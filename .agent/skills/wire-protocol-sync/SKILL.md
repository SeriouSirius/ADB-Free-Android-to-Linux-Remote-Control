---
name: wire-protocol-sync
description: >
  Use when editing `proto/remote_v1.proto`, modifying binary framing, or updating
  serialization/deserialization in `android-agent/` or `linux-client/`.
  Do not use for UI rendering, MediaProjection capture, or OS clipboard APIs.
---

# Wire Protocol Synchronization

Keep the wire protocol strictly identical across `proto/remote_v1.proto`, the Kotlin Android agent, and the Rust Linux client.

## 1. Layer 1: Outer Multiplexing Frame (Fixed 6-Byte Big-Endian Header)

Every message on every transport (TCP, Bluetooth RFCOMM, USB AOA) MUST use this exact framing:

| Offset | Size | Type | Field | Values |
| :--- | :--- | :--- | :--- | :--- |
| `0` | 1 byte | `u8` | `channel` | `0x01` = Video (Android -> Linux)<br>`0x02` = Control/Clipboard (Bidirectional Protobuf)<br>`0x03` = Ping/Pong (8-byte `u64` timestamp) |
| `1` | 1 byte | `u8` | `flags` | Video (`0x01`): `0x01` = SPS/PPS Config, `0x02` = IDR Keyframe<br>Control (`0x02`): `0x00` = Raw Protobuf |
| `2` | 4 bytes | `u32` | `payload_len` | Big-endian unsigned length of payload bytes |

### Hard Constraints
- **Never wrap raw H.264/H.265 NAL units inside Protobuf.** Video frames (`channel = 0x01`) MUST be framed as:
  `[ 6-byte header ] [ 8-byte pts_us (u64 big-endian) ] [ raw Annex-B NAL unit(s) ]`
- **Enforce a receiver cap:** Reject or reset the stream if `payload_len > 8 * 1024 * 1024` (8 MiB).
- **Use normalized coordinates:** All `TouchEvent` coordinates (`x`, `y`) MUST remain floats in `[0.0, 1.0]`. Never send raw screen pixels over the wire.

## 2. Layer 2: Protobuf Schema (`proto/remote_v1.proto`)

- All non-video messages (`channel = 0x02`) are serialized as `remote.v1.Envelope`.
- **Backwards compatibility:** Never reuse or renumber existing Protobuf field tags. Mark removed fields as `reserved`.
- **Clipboard loop safety:** Every `ClipboardSync` must carry a monotonic `sequence_id` and be acknowledged with `ClipboardAck`.

## 3. Sync Workflow

Whenever `proto/remote_v1.proto` changes, complete all steps before finishing:

1. **Validate schema:** Confirm `proto/remote_v1.proto` compiles cleanly with `protoc`.
2. **Update Rust (`linux-client/`):** Ensure `build.rs` (via `prost-build`) regenerates bindings and update all `match` arms on `envelope::Payload`.
3. **Update Kotlin (`android-agent/`):** Run Gradle proto generation and update all `when` branches on `Envelope.PayloadCase`.
4. **Verify framing parity:** Confirm any new channel or flag constants are updated in both `android-agent/.../protocol/` and `linux-client/src/protocol/`.