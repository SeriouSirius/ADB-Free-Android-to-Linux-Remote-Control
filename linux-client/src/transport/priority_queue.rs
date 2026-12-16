use tokio::sync::mpsc;

use crate::protocol::{channel, Frame};

use super::{TransportError, TransportWriter};

/// Outbound handle separating high-priority control/ping frames from low-priority video frames.
#[derive(Clone)]
pub struct PrioritySender {
    control_tx: mpsc::Sender<Frame>,
    video_tx: mpsc::Sender<Frame>,
}

/// Receiver side owned by the transport writer task.
pub struct PriorityReceiver {
    control_rx: mpsc::Receiver<Frame>,
    video_rx: mpsc::Receiver<Frame>,
}

/// Creates a two-channel priority send queue.
/// Control/clipboard/ping frames always preempt queued video frames.
pub fn priority_channel(control_capacity: usize, video_capacity: usize) -> (PrioritySender, PriorityReceiver) {
    let (control_tx, control_rx) = mpsc::channel(control_capacity);
    let (video_tx, video_rx) = mpsc::channel(video_capacity);
    (
        PrioritySender {
            control_tx,
            video_tx,
        },
        PriorityReceiver {
            control_rx,
            video_rx,
        },
    )
}

impl PrioritySender {
    /// Sends a control (`0x02`) or ping/pong (`0x03`) frame on the high-priority channel.
    pub async fn send_control(&self, frame: Frame) -> Result<(), TransportError> {
        self.control_tx
            .send(frame)
            .await
            .map_err(|_| TransportError::Closed)
    }

    /// Non-blocking send for control frames from synchronous callers (e.g. SDL2 main thread).
    pub fn try_send_control(&self, frame: Frame) -> Result<(), mpsc::error::TrySendError<Frame>> {
        self.control_tx.try_send(frame)
    }

    /// Sends any frame by routing `channel::VIDEO` to the low-priority channel and everything else
    /// to the high-priority control channel.
    pub async fn send(&self, frame: Frame) -> Result<(), TransportError> {
        if frame.channel == channel::VIDEO {
            self.video_tx
                .send(frame)
                .await
                .map_err(|_| TransportError::Closed)
        } else {
            self.send_control(frame).await
        }
    }
}

impl PriorityReceiver {
    /// Receives the next frame to transmit, strictly prioritizing `control_rx` over `video_rx`.
    pub async fn recv_next(&mut self) -> Option<Frame> {
        // Fast-path drain of already queued control frames before awaiting either channel.
        if let Ok(frame) = self.control_rx.try_recv() {
            return Some(frame);
        }

        tokio::select! {
            biased;
            maybe_ctrl = self.control_rx.recv() => {
                match maybe_ctrl {
                    Some(frame) => Some(frame),
                    None => self.video_rx.recv().await,
                }
            }
            maybe_video = self.video_rx.recv() => {
                match maybe_video {
                    Some(frame) => Some(frame),
                    None => self.control_rx.recv().await,
                }
            }
        }
    }

    /// Runs the writer loop until both channels close or the transport returns an error.
    pub async fn drive_writer<W: TransportWriter + ?Sized>(
        mut self,
        writer: &mut W,
    ) -> Result<(), TransportError> {
        while let Some(frame) = self.recv_next().await {
            writer.write_frame(&frame).await?;
        }
        writer.close().await?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{control_flags, video_flags};

    #[tokio::test]
    async fn control_frames_preempt_queued_video_frames() {
        let (tx, mut rx) = priority_channel(8, 4);

        let v1 = Frame::new(channel::VIDEO, video_flags::NONE, vec![1]).unwrap();
        let v2 = Frame::new(channel::VIDEO, video_flags::NONE, vec![2]).unwrap();
        let c1 = Frame::new(channel::CONTROL, control_flags::RAW_PROTOBUF, vec![10]).unwrap();
        let c2 = Frame::ping(42);

        tx.send(v1.clone()).await.unwrap();
        tx.send(v2.clone()).await.unwrap();
        tx.send(c1.clone()).await.unwrap();
        tx.send(c2.clone()).await.unwrap();

        assert_eq!(rx.recv_next().await.unwrap(), c1);
        assert_eq!(rx.recv_next().await.unwrap(), c2);
        assert_eq!(rx.recv_next().await.unwrap(), v1);
        assert_eq!(rx.recv_next().await.unwrap(), v2);
    }
}
