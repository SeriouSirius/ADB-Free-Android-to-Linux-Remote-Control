---
name: linux-rust-viewer
description: >
  Use when implementing or modifying Rust code under `linux-client/` for async
  networking (`tokio`), H.264 decoding (`ffmpeg-next`), window rendering and
  input capture (`sdl2`), or Wayland/X11 clipboard synchronization.
  Do not use for Android Kotlin code, Protobuf schema edits, or transport-specific
  Bluetooth/USB framing details.
---

# Linux Rust Viewer

Implement the Linux desktop client in Rust with strict thread separation between the async network runtime, video decoder, and SDL2 UI loop.

## Hard Constraints
- **SDL2 Main-Thread Rule:** All `sdl2` window, renderer, texture, and event-pump calls MUST run on the OS main thread. Never call `sdl2` APIs from inside `tokio` worker tasks.
- **No Blocking in Tokio:** Offload `ffmpeg-next` decoding and blocking clipboard subprocesses/calls to dedicated OS threads (`std::thread::spawn`) or `tokio::task::spawn_blocking`.
- **Zero ADB:** Never shell out to `adb` or assume a USB debugging connection.

---

## 1. Threading & Channel Architecture

Connect the three subsystems with bounded channels to prevent unbounded memory growth on slow networks or GPUs:

- **Tokio Runtime (Background Thread):** Owns the `Transport` reader/writer tasks, keep-alive pings (`0x03`), and Protobuf encoding/decoding (`0x02`).
- **Video Decoder Thread (`std::thread`):** Receives raw `(flags, pts_us, bytes)` packets from Tokio via a bounded `crossbeam_channel` or `std::sync::mpsc::sync_channel` (capacity 4–8). If full, drop non-keyframe packets or send `StreamControl { request_keyframe: true }`.
- **SDL2 Main Thread:** Polls decoded YUV frames from a `try_recv()` channel (keeping only the newest frame per render tick) and pushes `TouchEvent`, `KeyEvent`, `TextInput`, and `GlobalAction` messages back to Tokio's outbound control channel.

---

## 2. H.264 Decoding (`video/`)

- Initialize `ffmpeg-next` (`libavcodec`) for `codec::Id::H264` (or `H265` based on `Handshake.codec`).
- **Hardware Acceleration:** Attempt hardware decoding (VA-API or NVDEC/CUDA when available on the host), falling back cleanly to software `h264` decoding if initialization fails.
- **Config Packets (`flags & 0x01`):** Feed `SPS`/`PPS` Annex-B bytes directly into the decoder before frame packets, and re-initialize or flush the decoder (`send_eof` / `flush`) when `DisplayMetrics` reports a resolution or rotation change.
- **Pixel Format:** Convert decoded frames to `Pixel::YUV420P` (using `software::scaling::Context` only if the decoder outputs `NV12` or another format) so they upload directly to an SDL2 `PixelFormatEnum::IYUV` streaming texture.

---

## 3. SDL2 Rendering & Input Mapping (`ui/`)

- Create a resizable `sdl2` window with hardware-accelerated VSync (`present_vsync()`).
- Maintain a `PixelFormatEnum::IYUV` streaming texture matching the current `DisplayMetrics` (`width` x `height`). Recreate the texture whenever `DisplayMetrics` changes.
- **Aspect-Ratio-Preserving Rect:** Compute the centered letterboxed/pillarboxed destination `Rect` inside the current window dimensions.
- **Coordinate Normalization:** Convert mouse coordinates `(mx, my)` relative to the video destination `Rect`—not the full window:
  ```rust
  let norm_x = ((mx - dst.x) as f32 / dst.w as f32).clamp(0.0, 1.0);
  let norm_y = ((my - dst.y) as f32 / dst.h as f32).clamp(0.0, 1.0);
  ```
  
- Ignore pointer-down events outside dst.

    **Input Translation**:

        Map left mouse button Down/Motion/Up to TouchEvent (pointer_id = 0).

        Map right-click or middle-click (configurable) to GlobalAction::BACK / GlobalAction::HOME.

        Use SDL2 Event::TextInput for printable UTF-8 strings (TextInput) and Event::KeyDown/KeyUp for navigation/control keys (KeyEvent mapped to Android KEYCODE_*).

## 4. Wayland & X11 Clipboard Sync (clipboard/)

- Detect the active display server at startup by checking std::env::var_os("WAYLAND_DISPLAY") first,    falling back to DISPLAY (X11).

    **Wayland**:

        Watch local changes via wl-paste --type text/plain --watch (or native wlr-data-control protocol).

        Write incoming remote text via wl-copy --type text/plain.

    **X11**:

        Watch local changes via x11rb (XFixesSelectionNotify on CLIPBOARD) or a polling fallback with arboard.

        Write incoming remote text via arboard / xclip -selection clipboard.

    **Loop Prevention**:

        Maintain a shared Mutex<[u8; 32]> storing the SHA-256 hash of the most recently applied remote ClipboardSync.data.

        Before writing incoming remote text to the OS clipboard, update the hash and reply with ClipboardAck(sequence_id).

        When the local OS watcher fires, hash the clipboard text; if it matches the stored hash, suppress sending a ClipboardSync back to Android.