pub mod mdns;
pub mod priority_queue;
pub mod tcp;
pub mod tls;
pub mod usb;

use async_trait::async_trait;
use thiserror::Error;

use crate::protocol::{Frame, ProtocolError};

#[derive(Debug, Error)]
pub enum TransportError {
    #[error("protocol error: {0}")]
    Protocol(#[from] ProtocolError),

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("TLS / pairing error: {0}")]
    Tls(String),

    #[error("mDNS discovery error: {0}")]
    Discovery(String),

    #[error("USB transport error: {0}")]
    Usb(String),

    #[error("transport timed out: {0}")]
    Timeout(String),

    #[error("transport closed")]
    Closed,
}

/// Capabilities exposed by each transport so upper layers can adapt bitrate/FPS automatically.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TransportCapabilities {
    pub max_recommended_bitrate_bps: u32,
    pub max_recommended_fps: u32,
    pub supports_video: bool,
}

impl TransportCapabilities {
    pub const WIFI_LAN: Self = Self {
        max_recommended_bitrate_bps: 30_000_000,
        max_recommended_fps: 60,
        supports_video: true,
    };

    pub const USB_AOA: Self = Self {
        max_recommended_bitrate_bps: 30_000_000,
        max_recommended_fps: 60,
        supports_video: true,
    };
}

/// Transport-agnostic async framing interface implemented by Wi-Fi TCP/TLS and USB transports.
#[async_trait]
pub trait Transport: Send + Sync {
    async fn read_frame(&mut self) -> Result<Frame, TransportError>;
    async fn write_frame(&mut self, frame: &Frame) -> Result<(), TransportError>;
    async fn close(&mut self) -> Result<(), TransportError>;
    fn capabilities(&self) -> TransportCapabilities;
}

/// Read half of a full-duplex transport.
#[async_trait]
pub trait TransportReader: Send {
    async fn read_frame(&mut self) -> Result<Frame, TransportError>;
}

/// Write half of a full-duplex transport.
#[async_trait]
pub trait TransportWriter: Send {
    async fn write_frame(&mut self, frame: &Frame) -> Result<(), TransportError>;
    async fn close(&mut self) -> Result<(), TransportError>;
}

/// Boxed full-duplex transport endpoints + capabilities consumed by the transport-agnostic session.
pub struct SplitTransport {
    pub reader: Box<dyn TransportReader>,
    pub writer: Box<dyn TransportWriter>,
    pub capabilities: TransportCapabilities,
    pub label: String,
}
