use std::net::SocketAddr;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crossbeam_channel::{Sender, TrySendError};
use tokio::sync::{mpsc, watch};
use tracing::{debug, info, warn};

use crate::protocol::{
    channel, pb, ping_flags, video_flags, Frame, PROTOCOL_VERSION,
};
use crate::transport::priority_queue::{priority_channel, PrioritySender};
use crate::transport::tcp::TcpTransport;
use crate::transport::{TransportError, TransportReader};
use crate::ui::UiNotification;
use crate::video::{DecoderCommand, VideoCodec, VideoPacket};

#[derive(Debug, Clone)]
pub struct SessionConfig {
    pub addr: SocketAddr,
    pub target_bitrate_bps: u32,
    pub max_fps: u32,
    pub ping_interval: Duration,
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

/// Runs the async networking session inside the background Tokio runtime.
pub async fn run_tcp_session(
    config: SessionConfig,
    decoder_tx: Sender<DecoderCommand>,
    ui_tx: Sender<UiNotification>,
    mut keyframe_req_rx: mpsc::Receiver<()>,
    mut shutdown_rx: watch::Receiver<bool>,
) -> Result<(), TransportError> {
    info!(addr = %config.addr, "connecting to Android agent over TCP");
    let transport = TcpTransport::connect(config.addr).await?;
    let (mut reader, mut writer, caps) = transport.into_split();

    let (priority_tx, priority_rx) = priority_channel(64, 4);

    // Send client Handshake + initial StreamControl (bitrate/fps capped by transport capabilities + keyframe).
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

    let init_stream_ctrl = pb::Envelope {
        payload: Some(pb::envelope::Payload::StreamControl(pb::StreamControl {
            target_bitrate_bps: config
                .target_bitrate_bps
                .min(caps.max_recommended_bitrate_bps),
            max_fps: config.max_fps.min(caps.max_recommended_fps),
            request_keyframe: true,
        })),
    };
    priority_tx
        .send_control(Frame::from_envelope(&init_stream_ctrl)?)
        .await?;

    // Spawn writer task (biased priority queue).
    let writer_handle = tokio::spawn(async move { priority_rx.drive_writer(&mut writer).await });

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

    let mut active_codec = VideoCodec::H264;

    // Reader loop.
    let read_result: Result<(), TransportError> = loop {
        tokio::select! {
            _ = shutdown_rx.changed() => {
                if *shutdown_rx.borrow() {
                    info!("session shutdown requested");
                    break Ok(());
                }
            }
            Some(()) = keyframe_req_rx.recv() => {
                debug!("forwarding decoder keyframe request to Android agent");
                let _ = priority_tx.try_send_control(build_request_keyframe_frame());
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

    drop(priority_tx);
    ping_handle.abort();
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
                handle_envelope(envelope, active_codec, decoder_tx, ui_tx);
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

fn handle_envelope(
    envelope: pb::Envelope,
    active_codec: &mut VideoCodec,
    decoder_tx: &Sender<DecoderCommand>,
    ui_tx: &Sender<UiNotification>,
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
            debug!(
                seq = cb.sequence_id,
                mime = %cb.mime_type,
                len = cb.data.len(),
                "received ClipboardSync (Phase 2 handler pending)"
            );
        }
        pb::envelope::Payload::ClipboardAck(ack) => {
            debug!(seq = ack.sequence_id, "received ClipboardAck");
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

            // 2. Send server Handshake, DisplayMetrics, and a Ping.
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

            transport.write_frame(&Frame::ping(9999)).await.unwrap();

            // 3. Expect client to answer with Pong(9999).
            let pong = transport.read_frame().await.unwrap();
            assert_eq!(pong.channel, channel::PING_PONG);
            assert_eq!(pong.flags, ping_flags::PONG);
            assert_eq!(pong.parse_ping_timestamp().unwrap(), 9999);
        });

        let (decoder_tx, decoder_rx) = bounded(8);
        let (ui_tx, ui_rx) = bounded(8);
        let (_kf_tx, kf_rx) = mpsc::channel(4);
        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        let cfg = SessionConfig {
            addr,
            target_bitrate_bps: 6_000_000,
            max_fps: 60,
            ping_interval: Duration::from_secs(60),
        };

        let client_task = tokio::spawn(run_tcp_session(cfg, decoder_tx, ui_tx, kf_rx, shutdown_rx));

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
}

