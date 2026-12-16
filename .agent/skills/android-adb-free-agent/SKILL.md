---
name: android-adb-free-agent
description: >
  Use when implementing or modifying Kotlin code under `android-agent/` for
  screen capture (`MediaProjection`), H.264 encoding (`MediaCodec`), input
  injection (`AccessibilityService`), or Android 10+ clipboard sync.
  Do not use for Rust Linux client code, Protobuf schema edits, or transport framing rules.
---

# Android ADB-Free Agent

Implement the Android server agent using standard public Android APIs only.

## Hard Constraints
- **Zero ADB / Zero Root:** Never use `adb`, `scrcpy`, `su`, `input tap`, or hidden reflection APIs.
- **Foreground Service Required:** Never start `MediaProjection` without an active `ForegroundService` declared with `android:foregroundServiceType="mediaProjection"` and a visible notification.
- **Accept OS Security Boundaries:** Do not attempt to bypass `FLAG_SECURE` blackouts (banking apps, DRM, lock screens) or Android 10+ background clipboard restrictions via hacks.

---

## 1. Screen Capture & H.264 Encoding (`capture/`)

### Pipeline Setup
1. Request screen capture permission via `MediaProjectionManager.createScreenCaptureIntent()`.
2. Start the `ForegroundService` **before** calling `getMediaProjection(resultCode, data)`.
3. Configure `MediaCodec` (`video/avc`) with:
   - `KEY_COLOR_FORMAT = COLOR_FormatSurface`
   - `KEY_BIT_RATE` (default 4–8 Mbps for Wi-Fi; dynamically adjustable via `StreamControl`)
   - `KEY_FRAME_RATE` (default 60 fps)
   - `KEY_I_FRAME_INTERVAL = 2`
   - `KEY_LATENCY = 1` (API 26+, wrap in version/capability check)
4. Attach `mediaCodec.createInputSurface()` to `mediaProjection.createVirtualDisplay()`.

### Output Framing & Rotation
- Drain `MediaCodec` output buffers on a dedicated coroutine/thread (`Dispatchers.IO`).
- Frame every output buffer for `channel = 0x01`:
  - Set `flags = 0x01` when `BUFFER_FLAG_CODEC_CONFIG` is present (SPS/PPS).
  - Set `flags = 0x02` when `BUFFER_FLAG_KEY_FRAME` is present (IDR).
  - Prepend the 8-byte big-endian `bufferInfo.presentationTimeUs` before the raw Annex-B NAL bytes.
- **Keyframe on Demand:** On receiving `StreamControl(request_keyframe = true)`, pass `Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }` to `mediaCodec.setParameters()`.
- **Orientation Changes:** Listen to `DisplayManager.DisplayListener` or `onConfigurationChanged`. On rotation:
  1. Release the `VirtualDisplay` and `MediaCodec`.
  2. Recreate them with the new width/height.
  3. Send an updated `DisplayMetrics` message (`channel = 0x02`).
  4. Emit fresh `SPS`/`PPS` config packets (`flags = 0x01`) before resuming frames.

---

## 2. Input Injection (`input/`)

### Service Configuration
- Declare an `AccessibilityService` with `android:canPerformGestures="true"` in `res/xml/accessibility_service_config.xml`.
- Keep current `displayWidth` and `displayHeight` synchronized with `DisplayMetrics`.

### Coordinate & Gesture Mapping
- Convert incoming `TouchEvent(x, y)` normalized floats `[0.0, 1.0]` to pixels:
  `px = (x.coerceIn(0f, 1f) * displayWidth)`
  `py = (y.coerceIn(0f, 1f) * displayHeight)`
- **Taps & Drags:** Track active strokes by `pointer_id`.
  - For continuous drags on API 26+, chain `GestureDescription.StrokeDescription(..., willContinue = true)` across `DOWN` -> `MOVE` -> `UP` (`willContinue = false`) using `continueStroke()`.
  - Dispatch via `dispatchGesture(gesture, callback, null)`.
- **Global Actions:** Map `GlobalAction.Type` directly to `performGlobalAction()` (`GLOBAL_ACTION_BACK`, `GLOBAL_ACTION_HOME`, `GLOBAL_ACTION_RECENTS`, `GLOBAL_ACTION_NOTIFICATIONS`, `GLOBAL_ACTION_POWER_DIALOG`, `GLOBAL_ACTION_LOCK_SCREEN`).
- **Text Input:** For `TextInput`, locate the currently focused editable `AccessibilityNodeInfo` (`findFocus(FOCUS_INPUT)`) and apply `ACTION_SET_TEXT` (appending to existing text if needed) or paste via clipboard when appropriate.

---

## 3. Android 10+ Clipboard Sync (`clipboard/`)

### Linux -> Android
- Call `ClipboardManager.setPrimaryClip(ClipData.newPlainText("remote", text))`.
- **Loop Prevention:** Compute and store the SHA-256 hash of `data` in `lastRemoteClipboardHash` *before* calling `setPrimaryClip()`, then send `ClipboardAck(sequence_id)`.

### Android -> Linux
Because Android 10+ blocks background apps from reading the clipboard, implement a foreground-triggered bridge:
1. **Primary Trigger:** Provide a Quick Settings `TileService` and a persistent notification action ("Push Clipboard").
2. **Transparent Bridge Activity:** Tapping the tile/action launches a `Theme.Translucent.NoTitleBar` Activity (`excludeFromRecents="true"`).
3. In `onWindowFocusChanged(hasFocus = true)`:
   - Read `ClipboardManager.primaryClip`.
   - Hash the UTF-8 payload; if it matches `lastRemoteClipboardHash`, abort to prevent echo loops.
   - Otherwise, send `ClipboardSync` with an incremented `sequence_id` and immediately call `finish()`.