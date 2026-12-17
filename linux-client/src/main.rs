pub mod audio;
pub mod clipboard;
pub mod protocol;
pub mod session;
pub mod transport;
pub mod ui;
pub mod video;

use std::net::{IpAddr, SocketAddr};
use std::thread;
use std::time::{Duration, Instant};

use clap::{Parser, ValueEnum};
use crossbeam_channel::bounded;
use tokio::sync::{mpsc, watch};
use tracing::{error, info, warn};
use tracing_subscriber::EnvFilter;

use crate::protocol::pb;
use crate::session::{SessionChannels, SessionConfig};
use crate::transport::mdns::{discover_devices, DiscoveredDevice};
use crate::transport::tcp::TcpTransport;
use crate::transport::tls::{default_trust_store_path, TlsTcpTransport, TlsTrustPolicy};
use crate::transport::usb::{detect_usb_tether_gateway, UsbAoaTransport};
use crate::transport::{SplitTransport, TransportError};
use crate::ui::input::InputConfig;
use crate::ui::UiNotification;
use crate::video::{DecoderCommand, VideoCodec};

#[derive(Debug, Clone, Copy, PartialEq, Eq, ValueEnum)]
enum CodecArg {
    /// Use the codec selected on the Android agent (defaults to H.264).
    Auto,
    /// Force H.264 (AVC).
    H264,
    /// Request H.265 (HEVC), automatically falling back to H.264 if unsupported.
    #[value(alias = "hevc")]
    H265,
}

impl CodecArg {
    fn to_preferred(self) -> Option<VideoCodec> {
        match self {
            Self::Auto => None,
            Self::H264 => Some(VideoCodec::H264),
            Self::H265 => Some(VideoCodec::H265),
        }
    }
}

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

    /// Preferred video codec (`auto`, `h264`, or `h265`/`hevc`).
    #[arg(long, value_enum, default_value_t = CodecArg::Auto)]
    codec: CodecArg,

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

    /// Disable Android internal audio forwarding (`AudioPlaybackCapture`).
    #[arg(long, default_value_t = false)]
    no_audio: bool,

    /// Linux-side playback volume cap percentage (`0..=100`, applied on top of Android volume).
    #[arg(long, default_value_t = 100)]
    audio_volume: u8,

    /// Disable automatic reconnection when the transport drops unexpectedly.
    #[arg(long, default_value_t = false)]
    no_reconnect: bool,
}

#[derive(Debug, Clone)]
enum ReconnectTarget {
    DirectTcp {
        addr: SocketAddr,
        use_tls: bool,
        peer_key: String,
    },
    Mdns {
        last_addr: SocketAddr,
        last_use_tls: bool,
        last_peer_key: String,
        allow_tls: bool,
        discover_timeout: Duration,
    },
    UsbTether {
        port: u16,
        use_tls: bool,
        last_addr: SocketAddr,
        last_peer_key: String,
    },
    UsbAoa,
}

impl ReconnectTarget {
    fn description(&self) -> String {
        match self {
            Self::DirectTcp { addr, use_tls: true, .. }
            | Self::Mdns { last_addr: addr, last_use_tls: true, .. }
            | Self::UsbTether { last_addr: addr, use_tls: true, .. } => format!("TLS {addr}"),
            Self::DirectTcp { addr, use_tls: false, .. }
            | Self::Mdns { last_addr: addr, last_use_tls: false, .. }
            | Self::UsbTether { last_addr: addr, use_tls: false, .. } => format!("TCP {addr}"),
            Self::UsbAoa => "USB AOA".to_string(),
        }
    }
}

fn resolve_target(args: &Args) -> Result<ReconnectTarget, String> {
    if args.usb_aoa {
        return Ok(ReconnectTarget::UsbAoa);
    }
    if args.usb_tether {
        let gw = detect_usb_tether_gateway().ok_or_else(|| {
            "No USB Tethering (RNDIS) network interface detected. Enable USB Tethering on Android or pass --host <ip>."
                .to_string()
        })?;
        info!(%gw, "detected Android USB Tethering gateway");
        return Ok(ReconnectTarget::UsbTether {
            port: args.port,
            use_tls: !args.no_tls,
            last_addr: SocketAddr::new(gw, args.port),
            last_peer_key: format!("usb:{gw}:{}", args.port),
        });
    }
    if let Some(host) = args.host {
        return Ok(ReconnectTarget::DirectTcp {
            addr: SocketAddr::new(host, args.port),
            use_tls: !args.no_tls,
            peer_key: format!("{host}:{}", args.port),
        });
    }

    // Auto-discover via mDNS (`_androidremote._tcp`).
    info!("no --host specified; browsing LAN via mDNS (_androidremote._tcp)...");
    let discover_timeout = Duration::from_millis(args.discover_timeout_ms);
    let devices = discover_devices(discover_timeout).map_err(|e| e.to_string())?;
    let dev = devices.into_iter().next().ok_or_else(|| {
        "No Android Remote Agent found via mDNS. Pass --host <IP>, --usb-tether, or --usb-aoa."
            .to_string()
    })?;
    Ok(ReconnectTarget::Mdns {
        last_addr: SocketAddr::new(dev.host, dev.port),
        last_use_tls: !args.no_tls && dev.tls_enabled,
        last_peer_key: format!("{}:{}", dev.device_name.replace(' ', "_"), dev.port),
        allow_tls: !args.no_tls,
        discover_timeout,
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

async fn connect_tcp_endpoint(
    addr: SocketAddr,
    use_tls: bool,
    peer_key: String,
    pin: Option<String>,
    interactive_prompt: bool,
) -> Result<SplitTransport, TransportError> {
    if use_tls {
        let store_path = default_trust_store_path();
        let policy = match pin {
            Some(expected_pin) => TlsTrustPolicy::Pin {
                expected_pin,
                peer_key,
                trust_store_path: Some(store_path),
            },
            None if interactive_prompt => TlsTrustPolicy::TrustStoreOrPrompt {
                peer_key,
                trust_store_path: store_path,
            },
            None => TlsTrustPolicy::TrustStoreOnly {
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

async fn open_transport(
    target: &mut ReconnectTarget,
    pin: Option<String>,
    interactive_prompt: bool,
) -> Result<SplitTransport, TransportError> {
    const RECONNECT_TIMEOUT: Duration = Duration::from_secs(5);

    match target {
        ReconnectTarget::DirectTcp {
            addr,
            use_tls,
            peer_key,
        } => {
            let fut = connect_tcp_endpoint(
                *addr,
                *use_tls,
                peer_key.clone(),
                pin,
                interactive_prompt,
            );
            if interactive_prompt {
                fut.await
            } else {
                tokio::time::timeout(RECONNECT_TIMEOUT, fut)
                    .await
                    .map_err(|_| TransportError::Timeout(format!("connect to {addr} timed out")))?
            }
        }

        ReconnectTarget::Mdns {
            last_addr,
            last_use_tls,
            last_peer_key,
            allow_tls,
            discover_timeout,
        } => {
            let direct = connect_tcp_endpoint(
                *last_addr,
                *last_use_tls,
                last_peer_key.clone(),
                pin.clone(),
                interactive_prompt,
            );
            let direct_res = if interactive_prompt {
                direct.await
            } else {
                tokio::time::timeout(RECONNECT_TIMEOUT, direct)
                    .await
                    .map_err(|_| TransportError::Timeout(format!("connect to {last_addr} timed out")))?
            };
            if direct_res.is_ok() || interactive_prompt {
                return direct_res;
            }

            // Re-browse mDNS in case the Android device's LAN IP changed while disconnected.
            let timeout = *discover_timeout;
            info!("direct reconnect to {last_addr} failed; re-browsing mDNS...");
            let devices = tokio::task::spawn_blocking(move || discover_devices(timeout))
                .await
                .map_err(|e| TransportError::Discovery(format!("mDNS join error: {e}")))??;
            let Some(dev) = devices.into_iter().next() else {
                return direct_res;
            };
            *last_addr = SocketAddr::new(dev.host, dev.port);
            *last_use_tls = *allow_tls && dev.tls_enabled;
            *last_peer_key = format!("{}:{}", dev.device_name.replace(' ', "_"), dev.port);

            let fut = connect_tcp_endpoint(
                *last_addr,
                *last_use_tls,
                last_peer_key.clone(),
                pin,
                false,
            );
            tokio::time::timeout(RECONNECT_TIMEOUT, fut)
                .await
                .map_err(|_| TransportError::Timeout(format!("connect to {last_addr} timed out")))?
        }

        ReconnectTarget::UsbTether {
            port,
            use_tls,
            last_addr,
            last_peer_key,
        } => {
            if !interactive_prompt {
                if let Some(gw) = detect_usb_tether_gateway() {
                    *last_addr = SocketAddr::new(gw, *port);
                    *last_peer_key = format!("usb:{gw}:{port}");
                }
            }
            let fut = connect_tcp_endpoint(
                *last_addr,
                *use_tls,
                last_peer_key.clone(),
                pin,
                interactive_prompt,
            );
            if interactive_prompt {
                fut.await
            } else {
                tokio::time::timeout(RECONNECT_TIMEOUT, fut)
                    .await
                    .map_err(|_| TransportError::Timeout(format!("connect to {last_addr} timed out")))?
            }
        }

        ReconnectTarget::UsbAoa => {
            tokio::task::spawn_blocking(UsbAoaTransport::connect)
                .await
                .map_err(|e| TransportError::Usb(format!("USB AOA connect join error: {e}")))?
        }
    }
}

fn next_backoff_secs(attempt: u32) -> u64 {
    match attempt {
        0 | 1 => 1,
        2 => 2,
        3 => 4,
        4 => 8,
        _ => 10,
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

    let mut target = match resolve_target(&args) {
        Ok(t) => t,
        Err(msg) => {
            error!("{msg}");
            std::process::exit(1);
        }
    };

    let target_desc = target.description();
    let preferred_codec = args.codec.to_preferred();

    let session_cfg = SessionConfig {
        target_bitrate_bps: args.bitrate,
        max_fps: args.fps,
        control_only: args.control_only,
        ping_interval: Duration::from_millis(args.ping_interval_ms),
        enable_clipboard: !args.no_clipboard,
        enable_audio: !args.no_audio,
        preferred_codec,
    };

    // Establish initial transport BEFORE launching the SDL2 window so interactive TLS 6-digit PIN
    // confirmation in the terminal is cleanly visible before the window steals focus.
    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("failed to build Tokio runtime");

    let initial_transport = match rt.block_on(open_transport(&mut target, args.pin.clone(), true)) {
        Ok(t) => t,
        Err(err) => {
            error!(%err, "failed to establish transport connection");
            std::process::exit(1);
        }
    };

    // Bounded channels connecting Tokio <-> Video Decoder Thread <-> SDL2 Main Thread.
    let (decoder_tx, decoder_rx) = bounded::<DecoderCommand>(16);
    let (frame_tx, frame_rx) = bounded(2);
    let (audio_tx, audio_rx) = bounded(4);
    let (ui_tx, ui_rx) = bounded(16);
    let (outbound_tx, outbound_rx) = mpsc::channel::<pb::Envelope>(128);
    let (keyframe_req_tx, keyframe_req_rx) = mpsc::channel::<()>(4);
    let (shutdown_tx, mut shutdown_rx) = watch::channel(false);

    // Spawn dedicated OS thread for FFmpeg decoding (never blocks Tokio workers).
    let decoder_handle = video::spawn_decoder_thread(
        preferred_codec.unwrap_or(VideoCodec::H264),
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
    let auto_reconnect = !args.no_reconnect;
    let reconnect_pin = args.pin.clone();
    let net_handle = thread::Builder::new()
        .name("tokio-network".to_string())
        .spawn(move || {
            rt.block_on(async move {
                let mut current_transport = Some(initial_transport);
                let mut channels = SessionChannels {
                    outbound_rx,
                    keyframe_req_rx,
                };
                let mut reconnect_attempt: u32 = 0;

                loop {
                    if *shutdown_rx.borrow() {
                        break;
                    }

                    let transport = match current_transport.take() {
                        Some(t) => t,
                        None => match open_transport(&mut target, reconnect_pin.clone(), false).await {
                            Ok(t) => {
                                info!(target = %target.description(), "reconnected to Android agent");
                                t
                            }
                            Err(err) => {
                                reconnect_attempt = reconnect_attempt.saturating_add(1);
                                let delay_secs = next_backoff_secs(reconnect_attempt);
                                warn!(
                                    attempt = reconnect_attempt,
                                    delay_secs,
                                    %err,
                                    "reconnect attempt failed"
                                );
                                let _ = net_ui_tx.send(UiNotification::Reconnecting {
                                    attempt: reconnect_attempt,
                                    delay_secs,
                                    reason: err.to_string(),
                                });
                                tokio::select! {
                                    _ = tokio::time::sleep(Duration::from_secs(delay_secs)) => continue,
                                    _ = shutdown_rx.changed() => {
                                        if *shutdown_rx.borrow() {
                                            break;
                                        }
                                        continue;
                                    }
                                }
                            }
                        },
                    };

                    let started_at = Instant::now();
                    let (res, returned_channels) = session::run_session(
                        transport,
                        session_cfg.clone(),
                        net_decoder_tx.clone(),
                        audio_tx.clone(),
                        net_ui_tx.clone(),
                        net_outbound_tx.clone(),
                        channels,
                        shutdown_rx.clone(),
                    )
                    .await;
                    channels = returned_channels;

                    if *shutdown_rx.borrow() {
                        break;
                    }

                    let err_msg = match res {
                        Ok(()) => break,
                        Err(err) => {
                            error!(%err, "remote session ended with error");
                            err.to_string()
                        }
                    };

                    if !auto_reconnect {
                        let _ = net_ui_tx.send(UiNotification::Disconnected(err_msg));
                        break;
                    }

                    if started_at.elapsed() >= Duration::from_secs(5) {
                        reconnect_attempt = 0;
                    }
                    reconnect_attempt = reconnect_attempt.saturating_add(1);
                    let delay_secs = next_backoff_secs(reconnect_attempt);
                    let _ = net_ui_tx.send(UiNotification::Reconnecting {
                        attempt: reconnect_attempt,
                        delay_secs,
                        reason: err_msg,
                    });

                    tokio::select! {
                        _ = tokio::time::sleep(Duration::from_secs(delay_secs)) => {}
                        _ = shutdown_rx.changed() => {
                            if *shutdown_rx.borrow() {
                                break;
                            }
                        }
                    }
                }
            });
        })
        .expect("failed to spawn network thread");

    info!(%target_desc, "launching SDL2 viewer on main thread");
    let title = format!("Android Remote — {target_desc}");
    if let Err(err) = ui::run_viewer(
        &title,
        frame_rx,
        audio_rx,
        ui_rx,
        outbound_tx,
        InputConfig::default(),
        !args.no_audio,
        args.audio_volume,
    ) {
        error!(%err, "SDL2 viewer exited with error");
    }

    // Signal background threads to exit cleanly.
    let _ = shutdown_tx.send(true);
    let _ = decoder_tx.send(DecoderCommand::Shutdown);
    let _ = net_handle.join();
    let _ = decoder_handle.join();
}
