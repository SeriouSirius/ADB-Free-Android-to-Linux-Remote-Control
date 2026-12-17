pub mod priority_queue;
pub mod tcp;

use async_trait::async_trait;
use thiserror::Error;

use crate::protocol::{Frame, ProtocolError};

#[derive(Debug, Error)]
pub enum TransportError {
    #[error("protocol error: {0}")]
    Protocol(#[from] ProtocolError),

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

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

    pub const BLUETOOTH_RFCOMM: Self = Self {
        max_recommended_bitrate_bps: 800_000,
        max_recommended_fps: 10,
        supports_video: true,
    };
}

/// Transport-agnostic async framing interface implemented by Wi-Fi TCP, Bluetooth RFCOMM, and USB.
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
