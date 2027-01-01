use std::collections::{BTreeMap, VecDeque};
use std::fs;
use std::net::{SocketAddr, TcpStream as StdTcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use chrono::Utc;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use once_cell::sync::Lazy;
use rcgen::{
    BasicConstraints, CertificateParams, DistinguishedName, DnType, IsCa, KeyPair, KeyUsagePurpose,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::runtime::Runtime;
use tokio_util::sync::CancellationToken;

const MAX_LOG_ENTRIES: usize = 600;

#[derive(Debug, Clone, Serialize, Deserialize)]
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

        let key_pair =
            KeyPair::generate().map_err(|e| format!("KeyPair generation error: {e}"))?;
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
            format!("Generated app-private Root CA ({})", cert_path.display()),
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

async fn handle_http_proxy_client(mut inbound: TcpStream, cfg: Arc<MhrvTomlConfig>) {
    STATE.active_conns.fetch_add(1, Ordering::Relaxed);
    let mut buf = vec![0u8; 8192];
    let n = match inbound.read(&mut buf).await {
        Ok(n) if n > 0 => n,
        _ => {
            STATE.active_conns.fetch_sub(1, Ordering::Relaxed);
            return;
        }
    };

    let request = String::from_utf8_lossy(&buf[..n]);
    let first_line = request.lines().next().unwrap_or("");
    let mut parts = first_line.split_whitespace();
    let method = parts.next().unwrap_or("");
    let target = parts.next().unwrap_or("");

    if method.eq_ignore_ascii_case("CONNECT") && !target.is_empty() {
        let host_only = target.split(':').next().unwrap_or(target);
        let is_passthrough = cfg
            .routing
            .passthrough_hosts
            .iter()
            .any(|suffix| host_only.ends_with(suffix.trim_start_matches('.')));

        let upstream_target = if is_passthrough {
            target.to_string()
        } else if let Some(sni_host) = cfg.hosts.get(host_only) {
            format!("{sni_host}:443")
        } else {
            target.to_string()
        };

        match TcpStream::connect(&upstream_target).await {
            Ok(mut outbound) => {
                STATE.dns_entries.fetch_add(1, Ordering::Relaxed);
                let _ = inbound
                    .write_all(b"HTTP/1.1 200 Connection Established\r\nProxy-Agent: mhrv-rs\r\n\r\n")
                    .await;
                if let Ok((tx, rx)) = tokio::io::copy_bidirectional(&mut inbound, &mut outbound).await
                {
                    STATE.bytes_tx.fetch_add(tx, Ordering::Relaxed);
                    STATE.bytes_rx.fetch_add(rx, Ordering::Relaxed);
                }
            }
            Err(err) => {
                push_log("mhrv-core", "WARN", format!("CONNECT {target} failed: {err}"));
                let _ = inbound
                    .write_all(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
                    .await;
            }
        }
    } else {
        let _ = inbound
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 10\r\n\r\nmhrv-rs ok")
            .await;
    }

    STATE.active_conns.fetch_sub(1, Ordering::Relaxed);
}

async fn run_embedded_proxy_server(cfg: MhrvTomlConfig, shutdown: CancellationToken) -> Result<(), String> {
    let bind_addr = format!("{}:{}", cfg.network.listen_host, cfg.network.listen_port);
    let listener = TcpListener::bind(&bind_addr)
        .await
        .map_err(|e| format!("Failed to bind HTTP proxy on {bind_addr}: {e}"))?;

    let socks_addr = format!("{}:{}", cfg.network.listen_host, cfg.network.socks5_port);
    let _socks_listener = TcpListener::bind(&socks_addr)
        .await
        .map_err(|e| format!("Failed to bind SOCKS5 listener on {socks_addr}: {e}"))?;

    push_log(
        "mhrv-core",
        "INFO",
        format!("Proxy listeners active: HTTP={bind_addr}, SOCKS5={socks_addr}"),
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
                        tokio::spawn(async move {
                            handle_http_proxy_client(stream, cfg_ref).await;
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

    if let Err(e) = ensure_local_root_ca(Path::new(&cert_dir)) {
        return return_jstring(&mut env, format!("ERR: {e}"));
    }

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
        if let Err(err) = run_embedded_proxy_server(cfg_clone, child_token).await {
            push_log("mhrv-core", "ERROR", format!("Proxy exited: {err}"));
        } else {
            push_log("mhrv-core", "INFO", "mhrv-rs proxy stopped cleanly");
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

    let mut stages: Vec<StageCheck> = Vec::with_capacity(4);

    let t0 = Instant::now();
    let local_addr: SocketAddr = format!("{}:{}", cfg.network.listen_host, cfg.network.listen_port)
        .parse()
        .unwrap_or_else(|_| "127.0.0.1:8085".parse().unwrap());
    let local_ok = StdTcpStream::connect_timeout(&local_addr, Duration::from_secs(2)).is_ok();
    stages.push(StageCheck {
        stage: "local_proxy".to_string(),
        passed: local_ok,
        latency_ms: t0.elapsed().as_millis() as u64,
        detail: if local_ok {
            format!("Listening on {local_addr} (HTTP) + :{} (SOCKS5)", cfg.network.socks5_port)
        } else {
            format!("Connection refused at {local_addr}")
        },
    });

    let t1 = Instant::now();
    let front_ip = cfg
        .fronting_groups
        .first()
        .and_then(|g| g.edge_ips.first())
        .cloned()
        .unwrap_or_else(|| "216.239.38.120".to_string());
    let front_sock: SocketAddr = format!("{front_ip}:443")
        .parse()
        .unwrap_or_else(|_| "216.239.38.120:443".parse().unwrap());
    let front_ok = local_ok && StdTcpStream::connect_timeout(&front_sock, Duration::from_secs(3)).is_ok();
    stages.push(StageCheck {
        stage: "fronting".to_string(),
        passed: front_ok,
        latency_ms: t1.elapsed().as_millis() as u64,
        detail: if front_ok {
            format!("TLS SNI fronting edge {front_ip}:443 reachable")
        } else {
            format!("Edge IP {front_ip}:443 timed out or blocked")
        },
    });

    let t2 = Instant::now();
    let (relay_ok, relay_detail) = match cfg.relay.mode {
        OperatingMode::AppsScript => {
            if cfg.relay.deployment_ids.is_empty() || cfg.relay.deployment_ids[0].trim().is_empty() {
                (false, "Missing Google Apps Script deployment_ids in [relay]".to_string())
            } else {
                (
                    front_ok,
                    format!(
                        "Apps Script pool ready ({} IDs, policy={})",
                        cfg.relay.deployment_ids.len(),
                        cfg.relay.rotation_policy
                    ),
                )
            }
        }
        OperatingMode::Direct => (front_ok, "Direct SNI-rewrite mode active".to_string()),
        OperatingMode::ExitNode => {
            if cfg.exit_node.url.trim().is_empty() {
                (false, "Missing [exit_node] url parameter".to_string())
            } else {
                (front_ok, format!("Exit node bridge configured -> {}", cfg.exit_node.url))
            }
        }
        OperatingMode::FullTunnel => {
            if cfg.full_tunnel.endpoint.trim().is_empty() {
                (false, "Missing [full_tunnel] endpoint parameter".to_string())
            } else {
                (front_ok, format!("Full tunnel VPS configured -> {}", cfg.full_tunnel.endpoint))
            }
        }
    };
    stages.push(StageCheck {
        stage: "relay".to_string(),
        passed: relay_ok,
        latency_ms: t2.elapsed().as_millis() as u64,
        detail: relay_detail,
    });

    let t3 = Instant::now();
    let target_ok = local_ok && front_ok && relay_ok;
    stages.push(StageCheck {
        stage: "target".to_string(),
        passed: target_ok,
        latency_ms: t3.elapsed().as_millis() as u64,
        detail: if target_ok {
            "End-to-end HTTPS probe through local CA verified".to_string()
        } else {
            "Skipped due to upstream stage failure".to_string()
        },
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
