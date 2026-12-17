use std::io::{BufRead, BufReader, Write};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use sha2::{Digest, Sha256};
use tokio::sync::mpsc;
use tracing::{debug, info, warn};

use crate::protocol::pb;

/// Active Linux display server backend detected from environment variables.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DisplayServer {
    Wayland,
    X11,
    None,
}

impl DisplayServer {
    pub fn detect() -> Self {
        if std::env::var_os("WAYLAND_DISPLAY").is_some() {
            Self::Wayland
        } else if std::env::var_os("DISPLAY").is_some() {
            Self::X11
        } else {
            Self::None
        }
    }
}

pub fn sha256_hash(data: &[u8]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(data);
    hasher.finalize().into()
}

/// Thread-safe SHA-256 echo-suppression filter shared between inbound remote clipboard
/// writes and the outbound local OS clipboard watcher.
#[derive(Debug, Default)]
pub struct ClipboardLoopFilter {
    state: Mutex<FilterState>,
    next_seq: AtomicU64,
}

#[derive(Debug, Default)]
struct FilterState {
    last_remote_hash: Option<[u8; 32]>,
    last_local_hash: Option<[u8; 32]>,
}

impl ClipboardLoopFilter {
    pub fn new() -> Self {
        Self::default()
    }

    /// Records the SHA-256 hash of an incoming remote clipboard payload BEFORE writing it
    /// to the local OS clipboard so the subsequent OS change event is suppressed.
    pub fn record_remote_applied(&self, data: &[u8]) {
        let hash = sha256_hash(data);
        let mut guard = self.state.lock().expect("clipboard filter mutex poisoned");
        guard.last_remote_hash = Some(hash);
        guard.last_local_hash = Some(hash);
    }

    /// Checks whether a locally observed clipboard payload should be transmitted to Android.
    /// Returns `Some(sequence_id)` if this is genuinely new local content, or `None` if it
    /// is an echo of a remote write or a duplicate notification.
    pub fn should_send_local(&self, data: &[u8]) -> Option<u64> {
        if data.is_empty() {
            return None;
        }
        let hash = sha256_hash(data);
        let mut guard = self.state.lock().expect("clipboard filter mutex poisoned");
        if guard.last_remote_hash == Some(hash) || guard.last_local_hash == Some(hash) {
            return None;
        }
        guard.last_remote_hash = None;
        guard.last_local_hash = Some(hash);
        Some(self.next_seq.fetch_add(1, Ordering::Relaxed) + 1)
    }
}

/// Manages bidirectional Linux <-> Android clipboard synchronization without blocking Tokio.
pub struct ClipboardBridge {
    backend: DisplayServer,
    filter: Arc<ClipboardLoopFilter>,
    stop_flag: Arc<AtomicBool>,
    watcher_handle: Option<JoinHandle<()>>,
}

impl ClipboardBridge {
    pub fn start(outbound_tx: mpsc::Sender<pb::Envelope>) -> Self {
        let backend = DisplayServer::detect();
        let filter = Arc::new(ClipboardLoopFilter::new());
        let stop_flag = Arc::new(AtomicBool::new(false));

        let watcher_handle = match backend {
            DisplayServer::Wayland => {
                info!("clipboard sync using Wayland backend (wl-paste --watch / wl-copy)");
                spawn_wayland_watcher(Arc::clone(&filter), Arc::clone(&stop_flag), outbound_tx)
            }
            DisplayServer::X11 => {
                info!("clipboard sync using X11 backend (arboard)");
                spawn_x11_watcher(Arc::clone(&filter), Arc::clone(&stop_flag), outbound_tx)
            }
            DisplayServer::None => {
                warn!("neither WAYLAND_DISPLAY nor DISPLAY set; clipboard sync disabled");
                None
            }
        };

        Self {
            backend,
            filter,
            stop_flag,
            watcher_handle,
        }
    }

    /// Applies an incoming `ClipboardSync` payload from Android onto the local Linux clipboard.
    /// Updates the SHA-256 loop-prevention cache *before* touching the OS clipboard and executes
    /// the OS clipboard write via `spawn_blocking` so Tokio workers never block.
    pub fn apply_remote(&self, sync: pb::ClipboardSync) {
        if !sync.mime_type.is_empty() && !sync.mime_type.starts_with("text/") {
            debug!(mime = %sync.mime_type, "ignoring non-text remote clipboard payload");
            return;
        }

        // Record hash BEFORE writing to the OS clipboard to suppress the immediate echo event.
        self.filter.record_remote_applied(&sync.data);

        let backend = self.backend;
        let data = sync.data;
        let seq = sync.sequence_id;

        tokio::task::spawn_blocking(move || match backend {
            DisplayServer::Wayland => {
                if let Err(err) = write_wayland_clipboard(&data) {
                    warn!(seq, %err, "failed to write Wayland clipboard via wl-copy");
                } else {
                    debug!(seq, len = data.len(), "applied remote clipboard to Wayland");
                }
            }
            DisplayServer::X11 => {
                if let Err(err) = write_x11_clipboard(&data) {
                    warn!(seq, %err, "failed to write X11 clipboard via arboard");
                } else {
                    debug!(seq, len = data.len(), "applied remote clipboard to X11");
                }
            }
            DisplayServer::None => {}
        });
    }

    pub fn stop(&mut self) {
        self.stop_flag.store(true, Ordering::Relaxed);
        if let Some(handle) = self.watcher_handle.take() {
            // Watcher threads check stop_flag or exit when wl-paste terminates; detach if blocked on wl-paste.
            let _ = handle;
        }
    }
}

impl Drop for ClipboardBridge {
    fn drop(&mut self) {
        self.stop_flag.store(true, Ordering::Relaxed);
    }
}

fn write_wayland_clipboard(data: &[u8]) -> Result<(), String> {
    let mut child = Command::new("wl-copy")
        .args(["--type", "text/plain"])
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| format!("failed to spawn wl-copy: {e}"))?;

    if let Some(mut stdin) = child.stdin.take() {
        stdin
            .write_all(data)
            .map_err(|e| format!("failed to pipe text to wl-copy: {e}"))?;
    }

    let status = child
        .wait()
        .map_err(|e| format!("failed to wait for wl-copy: {e}"))?;
    if !status.success() {
        return Err(format!("wl-copy exited with {status}"));
    }
    Ok(())
}

fn read_wayland_clipboard() -> Option<Vec<u8>> {
    let out = Command::new("wl-paste")
        .args(["--no-newline", "--type", "text/plain"])
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .output()
        .ok()?;
    if !out.status.success() || out.stdout.is_empty() {
        return None;
    }
    Some(out.stdout)
}

fn write_x11_clipboard(data: &[u8]) -> Result<(), String> {
    let text = String::from_utf8(data.to_vec()).map_err(|e| format!("invalid UTF-8: {e}"))?;
    let mut cb = arboard::Clipboard::new().map_err(|e| format!("arboard init failed: {e}"))?;
    cb.set_text(text)
        .map_err(|e| format!("arboard set_text failed: {e}"))?;
    Ok(())
}

fn spawn_wayland_watcher(
    filter: Arc<ClipboardLoopFilter>,
    stop_flag: Arc<AtomicBool>,
    outbound_tx: mpsc::Sender<pb::Envelope>,
) -> Option<JoinHandle<()>> {
    thread::Builder::new()
        .name("clipboard-wayland".to_string())
        .spawn(move || {
            // Seed current clipboard hash so connecting does not immediately spam pre-existing text.
            if let Some(initial) = read_wayland_clipboard() {
                filter.record_remote_applied(&initial);
            }

            let mut child = match Command::new("wl-paste")
                .args(["--watch", "echo", "CHANGED"])
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .spawn()
            {
                Ok(c) => c,
                Err(err) => {
                    warn!(%err, "failed to launch wl-paste --watch; outbound Wayland clipboard sync unavailable");
                    return;
                }
            };

            let Some(stdout) = child.stdout.take() else {
                let _ = child.kill();
                return;
            };

            let reader = BufReader::new(stdout);
            for line in reader.lines() {
                if stop_flag.load(Ordering::Relaxed) {
                    break;
                }
                if line.is_err() {
                    break;
                }
                if let Some(bytes) = read_wayland_clipboard() {
                    if let Some(seq) = filter.should_send_local(&bytes) {
                        debug!(seq, len = bytes.len(), "sending local Wayland clipboard to Android");
                        let env = pb::Envelope {
                            payload: Some(pb::envelope::Payload::ClipboardSync(
                                pb::ClipboardSync {
                                    sequence_id: seq,
                                    mime_type: "text/plain".to_string(),
                                    data: bytes,
                                    auto_paste: false,
                                },
                            )),
                        };
                        if outbound_tx.blocking_send(env).is_err() {
                            break;
                        }
                    }
                }
            }

            let _ = child.kill();
            let _ = child.wait();
            debug!("Wayland clipboard watcher exiting");
        })
        .ok()
}

fn spawn_x11_watcher(
    filter: Arc<ClipboardLoopFilter>,
    stop_flag: Arc<AtomicBool>,
    outbound_tx: mpsc::Sender<pb::Envelope>,
) -> Option<JoinHandle<()>> {
    thread::Builder::new()
        .name("clipboard-x11".to_string())
        .spawn(move || {
            let mut cb = match arboard::Clipboard::new() {
                Ok(c) => c,
                Err(err) => {
                    warn!(%err, "failed to initialize arboard X11 clipboard");
                    return;
                }
            };

            if let Ok(initial) = cb.get_text() {
                filter.record_remote_applied(initial.as_bytes());
            }

            while !stop_flag.load(Ordering::Relaxed) {
                thread::sleep(Duration::from_millis(250));
                if let Ok(text) = cb.get_text() {
                    let bytes = text.into_bytes();
                    if let Some(seq) = filter.should_send_local(&bytes) {
                        debug!(seq, len = bytes.len(), "sending local X11 clipboard to Android");
                        let env = pb::Envelope {
                            payload: Some(pb::envelope::Payload::ClipboardSync(
                                pb::ClipboardSync {
                                    sequence_id: seq,
                                    mime_type: "text/plain".to_string(),
                                    data: bytes,
                                    auto_paste: false,
                                },
                            )),
                        };
                        if outbound_tx.blocking_send(env).is_err() {
                            break;
                        }
                    }
                }
            }
            debug!("X11 clipboard watcher exiting");
        })
        .ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn suppresses_remote_echo_and_allows_new_local_copy() {
        let filter = ClipboardLoopFilter::new();

        // Remote text arrives from Android.
        filter.record_remote_applied(b"hello from android");
        // OS watcher immediately observes the same text -> must suppress echo!
        assert_eq!(filter.should_send_local(b"hello from android"), None);

        // User copies different text locally -> must transmit with sequence_id = 1.
        assert_eq!(filter.should_send_local(b"hello from linux"), Some(1));
        // Duplicate OS notification for the same text -> suppressed.
        assert_eq!(filter.should_send_local(b"hello from linux"), None);

        // User copies the original string again locally -> now allowed with sequence_id = 2.
        assert_eq!(filter.should_send_local(b"hello from android"), Some(2));
    }

    #[test]
    fn ignores_empty_clipboard_payloads() {
        let filter = ClipboardLoopFilter::new();
        assert_eq!(filter.should_send_local(b""), None);
    }
}
