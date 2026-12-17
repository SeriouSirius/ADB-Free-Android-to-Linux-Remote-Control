use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crossbeam_channel::{Sender, TrySendError};
use tokio::sync::{mpsc, watch};
use tracing::{debug, info, warn};

use crate::clipboard::ClipboardBridge;
use crate::protocol::{channel, pb, ping_flags, video_flags, Frame, PROTOCOL_VERSION};
use crate::transport::priority_queue::{priority_channel, PrioritySender};
use crate::transport::{SplitTransport, TransportError};
use crate::ui::UiNotification;
use crate::video::{DecoderCommand, VideoCodec, VideoPacket};

#[derive(Debug, Clone)]
pub struct SessionConfig {
    pub target_bitrate_bps: u32,
    pub max_fps: u32,
    pub control_only: bool,
    pub ping_interval: Duration,
    pub enable_clipboard: bool,
}

fn now_epoch_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

pub fn build_request_keyframe_frame() -> Frame {
    let env = pb::Envelope {
        payload: Some(pb::envelope::Payload::StreamControl(pb::StreamControl {
            target_bitrate_bps: 0,
            max_fps: 0,
            request_keyframe: true,
        })),
    };
    Frame::from_envelope(&env).expect("StreamControl envelope is always small")
}

/// Runs the async networking session over ANY transport (Wi-Fi TLS/TCP, Bluetooth RFCOMM,
/// USB Tethering, or USB AOA) inside the background Tokio runtime.
pub async fn run_session(
    transport: SplitTransport,
    config: SessionConfig,
    decoder_tx: Sender<DecoderCommand>,
    ui_tx: Sender<UiNotification>,
    outbound_tx: mpsc::Sender<pb::Envelope>,
    mut outbound_rx: mpsc::Receiver<pb::Envelope>,
    mut keyframe_req_rx: mpsc::Receiver<()>,
    mut shutdown_rx: watch::Receiver<bool>,
) -> Result<(), TransportError> {
    let SplitTransport {
        mut reader,
        mut writer,
        capabilities: caps,
        label,
    } = transport;
    info!(transport = %label, ?caps, "starting remote control session");

    let (priority_tx, priority_rx) = priority_channel(128, 4);

    // Start bidirectional OS clipboard bridge if enabled.
    let mut clipboard_bridge = if config.enable_clipboard {
        Some(ClipboardBridge::start(outbound_tx))
    } else {
        None
    };

    // Send client Handshake + initial StreamControl (bitrate/fps automatically capped by transport
    // capabilities; e.g., Bluetooth RFCOMM automatically throttles to 800 kbps / 10 fps or 0 fps).
    let client_handshake = pb::Envelope {
        payload: Some(pb::envelope::Payload::Handshake(pb::Handshake {
            protocol_version: PROTOCOL_VERSION,
            device_name: "linux-client".to_string(),
            video_width: 0,
            video_height: 0,
            rotation_deg: 0,
            codec: "h264".to_string(),
        })),
    };
    priority_tx
        .send_control(Frame::from_envelope(&client_handshake)?)
        .await?;

    let effective_fps = if config.control_only || !caps.supports_video {
        0
    } else {
        config.max_fps.min(caps.max_recommended_fps)
    };
    let effective_bitrate = if effective_fps == 0 {
        0
    } else {
        config
            .target_bitrate_bps
            .min(caps.max_recommended_bitrate_bps)
    };

    let init_stream_ctrl = pb::Envelope {
        payload: Some(pb::envelope::Payload::StreamControl(pb::StreamControl {
            target_bitrate_bps: effective_bitrate,
            max_fps: effective_fps,
            request_keyframe: effective_fps > 0,
        })),
    };
    priority_tx
        .send_control(Frame::from_envelope(&init_stream_ctrl)?)
        .await?;

    // Spawn writer task (biased priority queue).
    let writer_handle = tokio::spawn(async move { priority_rx.drive_writer(writer.as_mut()).await });

    // Spawn heartbeat ping task.
    let ping_tx = priority_tx.clone();
    let ping_interval = config.ping_interval;
    let mut ping_shutdown = shutdown_rx.clone();
    let ping_handle = tokio::spawn(async move {
        let mut ticker = tokio::time::interval(ping_interval);
        ticker.tick().await; // skip immediate first tick
        loop {
            tokio::select! {
                _ = ticker.tick() => {
                    let ts = now_epoch_ms();
                    if ping_tx.send_control(Frame::ping(ts)).await.is_err() {
                        break;
                    }
                }
                _ = ping_shutdown.changed() => {
                    if *ping_shutdown.borrow() {
                        break;
                    }
                }
            }
        }
    });

    // Spawn dedicated outbound control/keyframe forwarder task so `reader.read_frame()` is NEVER
    // cancelled mid-frame by `tokio::select!` when mouse/keyboard/clipboard events fire.
    let fwd_tx = priority_tx.clone();
    let mut fwd_shutdown = shutdown_rx.clone();
    let outbound_handle = tokio::spawn(async move {
        loop {
            tokio::select! {
                _ = fwd_shutdown.changed() => {
                    if *fwd_shutdown.borrow() {
                        break;
                    }
                }
                maybe_kf = keyframe_req_rx.recv() => {
                    match maybe_kf {
                        Some(()) => {
                            debug!("forwarding decoder keyframe request to Android agent");
                            let _ = fwd_tx.try_send_control(build_request_keyframe_frame());
                        }
                        None => break,
                    }
                }
                maybe_env = outbound_rx.recv() => {
                    match maybe_env {
                        Some(envelope) => match Frame::from_envelope(&envelope) {
                            Ok(frame) => {
                                if fwd_tx.send_control(frame).await.is_err() {
                                    break;
                                }
                            }
                            Err(err) => warn!(%err, "failed to encode outbound Envelope"),
                        },
                        None => break,
                    }
                }
            }
        }
    });

    let mut active_codec = VideoCodec::H264;

    // Dedicated reader loop: only races with session-terminating shutdown so `read_frame()` is
    // never cancelled mid-read while the connection remains alive.
    let read_result: Result<(), TransportError> = loop {
        tokio::select! {
            _ = shutdown_rx.changed() => {
                if *shutdown_rx.borrow() {
                    info!("session shutdown requested");
                    break Ok(());
                }
            }
            frame_res = reader.read_frame() => {
                match frame_res {
                    Ok(frame) => {
                        handle_incoming_frame(
                            frame,
                            &mut active_codec,
                            &priority_tx,
                            &decoder_tx,
                            &ui_tx,
                            clipboard_bridge.as_ref(),
                        )
                        .await;
                    }
                    Err(err) => {
                        warn!(%err, "transport read error");
                        let _ = ui_tx.send(UiNotification::Disconnected(err.to_string()));
                        break Err(err);
                    }
                }
            }
        }
    };

    if let Some(bridge) = clipboard_bridge.as_mut() {
        bridge.stop();
    }
    outbound_handle.abort();
    ping_handle.abort();
    drop(priority_tx);
    let _ = writer_handle.await;
    let _ = decoder_tx.send(DecoderCommand::Shutdown);

    read_result
}

async fn handle_incoming_frame(
    frame: Frame,
    active_codec: &mut VideoCodec,
    priority_tx: &PrioritySender,
    decoder_tx: &Sender<DecoderCommand>,
    ui_tx: &Sender<UiNotification>,
    clipboard_bridge: Option<&ClipboardBridge>,
) {
    match frame.channel {
        channel::VIDEO => match frame.parse_video_payload() {
            Ok((pts_us, data)) => {
                let is_config = (frame.flags & video_flags::CONFIG) != 0;
                let pkt = VideoPacket {
                    flags: frame.flags,
                    pts_us,
                    data,
                };
                if is_config {
                    // Never drop SPS/PPS config packets.
                    let _ = decoder_tx.send(DecoderCommand::Packet(pkt));
                } else {
                    match decoder_tx.try_send(DecoderCommand::Packet(pkt)) {
                        Ok(()) => {}
                        Err(TrySendError::Full(_)) => {
                            debug!("decoder queue full; dropping video packet and requesting keyframe");
                            let _ = priority_tx.try_send_control(build_request_keyframe_frame());
                        }
                        Err(TrySendError::Disconnected(_)) => {}
                    }
                }
            }
            Err(err) => warn!(%err, "malformed video frame"),
        },

        channel::CONTROL => match frame.decode_envelope() {
            Ok(envelope) => {
                handle_envelope(
                    envelope,
                    active_codec,
                    priority_tx,
                    decoder_tx,
                    ui_tx,
                    clipboard_bridge,
                )
                .await;
            }
            Err(err) => warn!(%err, "failed to decode Protobuf Envelope"),
        },

        channel::PING_PONG => match frame.parse_ping_timestamp() {
            Ok(ts) => {
                if frame.flags == ping_flags::PING {
                    let _ = priority_tx.send_control(Frame::pong(ts)).await;
                } else {
                    let rtt_ms = now_epoch_ms().saturating_sub(ts);
                    debug!(rtt_ms, "received keep-alive pong");
                }
            }
            Err(err) => warn!(%err, "malformed ping/pong frame"),
        },

        unknown => {
            warn!(channel = unknown, "ignoring frame on unknown channel");
        }
    }
}

async fn handle_envelope(
    envelope: pb::Envelope,
    active_codec: &mut VideoCodec,
    priority_tx: &PrioritySender,
    decoder_tx: &Sender<DecoderCommand>,
    ui_tx: &Sender<UiNotification>,
    clipboard_bridge: Option<&ClipboardBridge>,
) {
    let Some(payload) = envelope.payload else {
        return;
    };

    match payload {
        pb::envelope::Payload::Handshake(hs) => {
            info!(
                device = %hs.device_name,
                width = hs.video_width,
                height = hs.video_height,
                rotation = hs.rotation_deg,
                codec = %hs.codec,
                version = hs.protocol_version,
                "received server Handshake"
            );
            let codec = VideoCodec::from_wire_name(&hs.codec);
            if codec != *active_codec {
                *active_codec = codec;
                let _ = decoder_tx.send(DecoderCommand::Reset { codec });
            }
            let _ = ui_tx.send(UiNotification::Connected {
                device_name: hs.device_name,
                width: hs.video_width,
                height: hs.video_height,
            });
        }
        pb::envelope::Payload::DisplayMetrics(dm) => {
            info!(
                width = dm.width,
                height = dm.height,
                rotation = dm.rotation_deg,
                "received DisplayMetrics update"
            );
            let _ = decoder_tx.send(DecoderCommand::Reset {
                codec: *active_codec,
            });
            let _ = ui_tx.send(UiNotification::DisplayMetrics {
                width: dm.width,
                height: dm.height,
                rotation_deg: dm.rotation_deg,
            });
        }
        pb::envelope::Payload::StreamControl(sc) => {
            debug!(?sc, "received StreamControl");
        }
        pb::envelope::Payload::ClipboardSync(cb) => {
            let seq = cb.sequence_id;
            info!(
                seq,
                mime = %cb.mime_type,
                len = cb.data.len(),
                "received remote ClipboardSync from Android"
            );
            if let Some(bridge) = clipboard_bridge {
                bridge.apply_remote(cb);
            }
            let ack = pb::Envelope {
                payload: Some(pb::envelope::Payload::ClipboardAck(pb::ClipboardAck {
                    sequence_id: seq,
                })),
            };
            if let Ok(frame) = Frame::from_envelope(&ack) {
                let _ = priority_tx.send_control(frame).await;
            }
        }
        pb::envelope::Payload::ClipboardAck(ack) => {
            debug!(seq = ack.sequence_id, "received ClipboardAck from Android");
        }
        pb::envelope::Payload::Touch(_)
        | pb::envelope::Payload::Key(_)
        | pb::envelope::Payload::Text(_)
        | pb::envelope::Payload::GlobalAction(_) => {
            debug!("ignoring unexpected Android->Linux input event");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transport::tcp::TcpTransport;
    use crate::transport::Transport;
    use crossbeam_channel::bounded;
    use tokio::net::TcpListener;

    #[tokio::test]
    async fn tcp_session_handshake_display_metrics_and_pong() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            let mut transport = TcpTransport::from_stream(stream).unwrap();

            // 1. Expect client Handshake and initial StreamControl(request_keyframe=true).
            let f1 = transport.read_frame().await.unwrap();
            let env1 = f1.decode_envelope().unwrap();
            assert!(matches!(env1.payload, Some(pb::envelope::Payload::Handshake(_))));

            let f2 = transport.read_frame().await.unwrap();
            let env2 = f2.decode_envelope().unwrap();
            match env2.payload {
                Some(pb::envelope::Payload::StreamControl(sc)) => {
                    assert!(sc.request_keyframe);
                }
                other => panic!("expected StreamControl, got {other:?}"),
            }

            // 2. Send server Handshake, DisplayMetrics, ClipboardSync, and a Ping.
            let hs = pb::Envelope {
                payload: Some(pb::envelope::Payload::Handshake(pb::Handshake {
                    protocol_version: PROTOCOL_VERSION,
                    device_name: "Pixel-9".to_string(),
                    video_width: 1080,
                    video_height: 2424,
                    rotation_deg: 0,
                    codec: "h264".to_string(),
                })),
            };
            transport
                .write_frame(&Frame::from_envelope(&hs).unwrap())
                .await
                .unwrap();

            let dm = pb::Envelope {
                payload: Some(pb::envelope::Payload::DisplayMetrics(pb::DisplayMetrics {
                    width: 2424,
                    height: 1080,
                    rotation_deg: 90,
                })),
            };
            transport
                .write_frame(&Frame::from_envelope(&dm).unwrap())
                .await
                .unwrap();

            let cb = pb::Envelope {
                payload: Some(pb::envelope::Payload::ClipboardSync(pb::ClipboardSync {
                    sequence_id: 7,
                    mime_type: "text/plain".to_string(),
                    data: b"copied".to_vec(),
                    auto_paste: false,
                })),
            };
            transport
                .write_frame(&Frame::from_envelope(&cb).unwrap())
                .await
                .unwrap();

            transport.write_frame(&Frame::ping(9999)).await.unwrap();

            // 3. Expect ClipboardAck(7) and Pong(9999).
            let ack_frame = transport.read_frame().await.unwrap();
            match ack_frame.decode_envelope().unwrap().payload {
                Some(pb::envelope::Payload::ClipboardAck(ack)) => assert_eq!(ack.sequence_id, 7),
                other => panic!("expected ClipboardAck, got {other:?}"),
            }

            let pong = transport.read_frame().await.unwrap();
            assert_eq!(pong.channel, channel::PING_PONG);
            assert_eq!(pong.flags, ping_flags::PONG);
            assert_eq!(pong.parse_ping_timestamp().unwrap(), 9999);
        });

        let (decoder_tx, decoder_rx) = bounded(8);
        let (ui_tx, ui_rx) = bounded(8);
        let (outbound_tx, outbound_rx) = mpsc::channel(32);
        let (_kf_tx, kf_rx) = mpsc::channel(4);
        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        let cfg = SessionConfig {
            target_bitrate_bps: 6_000_000,
            max_fps: 60,
            control_only: false,
            ping_interval: Duration::from_secs(60),
            enable_clipboard: false,
        };

        let client_task = tokio::spawn(async move {
            let transport = TcpTransport::connect(addr).await?.into_split_boxed();
            run_session(
                transport,
                cfg,
                decoder_tx,
                ui_tx,
                outbound_tx,
                outbound_rx,
                kf_rx,
                shutdown_rx,
            )
            .await
        });

        server.await.unwrap();
        let _ = shutdown_tx.send(true);
        let _ = client_task.await;

        // Verify UI received Connected + DisplayMetrics.
        let n1 = ui_rx.try_recv().unwrap();
        assert!(matches!(
            n1,
            UiNotification::Connected {
                width: 1080,
                height: 2424,
                ..
            }
        ));
        let n2 = ui_rx.try_recv().unwrap();
        assert!(matches!(
            n2,
            UiNotification::DisplayMetrics {
                width: 2424,
                height: 1080,
                rotation_deg: 90
            }
        ));

        // Verify decoder received Reset for DisplayMetrics.
        let cmd = decoder_rx.try_recv().unwrap();
        assert!(matches!(cmd, DecoderCommand::Reset { codec: VideoCodec::H264 }));
    }

    #[tokio::test]
    async fn outbound_input_burst_never_corrupts_chunked_inbound_video_frame() {
        use tokio::io::AsyncWriteExt;

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let big_nal = vec![0xABu8; 200_000];
        let expected_nal = big_nal.clone();

        let server = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            stream.set_nodelay(true).unwrap();

            // Drip-feed a 200 KB video frame in 10 chunks across 50ms while client floods outbound TouchEvents.
            let frame = Frame::video(video_flags::KEYFRAME, 42_000, &big_nal).unwrap();
            let raw = frame.encode_to_bytes().unwrap();
            for chunk in raw.chunks(20_000) {
                stream.write_all(chunk).await.unwrap();
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
            stream.flush().await.unwrap();

            // Read initial Handshake + StreamControl + all 30 TouchEvents sent concurrently.
            let mut transport = TcpTransport::from_stream(stream).unwrap();
            let mut received_touches = 0usize;
            while received_touches < 30 {
                let f = transport.read_frame().await.unwrap();
                if f.channel == channel::CONTROL {
                    if let Some(pb::envelope::Payload::Touch(_)) = f.decode_envelope().unwrap().payload {
                        received_touches += 1;
                    }
                }
            }
        });

        let (decoder_tx, decoder_rx) = bounded(8);
        let (ui_tx, _ui_rx) = bounded(8);
        let (outbound_tx, outbound_rx) = mpsc::channel(64);
        let (_kf_tx, kf_rx) = mpsc::channel(4);
        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        let cfg = SessionConfig {
            target_bitrate_bps: 16_000_000,
            max_fps: 60,
            control_only: false,
            ping_interval: Duration::from_secs(60),
            enable_clipboard: false,
        };

        let client_tx = outbound_tx.clone();
        let client_task = tokio::spawn(async move {
            let transport = TcpTransport::connect(addr).await?.into_split_boxed();
            run_session(
                transport,
                cfg,
                decoder_tx,
                ui_tx,
                outbound_tx,
                outbound_rx,
                kf_rx,
                shutdown_rx,
            )
            .await
        });

        // Concurrently flood 30 TouchEvents while the 200 KB video frame is arriving in pieces.
        for i in 0..30 {
            let env = pb::Envelope {
                payload: Some(pb::envelope::Payload::Touch(pb::TouchEvent {
                    action: pb::touch_event::Action::Move as i32,
                    pointer_id: 0,
                    x: (i as f32) / 30.0,
                    y: 0.5,
                    pressure: 1.0,
                })),
            };
            client_tx.send(env).await.unwrap();
            tokio::time::sleep(Duration::from_millis(2)).await;
        }

        server.await.unwrap();
        let _ = shutdown_tx.send(true);
        let _ = client_task.await;

        // Confirm the 200 KB video frame arrived completely intact without any framing desync.
        match decoder_rx.try_recv().unwrap() {
            DecoderCommand::Packet(pkt) => {
                assert_eq!(pkt.pts_us, 42_000);
                assert_eq!(pkt.data.as_ref(), expected_nal.as_slice());
            }
            other => panic!("expected VideoPacket, got {other:?}"),
        }
    }
}
