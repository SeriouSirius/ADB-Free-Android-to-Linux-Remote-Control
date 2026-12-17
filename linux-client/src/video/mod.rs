use std::ptr;
use std::sync::OnceLock;
use std::thread::{self, JoinHandle};

use bytes::Bytes;
use crossbeam_channel::{Receiver, Sender};
use ffmpeg_next as ffmpeg;
use ffmpeg_next::ffi;
use ffmpeg_next::format::Pixel;
use ffmpeg_next::software::scaling::{Context as Scaler, Flags as ScaleFlags};
use ffmpeg_next::util::frame::video::Video as VideoFrame;
use thiserror::Error;
use tracing::{debug, info, warn};

use crate::protocol::video_flags;

static FFMPEG_INIT: OnceLock<Result<(), String>> = OnceLock::new();

fn ensure_ffmpeg_init() -> Result<(), VideoError> {
    FFMPEG_INIT
        .get_or_init(|| ffmpeg::init().map_err(|e| e.to_string()))
        .clone()
        .map_err(VideoError::Init)
}

#[derive(Debug, Error)]
pub enum VideoError {
    #[error("failed to initialize FFmpeg: {0}")]
    Init(String),

    #[error("unsupported or missing decoder for codec: {0:?}")]
    DecoderNotFound(VideoCodec),

    #[error("FFmpeg error: {0}")]
    Ffmpeg(#[from] ffmpeg::Error),

    #[error("decoder stalled without producing frames; requesting keyframe")]
    NeedsKeyframe,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VideoCodec {
    H264,
    H265,
}

impl VideoCodec {
    pub fn from_wire_name(name: &str) -> Self {
        match name.to_ascii_lowercase().as_str() {
            "h265" | "hevc" => Self::H265,
            _ => Self::H264,
        }
    }

    pub fn wire_name(self) -> &'static str {
        match self {
            Self::H264 => "h264",
            Self::H265 => "h265",
        }
    }

    fn ffmpeg_id(self) -> ffmpeg::codec::Id {
        match self {
            Self::H264 => ffmpeg::codec::Id::H264,
            Self::H265 => ffmpeg::codec::Id::HEVC,
        }
    }
}

/// Raw Annex-B video packet received from the network transport.
#[derive(Debug, Clone)]
pub struct VideoPacket {
    pub flags: u8,
    pub pts_us: u64,
    pub data: Bytes,
}

/// Decoded YUV420P frame ready to upload into an SDL2 `IYUV` streaming texture.
#[derive(Debug, Clone)]
pub struct DecodedFrame {
    pub width: u32,
    pub height: u32,
    pub pts_us: u64,
    pub y_plane: Vec<u8>,
    pub u_plane: Vec<u8>,
    pub v_plane: Vec<u8>,
    pub y_stride: usize,
    pub u_stride: usize,
    pub v_stride: usize,
}

/// Commands sent from the Tokio network task to the dedicated decoder OS thread.
#[derive(Debug)]
pub enum DecoderCommand {
    Packet(VideoPacket),
    Reset { codec: VideoCodec },
    Shutdown,
}

/// Callback invoked when the decoder thread needs a fresh IDR keyframe from Android.
pub type KeyframeRequester = Box<dyn Fn() + Send + 'static>;

/// RAII wrapper holding a reusable FFmpeg hardware device context (`VA-API` / `CUDA`)
/// so rotation resets do not pay the ~300-500ms device re-open cost.
struct HwDeviceGuard {
    ptr: *mut ffi::AVBufferRef,
}

unsafe impl Send for HwDeviceGuard {}

impl HwDeviceGuard {
    fn try_create(codec: VideoCodec) -> Option<Self> {
        for dev_type in [
            ffi::AVHWDeviceType::AV_HWDEVICE_TYPE_VAAPI,
            ffi::AVHWDeviceType::AV_HWDEVICE_TYPE_CUDA,
        ] {
            unsafe {
                let mut hw_device_ctx: *mut ffi::AVBufferRef = ptr::null_mut();
                let ret = ffi::av_hwdevice_ctx_create(
                    &mut hw_device_ctx,
                    dev_type,
                    ptr::null(),
                    ptr::null_mut(),
                    0,
                );
                if ret >= 0 && !hw_device_ctx.is_null() {
                    info!(?dev_type, ?codec, "initialized hardware video decoder device");
                    return Some(Self { ptr: hw_device_ctx });
                }
            }
        }
        debug!(?codec, "no VA-API/CUDA hardware decoder available; using software decoder");
        None
    }

    fn attach_to(&self, ctx: &mut ffmpeg::codec::context::Context) -> bool {
        unsafe {
            let av_ctx = ctx.as_mut_ptr();
            (*av_ctx).hw_device_ctx = ffi::av_buffer_ref(self.ptr);
            !(*av_ctx).hw_device_ctx.is_null()
        }
    }
}

impl Drop for HwDeviceGuard {
    fn drop(&mut self) {
        if !self.ptr.is_null() {
            unsafe {
                ffi::av_buffer_unref(&mut self.ptr);
            }
        }
    }
}

/// Stateful FFmpeg decoder wrapping VA-API/CUDA hwaccel attempt with software fallback.
pub struct H264Decoder {
    codec: VideoCodec,
    allow_hwaccel: bool,
    hw_device: Option<HwDeviceGuard>,
    decoder: ffmpeg::decoder::Video,
    hw_active: bool,
    scaler: Option<ScalerState>,
    cached_config: Option<Bytes>,
    waiting_for_keyframe: bool,
    consecutive_empty_packets: u32,
}

struct ScalerState {
    src_format: Pixel,
    src_width: u32,
    src_height: u32,
    ctx: Scaler,
}

impl H264Decoder {
    pub fn new(codec: VideoCodec, allow_hwaccel: bool) -> Result<Self, VideoError> {
        ensure_ffmpeg_init()?;
        let hw_device = if allow_hwaccel {
            HwDeviceGuard::try_create(codec)
        } else {
            None
        };
        let (decoder, hw_active) = open_decoder(codec, hw_device.as_ref())?;
        Ok(Self {
            codec,
            allow_hwaccel,
            hw_device,
            decoder,
            hw_active,
            scaler: None,
            cached_config: None,
            waiting_for_keyframe: false,
            consecutive_empty_packets: 0,
        })
    }

    /// Re-initializes the underlying FFmpeg codec context (e.g., on screen rotation/resolution change)
    /// while reusing the opened VA-API/CUDA hardware device for fast rotation transitions.
    pub fn reset(&mut self, codec: VideoCodec) -> Result<(), VideoError> {
        self.codec = codec;
        let _ = self.decoder.send_eof();
        if self.allow_hwaccel && self.hw_device.is_none() {
            self.hw_device = HwDeviceGuard::try_create(codec);
        }
        let (decoder, hw_active) = open_decoder(codec, self.hw_device.as_ref())?;
        self.decoder = decoder;
        self.hw_active = hw_active;
        self.scaler = None;
        self.cached_config = None;
        self.waiting_for_keyframe = false;
        self.consecutive_empty_packets = 0;
        info!(?codec, hw_active, "video decoder reset");
        Ok(())
    }

    /// Decodes one incoming wire video packet and returns any produced YUV420P frames.
    pub fn decode_packet(&mut self, pkt: &VideoPacket) -> Result<Vec<DecodedFrame>, VideoError> {
        let is_config = (pkt.flags & video_flags::CONFIG) != 0;
        let is_keyframe = (pkt.flags & video_flags::KEYFRAME) != 0;

        if is_config {
            debug!(len = pkt.data.len(), "cached codec config (SPS/PPS)");
            self.cached_config = Some(pkt.data.clone());
            return Ok(Vec::new());
        }

        if self.waiting_for_keyframe && !is_keyframe {
            return Ok(Vec::new());
        }

        // Prepend cached SPS/PPS on keyframes when not already present to guarantee clean recovery.
        let mut combined;
        let payload_slice: &[u8] = if is_keyframe {
            if let Some(cfg) = &self.cached_config {
                combined = Vec::with_capacity(cfg.len() + pkt.data.len());
                combined.extend_from_slice(cfg);
                combined.extend_from_slice(&pkt.data);
                &combined
            } else {
                &pkt.data
            }
        } else {
            &pkt.data
        };

        let mut av_pkt = ffmpeg::Packet::copy(payload_slice);
        av_pkt.set_pts(Some(pkt.pts_us as i64));

        match self.decoder.send_packet(&av_pkt) {
            Ok(()) => {
                if is_keyframe {
                    self.waiting_for_keyframe = false;
                }
            }
            Err(err) => {
                // If hardware decoding fails mid-stream, fall back cleanly to software decoding.
                if self.hw_active {
                    warn!(%err, "hardware decoder failed; falling back to software decoder");
                    self.allow_hwaccel = false;
                    self.hw_device = None;
                    let (sw_dec, _) = open_decoder(self.codec, None)?;
                    self.decoder = sw_dec;
                    self.hw_active = false;
                    self.scaler = None;
                    self.waiting_for_keyframe = true;
                    self.consecutive_empty_packets = 0;
                    return Err(VideoError::NeedsKeyframe);
                }
                self.waiting_for_keyframe = true;
                self.consecutive_empty_packets = 0;
                return Err(VideoError::Ffmpeg(err));
            }
        }

        match self.drain_frames() {
            Ok(frames) => {
                if frames.is_empty() {
                    self.consecutive_empty_packets = self.consecutive_empty_packets.saturating_add(1);
                    if self.consecutive_empty_packets >= 8 {
                        self.waiting_for_keyframe = true;
                        self.consecutive_empty_packets = 0;
                        return Err(VideoError::NeedsKeyframe);
                    }
                } else {
                    self.consecutive_empty_packets = 0;
                }
                Ok(frames)
            }
            Err(err) if self.hw_active => {
                warn!(%err, "hardware frame transfer/decode failed; falling back to software decoder");
                self.allow_hwaccel = false;
                self.hw_device = None;
                let (sw_dec, _) = open_decoder(self.codec, None)?;
                self.decoder = sw_dec;
                self.hw_active = false;
                self.scaler = None;
                self.waiting_for_keyframe = true;
                self.consecutive_empty_packets = 0;
                Err(VideoError::NeedsKeyframe)
            }
            Err(err) => {
                self.waiting_for_keyframe = true;
                self.consecutive_empty_packets = 0;
                Err(err)
            }
        }
    }

    fn drain_frames(&mut self) -> Result<Vec<DecodedFrame>, VideoError> {
        let mut out = Vec::new();
        let mut raw = VideoFrame::empty();

        loop {
            match self.decoder.receive_frame(&mut raw) {
                Ok(()) => {
                    let sw_frame = if self.hw_active && is_hw_pixel_format(raw.format()) {
                        transfer_hw_frame(&raw)?
                    } else {
                        raw.clone()
                    };

                    let yuv = self.to_yuv420p(&sw_frame)?;
                    out.push(extract_decoded_frame(&yuv));
                }
                Err(ffmpeg::Error::Other { errno }) if errno == ffmpeg::error::EAGAIN => break,
                Err(ffmpeg::Error::Eof) => break,
                Err(err) => return Err(VideoError::Ffmpeg(err)),
            }
        }

        Ok(out)
    }

    fn to_yuv420p(&mut self, src: &VideoFrame) -> Result<VideoFrame, VideoError> {
        if src.format() == Pixel::YUV420P {
            return Ok(src.clone());
        }

        let w = src.width();
        let h = src.height();
        let fmt = src.format();

        let needs_rebuild = match &self.scaler {
            Some(s) => s.src_format != fmt || s.src_width != w || s.src_height != h,
            None => true,
        };

        if needs_rebuild {
            let ctx = Scaler::get(fmt, w, h, Pixel::YUV420P, w, h, ScaleFlags::BILINEAR)?;
            self.scaler = Some(ScalerState {
                src_format: fmt,
                src_width: w,
                src_height: h,
                ctx,
            });
        }

        let mut dst = VideoFrame::empty();
        dst.set_pts(src.pts());
        self.scaler.as_mut().unwrap().ctx.run(src, &mut dst)?;
        dst.set_pts(src.pts());
        Ok(dst)
    }
}

fn open_decoder(
    codec: VideoCodec,
    hw_device: Option<&HwDeviceGuard>,
) -> Result<(ffmpeg::decoder::Video, bool), VideoError> {
    let ff_codec = ffmpeg::decoder::find(codec.ffmpeg_id())
        .ok_or(VideoError::DecoderNotFound(codec))?;

    let mut ctx = ffmpeg::codec::context::Context::new_with_codec(ff_codec);
    let hw_active = hw_device.map(|d| d.attach_to(&mut ctx)).unwrap_or(false);

    // Configure low-latency flags on AVCodecContext.
    unsafe {
        let av_ctx = ctx.as_mut_ptr();
        (*av_ctx).flags |= ffi::AV_CODEC_FLAG_LOW_DELAY as i32;
        if !hw_active {
            // Single-threaded slice/frame decode minimizes buffering latency for interactive remote control.
            (*av_ctx).thread_count = 2;
        }
    }

    let video_decoder = ctx.decoder().video()?;
    Ok((video_decoder, hw_active))
}

fn is_hw_pixel_format(fmt: Pixel) -> bool {
    matches!(
        fmt,
        Pixel::VAAPI | Pixel::CUDA | Pixel::VDPAU | Pixel::DRM_PRIME | Pixel::VULKAN
    )
}

fn transfer_hw_frame(hw_frame: &VideoFrame) -> Result<VideoFrame, VideoError> {
    let mut sw_frame = VideoFrame::empty();
    let ret = unsafe { ffi::av_hwframe_transfer_data(sw_frame.as_mut_ptr(), hw_frame.as_ptr(), 0) };
    if ret < 0 {
        return Err(VideoError::Ffmpeg(ffmpeg::Error::from(ret)));
    }
    sw_frame.set_pts(hw_frame.pts());
    Ok(sw_frame)
}

fn copy_plane(src: &[u8], stride: usize, width: usize, height: usize) -> Vec<u8> {
    if stride == width && src.len() >= width * height {
        return src[..width * height].to_vec();
    }
    let mut dst = vec![0u8; width * height];
    for row in 0..height {
        let src_start = row * stride;
        let dst_start = row * width;
        if src_start + width <= src.len() {
            dst[dst_start..dst_start + width].copy_from_slice(&src[src_start..src_start + width]);
        }
    }
    dst
}

fn extract_decoded_frame(frame: &VideoFrame) -> DecodedFrame {
    let width = frame.width() as usize;
    let height = frame.height() as usize;
    let uv_width = width.div_ceil(2);
    let uv_height = height.div_ceil(2);

    let y_plane = copy_plane(frame.data(0), frame.stride(0), width, height);
    let u_plane = copy_plane(frame.data(1), frame.stride(1), uv_width, uv_height);
    let v_plane = copy_plane(frame.data(2), frame.stride(2), uv_width, uv_height);

    DecodedFrame {
        width: frame.width(),
        height: frame.height(),
        pts_us: frame.pts().unwrap_or(0).max(0) as u64,
        y_plane,
        u_plane,
        v_plane,
        y_stride: width,
        u_stride: uv_width,
        v_stride: uv_width,
    }
}

/// Spawns the dedicated OS thread for FFmpeg decoding (never runs inside Tokio workers).
pub fn spawn_decoder_thread(
    initial_codec: VideoCodec,
    allow_hwaccel: bool,
    cmd_rx: Receiver<DecoderCommand>,
    frame_tx: Sender<DecodedFrame>,
    request_keyframe: KeyframeRequester,
) -> std::io::Result<JoinHandle<()>> {
    thread::Builder::new()
        .name("video-decoder".to_string())
        .spawn(move || {
            let mut decoder = match H264Decoder::new(initial_codec, allow_hwaccel) {
                Ok(d) => d,
                Err(err) => {
                    warn!(%err, "failed to create video decoder");
                    return;
                }
            };

            while let Ok(cmd) = cmd_rx.recv() {
                match cmd {
                    DecoderCommand::Packet(pkt) => match decoder.decode_packet(&pkt) {
                        Ok(frames) => {
                            for frame in frames {
                                // Best-effort non-blocking handoff to SDL2; drop stale frames if UI lags.
                                let _ = frame_tx.try_send(frame);
                            }
                        }
                        Err(err) => {
                            warn!(%err, "video decode error; requesting keyframe");
                            request_keyframe();
                        }
                    },
                    DecoderCommand::Reset { codec } => {
                        if let Err(err) = decoder.reset(codec) {
                            warn!(%err, "failed to reset video decoder");
                        } else {
                            request_keyframe();
                        }
                    }
                    DecoderCommand::Shutdown => break,
                }
            }
            debug!("video decoder thread exiting");
        })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decoder_initializes_and_resets_cleanly() {
        let mut decoder = H264Decoder::new(VideoCodec::H264, false).unwrap();
        decoder.reset(VideoCodec::H264).unwrap();
        decoder.reset(VideoCodec::H265).unwrap();
        let mut hevc_decoder = H264Decoder::new(VideoCodec::H265, false).unwrap();
        hevc_decoder.reset(VideoCodec::H265).unwrap();
    }

    #[test]
    fn codec_wire_name_parsing() {
        assert_eq!(VideoCodec::from_wire_name("h264"), VideoCodec::H264);
        assert_eq!(VideoCodec::from_wire_name("H265"), VideoCodec::H265);
        assert_eq!(VideoCodec::from_wire_name("hevc"), VideoCodec::H265);
        assert_eq!(VideoCodec::from_wire_name("unknown"), VideoCodec::H264);
    }
}
