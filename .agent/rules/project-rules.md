---
trigger: always_on
---

# Project Rules: ADB-Free Android-to-Linux Remote Control

## 1. Strict ADB-Free & No-Root Policy
- **Never use ADB or root:** Do not suggest, generate, or depend on `adb`, `adb forward`, `adb reverse`, `scrcpy`, `su`, `shizuku`, or shell-based input injection (`input tap`, `input keyevent`).
- **Standard public APIs only:** The Android agent must rely exclusively on public Android SDK APIs (`MediaProjection`, `MediaCodec`, `AccessibilityService`, `ClipboardManager`, `NsdManager`, `BluetoothAdapter`, `UsbManager`). Do not use hidden APIs or reflection hacks.
- **Respect OS security boundaries:** Do not attempt to bypass `FLAG_SECURE` blackouts (banking apps, DRM, lock screens) or Android 10+ background clipboard restrictions.

## 2. Repository & Stack Boundaries
- **`proto/remote_v1.proto`:** Single source of truth for all control, input, and clipboard messages (`proto3`).
- **`android-agent/`:** Kotlin, Coroutines, Gradle.
- **`linux-client/`:** Rust, Cargo, `tokio`, `prost`, `ffmpeg-next`, `sdl2`.
- Keep upper layers (video, input, clipboard) completely decoupled from the underlying transport (Wi-Fi, Bluetooth, USB).

## 3. Wire Protocol Invariants
- **6-byte big-endian outer frame:** Every transport must use the exact `[channel: u8][flags: u8][payload_len: u32]` header.
- **No video in Protobuf:** Raw H.264/H.265 Annex-B NAL units (`channel = 0x01`) must never be wrapped inside Protobuf messages. Prefix them only with the 8-byte big-endian `pts_us` timestamp.
- **Normalized coordinates:** All pointer/touch coordinates on the wire must be floats in `[0.0, 1.0]`, never raw screen pixels.
- **Backwards compatibility:** Never reuse or renumber existing Protobuf field tags; mark removed fields as `reserved`.

## 4. Platform Runtime Invariants
- **Android Foreground Service:** Never initialize `MediaProjection` without an active `ForegroundService` (`foregroundServiceType="mediaProjection"`) and a visible notification.
- **Linux SDL2 Main Thread:** All `sdl2` window, texture, renderer, and event-pump calls must stay on the OS main thread. Never call `sdl2` from `tokio` worker tasks.
- **No Blocking in Tokio:** Offload `ffmpeg-next` decoding and blocking OS clipboard calls to dedicated OS threads or `spawn_blocking`.
- **Clipboard Loop Prevention:** Both platforms must hash incoming remote clipboard payloads (SHA-256) before writing to the OS clipboard and suppress outbound echoes matching that hash.
- **Control Priority:** Outbound `0x02` control/clipboard frames must always take priority over queued `0x01` video frames.

## 5. Verification Before Completion
- Any edit to `proto/remote_v1.proto` must be synced to both `linux-client/` and `android-agent/` in the same task.
- Before marking any code task complete, run:
  ```bash
  bash .agents/skills/verify-build-and-sync/scripts/check_all.sh
  ```