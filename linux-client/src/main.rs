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
use crate::transport::mdns::{discover_devices, DiscoveredDevice};
use crate::transport::tcp::TcpTransport;
use crate::transport::tls::{default_trust_store_path, TlsTcpTransport, TlsTrustPolicy};
use crate::transport::usb::{detect_usb_tether_gateway, UsbAoaTransport};
use crate::transport::{SplitTransport, TransportError};
use crate::ui::input::InputConfig;
use crate::video::{DecoderCommand, VideoCodec};

/// ADB-Free Android-to-Linux Remote Control desktop viewer.
#[derive(Debug, Parser)]
#[command(name = "linux-client", version, about)]
struct Args {
    /// IP address of the Android agent on the LAN (if omitted, auto-discovers via mDNS).
    #[arg(long)]
    host: Option<IpAddr>,

    /// TCP port listening on the Android agent.
    #[arg(long, default_value_t = 27183)]
    port: u16,

    /// Discover Android agents on LAN via mDNS (`_androidremote._tcp`), list them, and exit.
    #[arg(long, default_value_t = false)]
    discover: bool,

    /// mDNS discovery timeout in milliseconds.
    #[arg(long, default_value_t = 3_000)]
    discover_timeout_ms: u64,

    /// Auto-detect Android USB Tethering (RNDIS) gateway IP and connect over TCP/TLS.
    #[arg(long, default_value_t = false)]
    usb_tether: bool,

    /// Connect directly via Android Open Accessory (USB AOA bulk endpoints; zero ADB).
    #[arg(long, default_value_t = false)]
    usb_aoa: bool,

    /// 6-digit TLS pairing PIN displayed on the Android agent (bypasses interactive prompt).
    #[arg(long)]
    pin: Option<String>,

    /// Disable TLS encryption and connect with plaintext TCP (not recommended on shared Wi-Fi).
    #[arg(long, default_value_t = false)]
    no_tls: bool,

    /// Disable video streaming (`max_fps = 0`) for control + clipboard only.
    #[arg(long, default_value_t = false)]
    control_only: bool,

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

enum ResolvedTarget {
    Tcp {
        addr: SocketAddr,
        use_tls: bool,
        peer_key: String,
    },
    UsbAoa,
}

fn resolve_target(args: &Args) -> Result<ResolvedTarget, String> {
    if args.usb_aoa {
        return Ok(ResolvedTarget::UsbAoa);
    }
    if args.usb_tether {
        let gw = detect_usb_tether_gateway().ok_or_else(|| {
            "No USB Tethering (RNDIS) network interface detected. Enable USB Tethering on Android or pass --host <ip>."
                .to_string()
        })?;
        info!(%gw, "detected Android USB Tethering gateway");
        return Ok(ResolvedTarget::Tcp {
            addr: SocketAddr::new(gw, args.port),
            use_tls: !args.no_tls,
            peer_key: format!("usb:{gw}:{}", args.port),
        });
    }
    if let Some(host) = args.host {
        return Ok(ResolvedTarget::Tcp {
            addr: SocketAddr::new(host, args.port),
            use_tls: !args.no_tls,
            peer_key: format!("{host}:{}", args.port),
        });
    }

    // Auto-discover via mDNS (`_androidremote._tcp`).
    info!("no --host specified; browsing LAN via mDNS (_androidremote._tcp)...");
    let devices = discover_devices(Duration::from_millis(args.discover_timeout_ms))
        .map_err(|e| e.to_string())?;
    let dev = devices.into_iter().next().ok_or_else(|| {
        "No Android Remote Agent found via mDNS. Pass --host <IP>, --usb-tether, or --usb-aoa."
            .to_string()
    })?;
    Ok(ResolvedTarget::Tcp {
        addr: SocketAddr::new(dev.host, dev.port),
        use_tls: !args.no_tls && dev.tls_enabled,
        peer_key: format!("{}:{}", dev.device_name.replace(' ', "_"), dev.port),
    })
}

fn print_discovered_devices(devices: &[DiscoveredDevice]) {
    if devices.is_empty() {
        println!("No Android Remote Agent found on LAN (_androidremote._tcp).");
        return;
    }
    println!("Discovered Android Remote Agent(s):");
    for (idx, d) in devices.iter().enumerate() {
        let tls_str = if d.tls_enabled { "TLS" } else { "PLAIN" };
        let fp_str = d.cert_fp_prefix.as_deref().unwrap_or("-");
        println!(
            "  [{}] {}  {}:{}  [{} fp={}]",
            idx + 1,
            d.device_name,
            d.host,
            d.port,
            tls_str,
            fp_str
        );
    }
}

async fn open_transport(
    target: ResolvedTarget,
    pin: Option<String>,
) -> Result<SplitTransport, TransportError> {
    match target {
        ResolvedTarget::Tcp {
            addr,
            use_tls,
            peer_key,
        } => {
            if use_tls {
                let store_path = default_trust_store_path();
                let policy = match pin {
                    Some(expected_pin) => TlsTrustPolicy::Pin {
                        expected_pin,
                        peer_key,
                        trust_store_path: Some(store_path),
                    },
                    None => TlsTrustPolicy::TrustStoreOrPrompt {
                        peer_key,
                        trust_store_path: store_path,
                    },
                };
                info!(%addr, "connecting over encrypted TCP+TLS");
                let tls = TlsTcpTransport::connect(addr, policy).await?;
                Ok(tls.into_split_boxed())
            } else {
                info!(%addr, "connecting over plaintext TCP (--no-tls)");
                let tcp = TcpTransport::connect(addr).await?;
                Ok(tcp.into_split_boxed())
            }
        }
        ResolvedTarget::UsbAoa => {
            tokio::task::spawn_blocking(UsbAoaTransport::connect)
                .await
                .map_err(|e| TransportError::Usb(format!("USB AOA connect join error: {e}")))?
        }
    }
}

fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(
            EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info")),
        )
        .init();

    let args = Args::parse();

    if args.discover {
        match discover_devices(Duration::from_millis(args.discover_timeout_ms)) {
            Ok(devices) => print_discovered_devices(&devices),
            Err(err) => {
                error!(%err, "mDNS discovery failed");
                std::process::exit(1);
            }
        }
        return;
    }

    let target = match resolve_target(&args) {
        Ok(t) => t,
        Err(msg) => {
            error!("{msg}");
            std::process::exit(1);
        }
    };

    let target_desc = match &target {
        ResolvedTarget::Tcp { addr, use_tls: true, .. } => format!("TLS {addr}"),
        ResolvedTarget::Tcp { addr, use_tls: false, .. } => format!("TCP {addr}"),
        ResolvedTarget::UsbAoa => "USB AOA".to_string(),
    };

    let session_cfg = SessionConfig {
        target_bitrate_bps: args.bitrate,
        max_fps: args.fps,
        control_only: args.control_only,
        ping_interval: Duration::from_millis(args.ping_interval_ms),
        enable_clipboard: !args.no_clipboard,
    };

    // Establish transport BEFORE launching the SDL2 window so interactive TLS 6-digit PIN
    // confirmation in the terminal is cleanly visible before the window steals focus.
    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("failed to build Tokio runtime");

    let split_transport = match rt.block_on(open_transport(target, args.pin.clone())) {
        Ok(t) => t,
        Err(err) => {
            error!(%err, "failed to establish transport connection");
            std::process::exit(1);
        }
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

    // Move Tokio runtime onto background OS thread, keeping OS main thread strictly for SDL2.
    let net_decoder_tx = decoder_tx.clone();
    let net_ui_tx = ui_tx.clone();
    let net_outbound_tx = outbound_tx.clone();
    let net_handle = thread::Builder::new()
        .name("tokio-network".to_string())
        .spawn(move || {
            rt.block_on(async move {
                if let Err(err) = session::run_session(
                    split_transport,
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
                    error!(%err, "remote session ended with error");
                }
            });
        })
        .expect("failed to spawn network thread");

    info!(%target_desc, "launching SDL2 viewer on main thread");
    let title = format!("Android Remote — {target_desc}");
    if let Err(err) = ui::run_viewer(&title, frame_rx, ui_rx, outbound_tx, InputConfig::default()) {
        error!(%err, "SDL2 viewer exited with error");
    }

    // Signal background threads to exit cleanly.
    let _ = shutdown_tx.send(true);
    let _ = decoder_tx.send(DecoderCommand::Shutdown);
    let _ = net_handle.join();
    let _ = decoder_handle.join();
}
