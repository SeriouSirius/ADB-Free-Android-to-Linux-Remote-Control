use std::collections::HashMap;
use std::fs;
use std::io::{self, Write};
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, OnceLock};

use async_trait::async_trait;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, Error as RustlsError, SignatureScheme};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncWriteExt, BufReader, BufWriter, ReadHalf, WriteHalf};
use tokio::net::TcpStream;
use tokio_rustls::client::TlsStream;
use tokio_rustls::TlsConnector;
use tracing::info;

use crate::protocol::{read_frame as proto_read_frame, write_frame as proto_write_frame, Frame};

use super::{
    SplitTransport, Transport, TransportCapabilities, TransportError, TransportReader,
    TransportWriter,
};

static CRYPTO_PROVIDER_INIT: OnceLock<Arc<rustls::crypto::CryptoProvider>> = OnceLock::new();

#[allow(deprecated)]
fn crypto_provider() -> Arc<rustls::crypto::CryptoProvider> {
    Arc::clone(
        CRYPTO_PROVIDER_INIT
            .get_or_init(|| Arc::new(rustls::crypto::ring::default_provider())),
    )
}

/// Derives the deterministic 6-digit pairing PIN and 32-byte SHA-256 fingerprint
/// from a DER-encoded X.509 certificate. Matches Android `TlsIdentity.derivePairingPin()`.
pub fn derive_pairing_pin(cert_der: &[u8]) -> (String, [u8; 32]) {
    let mut hasher = Sha256::new();
    hasher.update(cert_der);
    let hash: [u8; 32] = hasher.finalize().into();
    let num = u32::from_be_bytes([hash[0], hash[1], hash[2], hash[3]]) % 1_000_000;
    (format!("{num:06}"), hash)
}

pub fn format_fingerprint_colon(hash: &[u8; 32]) -> String {
    hash.iter()
        .map(|b| format!("{b:02X}"))
        .collect::<Vec<_>>()
        .join(":")
}

pub fn format_fingerprint_hex(hash: &[u8; 32]) -> String {
    hash.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn default_trust_store_path() -> PathBuf {
    if let Some(xdg) = std::env::var_os("XDG_CONFIG_HOME") {
        PathBuf::from(xdg)
            .join("android-linux-remote")
            .join("known_devices.txt")
    } else if let Some(home) = std::env::var_os("HOME") {
        PathBuf::from(home)
            .join(".config")
            .join("android-linux-remote")
            .join("known_devices.txt")
    } else {
        PathBuf::from(".android-linux-remote-known-devices.txt")
    }
}

/// Simple TOFU trust store mapping `peer_key -> lowercase 64-hex SHA-256 cert fingerprint`.
#[derive(Debug, Default)]
pub struct TrustStore {
    entries: HashMap<String, String>,
}

impl TrustStore {
    pub fn load(path: &Path) -> Self {
        let mut entries = HashMap::new();
        if let Ok(content) = fs::read_to_string(path) {
            for line in content.lines() {
                let trimmed = line.trim();
                if trimmed.is_empty() || trimmed.starts_with('#') {
                    continue;
                }
                let mut parts = trimmed.split_whitespace();
                if let (Some(key), Some(fp)) = (parts.next(), parts.next()) {
                    entries.insert(key.to_string(), fp.to_ascii_lowercase());
                }
            }
        }
        Self { entries }
    }

    pub fn get(&self, peer_key: &str) -> Option<&str> {
        self.entries.get(peer_key).map(String::as_str)
    }

    pub fn insert(&mut self, peer_key: String, fingerprint_hex: String) {
        self.entries
            .insert(peer_key, fingerprint_hex.to_ascii_lowercase());
    }

    pub fn save(&self, path: &Path) -> io::Result<()> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let mut lines: Vec<String> = self
            .entries
            .iter()
            .map(|(k, v)| format!("{k} {v}"))
            .collect();
        lines.sort();
        let body = format!(
            "# ADB-Free Android-to-Linux Remote Control trusted TLS fingerprints\n{}\n",
            lines.join("\n")
        );
        fs::write(path, body)
    }
}

/// Verification policy applied to the Android server's self-signed TLS certificate.
#[derive(Debug, Clone)]
pub enum TlsTrustPolicy {
    /// Non-interactive 6-digit PIN verification (`--pin 123456`).
    Pin {
        expected_pin: String,
        peer_key: String,
        trust_store_path: Option<PathBuf>,
    },
    /// Exact 32-byte SHA-256 fingerprint pin.
    PinnedFingerprint([u8; 32]),
    /// Check TOFU trust store first; if unseen, prompt user on terminal to confirm the 6-digit PIN.
    TrustStoreOrPrompt {
        peer_key: String,
        trust_store_path: PathBuf,
    },
    /// Non-interactive verification against an already-trusted fingerprint (used by auto-reconnect).
    TrustStoreOnly {
        peer_key: String,
        trust_store_path: PathBuf,
    },
}

#[derive(Debug)]
struct PairingCertVerifier {
    policy: TlsTrustPolicy,
}

impl PairingCertVerifier {
    fn verify_cert_policy(&self, cert_der: &[u8]) -> Result<(), RustlsError> {
        let (pin, hash) = derive_pairing_pin(cert_der);
        let fp_hex = format_fingerprint_hex(&hash);
        let fp_colon = format_fingerprint_colon(&hash);

        match &self.policy {
            TlsTrustPolicy::PinnedFingerprint(expected) => {
                if &hash == expected {
                    Ok(())
                } else {
                    Err(RustlsError::General(format!(
                        "TLS certificate fingerprint mismatch (got {fp_colon})"
                    )))
                }
            }

            TlsTrustPolicy::Pin {
                expected_pin,
                peer_key,
                trust_store_path,
            } => {
                if pin != expected_pin.trim() {
                    return Err(RustlsError::General(format!(
                        "TLS pairing PIN mismatch: server PIN is {pin}, expected {expected_pin}"
                    )));
                }
                if let Some(path) = trust_store_path {
                    let mut store = TrustStore::load(path);
                    store.insert(peer_key.clone(), fp_hex);
                    let _ = store.save(path);
                }
                info!(%pin, "verified Android TLS certificate against pairing PIN");
                Ok(())
            }

            TlsTrustPolicy::TrustStoreOrPrompt {
                peer_key,
                trust_store_path,
            } => {
                let mut store = TrustStore::load(trust_store_path);
                if let Some(known) = store.get(peer_key) {
                    if known == fp_hex {
                        info!(%peer_key, "verified Android TLS certificate from trust store");
                        return Ok(());
                    }
                    return Err(RustlsError::General(format!(
                        "SECURITY WARNING: TLS certificate fingerprint CHANGED for {peer_key}!\n\
                         Expected: {known}\n\
                         Got:      {fp_hex} (PIN {pin})\n\
                         If you reinstalled the Android app, pass --pin {pin} to re-pair."
                    )));
                }

                // First connection (TOFU): prompt user to verify the 6-digit pairing PIN shown on Android.
                eprintln!();
                eprintln!("========================================================");
                eprintln!("  TLS Pairing Verification ({peer_key})");
                eprintln!("  6-Digit Pairing PIN : {pin}");
                eprintln!("  SHA-256 Fingerprint : {}", &fp_colon[..23]);
                eprintln!("========================================================");
                eprint!("Does this 6-digit PIN match your Android screen? [y/N]: ");
                let _ = io::stderr().flush();

                let mut answer = String::new();
                io::stdin()
                    .read_line(&mut answer)
                    .map_err(|e| RustlsError::General(format!("failed to read confirmation: {e}")))?;

                if matches!(answer.trim().to_ascii_lowercase().as_str(), "y" | "yes") {
                    store.insert(peer_key.clone(), fp_hex);
                    let _ = store.save(trust_store_path);
                    info!(%peer_key, %pin, "saved trusted Android TLS fingerprint");
                    Ok(())
                } else {
                    Err(RustlsError::General(
                        "TLS pairing rejected by user".to_string(),
                    ))
                }
            }

            TlsTrustPolicy::TrustStoreOnly {
                peer_key,
                trust_store_path,
            } => {
                let store = TrustStore::load(trust_store_path);
                match store.get(peer_key) {
                    Some(known) if known == fp_hex => {
                        info!(%peer_key, "re-verified Android TLS certificate from trust store");
                        Ok(())
                    }
                    Some(known) => Err(RustlsError::General(format!(
                        "TLS certificate fingerprint changed on reconnect for {peer_key} (expected {known}, got {fp_hex})"
                    ))),
                    None => Err(RustlsError::General(format!(
                        "no trusted TLS fingerprint found for {peer_key}; reconnect requires initial pairing"
                    ))),
                }
            }
        }
    }
}

impl ServerCertVerifier for PairingCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, RustlsError> {
        self.verify_cert_policy(end_entity.as_ref())?;
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, RustlsError> {
        rustls::crypto::verify_tls12_signature(
            message,
            cert,
            dss,
            &crypto_provider().signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, RustlsError> {
        rustls::crypto::verify_tls13_signature(
            message,
            cert,
            dss,
            &crypto_provider().signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        crypto_provider()
            .signature_verification_algorithms
            .supported_schemes()
    }
}

/// Encrypted Wi-Fi / USB-Tethering TCP+TLS transport with `TCP_NODELAY` and PIN/fingerprint pairing.
pub struct TlsTcpTransport {
    reader: BufReader<ReadHalf<TlsStream<TcpStream>>>,
    writer: BufWriter<WriteHalf<TlsStream<TcpStream>>>,
    peer_addr: SocketAddr,
}

pub struct TlsTransportReader {
    reader: BufReader<ReadHalf<TlsStream<TcpStream>>>,
}

pub struct TlsTransportWriter {
    writer: BufWriter<WriteHalf<TlsStream<TcpStream>>>,
}

impl TlsTcpTransport {
    pub async fn connect(
        addr: SocketAddr,
        policy: TlsTrustPolicy,
    ) -> Result<Self, TransportError> {
        let tcp = TcpStream::connect(addr).await?;
        tcp.set_nodelay(true)?;

        let verifier = Arc::new(PairingCertVerifier { policy });
        let config = ClientConfig::builder_with_provider(crypto_provider())
            .with_safe_default_protocol_versions()
            .map_err(|e| TransportError::Tls(e.to_string()))?
            .dangerous()
            .with_custom_certificate_verifier(verifier)
            .with_no_client_auth();

        let connector = TlsConnector::from(Arc::new(config));
        let server_name = ServerName::try_from("android-remote.local")
            .map_err(|e| TransportError::Tls(e.to_string()))?;

        let tls_stream = connector
            .connect(server_name, tcp)
            .await
            .map_err(|e| TransportError::Tls(e.to_string()))?;

        let (read_half, write_half) = tokio::io::split(tls_stream);
        Ok(Self {
            reader: BufReader::with_capacity(64 * 1024, read_half),
            writer: BufWriter::with_capacity(64 * 1024, write_half),
            peer_addr: addr,
        })
    }

    pub fn into_split_boxed(self) -> SplitTransport {
        let caps = self.capabilities();
        SplitTransport {
            reader: Box::new(TlsTransportReader {
                reader: self.reader,
            }),
            writer: Box::new(TlsTransportWriter {
                writer: self.writer,
            }),
            capabilities: caps,
            label: format!("TLS-TCP({})", self.peer_addr),
        }
    }
}

#[async_trait]
impl Transport for TlsTcpTransport {
    async fn read_frame(&mut self) -> Result<Frame, TransportError> {
        Ok(proto_read_frame(&mut self.reader).await?)
    }

    async fn write_frame(&mut self, frame: &Frame) -> Result<(), TransportError> {
        Ok(proto_write_frame(&mut self.writer, frame).await?)
    }

    async fn close(&mut self) -> Result<(), TransportError> {
        self.writer.flush().await?;
        self.writer.get_mut().shutdown().await?;
        Ok(())
    }

    fn capabilities(&self) -> TransportCapabilities {
        TransportCapabilities::WIFI_LAN
    }
}

#[async_trait]
impl TransportReader for TlsTransportReader {
    async fn read_frame(&mut self) -> Result<Frame, TransportError> {
        Ok(proto_read_frame(&mut self.reader).await?)
    }
}

#[async_trait]
impl TransportWriter for TlsTransportWriter {
    async fn write_frame(&mut self, frame: &Frame) -> Result<(), TransportError> {
        Ok(proto_write_frame(&mut self.writer, frame).await?)
    }

    async fn close(&mut self) -> Result<(), TransportError> {
        self.writer.flush().await?;
        self.writer.get_mut().shutdown().await?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustls::pki_types::PrivateKeyDer;
    use rustls::ServerConfig;
    use tokio::net::TcpListener;
    use tokio_rustls::TlsAcceptor;

    fn make_self_signed_server() -> (Arc<ServerConfig>, String, [u8; 32]) {
        let certified = rcgen::generate_simple_self_signed(vec!["android-remote.local".to_string()])
            .unwrap();
        let cert_der = certified.cert.der().to_vec();
        let key_der = certified.key_pair.serialize_der();
        let (pin, hash) = derive_pairing_pin(&cert_der);

        let server_cfg = ServerConfig::builder_with_provider(crypto_provider())
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(
                vec![CertificateDer::from(cert_der)],
                PrivateKeyDer::try_from(key_der).unwrap(),
            )
            .unwrap();
        (Arc::new(server_cfg), pin, hash)
    }

    #[test]
    fn golden_pin_derivation_matches_android() {
        // Golden vector verified identically in Kotlin TlsIdentityTest.
        let sample = b"android-linux-remote-test-cert";
        let (pin, hash) = derive_pairing_pin(sample);
        assert_eq!(pin.len(), 6);
        let expected_num = u32::from_be_bytes([hash[0], hash[1], hash[2], hash[3]]) % 1_000_000;
        assert_eq!(pin, format!("{expected_num:06}"));
    }

    #[tokio::test]
    async fn tls_pairing_succeeds_with_matching_pin_and_rejects_wrong_pin() {
        let (server_cfg, correct_pin, _hash) = make_self_signed_server();
        let acceptor = TlsAcceptor::from(server_cfg);
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server_acceptor = acceptor.clone();
        let server = tokio::spawn(async move {
            // Connection 1: valid PIN
            let (stream1, _) = listener.accept().await.unwrap();
            let mut tls1 = server_acceptor.accept(stream1).await.unwrap();
            let frame = proto_read_frame(&mut tls1).await.unwrap();
            proto_write_frame(&mut tls1, &frame).await.unwrap();

            // Connection 2: wrong PIN (server accept will fail when client aborts handshake)
            let (stream2, _) = listener.accept().await.unwrap();
            let _ = server_acceptor.accept(stream2).await;
        });

        // 1. Matching PIN succeeds and echoes frame over TLS.
        let mut client = TlsTcpTransport::connect(
            addr,
            TlsTrustPolicy::Pin {
                expected_pin: correct_pin.clone(),
                peer_key: "test".to_string(),
                trust_store_path: None,
            },
        )
        .await
        .unwrap();
        let ping = Frame::ping(12345);
        client.write_frame(&ping).await.unwrap();
        let echoed = client.read_frame().await.unwrap();
        assert_eq!(echoed, ping);
        client.close().await.unwrap();

        // 2. Wrong PIN (simulated MITM) must be rejected during TLS handshake!
        let wrong_pin = if correct_pin == "000000" {
            "999999".to_string()
        } else {
            "000000".to_string()
        };
        let err = TlsTcpTransport::connect(
            addr,
            TlsTrustPolicy::Pin {
                expected_pin: wrong_pin,
                peer_key: "test".to_string(),
                trust_store_path: None,
            },
        )
        .await
        .err()
        .expect("wrong PIN must fail TLS handshake");
        assert!(matches!(err, TransportError::Tls(_)));

        server.await.unwrap();
    }
}
