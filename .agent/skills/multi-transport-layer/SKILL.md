---
name: multi-transport-layer
description: >
  Use when implementing or modifying transport abstractions, socket management,
  priority send queues, mDNS discovery, Bluetooth RFCOMM, or USB Tethering/AOA
  in `linux-client/src/transport/` or `android-agent/.../transport/`.
  Do not use for MediaCodec capture, SDL2 rendering, or Protobuf schema definitions.
---

# Multi-Transport Layer

Keep all upper layers (video, input, clipboard) completely agnostic to whether the connection runs over Wi-Fi, Bluetooth, or USB.

## Hard Constraints
- **Zero ADB:** Never use `adb forward`, `adb reverse`, or ADB USB interfaces.
- **Single Framing Contract:** Every transport MUST read and write the exact 6-byte big-endian outer frame (`channel`, `flags`, `payload_len`) defined in `wire-protocol-sync`.
- **Control Priority:** Control and clipboard frames (`0x02`) MUST never be starved by queued H.264 video frames (`0x01`).

---

## 1. Shared Transport Interface

Define a minimal async byte/frame interface on both platforms so upper layers interact only with frames:

### Rust (`linux-client/src/transport/mod.rs`)
```rust
#[async_trait::async_trait]
pub trait Transport: Send + Sync {
    async fn read_frame(&mut self) -> Result<Frame, TransportError>;
    async fn write_frame(&mut self, frame: &Frame) -> Result<(), TransportError>;
    async fn close(&mut self) -> Result<(), TransportError>;
    fn capabilities(&self) -> TransportCapabilities;
}

```

### Kotlin (`android-agent/.../transport/Transport.kt`)

```kotlin
interface Transport {
    suspend fun readFrame(): Frame
    suspend fun writeFrame(frame: Frame)
    suspend fun close()
    val capabilities: TransportCapabilities
}

```

`TransportCapabilities` exposes `maxRecommendedBitrateBps`, `maxRecommendedFps`, and `supportsVideo` so the session manager can configure the encoder automatically on connect.

---

## 2. Priority Send Queue & Back-Pressure

Single-socket transports (TCP, Bluetooth RFCOMM, USB AOA) suffer from head-of-line blocking if large video frames queue ahead of touch events.

* **Two-Channel Outbound Queue:** Separate outgoing traffic into:
1. `control_tx` (high priority: `0x02` Control/Clipboard, `0x03` Ping/Pong).
2. `video_tx` (low priority, bounded capacity 2–4: `0x01` Video).


* **Writer Loop Policy:** Always `select!`/poll `control_tx` with bias first. Drain all pending control frames before writing the next video frame.
* **Stale Frame Dropping (Android Sender):** If `video_tx` is full due to socket back-pressure:
* Drop queued non-keyframe (`flags & 0x02 == 0`) packets immediately.
* Never drop `SPS`/`PPS` config packets (`flags & 0x01 != 0`).
* If consecutive drops occur, request a fresh IDR keyframe (`PARAMETER_KEY_REQUEST_SYNC_FRAME`) once the queue clears.



---

## 3. Transport Implementations

### Wi-Fi (Primary — TCP + mDNS)

* **Android:** `ServerSocket` (wrapped in TLS `SSLServerSocket` once pairing is enabled) + `NsdManager` advertising `_androidremote._tcp`.
* **Linux:** `tokio::net::TcpStream` (wrapped in `tokio-rustls`) + `mdns-sd` / Avahi discovery.
* **Socket Tuning:** Enable `TCP_NODELAY` (`set_nodelay(true)`) on both ends to prevent Nagle's algorithm from delaying small `TouchEvent` packets.

### Bluetooth (RFCOMM — Control/Clipboard + Low-FPS Fallback)

* **Android:** `BluetoothAdapter.listenUsingRfcommWithServiceRecord()` with a fixed project UUID.
* **Linux:** `bluer` (BlueZ D-Bus RFCOMM socket).
* **Throttling Rules:** Classic Bluetooth real-world throughput is typically ~2–3 Mbps. Upon connecting over RFCOMM, Linux MUST immediately send a `StreamControl` frame:
* Default mode: `max_fps = 10`, `target_bitrate_bps = 800_000` (or `max_fps = 0` for control + clipboard only).
* Never attempt 1080p @ 60fps over RFCOMM.



### Wired (Optional — USB Tethering or AOA)

1. **USB Tethering / RNDIS (Preferred):** When USB tethering is enabled on Android, Linux sees a standard `usb0`/`enp*` network interface. Reuse the exact Wi-Fi TCP stack over the tethered subnet (no extra USB protocol code required).
2. **Android Open Accessory / AOA (Fallback without Tethering):**
* **Linux (`rusb` / `libusb`):** Send AOA control requests (`51` get protocol, `52` send manufacturer/model/description/version/URI/serial strings, `53` start accessory mode), then re-enumerate the device (`0x2D00` / `0x2D01`) and open bulk IN/OUT endpoints.
* **Android (`UsbManager`):** Receive `ACTION_USB_ACCESSORY_ATTACHED`, open `ParcelFileDescriptor` via `openAccessory()`, and wrap `FileInputStream` / `FileOutputStream` in the 6-byte framer.


