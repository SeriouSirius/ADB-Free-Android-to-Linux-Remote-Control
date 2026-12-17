pub mod clipboard;
pub mod protocol;
pub mod session;
pub mod transport;
pub mod ui;
pub mod video;

use std::net::{IpAddr, SocketAddr};
use std::thread;
use std::time::Duration;

use clap::Parser;
use crossbeam_channel::bounded;
use tokio::sync::{mpsc, watch};
use tracing::{error, info};
use tracing_subscriber::EnvFilter;

use crate::protocol::pb;
use crate::session::SessionConfig;
use crate::ui::input::InputConfig;
use crate::video::{DecoderCommand, VideoCodec};

/// ADB-Free Android-to-Linux Remote Control desktop viewer.
#[derive(Debug, Parser)]
#[command(name = "linux-client", version, about)]
struct Args {
    /// IP address of the Android agent on the LAN (or USB-tethered subnet).
    #[arg(long, default_value = "127.0.0.1")]
    host: IpAddr,

    /// TCP port listening on the Android agent.
    #[arg(long, default_value_t = 27183)]
    port: u16,

    /// Requested target video bitrate in bits per second.
    #[arg(long, default_value_t = 16_000_000)]
    bitrate: u32,

    /// Requested maximum video frame rate.
    #[arg(long, default_value_t = 60)]
    fps: u32,

    /// Keep-alive ping interval in milliseconds.
    #[arg(long, default_value_t = 5_000)]
    ping_interval_ms: u64,

    /// Disable hardware video decoding (VA-API / NVDEC) and force software H.264/H.265 decoding.
    #[arg(long, default_value_t = false)]
    no_hwaccel: bool,

    /// Disable bidirectional OS clipboard synchronization.
    #[arg(long, default_value_t = false)]
    no_clipboard: bool,
}

fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(
            EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info")),
        )
        .init();

    let args = Args::parse();
    let addr = SocketAddr::new(args.host, args.port);
    let session_cfg = SessionConfig {
        addr,
        target_bitrate_bps: args.bitrate,
        max_fps: args.fps,
        ping_interval: Duration::from_millis(args.ping_interval_ms),
        enable_clipboard: !args.no_clipboard,
    };

    // Bounded channels connecting Tokio <-> Video Decoder Thread <-> SDL2 Main Thread.
    let (decoder_tx, decoder_rx) = bounded::<DecoderCommand>(6);
    let (frame_tx, frame_rx) = bounded(2);
    let (ui_tx, ui_rx) = bounded(16);
    let (outbound_tx, outbound_rx) = mpsc::channel::<pb::Envelope>(128);
    let (keyframe_req_tx, keyframe_req_rx) = mpsc::channel::<()>(4);
    let (shutdown_tx, shutdown_rx) = watch::channel(false);

    // Spawn dedicated OS thread for FFmpeg decoding (never blocks Tokio workers).
    let decoder_handle = video::spawn_decoder_thread(
        VideoCodec::H264,
        !args.no_hwaccel,
        decoder_rx,
        frame_tx,
        Box::new(move || {
            let _ = keyframe_req_tx.try_send(());
        }),
    )
    .expect("failed to spawn video decoder thread");

    // Spawn background Tokio runtime on its own OS thread, keeping OS main thread strictly for SDL2.
    let net_decoder_tx = decoder_tx.clone();
    let net_ui_tx = ui_tx.clone();
    let net_outbound_tx = outbound_tx.clone();
    let net_handle = thread::Builder::new()
        .name("tokio-network".to_string())
        .spawn(move || {
            let rt = tokio::runtime::Builder::new_multi_thread()
                .enable_all()
                .build()
                .expect("failed to build Tokio runtime");

            rt.block_on(async move {
                if let Err(err) = session::run_tcp_session(
                    session_cfg,
                    net_decoder_tx,
                    net_ui_tx,
                    net_outbound_tx,
                    outbound_rx,
                    keyframe_req_rx,
                    shutdown_rx,
                )
                .await
                {
                    error!(%err, "TCP session ended with error");
                }
            });
        })
        .expect("failed to spawn network thread");

    info!(%addr, "launching SDL2 viewer on main thread");
    let title = format!("Android Remote — Connecting to {addr}...");
    if let Err(err) = ui::run_viewer(&title, frame_rx, ui_rx, outbound_tx, InputConfig::default()) {
        error!(%err, "SDL2 viewer exited with error");
    }

    // Signal background threads to exit cleanly.
    let _ = shutdown_tx.send(true);
    let _ = decoder_tx.send(DecoderCommand::Shutdown);
    let _ = net_handle.join();
    let _ = decoder_handle.join();
}
