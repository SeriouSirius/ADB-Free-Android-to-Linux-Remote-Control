use bytes::{Buf, BufMut, Bytes, BytesMut};
use prost::Message;
use thiserror::Error;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub mod pb {
    include!(concat!(env!("OUT_DIR"), "/remote.v1.rs"));
}

/// Fixed 6-byte big-endian outer frame header size:
/// `[channel: u8][flags: u8][payload_len: u32]`.
pub const HEADER_LEN: usize = 6;

/// Hard cap on any single frame payload (8 MiB) to protect against malformed streams.
pub const MAX_PAYLOAD_LEN: usize = 8 * 1024 * 1024;

/// Prefix length inside video and audio channel payloads: 8-byte big-endian `pts_us`.
pub const VIDEO_PTS_LEN: usize = 8;
pub const AUDIO_PTS_LEN: usize = 8;

/// Wire protocol version exchanged in `Handshake`.
pub const PROTOCOL_VERSION: u32 = 1;

/// Multiplexed frame channels.
pub mod channel {
    /// Video stream (Android -> Linux): `[8-byte pts_us][raw Annex-B NAL unit(s)]`.
    pub const VIDEO: u8 = 0x01;
    /// Bidirectional Protobuf `remote.v1.Envelope`.
    pub const CONTROL: u8 = 0x02;
    /// Keep-alive Ping/Pong (`8-byte u64 timestamp`).
    pub const PING_PONG: u8 = 0x03;
    /// Audio stream (Android -> Linux): `[8-byte pts_us][raw PCM s16le or Opus bytes]`.
    pub const AUDIO: u8 = 0x04;
}

/// Flags for `channel::AUDIO` frames.
pub mod audio_flags {
    /// Raw 16-bit signed little-endian interleaved PCM (`pcm_s16le`).
    pub const PCM_S16LE: u8 = 0x00;
    /// Reserved for Opus packet payloads.
    pub const OPUS: u8 = 0x01;
}

/// Flags for `channel::VIDEO` frames.
pub mod video_flags {
    pub const NONE: u8 = 0x00;
    /// Codec configuration packet (SPS/PPS or VPS/SPS/PPS).
    pub const CONFIG: u8 = 0x01;
    /// Keyframe (IDR).
    pub const KEYFRAME: u8 = 0x02;
}

/// Flags for `channel::CONTROL` frames.
pub mod control_flags {
    /// Raw Protobuf-encoded `remote.v1.Envelope`.
    pub const RAW_PROTOBUF: u8 = 0x00;
}

/// Flags for `channel::PING_PONG` frames.
pub mod ping_flags {
    pub const PING: u8 = 0x00;
    pub const PONG: u8 = 0x01;
}

#[derive(Debug, Error)]
pub enum ProtocolError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("frame payload length {0} exceeds hard cap of {MAX_PAYLOAD_LEN} bytes")]
    PayloadTooLarge(usize),

    #[error("invalid video payload: expected at least {VIDEO_PTS_LEN} bytes, got {0}")]
    VideoPayloadTooShort(usize),

    #[error("invalid audio payload: expected at least {AUDIO_PTS_LEN} bytes, got {0}")]
    AudioPayloadTooShort(usize),

    #[error("invalid ping/pong payload: expected 8 bytes, got {0}")]
    InvalidPingPayload(usize),

    #[error("protobuf decode error: {0}")]
    ProtobufDecode(#[from] prost::DecodeError),
}

/// Outer multiplexing frame carried identically across Wi-Fi, Bluetooth, and USB transports.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub channel: u8,
    pub flags: u8,
    pub payload: Bytes,
}

impl Frame {
    pub fn new(channel: u8, flags: u8, payload: impl Into<Bytes>) -> Result<Self, ProtocolError> {
        let payload = payload.into();
        if payload.len() > MAX_PAYLOAD_LEN {
            return Err(ProtocolError::PayloadTooLarge(payload.len()));
        }
        Ok(Self {
            channel,
            flags,
            payload,
        })
    }

    pub fn from_envelope(envelope: &pb::Envelope) -> Result<Self, ProtocolError> {
        let mut buf = BytesMut::with_capacity(envelope.encoded_len());
        envelope
            .encode(&mut buf)
            .expect("BytesMut always has sufficient capacity");
        Self::new(channel::CONTROL, control_flags::RAW_PROTOBUF, buf.freeze())
    }

    pub fn decode_envelope(&self) -> Result<pb::Envelope, ProtocolError> {
        Ok(pb::Envelope::decode(self.payload.as_ref())?)
    }

    pub fn video(flags: u8, pts_us: u64, nal_bytes: &[u8]) -> Result<Self, ProtocolError> {
        let total_len = VIDEO_PTS_LEN
            .checked_add(nal_bytes.len())
            .ok_or(ProtocolError::PayloadTooLarge(usize::MAX))?;
        if total_len > MAX_PAYLOAD_LEN {
            return Err(ProtocolError::PayloadTooLarge(total_len));
        }
        let mut buf = BytesMut::with_capacity(total_len);
        buf.put_u64(pts_us);
        buf.put_slice(nal_bytes);
        Ok(Self {
            channel: channel::VIDEO,
            flags,
            payload: buf.freeze(),
        })
    }

    pub fn parse_video_payload(&self) -> Result<(u64, Bytes), ProtocolError> {
        if self.payload.len() < VIDEO_PTS_LEN {
            return Err(ProtocolError::VideoPayloadTooShort(self.payload.len()));
        }
        let mut header = &self.payload[..VIDEO_PTS_LEN];
        let pts_us = header.get_u64();
        let nal = self.payload.slice(VIDEO_PTS_LEN..);
        Ok((pts_us, nal))
    }

    pub fn audio(flags: u8, pts_us: u64, audio_bytes: &[u8]) -> Result<Self, ProtocolError> {
        let total_len = AUDIO_PTS_LEN
            .checked_add(audio_bytes.len())
            .ok_or(ProtocolError::PayloadTooLarge(usize::MAX))?;
        if total_len > MAX_PAYLOAD_LEN {
            return Err(ProtocolError::PayloadTooLarge(total_len));
        }
        let mut buf = BytesMut::with_capacity(total_len);
        buf.put_u64(pts_us);
        buf.put_slice(audio_bytes);
        Ok(Self {
            channel: channel::AUDIO,
            flags,
            payload: buf.freeze(),
        })
    }

    pub fn parse_audio_payload(&self) -> Result<(u64, Bytes), ProtocolError> {
        if self.payload.len() < AUDIO_PTS_LEN {
            return Err(ProtocolError::AudioPayloadTooShort(self.payload.len()));
        }
        let mut header = &self.payload[..AUDIO_PTS_LEN];
        let pts_us = header.get_u64();
        let data = self.payload.slice(AUDIO_PTS_LEN..);
        Ok((pts_us, data))
    }

    pub fn ping(timestamp_ms: u64) -> Self {
        let mut buf = BytesMut::with_capacity(8);
        buf.put_u64(timestamp_ms);
        Self {
            channel: channel::PING_PONG,
            flags: ping_flags::PING,
            payload: buf.freeze(),
        }
    }

    pub fn pong(timestamp_ms: u64) -> Self {
        let mut buf = BytesMut::with_capacity(8);
        buf.put_u64(timestamp_ms);
        Self {
            channel: channel::PING_PONG,
            flags: ping_flags::PONG,
            payload: buf.freeze(),
        }
    }

    pub fn parse_ping_timestamp(&self) -> Result<u64, ProtocolError> {
        if self.payload.len() != 8 {
            return Err(ProtocolError::InvalidPingPayload(self.payload.len()));
        }
        let mut slice = self.payload.as_ref();
        Ok(slice.get_u64())
    }

    pub fn encode_header(&self) -> Result<[u8; HEADER_LEN], ProtocolError> {
        let len = self.payload.len();
        if len > MAX_PAYLOAD_LEN {
            return Err(ProtocolError::PayloadTooLarge(len));
        }
        let len_bytes = (len as u32).to_be_bytes();
        Ok([
            self.channel,
            self.flags,
            len_bytes[0],
            len_bytes[1],
            len_bytes[2],
            len_bytes[3],
        ])
    }

    pub fn encode_to_bytes(&self) -> Result<Bytes, ProtocolError> {
        let header = self.encode_header()?;
        let mut out = BytesMut::with_capacity(HEADER_LEN + self.payload.len());
        out.put_slice(&header);
        out.put_slice(&self.payload);
        Ok(out.freeze())
    }
}

/// Decodes a 6-byte big-endian outer frame header into `(channel, flags, payload_len)`.
pub fn decode_header(header: [u8; HEADER_LEN]) -> Result<(u8, u8, usize), ProtocolError> {
    let channel = header[0];
    let flags = header[1];
    let payload_len = u32::from_be_bytes([header[2], header[3], header[4], header[5]]) as usize;
    if payload_len > MAX_PAYLOAD_LEN {
        return Err(ProtocolError::PayloadTooLarge(payload_len));
    }
    Ok((channel, flags, payload_len))
}

/// Reads a single length-prefixed frame from an async reader, enforcing the 8 MiB hard cap.
pub async fn read_frame<R: AsyncRead + Unpin>(reader: &mut R) -> Result<Frame, ProtocolError> {
    let mut header = [0u8; HEADER_LEN];
    reader.read_exact(&mut header).await?;
    let (channel, flags, payload_len) = decode_header(header)?;

    let mut payload = vec![0u8; payload_len];
    if payload_len > 0 {
        reader.read_exact(&mut payload).await?;
    }

    Ok(Frame {
        channel,
        flags,
        payload: Bytes::from(payload),
    })
}

/// Writes a single length-prefixed frame to an async writer.
pub async fn write_frame<W: AsyncWrite + Unpin>(
    writer: &mut W,
    frame: &Frame,
) -> Result<(), ProtocolError> {
    let header = frame.encode_header()?;
    writer.write_all(&header).await?;
    if !frame.payload.is_empty() {
        writer.write_all(&frame.payload).await?;
    }
    writer.flush().await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn golden_video_frame_encoding() {
        let nal = [0x00u8, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E];
        let frame = Frame::video(video_flags::CONFIG, 0x0102_0304_0506_0708, &nal).unwrap();
        let raw = frame.encode_to_bytes().unwrap();

        let expected: Vec<u8> = vec![
            0x01, // channel = VIDEO
            0x01, // flags = CONFIG (SPS/PPS)
            0x00, 0x00, 0x00, 0x10, // payload_len = 16 (8 pts + 8 nal)
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, // pts_us big-endian
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E, // Annex-B NAL
        ];
        assert_eq!(raw.as_ref(), expected.as_slice());

        let (pts, parsed_nal) = frame.parse_video_payload().unwrap();
        assert_eq!(pts, 0x0102_0304_0506_0708);
        assert_eq!(parsed_nal.as_ref(), &nal);
    }

    #[tokio::test]
    async fn async_roundtrip_envelope_and_ping() {
        let envelope = pb::Envelope {
            payload: Some(pb::envelope::Payload::Handshake(pb::Handshake {
                protocol_version: PROTOCOL_VERSION,
                device_name: "Pixel-Test".to_string(),
                video_width: 1080,
                video_height: 2400,
                rotation_deg: 0,
                codec: "h264".to_string(),
            })),
        };
        let control_frame = Frame::from_envelope(&envelope).unwrap();
        let ping_frame = Frame::ping(1_700_000_000_000);

        let mut wire = Vec::new();
        write_frame(&mut wire, &control_frame).await.unwrap();
        write_frame(&mut wire, &ping_frame).await.unwrap();

        let mut cursor = Cursor::new(wire);
        let decoded_control = read_frame(&mut cursor).await.unwrap();
        assert_eq!(decoded_control.channel, channel::CONTROL);
        assert_eq!(decoded_control.flags, control_flags::RAW_PROTOBUF);
        assert_eq!(decoded_control.decode_envelope().unwrap(), envelope);

        let decoded_ping = read_frame(&mut cursor).await.unwrap();
        assert_eq!(decoded_ping.channel, channel::PING_PONG);
        assert_eq!(decoded_ping.flags, ping_flags::PING);
        assert_eq!(
            decoded_ping.parse_ping_timestamp().unwrap(),
            1_700_000_000_000
        );
    }

    #[tokio::test]
    async fn rejects_payload_over_8_mib() {
        let oversized = (MAX_PAYLOAD_LEN as u32 + 1).to_be_bytes();
        let wire = vec![
            channel::VIDEO,
            video_flags::KEYFRAME,
            oversized[0],
            oversized[1],
            oversized[2],
            oversized[3],
        ];
        let mut cursor = Cursor::new(wire);
        let err = read_frame(&mut cursor).await.unwrap_err();
        assert!(matches!(err, ProtocolError::PayloadTooLarge(n) if n == MAX_PAYLOAD_LEN + 1));
    }

    #[test]
    fn rejects_short_video_payload() {
        let frame = Frame::new(channel::VIDEO, video_flags::NONE, vec![1, 2, 3]).unwrap();
        let err = frame.parse_video_payload().unwrap_err();
        assert!(matches!(err, ProtocolError::VideoPayloadTooShort(3)));
    }

    #[test]
    fn golden_audio_frame_encoding() {
        let pcm = [0x01u8, 0x00, 0xFF, 0x7F];
        let frame = Frame::audio(audio_flags::PCM_S16LE, 0x0000_0000_0000_4E20, &pcm).unwrap();
        let raw = frame.encode_to_bytes().unwrap();

        let expected: Vec<u8> = vec![
            0x04, // channel = AUDIO
            0x00, // flags = PCM_S16LE
            0x00, 0x00, 0x00, 0x0C, // payload_len = 12 (8 pts + 4 pcm)
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x4E, 0x20, // pts_us = 20000
            0x01, 0x00, 0xFF, 0x7F, // pcm_s16le samples
        ];
        assert_eq!(raw.as_ref(), expected.as_slice());

        let (pts, data) = frame.parse_audio_payload().unwrap();
        assert_eq!(pts, 20_000);
        assert_eq!(data.as_ref(), &pcm);
    }
}
