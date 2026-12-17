use std::fs;
use std::net::{IpAddr, Ipv4Addr};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use async_trait::async_trait;
use bytes::Bytes;
use rusb::{Context, DeviceHandle, Direction, TransferType, UsbContext};
use tokio::sync::mpsc;
use tracing::{debug, info, warn};

use crate::protocol::{decode_header, Frame, HEADER_LEN};

use super::{
    SplitTransport, TransportCapabilities, TransportError, TransportReader, TransportWriter,
};

// Android Open Accessory (AOA) protocol constants (zero ADB!).
pub const AOA_VID_GOOGLE: u16 = 0x18D1;
pub const AOA_PID_ACCESSORY: u16 = 0x2D00;
pub const AOA_PID_ACCESSORY_ADB: u16 = 0x2D01;

const AOA_REQ_GET_PROTOCOL: u8 = 51;
const AOA_REQ_SEND_STRING: u8 = 52;
const AOA_REQ_START_ACCESSORY: u8 = 53;

pub const AOA_MANUFACTURER: &str = "AndroidLinuxRemote";
pub const AOA_MODEL: &str = "LinuxClient";
pub const AOA_DESCRIPTION: &str = "ADB-Free Android-to-Linux Remote Control";
pub const AOA_VERSION: &str = "1.0";
pub const AOA_URI: &str = "https://github.com/android-linux-remote";
pub const AOA_SERIAL: &str = "0001";

/// Detects an Android USB Tethering (RNDIS / CDC-NCM) gateway IPv4 address from `/proc/net/route`.
/// USB Tethering reuses the Wi-Fi TCP+TLS stack with zero extra protocol code.
pub fn detect_usb_tether_gateway() -> Option<IpAddr> {
    let table = fs::read_to_string("/proc/net/route").ok()?;
    parse_usb_tether_gateway_from_proc_route(&table)
}

pub fn parse_usb_tether_gateway_from_proc_route(route_table: &str) -> Option<IpAddr> {
    for line in route_table.lines().skip(1) {
        let cols: Vec<&str> = line.split_whitespace().collect();
        if cols.len() < 3 {
            continue;
        }
        let iface = cols[0];
        let is_usb_iface = iface.starts_with("usb")
            || iface.starts_with("rndis")
            || (iface.starts_with("enp") && iface.contains('u'))
            || iface.starts_with("enx");
        if !is_usb_iface {
            continue;
        }
        let gw_hex = cols[2];
        if let Ok(gw_le) = u32::from_str_radix(gw_hex, 16) {
            if gw_le != 0 {
                // `/proc/net/route` stores IPv4 addresses in host-endian (little-endian on x86_64).
                let octets = gw_le.to_le_bytes();
                return Some(IpAddr::V4(Ipv4Addr::from(octets)));
            }
        }
    }
    None
}

/// Optional Android Open Accessory (AOA) bulk-endpoint USB transport (`rusb` / `libusb`).
/// Never touches ADB USB interfaces; uses strictly AOA requests 51/52/53 + bulk IN/OUT.
pub struct UsbAoaTransport;

struct UsbAoaReader {
    rx: mpsc::Receiver<Result<Frame, TransportError>>,
}

struct UsbAoaWriter {
    tx: mpsc::Sender<Frame>,
}

impl UsbAoaTransport {
    pub fn connect() -> Result<SplitTransport, TransportError> {
        let ctx = Context::new()
            .map_err(|e| TransportError::Usb(format!("libusb init failed: {e}")))?;

        // 1. Check if an Android device is already in AOA accessory mode (0x18D1:0x2D00/0x2D01).
        if let Some(split) = try_open_existing_aoa(&ctx)? {
            return Ok(split);
        }

        // 2. Otherwise, probe attached USB devices for AOA support (request 51) and switch one into AOA mode.
        let switched = try_switch_android_to_aoa(&ctx)?;
        if !switched {
            return Err(TransportError::Usb(
                "No AOA-capable Android USB device found (make sure USB cable is connected and you have udev permissions)"
                    .to_string(),
            ));
        }

        // 3. Wait up to 4 seconds for the Android device to re-enumerate in AOA accessory mode.
        for _ in 0..20 {
            thread::sleep(Duration::from_millis(200));
            if let Some(split) = try_open_existing_aoa(&ctx)? {
                return Ok(split);
            }
        }

        Err(TransportError::Usb(
            "Timed out waiting for Android device to re-enumerate in USB AOA mode".to_string(),
        ))
    }
}

fn try_switch_android_to_aoa(ctx: &Context) -> Result<bool, TransportError> {
    let devices = ctx
        .devices()
        .map_err(|e| TransportError::Usb(format!("failed to enumerate USB devices: {e}")))?;

    let timeout = Duration::from_millis(1000);
    for dev in devices.iter() {
        let Ok(desc) = dev.device_descriptor() else {
            continue;
        };
        if desc.vendor_id() == 0x1d6b {
            // Skip Linux root hubs.
            continue;
        }
        let Ok(handle) = dev.open() else {
            continue;
        };

        // Request 51: Get AOA protocol version.
        let mut ver_buf = [0u8; 2];
        let req_type_in = rusb::request_type(
            Direction::In,
            rusb::RequestType::Vendor,
            rusb::Recipient::Device,
        );
        let Ok(n) = handle.read_control(req_type_in, AOA_REQ_GET_PROTOCOL, 0, 0, &mut ver_buf, timeout) else {
            continue;
        };
        if n < 2 {
            continue;
        }
        let aoa_version = u16::from_le_bytes(ver_buf);
        if aoa_version == 0 {
            continue;
        }

        info!(
            vid = format_args!("{:04x}", desc.vendor_id()),
            pid = format_args!("{:04x}", desc.product_id()),
            aoa_version,
            "found AOA-capable Android device; switching to accessory mode"
        );

        let req_type_out = rusb::request_type(
            Direction::Out,
            rusb::RequestType::Vendor,
            rusb::Recipient::Device,
        );
        let strings = [
            AOA_MANUFACTURER,
            AOA_MODEL,
            AOA_DESCRIPTION,
            AOA_VERSION,
            AOA_URI,
            AOA_SERIAL,
        ];
        for (idx, s) in strings.iter().enumerate() {
            let mut nul_terminated = s.as_bytes().to_vec();
            nul_terminated.push(0);
            handle
                .write_control(
                    req_type_out,
                    AOA_REQ_SEND_STRING,
                    0,
                    idx as u16,
                    &nul_terminated,
                    timeout,
                )
                .map_err(|e| TransportError::Usb(format!("AOA send string {idx} failed: {e}")))?;
        }

        // Request 53: Switch into AOA accessory mode (device disconnects and re-enumerates as 0x18D1:0x2D00/2D01).
        handle
            .write_control(req_type_out, AOA_REQ_START_ACCESSORY, 0, 0, &[], timeout)
            .map_err(|e| TransportError::Usb(format!("AOA start accessory failed: {e}")))?;

        return Ok(true);
    }

    Ok(false)
}

fn try_open_existing_aoa(ctx: &Context) -> Result<Option<SplitTransport>, TransportError> {
    let devices = ctx
        .devices()
        .map_err(|e| TransportError::Usb(format!("failed to enumerate USB devices: {e}")))?;

    for dev in devices.iter() {
        let Ok(desc) = dev.device_descriptor() else {
            continue;
        };
        if desc.vendor_id() != AOA_VID_GOOGLE
            || (desc.product_id() != AOA_PID_ACCESSORY
                && desc.product_id() != AOA_PID_ACCESSORY_ADB)
        {
            continue;
        }

        let config = dev
            .active_config_descriptor()
            .map_err(|e| TransportError::Usb(format!("failed to read AOA config descriptor: {e}")))?;

        let mut bulk_in: Option<u8> = None;
        let mut bulk_out: Option<u8> = None;
        let mut iface_num: u8 = 0;

        'outer: for iface in config.interfaces() {
            for idesc in iface.descriptors() {
                let mut ep_in = None;
                let mut ep_out = None;
                for ep in idesc.endpoint_descriptors() {
                    if ep.transfer_type() == TransferType::Bulk {
                        match ep.direction() {
                            Direction::In => ep_in = Some(ep.address()),
                            Direction::Out => ep_out = Some(ep.address()),
                        }
                    }
                }
                if let (Some(i), Some(o)) = (ep_in, ep_out) {
                    bulk_in = Some(i);
                    bulk_out = Some(o);
                    iface_num = idesc.interface_number();
                    break 'outer;
                }
            }
        }

        let (Some(ep_in), Some(ep_out)) = (bulk_in, bulk_out) else {
            continue;
        };

        let handle = dev
            .open()
            .map_err(|e| TransportError::Usb(format!("failed to open AOA device: {e}")))?;
        let _ = handle.set_auto_detach_kernel_driver(true);
        handle
            .claim_interface(iface_num)
            .map_err(|e| TransportError::Usb(format!("failed to claim AOA interface {iface_num}: {e}")))?;

        info!(
            iface = iface_num,
            ep_in = format_args!("0x{ep_in:02x}"),
            ep_out = format_args!("0x{ep_out:02x}"),
            "opened Android Open Accessory (AOA) bulk transport"
        );

        let shared = Arc::new(handle);
        let (in_tx, in_rx) = mpsc::channel::<Result<Frame, TransportError>>(16);
        let (out_tx, mut out_rx) = mpsc::channel::<Frame>(64);

        // Dedicated blocking USB bulk-IN reader thread (never blocks Tokio workers).
        let read_handle = Arc::clone(&shared);
        thread::Builder::new()
            .name("usb-aoa-read".to_string())
            .spawn(move || {
                run_aoa_read_loop(&read_handle, ep_in, in_tx);
            })
            .map_err(|e| TransportError::Usb(e.to_string()))?;

        // Dedicated blocking USB bulk-OUT writer thread.
        let write_handle = Arc::clone(&shared);
        thread::Builder::new()
            .name("usb-aoa-write".to_string())
            .spawn(move || {
                while let Some(frame) = out_rx.blocking_recv() {
                    let Ok(raw) = frame.encode_to_bytes() else {
                        continue;
                    };
                    if let Err(err) = write_all_bulk(&write_handle, ep_out, &raw) {
                        warn!(%err, "USB AOA bulk write failed");
                        break;
                    }
                }
                debug!("USB AOA writer thread exiting");
            })
            .map_err(|e| TransportError::Usb(e.to_string()))?;

        return Ok(Some(SplitTransport {
            reader: Box::new(UsbAoaReader { rx: in_rx }),
            writer: Box::new(UsbAoaWriter { tx: out_tx }),
            capabilities: TransportCapabilities::USB_AOA,
            label: format!("USB-AOA({:04x}:{:04x})", desc.vendor_id(), desc.product_id()),
        }));
    }

    Ok(None)
}

fn read_exact_bulk(
    handle: &DeviceHandle<Context>,
    ep_in: u8,
    buf: &mut Vec<u8>,
    scratch: &mut [u8],
    needed: usize,
) -> Result<(), TransportError> {
    while buf.len() < needed {
        match handle.read_bulk(ep_in, scratch, Duration::from_millis(500)) {
            Ok(n) if n > 0 => buf.extend_from_slice(&scratch[..n]),
            Ok(_) => {}
            Err(rusb::Error::Timeout) => continue,
            Err(err) => return Err(TransportError::Usb(format!("bulk read error: {err}"))),
        }
    }
    Ok(())
}

fn run_aoa_read_loop(
    handle: &DeviceHandle<Context>,
    ep_in: u8,
    tx: mpsc::Sender<Result<Frame, TransportError>>,
) {
    let mut ring = Vec::with_capacity(64 * 1024);
    let mut scratch = vec![0u8; 16 * 1024];

    loop {
        if let Err(err) = read_exact_bulk(handle, ep_in, &mut ring, &mut scratch, HEADER_LEN) {
            let _ = tx.blocking_send(Err(err));
            break;
        }
        let header: [u8; HEADER_LEN] = ring[..HEADER_LEN].try_into().unwrap();
        let (channel, flags, payload_len) = match decode_header(header) {
            Ok(h) => h,
            Err(err) => {
                let _ = tx.blocking_send(Err(TransportError::Protocol(err)));
                break;
            }
        };
        let total = HEADER_LEN + payload_len;
        if let Err(err) = read_exact_bulk(handle, ep_in, &mut ring, &mut scratch, total) {
            let _ = tx.blocking_send(Err(err));
            break;
        }

        let payload = Bytes::copy_from_slice(&ring[HEADER_LEN..total]);
        ring.drain(..total);
        let frame = Frame {
            channel,
            flags,
            payload,
        };
        if tx.blocking_send(Ok(frame)).is_err() {
            break;
        }
    }
    debug!("USB AOA reader thread exiting");
}

const AOA_MAX_PACKET_BYTES: usize = 16 * 1024;

fn write_all_bulk(
    handle: &DeviceHandle<Context>,
    ep_out: u8,
    mut data: &[u8],
) -> Result<(), rusb::Error> {
    while !data.is_empty() {
        let chunk = &data[..data.len().min(AOA_MAX_PACKET_BYTES)];
        match handle.write_bulk(ep_out, chunk, Duration::from_millis(500)) {
            Ok(written) if written > 0 => {
                data = &data[written..];
            }
            Ok(_) => {}
            // Android may still be prompting for USB accessory permission before opening /dev/usb_accessory.
            Err(rusb::Error::Timeout) => continue,
            Err(err) => return Err(err),
        }
    }
    Ok(())
}

#[async_trait]
impl TransportReader for UsbAoaReader {
    async fn read_frame(&mut self) -> Result<Frame, TransportError> {
        self.rx.recv().await.ok_or(TransportError::Closed)?
    }
}

#[async_trait]
impl TransportWriter for UsbAoaWriter {
    async fn write_frame(&mut self, frame: &Frame) -> Result<(), TransportError> {
        self.tx
            .send(frame.clone())
            .await
            .map_err(|_| TransportError::Closed)
    }

    async fn close(&mut self) -> Result<(), TransportError> {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_usb_tether_gateway_from_proc_route() {
        let sample = "\
Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT
enp5s0\t00000000\t011E140A\t0003\t0\t0\t100\t00000000\t0\t0\t0
usb0\t00000000\t812AA8C0\t0003\t0\t0\t200\t00000000\t0\t0\t0
";
        // 0x812AA8C0 little-endian bytes = [0xC0, 0xA8, 0x2A, 0x81] = 192.168.42.129
        assert_eq!(
            parse_usb_tether_gateway_from_proc_route(sample),
            Some(IpAddr::V4(Ipv4Addr::new(192, 168, 42, 129)))
        );
    }

    #[test]
    fn returns_none_when_no_usb_interface_present() {
        let sample = "\
Iface\tDestination\tGateway\tFlags
enp5s0\t00000000\t011E140A\t0003
";
        assert_eq!(parse_usb_tether_gateway_from_proc_route(sample), None);
    }
}
