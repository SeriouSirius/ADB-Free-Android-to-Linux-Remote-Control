use std::net::IpAddr;
use std::time::{Duration, Instant};

use mdns_sd::{ServiceDaemon, ServiceEvent};
use tracing::{debug, info};

use super::TransportError;

/// mDNS service type advertised by Android's `NsdManager` (`_androidremote._tcp`).
pub const MDNS_SERVICE_TYPE: &str = "_androidremote._tcp.local.";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DiscoveredDevice {
    pub instance_name: String,
    pub host: IpAddr,
    pub port: u16,
    pub device_name: String,
    pub tls_enabled: bool,
    pub cert_fp_prefix: Option<String>,
}

/// Discovers Android Remote Agent instances advertising `_androidremote._tcp` on the LAN.
pub fn discover_devices(timeout: Duration) -> Result<Vec<DiscoveredDevice>, TransportError> {
    let mdns = ServiceDaemon::new()
        .map_err(|e| TransportError::Discovery(format!("failed to start mDNS daemon: {e}")))?;
    let receiver = mdns
        .browse(MDNS_SERVICE_TYPE)
        .map_err(|e| TransportError::Discovery(format!("failed to browse {MDNS_SERVICE_TYPE}: {e}")))?;

    let deadline = Instant::now() + timeout;
    let mut devices: Vec<DiscoveredDevice> = Vec::new();

    while Instant::now() < deadline {
        let remaining = deadline.saturating_duration_since(Instant::now());
        match receiver.recv_timeout(remaining.min(Duration::from_millis(200))) {
            Ok(ServiceEvent::ServiceResolved(info)) => {
                // Prefer IPv4 address for direct LAN socket connections.
                let ip = info
                    .get_addresses_v4()
                    .into_iter()
                    .next()
                    .map(|v4| IpAddr::V4(*v4))
                    .or_else(|| info.get_addresses().iter().next().copied());

                let Some(host) = ip else { continue };
                let port = info.get_port();
                let device_name = info
                    .get_property_val_str("device")
                    .map(str::to_string)
                    .unwrap_or_else(|| info.get_fullname().to_string());
                let tls_enabled = info
                    .get_property_val_str("tls")
                    .map(|v| v != "0" && v.eq_ignore_ascii_case("true") || v == "1")
                    .unwrap_or(true);
                let cert_fp_prefix = info
                    .get_property_val_str("fp")
                    .map(str::to_string);

                let candidate = DiscoveredDevice {
                    instance_name: info.get_fullname().to_string(),
                    host,
                    port,
                    device_name,
                    tls_enabled,
                    cert_fp_prefix,
                };

                if !devices.iter().any(|d| d.host == candidate.host && d.port == candidate.port) {
                    info!(
                        device = %candidate.device_name,
                        host = %candidate.host,
                        port = candidate.port,
                        tls = candidate.tls_enabled,
                        "discovered Android agent via mDNS"
                    );
                    devices.push(candidate);
                }
            }
            Ok(other) => {
                debug!(?other, "mDNS event");
            }
            Err(_) => {
                if !devices.is_empty() {
                    // Return promptly once at least one device has resolved and no more arrive in 200ms.
                    break;
                }
            }
        }
    }

    let _ = mdns.shutdown();
    Ok(devices)
}
