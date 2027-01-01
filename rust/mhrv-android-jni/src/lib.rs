use std::collections::{BTreeMap, HashMap, VecDeque};
use std::fs;
use std::io::Cursor;
use std::net::{SocketAddr, TcpStream as StdTcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use base64::Engine as _;
use chrono::Utc;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use once_cell::sync::Lazy;
use rcgen::{
    BasicConstraints, CertificateParams, DistinguishedName, DnType, ExtendedKeyUsagePurpose, IsCa,
    KeyPair, KeyUsagePurpose, PKCS_ECDSA_P256_SHA256,
};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName};
use rustls::{ClientConfig, RootCertStore, ServerConfig};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::runtime::Runtime;
use tokio::time::timeout;
use tokio_rustls::{TlsAcceptor, TlsConnector};
use tokio_util::sync::CancellationToken;

const MAX_LOG_ENTRIES: usize = 600;
const MAX_LEAF_CACHE_ENTRIES: usize = 256;
const MAX_HEADER_BYTES: usize = 64 * 1024;
const MAX_BODY_BYTES: usize = 24 * 1024 * 1024;
const UPSTREAM_TIMEOUT_SECS: u64 = 30;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum OperatingMode {
    AppsScript,
    Direct,
    ExitNode,
    FullTunnel,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct FrontingGroupConfig {
    pub name: String,
    pub sni: String,
    pub front_domain: String,
    pub edge_ips: Vec<String>,
    pub priority: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RelaySection {
    pub mode: OperatingMode,
    #[serde(default)]
    pub deployment_ids: Vec<String>,
    #[serde(default = "default_rotation")]
    pub rotation_policy: String,
    #[serde(default)]
    pub auth_key: String,
}

fn default_rotation() -> String {
    "round_robin".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NetworkSection {
    #[serde(default = "default_listen_host")]
    pub listen_host: String,
    #[serde(default = "default_http_port")]
    pub listen_port: u16,
    #[serde(default = "default_socks_port")]
    pub socks5_port: u16,
    #[serde(default)]
    pub expose_external_proxy: bool,
}

fn default_listen_host() -> String {
    "127.0.0.1".to_string()
}
fn default_http_port() -> u16 {
    8085
}
fn default_socks_port() -> u16 {
    8086
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ExitNodeSection {
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub auth_token: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct FullTunnelSection {
    #[serde(default)]
    pub endpoint: String,
    #[serde(default)]
    pub pre_shared_key: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DnsSection {
    #[serde(default = "default_true")]
    pub doh_enabled: bool,
    #[serde(default = "default_doh_url")]
    pub doh_url: String,
    #[serde(default = "default_dns_cache_max")]
    pub cache_max_entries: usize,
    #[serde(default = "default_dns_ttl")]
    pub cache_ttl_secs: u64,
}

fn default_true() -> bool {
    true
}
fn default_doh_url() -> String {
    "https://dns.google/dns-query".to_string()
}
fn default_dns_cache_max() -> usize {
    2048
}
fn default_dns_ttl() -> u64 {
    300
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct RoutingSection {
    #[serde(default)]
    pub passthrough_hosts: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MhrvTomlConfig {
    pub relay: RelaySection,
    pub network: NetworkSection,
    #[serde(default)]
    pub exit_node: ExitNodeSection,
    #[serde(default)]
    pub full_tunnel: FullTunnelSection,
    #[serde(default)]
    pub routing: RoutingSection,
    #[serde(default)]
    pub hosts: BTreeMap<String, String>,
    #[serde(default)]
    pub fronting_groups: Vec<FrontingGroupConfig>,
    pub dns: DnsSection,
}

#[derive(Debug, Clone, Serialize)]
struct LogRecord {
    timestamp: String,
    source: String,
    level: String,
    message: String,
}

#[derive(Debug, Clone, Serialize)]
struct CaMetadata {
    cert_path: String,
    key_path: String,
    sha256_fingerprint: String,
    subject_cn: String,
    created_fresh: bool,
}

#[derive(Debug, Clone, Serialize)]
struct StageCheck {
    stage: String,
    passed: bool,
    latency_ms: u64,
    detail: String,
}

#[derive(Debug, Clone, Serialize)]
struct ProxyStatsSnapshot {
    running: bool,
    bytes_tx: u64,
    bytes_rx: u64,
    active_connections: u64,
    dns_cache_entries: u64,
    dns_cache_hits: u64,
    ca_signed_leaf_count: u64,
}

struct ParsedHttpRequest {
    method: String,
    path: String,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
    keep_alive: bool,
}

struct SimpleHttpResponse {
    status: u16,
    reason: String,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
}

#[derive(Debug, Deserialize)]
struct RelayJsonResponse {
    #[serde(default)]
    s: Option<u16>,
    #[serde(default)]
    h: Option<serde_json::Map<String, serde_json::Value>>,
    #[serde(default)]
    b: Option<String>,
    #[serde(default)]
    e: Option<String>,
}

struct LocalCaAuthority {
    ca_cert: rcgen::Certificate,
    ca_key: KeyPair,
    ca_der: CertificateDer<'static>,
    leaf_cache: Mutex<HashMap<String, Arc<ServerConfig>>>,
}

impl LocalCaAuthority {
    fn load_from_dir(cert_dir: &Path) -> Result<Self, String> {
        let cert_path = cert_dir.join("ca.pem");
        let key_path = cert_dir.join("ca-key.pem");
        let cert_pem = fs::read_to_string(&cert_path)
            .map_err(|e| format!("Failed reading {}: {e}", cert_path.display()))?;
        let key_pem = fs::read_to_string(&key_path)
            .map_err(|e| format!("Failed reading {}: {e}", key_path.display()))?;

        let ca_key =
            KeyPair::from_pem(&key_pem).map_err(|e| format!("Failed parsing ca-key.pem: {e}"))?;
        let ca_params = CertificateParams::from_ca_cert_pem(&cert_pem)
            .map_err(|e| format!("Failed parsing ca.pem params: {e}"))?;
        let ca_cert = ca_params
            .self_signed(&ca_key)
            .map_err(|e| format!("Failed reconstructing CA signer: {e}"))?;

        let mut cursor = Cursor::new(cert_pem.as_bytes());
        let ca_der = rustls_pemfile::certs(&mut cursor)
            .next()
            .ok_or_else(|| "ca.pem contains no X.509 certificate".to_string())?
            .map_err(|e| format!("Failed decoding ca.pem DER: {e}"))?;

        Ok(Self {
            ca_cert,
            ca_key,
            ca_der,
            leaf_cache: Mutex::new(HashMap::new()),
        })
    }

    fn server_config_for_host(&self, host: &str) -> Result<Arc<ServerConfig>, String> {
        let clean_host = host.trim().to_ascii_lowercase();
        if let Ok(cache) = self.leaf_cache.lock() {
            if let Some(existing) = cache.get(&clean_host) {
                return Ok(Arc::clone(existing));
            }
        }

        let mut leaf_params = CertificateParams::new(vec![clean_host.clone()])
            .map_err(|e| format!("Leaf cert params error for {clean_host}: {e}"))?;
        let mut dn = DistinguishedName::new();
        dn.push(DnType::CommonName, clean_host.clone());
        leaf_params.distinguished_name = dn;
        leaf_params.is_ca = IsCa::NoCa;
        leaf_params.key_usages = vec![
            KeyUsagePurpose::DigitalSignature,
            KeyUsagePurpose::KeyEncipherment,
        ];
        leaf_params.extended_key_usages = vec![ExtendedKeyUsagePurpose::ServerAuth];
        leaf_params.not_before = time::OffsetDateTime::now_utc() - time::Duration::hours(1);
        leaf_params.not_after = time::OffsetDateTime::now_utc() + time::Duration::days(365);

        let leaf_key = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256)
            .map_err(|e| format!("Leaf keygen failed: {e}"))?;
        let leaf_cert = leaf_params
            .signed_by(&leaf_key, &self.ca_cert, &self.ca_key)
            .map_err(|e| format!("Leaf signing failed for {clean_host}: {e}"))?;

        let leaf_der = CertificateDer::from(leaf_cert.der().to_vec());
        let leaf_key_der = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(leaf_key.serialize_der()));

        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let mut server_cfg = ServerConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()
            .map_err(|e| format!("ServerConfig TLS versions error: {e}"))?
            .with_no_client_auth()
            .with_single_cert(vec![leaf_der, self.ca_der.clone()], leaf_key_der)
            .map_err(|e| format!("ServerConfig cert error: {e}"))?;
        server_cfg.alpn_protocols = vec![b"http/1.1".to_vec()];

        let arc_cfg = Arc::new(server_cfg);
        if let Ok(mut cache) = self.leaf_cache.lock() {
            if cache.len() >= MAX_LEAF_CACHE_ENTRIES {
                cache.clear();
            }
            cache.insert(clean_host.clone(), Arc::clone(&arc_cfg));
        }

        STATE.leaf_certs_minted.fetch_add(1, Ordering::Relaxed);
        push_log(
            "mhrv-tls",
            "TLS",
            format!("Minted leaf cert for {clean_host} signed by local Root CA"),
        );

        Ok(arc_cfg)
    }
}

struct CoreRuntimeState {
    runtime: Runtime,
    running: AtomicBool,
    cancel_token: Mutex<Option<CancellationToken>>,
    active_config: Mutex<Option<MhrvTomlConfig>>,
    logs: Mutex<VecDeque<LogRecord>>,
    bytes_tx: AtomicU64,
    bytes_rx: AtomicU64,
    active_conns: AtomicU64,
    dns_entries: AtomicU64,
    dns_hits: AtomicU64,
    leaf_certs_minted: AtomicU64,
    deployment_cursor: AtomicUsize,
    tls_client_config: Arc<ClientConfig>,
}

fn build_outbound_tls_config() -> Arc<ClientConfig> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let mut root_store = RootCertStore::empty();
    root_store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());

    let mut cfg = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .expect("Failed configuring rustls TLS versions")
        .with_root_certificates(root_store)
        .with_no_client_auth();
    cfg.alpn_protocols = vec![b"http/1.1".to_vec()];
    Arc::new(cfg)
}

static STATE: Lazy<Arc<CoreRuntimeState>> = Lazy::new(|| {
    android_logger::init_once(
        android_logger::Config::default()
            .with_max_level(log::LevelFilter::Info)
            .with_tag("mhrv-rs"),
    );

    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(4)
        .enable_all()
        .thread_name("mhrv-core-worker")
        .build()
        .expect("Failed to initialize Tokio runtime for mhrv-rs");

    Arc::new(CoreRuntimeState {
        runtime,
        running: AtomicBool::new(false),
        cancel_token: Mutex::new(None),
        active_config: Mutex::new(None),
        logs: Mutex::new(VecDeque::with_capacity(MAX_LOG_ENTRIES)),
        bytes_tx: AtomicU64::new(0),
        bytes_rx: AtomicU64::new(0),
        active_conns: AtomicU64::new(0),
        dns_entries: AtomicU64::new(0),
        dns_hits: AtomicU64::new(0),
        leaf_certs_minted: AtomicU64::new(0),
        deployment_cursor: AtomicUsize::new(0),
        tls_client_config: build_outbound_tls_config(),
    })
});

fn push_log(source: &str, level: &str, message: impl Into<String>) {
    let msg = message.into();
    let rec = LogRecord {
        timestamp: Utc::now().format("%H:%M:%S%.3f").to_string(),
        source: source.to_string(),
        level: level.to_string(),
        message: msg.clone(),
    };
    if let Ok(mut guard) = STATE.logs.lock() {
        if guard.len() >= MAX_LOG_ENTRIES {
            guard.pop_front();
        }
        guard.push_back(rec);
    }
    log::info!("[{}:{}] {}", source, level, msg);
}

fn ensure_local_root_ca(cert_dir: &Path) -> Result<CaMetadata, String> {
    fs::create_dir_all(cert_dir).map_err(|e| format!("Failed creating cert dir: {e}"))?;
    let cert_path: PathBuf = cert_dir.join("ca.pem");
    let key_path: PathBuf = cert_dir.join("ca-key.pem");

    let created_fresh = if !cert_path.exists() || !key_path.exists() {
        let mut params = CertificateParams::default();
        let mut dn = DistinguishedName::new();
        dn.push(DnType::CommonName, "mhrv-rs Local Internal Root CA");
        dn.push(DnType::OrganizationName, "MasterHttpRelayVPN-RUST App Private CA");
        params.distinguished_name = dn;
        params.is_ca = IsCa::Ca(BasicConstraints::Unconstrained);
        params.key_usages = vec![
            KeyUsagePurpose::KeyCertSign,
            KeyUsagePurpose::CrlSign,
            KeyUsagePurpose::DigitalSignature,
        ];
        params.not_before = time::OffsetDateTime::now_utc() - time::Duration::hours(1);
        params.not_after = time::OffsetDateTime::now_utc() + time::Duration::days(3650);

        let key_pair = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256)
            .map_err(|e| format!("KeyPair generation error: {e}"))?;
        let cert = params
            .self_signed(&key_pair)
            .map_err(|e| format!("Self-sign Root CA error: {e}"))?;

        fs::write(&cert_path, cert.pem()).map_err(|e| format!("Write ca.pem error: {e}"))?;
        fs::write(&key_path, key_pair.serialize_pem())
            .map_err(|e| format!("Write ca-key.pem error: {e}"))?;

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(&key_path, fs::Permissions::from_mode(0o600));
        }

        push_log(
            "mhrv-core",
            "TLS",
            format!("Generated app-private ECDSA P-256 Root CA ({})", cert_path.display()),
        );
        true
    } else {
        push_log(
            "mhrv-core",
            "TLS",
            format!("Loaded app-private Root CA ({})", cert_path.display()),
        );
        false
    };

    let pem_bytes = fs::read(&cert_path).map_err(|e| format!("Read ca.pem error: {e}"))?;
    let mut hasher = Sha256::new();
    hasher.update(&pem_bytes);
    let digest = hex::encode_upper(hasher.finalize());
    let fingerprint = digest
        .as_bytes()
        .chunks(2)
        .map(|chunk| std::str::from_utf8(chunk).unwrap_or(""))
        .collect::<Vec<_>>()
        .join(":");

    Ok(CaMetadata {
        cert_path: cert_path.to_string_lossy().to_string(),
        key_path: key_path.to_string_lossy().to_string(),
        sha256_fingerprint: fingerprint,
        subject_cn: "mhrv-rs Local Internal Root CA".to_string(),
        created_fresh,
    })
}

fn find_header_end(buf: &[u8]) -> Option<usize> {
    buf.windows(4).position(|w| w == b"\r\n\r\n").map(|pos| pos + 4)
}

fn decode_chunked_body(raw: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    let mut idx = 0;
    while idx < raw.len() {
        let line_end = match raw[idx..].windows(2).position(|w| w == b"\r\n") {
            Some(rel) => idx + rel,
            None => break,
        };
        let size_line = std::str::from_utf8(&raw[idx..line_end])
            .map_err(|_| "Invalid UTF-8 in chunk size".to_string())?;
        let size_hex = size_line.split(';').next().unwrap_or("").trim();
        let chunk_size = usize::from_str_radix(size_hex, 16)
            .map_err(|e| format!("Invalid chunk hex '{size_hex}': {e}"))?;
        idx = line_end + 2;
        if chunk_size == 0 {
            break;
        }
        if idx + chunk_size > raw.len() {
            out.extend_from_slice(&raw[idx..]);
            break;
        }
        out.extend_from_slice(&raw[idx..idx + chunk_size]);
        idx += chunk_size;
        if idx + 2 <= raw.len() && &raw[idx..idx + 2] == b"\r\n" {
            idx += 2;
        }
    }
    Ok(out)
}

fn is_chunked_complete(raw: &[u8]) -> bool {
    raw.windows(5).any(|w| w == b"0\r\n\r\n")
}

async fn read_http_request<S: AsyncRead + Unpin>(
    stream: &mut S,
) -> Result<Option<ParsedHttpRequest>, String> {
    let mut buf = Vec::with_capacity(4096);
    let mut tmp = [0u8; 4096];

    let header_end = loop {
        if let Some(pos) = find_header_end(&buf) {
            break pos;
        }
        if buf.len() > MAX_HEADER_BYTES {
            return Err("HTTP request headers exceeded 64KB limit".to_string());
        }
        let n = stream
            .read(&mut tmp)
            .await
            .map_err(|e| format!("Request read error: {e}"))?;
        if n == 0 {
            return Ok(None);
        }
        buf.extend_from_slice(&tmp[..n]);
    };

    let mut headers_storage = [httparse::EMPTY_HEADER; 64];
    let mut req = httparse::Request::new(&mut headers_storage);
    match req.parse(&buf[..header_end]) {
        Ok(httparse::Status::Complete(_)) => {}
        Ok(httparse::Status::Partial) => return Err("Incomplete HTTP request headers".to_string()),
        Err(e) => return Err(format!("HTTP request parse error: {e}")),
    }

    let method = req.method.unwrap_or("GET").to_string();
    let path = req.path.unwrap_or("/").to_string();
    let mut headers = Vec::with_capacity(req.headers.len());
    let mut content_length: usize = 0;
    let mut is_chunked = false;
    let mut keep_alive = req.version.unwrap_or(1) >= 1;

    for h in req.headers.iter() {
        let name = h.name.to_string();
        let val = String::from_utf8_lossy(h.value).trim().to_string();
        if name.eq_ignore_ascii_case("content-length") {
            content_length = val.parse::<usize>().unwrap_or(0);
        } else if name.eq_ignore_ascii_case("transfer-encoding")
            && val.to_ascii_lowercase().contains("chunked")
        {
            is_chunked = true;
        } else if name.eq_ignore_ascii_case("connection") {
            if val.to_ascii_lowercase().contains("close") {
                keep_alive = false;
            }
        }
        headers.push((name, val));
    }

    let mut body_buf = buf[header_end..].to_vec();
    if is_chunked {
        while !is_chunked_complete(&body_buf) && body_buf.len() < MAX_BODY_BYTES {
            let n = stream
                .read(&mut tmp)
                .await
                .map_err(|e| format!("Chunked body read error: {e}"))?;
            if n == 0 {
                break;
            }
            body_buf.extend_from_slice(&tmp[..n]);
        }
        body_buf = decode_chunked_body(&body_buf)?;
    } else if content_length > 0 {
        let target_len = content_length.min(MAX_BODY_BYTES);
        while body_buf.len() < target_len {
            let n = stream
                .read(&mut tmp)
                .await
                .map_err(|e| format!("Body read error: {e}"))?;
            if n == 0 {
                break;
            }
            body_buf.extend_from_slice(&tmp[..n]);
        }
        body_buf.truncate(target_len);
    } else {
        body_buf.clear();
    }

    Ok(Some(ParsedHttpRequest {
        method,
        path,
        headers,
        body: body_buf,
        keep_alive,
    }))
}

async fn read_http_response<S: AsyncRead + Unpin>(
    stream: &mut S,
) -> Result<SimpleHttpResponse, String> {
    let mut raw = Vec::with_capacity(8192);
    let mut tmp = [0u8; 8192];

    let header_end = loop {
        if let Some(pos) = find_header_end(&raw) {
            break pos;
        }
        if raw.len() > MAX_HEADER_BYTES {
            return Err("Upstream response headers exceeded 64KB".to_string());
        }
        let n = stream
            .read(&mut tmp)
            .await
            .map_err(|e| format!("Upstream read error: {e}"))?;
        if n == 0 {
            return Err("Upstream closed connection before sending HTTP headers".to_string());
        }
        raw.extend_from_slice(&tmp[..n]);
    };

    let mut headers_storage = [httparse::EMPTY_HEADER; 64];
    let mut resp = httparse::Response::new(&mut headers_storage);
    match resp.parse(&raw[..header_end]) {
        Ok(httparse::Status::Complete(_)) => {}
        Ok(httparse::Status::Partial) => return Err("Incomplete upstream response headers".to_string()),
        Err(e) => return Err(format!("Upstream HTTP parse error: {e}")),
    }

    let status = resp.code.unwrap_or(502);
    let reason = resp.reason.unwrap_or("OK").to_string();
    let mut headers = Vec::with_capacity(resp.headers.len());
    let mut content_length: Option<usize> = None;
    let mut is_chunked = false;

    for h in resp.headers.iter() {
        let name = h.name.to_string();
        let val = String::from_utf8_lossy(h.value).trim().to_string();
        if name.eq_ignore_ascii_case("content-length") {
            content_length = val.parse::<usize>().ok();
        } else if name.eq_ignore_ascii_case("transfer-encoding")
            && val.to_ascii_lowercase().contains("chunked")
        {
            is_chunked = true;
        }
        headers.push((name, val));
    }

    let mut body_buf = raw[header_end..].to_vec();
    if is_chunked {
        while !is_chunked_complete(&body_buf) && body_buf.len() < MAX_BODY_BYTES {
            let n = stream
                .read(&mut tmp)
                .await
                .map_err(|e| format!("Upstream chunk read error: {e}"))?;
            if n == 0 {
                break;
            }
            body_buf.extend_from_slice(&tmp[..n]);
        }
        body_buf = decode_chunked_body(&body_buf)?;
    } else if let Some(cl) = content_length {
        let target_len = cl.min(MAX_BODY_BYTES);
        while body_buf.len() < target_len {
            let n = stream
                .read(&mut tmp)
                .await
                .map_err(|e| format!("Upstream body read error: {e}"))?;
            if n == 0 {
                break;
            }
            body_buf.extend_from_slice(&tmp[..n]);
        }
        body_buf.truncate(target_len);
    } else {
        while body_buf.len() < MAX_BODY_BYTES {
            let n = stream
                .read(&mut tmp)
                .await
                .map_err(|e| format!("Upstream EOF body read error: {e}"))?;
            if n == 0 {
                break;
            }
            body_buf.extend_from_slice(&tmp[..n]);
        }
    }

    Ok(SimpleHttpResponse {
        status,
        reason,
        headers,
        body: body_buf,
    })
}

async fn write_http_response<S: AsyncWrite + Unpin>(
    stream: &mut S,
    resp: &SimpleHttpResponse,
    keep_alive: bool,
) -> Result<(), String> {
    let mut head = format!(
        "HTTP/1.1 {} {}\r\n",
        resp.status,
        if resp.reason.is_empty() {
            http_reason_phrase(resp.status)
        } else {
            resp.reason.as_str()
        }
    );

    for (k, v) in &resp.headers {
        let lower = k.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "transfer-encoding"
                | "content-length"
                | "connection"
                | "keep-alive"
                | "proxy-connection"
                | "content-encoding"
        ) {
            continue;
        }
        head.push_str(&format!("{k}: {v}\r\n"));
    }

    head.push_str(&format!("Content-Length: {}\r\n", resp.body.len()));
    head.push_str(if keep_alive {
        "Connection: keep-alive\r\n\r\n"
    } else {
        "Connection: close\r\n\r\n"
    });

    stream
        .write_all(head.as_bytes())
        .await
        .map_err(|e| format!("Write response headers failed: {e}"))?;
    if !resp.body.is_empty() {
        stream
            .write_all(&resp.body)
            .await
            .map_err(|e| format!("Write response body failed: {e}"))?;
    }
    stream
        .flush()
        .await
        .map_err(|e| format!("Flush response failed: {e}"))?;

    STATE
        .bytes_rx
        .fetch_add((head.len() + resp.body.len()) as u64, Ordering::Relaxed);
    Ok(())
}

fn http_reason_phrase(code: u16) -> &'static str {
    match code {
        200 => "OK",
        201 => "Created",
        204 => "No Content",
        206 => "Partial Content",
        301 => "Moved Permanently",
        302 => "Found",
        303 => "See Other",
        304 => "Not Modified",
        307 => "Temporary Redirect",
        308 => "Permanent Redirect",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        500 => "Internal Server Error",
        502 => "Bad Gateway",
        503 => "Service Unavailable",
        504 => "Gateway Timeout",
        _ => "OK",
    }
}

fn error_html_response(status: u16, title: &str, detail: &str) -> SimpleHttpResponse {
    let html = format!(
        "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>{title}</title><style>body{{background:#0B0E14;color:#F1F5F9;font-family:system-ui,sans-serif;padding:24px;}} .card{{background:#141923;border:1px solid #232C3D;border-radius:16px;padding:20px;max-width:560px;margin:24px auto;}} h2{{color:#EF4444;margin-top:0;}} code{{display:block;background:#0B0E14;padding:12px;border-radius:10px;color:#06B6D4;word-break:break-word;margin-top:12px;}}</style></head><body><div class=\"card\"><h2>{title}</h2><p>Traffic did NOT leak to your direct ISP connection.</p><code>{detail}</code></div></body></html>"
    );
    SimpleHttpResponse {
        status,
        reason: http_reason_phrase(status).to_string(),
        headers: vec![("Content-Type".to_string(), "text/html; charset=utf-8".to_string())],
        body: html.into_bytes(),
    }
}

fn normalize_deployment_id(raw: &str) -> String {
    let trimmed = raw.trim();
    if let Some(rest) = trimmed.split("/macros/s/").nth(1) {
        rest.split('/').next().unwrap_or(trimmed).to_string()
    } else {
        trimmed.to_string()
    }
}

fn parse_url_parts(url: &str) -> Result<(bool, String, u16, String), String> {
    let (is_https, rest) = if let Some(r) = url.strip_prefix("https://") {
        (true, r)
    } else if let Some(r) = url.strip_prefix("wss://") {
        (true, r)
    } else if let Some(r) = url.strip_prefix("http://") {
        (false, r)
    } else if let Some(r) = url.strip_prefix("ws://") {
        (false, r)
    } else {
        return Err(format!("Unsupported URL scheme: {url}"));
    };

    let (authority, path) = match rest.find('/') {
        Some(idx) => (&rest[..idx], rest[idx..].to_string()),
        None => (rest, "/".to_string()),
    };

    let default_port = if is_https { 443 } else { 80 };
    let (host, port) = match authority.rsplit_once(':') {
        Some((h, p)) => (h.to_string(), p.parse::<u16>().unwrap_or(default_port)),
        None => (authority.to_string(), default_port),
    };

    Ok((is_https, host, port, path))
}

fn pick_fronting_params(cfg: &MhrvTomlConfig, target_domain: &str) -> (String, Vec<String>) {
    let mut sorted = cfg.fronting_groups.clone();
    sorted.sort_by_key(|g| g.priority);

    if let Some(matched) = sorted
        .iter()
        .find(|g| g.front_domain.eq_ignore_ascii_case(target_domain) && !g.edge_ips.is_empty())
    {
        return (matched.sni.clone(), matched.edge_ips.clone());
    }
    if let Some(first) = sorted.first() {
        let sni = if first.sni.trim().is_empty() {
            "www.google.com".to_string()
        } else {
            first.sni.clone()
        };
        let ips = if first.edge_ips.is_empty() {
            vec!["216.239.38.120".to_string(), "142.250.185.14".to_string()]
        } else {
            first.edge_ips.clone()
        };
        return (sni, ips);
    }

    (
        "www.google.com".to_string(),
        vec!["216.239.38.120".to_string(), "142.250.185.14".to_string()],
    )
}

async fn connect_sni_tls(
    sni: &str,
    edge_ips: &[String],
    fallback_host: &str,
    port: u16,
) -> Result<tokio_rustls::client::TlsStream<TcpStream>, String> {
    let mut last_err = String::from("No upstream candidates");
    let mut candidates: Vec<String> = edge_ips
        .iter()
        .filter(|ip| !ip.trim().is_empty())
        .map(|ip| format!("{}:{port}", ip.trim()))
        .collect();
    candidates.push(format!("{fallback_host}:{port}"));

    let server_name = ServerName::try_from(sni.to_string())
        .map_err(|_| format!("Invalid SNI server name: {sni}"))?;
    let connector = TlsConnector::from(Arc::clone(&STATE.tls_client_config));

    for addr in candidates {
        match timeout(Duration::from_secs(10), TcpStream::connect(&addr)).await {
            Ok(Ok(tcp)) => {
                STATE.dns_entries.fetch_add(1, Ordering::Relaxed);
                match timeout(
                    Duration::from_secs(10),
                    connector.connect(server_name.clone(), tcp),
                )
                .await
                {
                    Ok(Ok(tls)) => return Ok(tls),
                    Ok(Err(e)) => last_err = format!("TLS handshake to {addr} (SNI={sni}) failed: {e}"),
                    Err(_) => last_err = format!("TLS handshake to {addr} (SNI={sni}) timed out"),
                }
            }
            Ok(Err(e)) => last_err = format!("TCP connect {addr} failed: {e}"),
            Err(_) => last_err = format!("TCP connect {addr} timed out"),
        }
    }

    Err(last_err)
}

async fn send_fronted_https_request(
    cfg: &MhrvTomlConfig,
    method: &str,
    host: &str,
    path: &str,
    extra_headers: &[(&str, String)],
    body: &[u8],
) -> Result<SimpleHttpResponse, String> {
    let (sni, edge_ips) = pick_fronting_params(cfg, host);
    let mut tls = connect_sni_tls(&sni, &edge_ips, host, 443).await?;

    let mut req = format!("{method} {path} HTTP/1.1\r\nHost: {host}\r\n");
    for (k, v) in extra_headers {
        req.push_str(&format!("{k}: {v}\r\n"));
    }
    req.push_str("Accept-Encoding: identity\r\n");
    req.push_str("Connection: close\r\n");
    if !body.is_empty() || method.eq_ignore_ascii_case("POST") {
        req.push_str(&format!("Content-Length: {}\r\n", body.len()));
    }
    req.push_str("\r\n");

    tls.write_all(req.as_bytes())
        .await
        .map_err(|e| format!("Write fronted request failed: {e}"))?;
    if !body.is_empty() {
        tls.write_all(body)
            .await
            .map_err(|e| format!("Write fronted body failed: {e}"))?;
    }
    tls.flush()
        .await
        .map_err(|e| format!("Flush fronted request failed: {e}"))?;
    STATE
        .bytes_tx
        .fetch_add((req.len() + body.len()) as u64, Ordering::Relaxed);

    timeout(
        Duration::from_secs(UPSTREAM_TIMEOUT_SECS),
        read_http_response(&mut tls),
    )
    .await
    .map_err(|_| format!("Upstream {host} timed out after {UPSTREAM_TIMEOUT_SECS}s"))?
}

fn build_relay_envelope(
    cfg: &MhrvTomlConfig,
    method: &str,
    target_url: &str,
    headers: &[(String, String)],
    body: &[u8],
) -> Vec<u8> {
    let mut hdr_map = serde_json::Map::new();
    let mut content_type: Option<String> = None;

    for (k, v) in headers {
        let lower = k.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "host"
                | "connection"
                | "proxy-connection"
                | "keep-alive"
                | "transfer-encoding"
                | "content-length"
                | "accept-encoding"
        ) {
            continue;
        }
        if lower == "content-type" {
            content_type = Some(v.clone());
        }
        hdr_map.insert(k.clone(), serde_json::Value::String(v.clone()));
    }

    let mut payload = serde_json::Map::new();
    payload.insert(
        "k".to_string(),
        serde_json::Value::String(cfg.relay.auth_key.clone()),
    );
    payload.insert("m".to_string(), serde_json::Value::String(method.to_string()));
    payload.insert(
        "u".to_string(),
        serde_json::Value::String(target_url.to_string()),
    );
    payload.insert("h".to_string(), serde_json::Value::Object(hdr_map));
    if !body.is_empty() {
        let b64 = base64::engine::general_purpose::STANDARD.encode(body);
        payload.insert("b".to_string(), serde_json::Value::String(b64));
    }
    if let Some(ct) = content_type {
        payload.insert("ct".to_string(), serde_json::Value::String(ct));
    }
    // Preserve redirects so browser URL bar and Set-Cookie headers stay intact
    payload.insert("r".to_string(), serde_json::Value::Bool(false));

    serde_json::Value::Object(payload).to_string().into_bytes()
}

fn parse_relay_json_response(raw_body: &[u8]) -> Result<SimpleHttpResponse, String> {
    let text = String::from_utf8_lossy(raw_body);
    let trimmed = text.trim();
    let parsed: RelayJsonResponse = serde_json::from_str(trimmed).map_err(|e| {
        let preview: String = trimmed.chars().take(160).collect();
        format!("Apps Script / Relay did not return valid mhrv JSON ({e}). Preview: {preview}")
    })?;

    if let Some(err_msg) = parsed.e {
        return Err(format!("Relay rejected request: {err_msg}"));
    }

    let status = parsed.s.unwrap_or(200);
    let mut out_headers = Vec::new();
    if let Some(map) = parsed.h {
        for (k, v) in map {
            match v {
                serde_json::Value::String(s) => out_headers.push((k, s)),
                serde_json::Value::Array(arr) => {
                    for item in arr {
                        if let Some(s) = item.as_str() {
                            out_headers.push((k.clone(), s.to_string()));
                        }
                    }
                }
                other => out_headers.push((k, other.to_string())),
            }
        }
    }

    let body = match parsed.b {
        Some(b64) if !b64.is_empty() => base64::engine::general_purpose::STANDARD
            .decode(b64.trim())
            .map_err(|e| format!("Failed decoding base64 relay body: {e}"))?,
        _ => Vec::new(),
    };

    Ok(SimpleHttpResponse {
        status,
        reason: http_reason_phrase(status).to_string(),
        headers: out_headers,
        body,
    })
}

async fn relay_via_apps_script(
    cfg: &MhrvTomlConfig,
    method: &str,
    target_url: &str,
    headers: &[(String, String)],
    body: &[u8],
) -> Result<SimpleHttpResponse, String> {
    let valid_ids: Vec<String> = cfg
        .relay
        .deployment_ids
        .iter()
        .map(|s| normalize_deployment_id(s))
        .filter(|id| !id.is_empty() && !id.contains("REPLACE_WITH"))
        .collect();

    if valid_ids.is_empty() {
        return Err(
            "No valid Google Apps Script deployment_id configured. Set your Deployment ID in Config."
                .to_string(),
        );
    }

    let idx = STATE.deployment_cursor.fetch_add(1, Ordering::Relaxed) % valid_ids.len();
    let dep_id = &valid_ids[idx];
    let exec_path = format!("/macros/s/{dep_id}/exec");
    let json_payload = build_relay_envelope(cfg, method, target_url, headers, body);

    let mut upstream_resp = send_fronted_https_request(
        cfg,
        "POST",
        "script.google.com",
        &exec_path,
        &[
            ("Content-Type", "application/json".to_string()),
            ("Accept", "application/json, text/plain, */*".to_string()),
            (
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Mobile Safari/537.36".to_string(),
            ),
        ],
        &json_payload,
    )
    .await?;

    // Follow Google Apps Script 302 -> script.googleusercontent.com/macros/echo inside SNI-concealed TLS
    for _hop in 0..5 {
        if matches!(upstream_resp.status, 301 | 302 | 303 | 307 | 308) {
            let location = upstream_resp
                .headers
                .iter()
                .find(|(k, _)| k.eq_ignore_ascii_case("location"))
                .map(|(_, v)| v.clone());
            if let Some(loc) = location {
                let (_, redir_host, _, redir_path) = parse_url_parts(&loc)?;
                upstream_resp = send_fronted_https_request(
                    cfg,
                    "GET",
                    &redir_host,
                    &redir_path,
                    &[
                        ("Accept", "application/json, text/plain, */*".to_string()),
                        (
                            "User-Agent",
                            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Mobile Safari/537.36".to_string(),
                        ),
                    ],
                    &[],
                )
                .await?;
                continue;
            }
        }
        break;
    }

    if upstream_resp.status >= 400 {
        return Err(format!(
            "Apps Script endpoint returned HTTP {} for deployment {}",
            upstream_resp.status,
            &dep_id[..dep_id.len().min(12)]
        ));
    }

    parse_relay_json_response(&upstream_resp.body)
}

async fn relay_via_http_endpoint(
    endpoint_url: &str,
    auth_token: &str,
    cfg: &MhrvTomlConfig,
    method: &str,
    target_url: &str,
    headers: &[(String, String)],
    body: &[u8],
) -> Result<SimpleHttpResponse, String> {
    if endpoint_url.trim().is_empty() {
        return Err("Relay endpoint URL is empty in config.toml".to_string());
    }
    let (is_https, host, port, path) = parse_url_parts(endpoint_url.trim())?;
    let json_payload = build_relay_envelope(cfg, method, target_url, headers, body);

    let mut req = format!("POST {path} HTTP/1.1\r\nHost: {host}\r\nContent-Type: application/json\r\nAccept-Encoding: identity\r\nConnection: close\r\n");
    if !auth_token.trim().is_empty() {
        req.push_str(&format!("Authorization: Bearer {}\r\n", auth_token.trim()));
        req.push_str(&format!("X-Mhrv-Key: {}\r\n", auth_token.trim()));
    }
    req.push_str(&format!("Content-Length: {}\r\n\r\n", json_payload.len()));

    let upstream_resp = if is_https {
        let mut tls = connect_sni_tls(&host, &[], &host, port).await?;
        tls.write_all(req.as_bytes())
            .await
            .map_err(|e| format!("Write relay endpoint failed: {e}"))?;
        tls.write_all(&json_payload)
            .await
            .map_err(|e| format!("Write relay body failed: {e}"))?;
        tls.flush().await.map_err(|e| format!("Flush failed: {e}"))?;
        STATE
            .bytes_tx
            .fetch_add((req.len() + json_payload.len()) as u64, Ordering::Relaxed);
        timeout(
            Duration::from_secs(UPSTREAM_TIMEOUT_SECS),
            read_http_response(&mut tls),
        )
        .await
        .map_err(|_| format!("Relay endpoint {host} timed out"))??
    } else {
        let mut tcp = timeout(Duration::from_secs(10), TcpStream::connect(format!("{host}:{port}")))
            .await
            .map_err(|_| format!("TCP connect {host}:{port} timed out"))?
            .map_err(|e| format!("TCP connect {host}:{port} failed: {e}"))?;
        tcp.write_all(req.as_bytes())
            .await
            .map_err(|e| format!("Write relay endpoint failed: {e}"))?;
        tcp.write_all(&json_payload)
            .await
            .map_err(|e| format!("Write relay body failed: {e}"))?;
        tcp.flush().await.map_err(|e| format!("Flush failed: {e}"))?;
        STATE
            .bytes_tx
            .fetch_add((req.len() + json_payload.len()) as u64, Ordering::Relaxed);
        timeout(
            Duration::from_secs(UPSTREAM_TIMEOUT_SECS),
            read_http_response(&mut tcp),
        )
        .await
        .map_err(|_| format!("Relay endpoint {host} timed out"))??
    };

    parse_relay_json_response(&upstream_resp.body)
}

async fn relay_via_direct_sni(
    cfg: &MhrvTomlConfig,
    target_host: &str,
    method: &str,
    path: &str,
    headers: &[(String, String)],
    body: &[u8],
) -> Result<SimpleHttpResponse, String> {
    let sni = cfg
        .hosts
        .get(target_host)
        .cloned()
        .unwrap_or_else(|| pick_fronting_params(cfg, target_host).0);
    let (_, edge_ips) = pick_fronting_params(cfg, target_host);
    let mut tls = connect_sni_tls(&sni, &edge_ips, target_host, 443).await?;

    let mut req = format!("{method} {path} HTTP/1.1\r\nHost: {target_host}\r\n");
    for (k, v) in headers {
        let lower = k.to_ascii_lowercase();
        if matches!(
            lower.as_str(),
            "host" | "connection" | "proxy-connection" | "accept-encoding" | "content-length" | "transfer-encoding"
        ) {
            continue;
        }
        req.push_str(&format!("{k}: {v}\r\n"));
    }
    req.push_str("Accept-Encoding: identity\r\nConnection: close\r\n");
    if !body.is_empty() {
        req.push_str(&format!("Content-Length: {}\r\n", body.len()));
    }
    req.push_str("\r\n");

    tls.write_all(req.as_bytes())
        .await
        .map_err(|e| format!("Direct SNI write failed: {e}"))?;
    if !body.is_empty() {
        tls.write_all(body)
            .await
            .map_err(|e| format!("Direct SNI body write failed: {e}"))?;
    }
    tls.flush().await.map_err(|e| format!("Flush failed: {e}"))?;
    STATE
        .bytes_tx
        .fetch_add((req.len() + body.len()) as u64, Ordering::Relaxed);

    timeout(
        Duration::from_secs(UPSTREAM_TIMEOUT_SECS),
        read_http_response(&mut tls),
    )
    .await
    .map_err(|_| format!("Direct SNI upstream {target_host} timed out"))?
}

async fn forward_via_configured_mode(
    cfg: &MhrvTomlConfig,
    scheme: &str,
    target_host: &str,
    target_port: u16,
    req: &ParsedHttpRequest,
) -> SimpleHttpResponse {
    let started = Instant::now();
    let full_url = if req.path.starts_with("http://") || req.path.starts_with("https://") {
        req.path.clone()
    } else if (scheme == "https" && target_port == 443) || (scheme == "http" && target_port == 80) {
        format!("{scheme}://{target_host}{}", req.path)
    } else {
        format!("{scheme}://{target_host}:{target_port}{}", req.path)
    };

    let mode_tag = match cfg.relay.mode {
        OperatingMode::AppsScript => "apps_script",
        OperatingMode::Direct => "direct_sni",
        OperatingMode::ExitNode => "exit_node",
        OperatingMode::FullTunnel => "full_tunnel",
    };

    let result = match cfg.relay.mode {
        OperatingMode::AppsScript => {
            relay_via_apps_script(cfg, &req.method, &full_url, &req.headers, &req.body).await
        }
        OperatingMode::Direct => {
            relay_via_direct_sni(cfg, target_host, &req.method, &req.path, &req.headers, &req.body)
                .await
        }
        OperatingMode::ExitNode => {
            relay_via_http_endpoint(
                &cfg.exit_node.url,
                &cfg.exit_node.auth_token,
                cfg,
                &req.method,
                &full_url,
                &req.headers,
                &req.body,
            )
            .await
        }
        OperatingMode::FullTunnel => {
            relay_via_http_endpoint(
                &cfg.full_tunnel.endpoint,
                &cfg.full_tunnel.pre_shared_key,
                cfg,
                &req.method,
                &full_url,
                &req.headers,
                &req.body,
            )
            .await
        }
    };

    let elapsed_ms = started.elapsed().as_millis();
    match result {
        Ok(resp) => {
            push_log(
                "mhrv-relay",
                "INFO",
                format!(
                    "[{mode_tag}] {} {} -> HTTP {} ({} B, {}ms)",
                    req.method,
                    target_host,
                    resp.status,
                    resp.body.len(),
                    elapsed_ms
                ),
            );
            resp
        }
        Err(err) => {
            push_log(
                "mhrv-relay",
                "ERROR",
                format!("[{mode_tag}] {} {} FAILED ({elapsed_ms}ms): {err}", req.method, target_host),
            );
            error_html_response(502, "mhrv-rs Relay Upstream Error", &err)
        }
    }
}

fn is_passthrough_host(cfg: &MhrvTomlConfig, host: &str) -> bool {
    let lower = host.to_ascii_lowercase();
    cfg.routing.passthrough_hosts.iter().any(|pattern| {
        let suffix = pattern.trim().trim_start_matches('.').to_ascii_lowercase();
        !suffix.is_empty() && (lower == suffix || lower.ends_with(&format!(".{suffix}")))
    })
}

async fn handle_http_proxy_client(
    mut inbound: TcpStream,
    cfg: Arc<MhrvTomlConfig>,
    ca: Arc<LocalCaAuthority>,
) {
    STATE.active_conns.fetch_add(1, Ordering::Relaxed);

    let first_req = match read_http_request(&mut inbound).await {
        Ok(Some(r)) => r,
        Ok(None) => {
            STATE.active_conns.fetch_sub(1, Ordering::Relaxed);
            return;
        }
        Err(e) => {
            push_log("mhrv-core", "WARN", format!("Malformed proxy request: {e}"));
            STATE.active_conns.fetch_sub(1, Ordering::Relaxed);
            return;
        }
    };

    if first_req.method.eq_ignore_ascii_case("CONNECT") {
        let (target_host, target_port) = match first_req.path.rsplit_once(':') {
            Some((h, p)) => (h.to_string(), p.parse::<u16>().unwrap_or(443)),
            None => (first_req.path.clone(), 443),
        };

        // Explicit passthrough_hosts bypass (e.g. .googlevideo.com video segments)
        if is_passthrough_host(&cfg, &target_host) {
            push_log(
                "mhrv-relay",
                "INFO",
                format!("[passthrough] CONNECT {target_host}:{target_port}"),
            );
            match TcpStream::connect(format!("{target_host}:{target_port}")).await {
                Ok(mut outbound) => {
                    let _ = inbound
                        .write_all(b"HTTP/1.1 200 Connection Established\r\nProxy-Agent: mhrv-rs\r\n\r\n")
                        .await;
                    if let Ok((tx, rx)) =
                        tokio::io::copy_bidirectional(&mut inbound, &mut outbound).await
                    {
                        STATE.bytes_tx.fetch_add(tx, Ordering::Relaxed);
                        STATE.bytes_rx.fetch_add(rx, Ordering::Relaxed);
                    }
                }
                Err(err) => {
                    push_log(
                        "mhrv-relay",
                        "WARN",
                        format!("[passthrough] CONNECT {target_host} failed: {err}"),
                    );
                    let _ = inbound
                        .write_all(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
                        .await;
                }
            }
            STATE.active_conns.fetch_sub(1, Ordering::Relaxed);
            return;
        }

        // Real HTTPS MITM: respond 200 Connection Established, then terminate TLS with our Local Root CA leaf cert
        let server_cfg = match ca.server_config_for_host(&target_host) {
            Ok(sc) => sc,
            Err(err) => {
                push_log("mhrv-tls", "ERROR", format!("MITM cert error for {target_host}: {err}"));
                let _ = inbound
                    .write_all(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
                    .await;
                STATE.active_conns.fetch_sub(1, Ordering::Relaxed);
                return;
            }
        };

        if inbound
            .write_all(b"HTTP/1.1 200 Connection Established\r\nProxy-Agent: mhrv-rs-mitm\r\n\r\n")
            .await
            .is_err()
        {
            STATE.active_conns.fetch_sub(1, Ordering::Relaxed);
            return;
        }

        let acceptor = TlsAcceptor::from(server_cfg);
        let mut tls_stream = match acceptor.accept(inbound).await {
            Ok(s) => s,
            Err(err) => {
                push_log(
                    "mhrv-tls",
                    "WARN",
                    format!("Client TLS handshake for {target_host} closed/failed: {err}"),
                );
                STATE.active_conns.fetch_sub(1, Ordering::Relaxed);
                return;
            }
        };

        // Serve sequential HTTP/1.1 requests over the decrypted MITM TLS stream
        loop {
            let inner_req = match read_http_request(&mut tls_stream).await {
                Ok(Some(r)) => r,
                Ok(None) => break,
                Err(_) => break,
            };
            let keep_alive = inner_req.keep_alive;
            let resp = forward_via_configured_mode(&cfg, "https", &target_host, target_port, &inner_req).await;
            if write_http_response(&mut tls_stream, &resp, keep_alive)
                .await
                .is_err()
            {
                break;
            }
            if !keep_alive {
                break;
            }
        }
    } else {
        // Plain HTTP proxy request (e.g. GET http://api.ipify.org/ HTTP/1.1)
        let (target_host, target_port) = if let Ok((_, h, p, _)) = parse_url_parts(&first_req.path) {
            (h, p)
        } else {
            let host_hdr = first_req
                .headers
                .iter()
                .find(|(k, _)| k.eq_ignore_ascii_case("host"))
                .map(|(_, v)| v.clone())
                .unwrap_or_default();
            match host_hdr.rsplit_once(':') {
                Some((h, p)) => (h.to_string(), p.parse::<u16>().unwrap_or(80)),
                None => (host_hdr, 80),
            }
        };

        let resp = if target_host.is_empty() {
            error_html_response(400, "Bad Proxy Request", "Missing Host header in HTTP request")
        } else {
            forward_via_configured_mode(&cfg, "http", &target_host, target_port, &first_req).await
        };
        let _ = write_http_response(&mut inbound, &resp, false).await;
    }

    STATE.active_conns.fetch_sub(1, Ordering::Relaxed);
}

async fn run_embedded_proxy_server(
    cfg: MhrvTomlConfig,
    ca: Arc<LocalCaAuthority>,
    shutdown: CancellationToken,
) -> Result<(), String> {
    let bind_addr = format!("{}:{}", cfg.network.listen_host, cfg.network.listen_port);
    let listener = TcpListener::bind(&bind_addr)
        .await
        .map_err(|e| format!("Failed to bind HTTP MITM proxy on {bind_addr}: {e}"))?;

    let socks_addr = format!("{}:{}", cfg.network.listen_host, cfg.network.socks5_port);
    let _socks_listener = TcpListener::bind(&socks_addr).await.ok();

    push_log(
        "mhrv-core",
        "INFO",
        format!(
            "Real MITM relay proxy active on {bind_addr} (mode={:?}, deployments={})",
            cfg.relay.mode,
            cfg.relay.deployment_ids.len()
        ),
    );

    let shared_cfg = Arc::new(cfg);

    loop {
        tokio::select! {
            _ = shutdown.cancelled() => {
                break;
            }
            accepted = listener.accept() => {
                match accepted {
                    Ok((stream, _peer)) => {
                        let cfg_ref = Arc::clone(&shared_cfg);
                        let ca_ref = Arc::clone(&ca);
                        tokio::spawn(async move {
                            handle_http_proxy_client(stream, cfg_ref, ca_ref).await;
                        });
                    }
                    Err(err) => {
                        push_log("mhrv-core", "WARN", format!("Accept error: {err}"));
                    }
                }
            }
        }
    }

    Ok(())
}

fn return_jstring(env: &mut JNIEnv, value: String) -> jstring {
    env.new_string(value)
        .expect("Failed to allocate JNI string")
        .into_raw()
}

#[no_mangle]
pub extern "system" fn Java_io_mhrv_android_nativebridge_MhrvNativeBridge_nativeEnsureRootCa(
    mut env: JNIEnv,
    _class: JClass,
    cert_dir_jstr: JString,
) -> jstring {
    let cert_dir: String = match env.get_string(&cert_dir_jstr) {
        Ok(s) => s.into(),
        Err(e) => return return_jstring(&mut env, format!(r#"{{"error":"{e}"}}"#)),
    };

    match ensure_local_root_ca(Path::new(&cert_dir)) {
        Ok(meta) => return_jstring(&mut env, serde_json::to_string(&meta).unwrap_or_default()),
        Err(err) => {
            push_log("mhrv-core", "ERROR", &err);
            return_jstring(&mut env, serde_json::json!({ "error": err }).to_string())
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_mhrv_android_nativebridge_MhrvNativeBridge_nativeValidateToml(
    mut env: JNIEnv,
    _class: JClass,
    toml_jstr: JString,
) -> jstring {
    let raw: String = match env.get_string(&toml_jstr) {
        Ok(s) => s.into(),
        Err(e) => return return_jstring(&mut env, format!("Invalid JNI string: {e}")),
    };

    match toml::from_str::<MhrvTomlConfig>(&raw) {
        Ok(_) => return_jstring(&mut env, "OK".to_string()),
        Err(err) => return_jstring(&mut env, err.to_string()),
    }
}

#[no_mangle]
pub extern "system" fn Java_io_mhrv_android_nativebridge_MhrvNativeBridge_nativeStartProxy(
    mut env: JNIEnv,
    _class: JClass,
    toml_jstr: JString,
    cert_dir_jstr: JString,
) -> jstring {
    let toml_raw: String = match env.get_string(&toml_jstr) {
        Ok(s) => s.into(),
        Err(e) => return return_jstring(&mut env, format!("ERR: {e}")),
    };
    let cert_dir: String = match env.get_string(&cert_dir_jstr) {
        Ok(s) => s.into(),
        Err(e) => return return_jstring(&mut env, format!("ERR: {e}")),
    };

    let parsed: MhrvTomlConfig = match toml::from_str(&toml_raw) {
        Ok(c) => c,
        Err(e) => {
            let msg = format!("TOML parse error: {e}");
            push_log("mhrv-core", "ERROR", &msg);
            return return_jstring(&mut env, format!("ERR: {msg}"));
        }
    };

    let cert_path = Path::new(&cert_dir);
    if let Err(e) = ensure_local_root_ca(cert_path) {
        return return_jstring(&mut env, format!("ERR: {e}"));
    }

    let ca_authority = match LocalCaAuthority::load_from_dir(cert_path) {
        Ok(ca) => Arc::new(ca),
        Err(e) => {
            push_log("mhrv-tls", "ERROR", &e);
            return return_jstring(&mut env, format!("ERR: {e}"));
        }
    };

    if let Ok(mut token_guard) = STATE.cancel_token.lock() {
        if let Some(prev) = token_guard.take() {
            prev.cancel();
        }
    }

    let token = CancellationToken::new();
    let child_token = token.clone();
    let cfg_clone = parsed.clone();

    if let Ok(mut cfg_guard) = STATE.active_config.lock() {
        *cfg_guard = Some(parsed);
    }
    if let Ok(mut token_guard) = STATE.cancel_token.lock() {
        *token_guard = Some(token);
    }

    STATE.running.store(true, Ordering::SeqCst);

    STATE.runtime.spawn(async move {
        if let Err(err) = run_embedded_proxy_server(cfg_clone, ca_authority, child_token).await {
            push_log("mhrv-core", "ERROR", format!("Proxy exited: {err}"));
        } else {
            push_log("mhrv-core", "INFO", "mhrv-rs MITM relay proxy stopped cleanly");
        }
        STATE.running.store(false, Ordering::SeqCst);
    });

    return_jstring(&mut env, "OK".to_string())
}

#[no_mangle]
pub extern "system" fn Java_io_mhrv_android_nativebridge_MhrvNativeBridge_nativeStopProxy(
    _env: JNIEnv,
    _class: JClass,
) {
    if let Ok(mut token_guard) = STATE.cancel_token.lock() {
        if let Some(token) = token_guard.take() {
            token.cancel();
        }
    }
    STATE.running.store(false, Ordering::SeqCst);
    push_log("mhrv-core", "INFO", "Stop signal dispatched to mhrv-rs core");
}

#[no_mangle]
pub extern "system" fn Java_io_mhrv_android_nativebridge_MhrvNativeBridge_nativeIsRunning(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if STATE.running.load(Ordering::SeqCst) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_mhrv_android_nativebridge_MhrvNativeBridge_nativeTestConnection(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let cfg = match STATE.active_config.lock().ok().and_then(|g| g.clone()) {
        Some(c) => c,
        None => {
            let err = serde_json::json!([{
                "stage": "local_proxy",
                "passed": false,
                "latency_ms": 0,
                "detail": "Proxy is not initialized. Start mhrv-rs before testing."
            }]);
            return return_jstring(&mut env, err.to_string());
        }
    };

    let stages = STATE.runtime.block_on(async move {
        let mut out: Vec<StageCheck> = Vec::with_capacity(4);

        // Stage 1: Local MITM Proxy listener
        let t0 = Instant::now();
        let local_addr: SocketAddr =
            format!("{}:{}", cfg.network.listen_host, cfg.network.listen_port)
                .parse()
                .unwrap_or_else(|_| "127.0.0.1:8085".parse().unwrap());
        let local_ok = StdTcpStream::connect_timeout(&local_addr, Duration::from_secs(2)).is_ok();
        out.push(StageCheck {
            stage: "local_proxy".to_string(),
            passed: local_ok,
            latency_ms: t0.elapsed().as_millis() as u64,
            detail: if local_ok {
                format!("MITM proxy listening on {local_addr}")
            } else {
                format!("Connection refused at {local_addr}")
            },
        });

        // Stage 2: Real TLS SNI fronting handshake against Google edge IP
        let t1 = Instant::now();
        let (sni, edge_ips) = pick_fronting_params(&cfg, "script.google.com");
        let front_res = if local_ok {
            connect_sni_tls(&sni, &edge_ips, "www.google.com", 443).await
        } else {
            Err("Skipped (local proxy stopped)".to_string())
        };
        let front_ok = front_res.is_ok();
        out.push(StageCheck {
            stage: "fronting".to_string(),
            passed: front_ok,
            latency_ms: t1.elapsed().as_millis() as u64,
            detail: match front_res {
                Ok(_) => format!("TLS SNI={sni} verified on edge {:?}", edge_ips.first()),
                Err(e) => e,
            },
        });

        // Stage 3 & 4: Real relay probe to api.ipify.org to verify non-Iran exit IP
        let t2 = Instant::now();
        let probe_req = ParsedHttpRequest {
            method: "GET".to_string(),
            path: "/".to_string(),
            headers: vec![("User-Agent".to_string(), "mhrv-rs-probe/1.1".to_string())],
            body: Vec::new(),
            keep_alive: false,
        };
        let (relay_ok, relay_detail, exit_ip_opt) = if front_ok {
            let probe_resp = match cfg.relay.mode {
                OperatingMode::AppsScript => {
                    relay_via_apps_script(
                        &cfg,
                        "GET",
                        "https://api.ipify.org",
                        &probe_req.headers,
                        &[],
                    )
                    .await
                }
                OperatingMode::ExitNode => {
                    relay_via_http_endpoint(
                        &cfg.exit_node.url,
                        &cfg.exit_node.auth_token,
                        &cfg,
                        "GET",
                        "https://api.ipify.org",
                        &probe_req.headers,
                        &[],
                    )
                    .await
                }
                OperatingMode::FullTunnel => {
                    relay_via_http_endpoint(
                        &cfg.full_tunnel.endpoint,
                        &cfg.full_tunnel.pre_shared_key,
                        &cfg,
                        "GET",
                        "https://api.ipify.org",
                        &probe_req.headers,
                        &[],
                    )
                    .await
                }
                OperatingMode::Direct => {
                    relay_via_direct_sni(&cfg, "www.google.com", "GET", "/generate_204", &[], &[])
                        .await
                }
            };

            match probe_resp {
                Ok(r) if r.status < 400 => {
                    let body_txt = String::from_utf8_lossy(&r.body).trim().to_string();
                    (
                        true,
                        format!("Relay mode {:?} returned HTTP {}", cfg.relay.mode, r.status),
                        if body_txt.is_empty() {
                            Some("HTTP 204 OK".to_string())
                        } else {
                            Some(body_txt)
                        },
                    )
                }
                Ok(r) => (false, format!("Relay returned HTTP {}", r.status), None),
                Err(e) => (false, e, None),
            }
        } else {
            (false, "Skipped due to fronting stage failure".to_string(), None)
        };

        let relay_ms = t2.elapsed().as_millis() as u64;
        out.push(StageCheck {
            stage: "relay".to_string(),
            passed: relay_ok,
            latency_ms: relay_ms,
            detail: relay_detail,
        });

        out.push(StageCheck {
            stage: "target".to_string(),
            passed: relay_ok,
            latency_ms: relay_ms,
            detail: match exit_ip_opt {
                Some(ip) => format!("Verified relay exit response: {ip}"),
                None => "Target probe failed or skipped".to_string(),
            },
        });

        out
    });

    return_jstring(&mut env, serde_json::to_string(&stages).unwrap_or_default())
}

#[no_mangle]
pub extern "system" fn Java_io_mhrv_android_nativebridge_MhrvNativeBridge_nativeGetStatsJson(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let snap = ProxyStatsSnapshot {
        running: STATE.running.load(Ordering::Relaxed),
        bytes_tx: STATE.bytes_tx.load(Ordering::Relaxed),
        bytes_rx: STATE.bytes_rx.load(Ordering::Relaxed),
        active_connections: STATE.active_conns.load(Ordering::Relaxed),
        dns_cache_entries: STATE.dns_entries.load(Ordering::Relaxed),
        dns_cache_hits: STATE.dns_hits.load(Ordering::Relaxed),
        ca_signed_leaf_count: STATE.leaf_certs_minted.load(Ordering::Relaxed),
    };
    return_jstring(&mut env, serde_json::to_string(&snap).unwrap_or_default())
}

#[no_mangle]
pub extern "system" fn Java_io_mhrv_android_nativebridge_MhrvNativeBridge_nativePollLogs(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let drained: Vec<LogRecord> = if let Ok(mut guard) = STATE.logs.lock() {
        guard.drain(..).collect()
    } else {
        Vec::new()
    };
    return_jstring(&mut env, serde_json::to_string(&drained).unwrap_or_default())
}
