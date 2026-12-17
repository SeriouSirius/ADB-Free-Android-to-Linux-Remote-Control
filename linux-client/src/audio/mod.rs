use sdl2::audio::{AudioQueue, AudioSpecDesired};
use sdl2::Sdl;
use tracing::{debug, info, warn};

/// Default audio capture/playback parameters (48 kHz stereo signed 16-bit PCM).
pub const DEFAULT_SAMPLE_RATE_HZ: u32 = 48_000;
pub const DEFAULT_CHANNELS: u8 = 2;

/// Maximum queued audio duration before clearing stale backlog to maintain tight A/V sync.
const MAX_BUFFER_MS: u32 = 80;

/// Events sent from the Tokio network session to the SDL2 main-thread audio player.
#[derive(Debug)]
pub enum AudioEvent {
    Configure {
        enabled: bool,
        sample_rate_hz: u32,
        channels: u8,
    },
    PcmSamples {
        pts_us: u64,
        samples: Vec<i16>,
    },
}

/// Decodes raw little-endian 16-bit signed interleaved PCM bytes (`pcm_s16le`) into `i16` samples.
pub fn pcm_s16le_bytes_to_i16(bytes: &[u8]) -> Vec<i16> {
    let sample_count = bytes.len() / 2;
    let mut out = Vec::with_capacity(sample_count);
    for chunk in bytes.chunks_exact(2) {
        out.push(i16::from_le_bytes([chunk[0], chunk[1]]));
    }
    out
}

/// Computes the byte cap corresponding to [MAX_BUFFER_MS] of 16-bit PCM audio.
pub fn max_queued_bytes(sample_rate_hz: u32, channels: u8) -> u32 {
    let bytes_per_sec = sample_rate_hz
        .saturating_mul(channels as u32)
        .saturating_mul(2);
    (bytes_per_sec / 1000).saturating_mul(MAX_BUFFER_MS).max(4096)
}

/// Main-thread SDL2 audio player wrapping `AudioQueue<i16>`.
/// Must live on the OS main thread alongside SDL2 video/events.
pub struct SdlAudioPlayer {
    subsystem: Option<sdl2::AudioSubsystem>,
    queue: Option<AudioQueue<i16>>,
    active_rate: u32,
    active_channels: u8,
    max_bytes: u32,
    enabled: bool,
    gain: f32,
}

/// Converts a Linux-side `--audio-volume` percentage (`0..=100`) into a perceptual amplitude gain.
pub fn audio_volume_percent_to_gain(percent: u8) -> f32 {
    let clamped = percent.min(100) as f32 / 100.0;
    clamped * clamped
}

impl SdlAudioPlayer {
    pub fn new(sdl_context: &Sdl, initially_enabled: bool, volume_percent: u8) -> Self {
        let subsystem = if initially_enabled {
            match sdl_context.audio() {
                Ok(sub) => Some(sub),
                Err(err) => {
                    warn!(%err, "failed to initialize SDL2 audio subsystem; audio disabled");
                    None
                }
            }
        } else {
            None
        };

        Self {
            subsystem,
            queue: None,
            active_rate: 0,
            active_channels: 0,
            max_bytes: max_queued_bytes(DEFAULT_SAMPLE_RATE_HZ, DEFAULT_CHANNELS),
            enabled: initially_enabled,
            gain: audio_volume_percent_to_gain(volume_percent),
        }
    }

    pub fn handle_event(&mut self, event: AudioEvent) {
        match event {
            AudioEvent::Configure {
                enabled,
                sample_rate_hz,
                channels,
            } => {
                if !enabled || !self.enabled {
                    self.queue = None;
                    self.active_rate = 0;
                    self.active_channels = 0;
                    debug!("SDL2 audio playback paused/disabled");
                    return;
                }
                let rate = if sample_rate_hz > 0 {
                    sample_rate_hz
                } else {
                    DEFAULT_SAMPLE_RATE_HZ
                };
                let ch = if channels > 0 {
                    channels
                } else {
                    DEFAULT_CHANNELS
                };
                self.open_or_reconfigure(rate, ch);
            }
            AudioEvent::PcmSamples { pts_us: _, mut samples } => {
                if !self.enabled || samples.is_empty() || self.gain <= 0.0001 {
                    return;
                }
                if self.gain < 0.999 {
                    for s in &mut samples {
                        *s = ((*s as f32) * self.gain)
                            .round()
                            .clamp(i16::MIN as f32, i16::MAX as f32) as i16;
                    }
                }
                if self.queue.is_none() {
                    self.open_or_reconfigure(DEFAULT_SAMPLE_RATE_HZ, DEFAULT_CHANNELS);
                }
                if let Some(queue) = &self.queue {
                    if queue.size() > self.max_bytes {
                        debug!(
                            queued = queue.size(),
                            cap = self.max_bytes,
                            "clearing stale SDL2 audio backlog to preserve low latency"
                        );
                        queue.clear();
                    }
                    if let Err(err) = queue.queue_audio(&samples) {
                        warn!(%err, "failed to queue SDL2 audio samples");
                    }
                }
            }
        }
    }

    fn open_or_reconfigure(&mut self, sample_rate_hz: u32, channels: u8) {
        if self.queue.is_some()
            && self.active_rate == sample_rate_hz
            && self.active_channels == channels
        {
            return;
        }
        let Some(sub) = &self.subsystem else {
            return;
        };

        let desired = AudioSpecDesired {
            freq: Some(sample_rate_hz as i32),
            channels: Some(channels),
            samples: Some(512),
        };

        match sub.open_queue::<i16, _>(None, &desired) {
            Ok(q) => {
                q.resume();
                let spec = *q.spec();
                self.active_rate = sample_rate_hz;
                self.active_channels = channels;
                self.max_bytes = max_queued_bytes(sample_rate_hz, channels);
                self.queue = Some(q);
                info!(
                    freq = spec.freq,
                    channels = spec.channels,
                    samples = spec.samples,
                    "opened SDL2 audio playback queue"
                );
            }
            Err(err) => {
                warn!(%err, sample_rate_hz, channels, "failed to open SDL2 audio queue");
                self.queue = None;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_pcm_s16le_samples() {
        let bytes = [0x00, 0x00, 0x01, 0x00, 0xFF, 0xFF, 0x00, 0x80, 0xFF, 0x7F];
        assert_eq!(
            pcm_s16le_bytes_to_i16(&bytes),
            vec![0, 1, -1, i16::MIN, i16::MAX]
        );
    }

    #[test]
    fn ignores_trailing_odd_byte_safely() {
        assert_eq!(pcm_s16le_bytes_to_i16(&[0x34, 0x12, 0x99]), vec![0x1234]);
    }

    #[test]
    fn max_queued_bytes_matches_80ms_at_48khz_stereo() {
        // 48000 * 2 ch * 2 bytes/sample * 0.080s = 15360 bytes
        assert_eq!(max_queued_bytes(48_000, 2), 15_360);
    }

    #[test]
    fn audio_volume_percent_scales_perceptually() {
        assert_eq!(audio_volume_percent_to_gain(0), 0.0);
        assert!((audio_volume_percent_to_gain(50) - 0.25).abs() < 0.001);
        assert_eq!(audio_volume_percent_to_gain(100), 1.0);
        assert_eq!(audio_volume_percent_to_gain(200), 1.0);
    }
}
