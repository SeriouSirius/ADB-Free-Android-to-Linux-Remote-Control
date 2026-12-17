use std::net::SocketAddr;

use async_trait::async_trait;
use tokio::io::{AsyncWriteExt, BufReader, BufWriter};
use tokio::net::tcp::{OwnedReadHalf, OwnedWriteHalf};
use tokio::net::TcpStream;

use crate::protocol::{read_frame as proto_read_frame, write_frame as proto_write_frame, Frame};

use super::{
    SplitTransport, Transport, TransportCapabilities, TransportError, TransportReader,
    TransportWriter,
};

/// Primary Wi-Fi / USB-Tethering TCP transport with `TCP_NODELAY` enabled.
pub struct TcpTransport {
    reader: BufReader<OwnedReadHalf>,
    writer: BufWriter<OwnedWriteHalf>,
    peer_addr: SocketAddr,
}

pub struct TcpTransportReader {
    reader: BufReader<OwnedReadHalf>,
}

pub struct TcpTransportWriter {
    writer: BufWriter<OwnedWriteHalf>,
}

impl TcpTransport {
    pub async fn connect(addr: SocketAddr) -> Result<Self, TransportError> {
        let stream = TcpStream::connect(addr).await?;
        Self::from_stream(stream)
    }

    pub fn from_stream(stream: TcpStream) -> Result<Self, TransportError> {
        stream.set_nodelay(true)?;
        let peer_addr = stream.peer_addr()?;
        let (read_half, write_half) = stream.into_split();
        Ok(Self {
            reader: BufReader::with_capacity(64 * 1024, read_half),
            writer: BufWriter::with_capacity(64 * 1024, write_half),
            peer_addr,
        })
    }

    pub fn peer_addr(&self) -> SocketAddr {
        self.peer_addr
    }

    /// Splits the transport into independent full-duplex reader and writer halves.
    pub fn into_split(self) -> (TcpTransportReader, TcpTransportWriter, TransportCapabilities) {
        let caps = self.capabilities();
        (
            TcpTransportReader {
                reader: self.reader,
            },
            TcpTransportWriter {
                writer: self.writer,
            },
            caps,
        )
    }

    pub fn into_split_boxed(self) -> SplitTransport {
        let peer = self.peer_addr;
        let (reader, writer, caps) = self.into_split();
        SplitTransport {
            reader: Box::new(reader),
            writer: Box::new(writer),
            capabilities: caps,
            label: format!("Plain-TCP({peer})"),
        }
    }
}

#[async_trait]
impl Transport for TcpTransport {
    async fn read_frame(&mut self) -> Result<Frame, TransportError> {
        Ok(proto_read_frame(&mut self.reader).await?)
    }

    async fn write_frame(&mut self, frame: &Frame) -> Result<(), TransportError> {
        Ok(proto_write_frame(&mut self.writer, frame).await?)
    }

    async fn close(&mut self) -> Result<(), TransportError> {
        self.writer.flush().await?;
        self.writer.get_mut().shutdown().await?;
        Ok(())
    }

    fn capabilities(&self) -> TransportCapabilities {
        TransportCapabilities::WIFI_LAN
    }
}

#[async_trait]
impl TransportReader for TcpTransportReader {
    async fn read_frame(&mut self) -> Result<Frame, TransportError> {
        Ok(proto_read_frame(&mut self.reader).await?)
    }
}

#[async_trait]
impl TransportWriter for TcpTransportWriter {
    async fn write_frame(&mut self, frame: &Frame) -> Result<(), TransportError> {
        Ok(proto_write_frame(&mut self.writer, frame).await?)
    }

    async fn close(&mut self) -> Result<(), TransportError> {
        self.writer.flush().await?;
        self.writer.get_mut().shutdown().await?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{pb, video_flags};
    use tokio::net::TcpListener;

    #[tokio::test]
    async fn tcp_transport_loopback_roundtrip() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            let mut transport = TcpTransport::from_stream(stream).unwrap();
            let frame = transport.read_frame().await.unwrap();
            transport.write_frame(&frame).await.unwrap();
            transport.close().await.unwrap();
        });

        let mut client = TcpTransport::connect(addr).await.unwrap();
        let envelope = pb::Envelope {
            payload: Some(pb::envelope::Payload::DisplayMetrics(pb::DisplayMetrics {
                width: 1080,
                height: 1920,
                rotation_deg: 90,
            })),
        };
        let frame = Frame::from_envelope(&envelope).unwrap();
        client.write_frame(&frame).await.unwrap();

        let echoed = client.read_frame().await.unwrap();
        assert_eq!(echoed.decode_envelope().unwrap(), envelope);

        // Also test video frame helper parity.
        let vframe = Frame::video(video_flags::KEYFRAME, 123_456, &[0, 0, 0, 1, 0x65]).unwrap();
        assert_eq!(vframe.parse_video_payload().unwrap().0, 123_456);

        client.close().await.unwrap();
        server.await.unwrap();
    }
}
