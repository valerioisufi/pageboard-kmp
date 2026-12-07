//! The store of the changes kept for the devices offline (`docs/plans/store-and-forward-relay.md`),
//! a service of its own beside the relay: an iroh endpoint with a key of its own, the relay as its
//! home relay, WAL SQLite.
//!
//! Usage:
//!   mailbox_store --data <dir> --relay <url> --token-file <file> [--key-file <file>]
//!                 [--retention-days 30] [--max-bytes <bytes>] [--max-connections <n>]
//!                 [--metrics 127.0.0.1:9091]
//!   mailbox_store --dev <relay url> <token>   (the tests: a database in memory, a key made now;
//!                                              it prints its address, then runs until its input closes)
//!
//! The key (made once, 0600) and the token are in files, never on the command line of a service.
//! It prints its address (its endpoint identifier first: what the applications are given).

use std::io::{Read, Write};
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use iroh_bridge::auth::{AuthPolicy, decode_base64url};
use iroh_bridge::bridge;
use iroh_bridge::mailbox::store::{Limits, StorePool};
use iroh_bridge::mailbox::{self, EXPIRE_INTERVAL, HttpWebhookNotifier, MAX_SERVER_INCOMING, Metrics, NoopPushNotifier, PushNotifier};

fn now() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}

fn fail(message: &str) -> ! {
    eprintln!("mailbox_store: {message}");
    std::process::exit(2)
}

/// The key of [path], made (32 random bytes, readable by its owner only) the first time.
fn key_of(path: &Path) -> Vec<u8> {
    if let Ok(key) = std::fs::read(path) {
        if key.len() != 32 {
            fail("the key file does not hold a key");
        }
        return key;
    }
    let key = iroh::SecretKey::generate().to_bytes().to_vec();
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(path).unwrap_or_else(|e| fail(&format!("the key file: {e}")));
    file.write_all(&key).unwrap_or_else(|e| fail(&format!("the key file: {e}")));
    key
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let value = |name: &str| args.iter().position(|a| a == name).and_then(|i| args.get(i + 1)).cloned();
    let max_connections = value("--max-connections")
        .and_then(|v| v.parse::<usize>().ok())
        .filter(|&v| v > 0)
        .unwrap_or(MAX_SERVER_INCOMING);
    let (key, relay, relay_token, auth_policy, database, limits, metrics_address, notifier): (
        Vec<u8>,
        String,
        String,
        Arc<AuthPolicy>,
        PathBuf,
        Limits,
        Option<String>,
        Arc<dyn PushNotifier>,
    ) = if let Some(i) = args.iter().position(|a| a == "--dev") {
        let relay = args.get(i + 1).cloned().unwrap_or_else(|| fail("--dev <relay url> <token>"));
        let token = args.get(i + 2).cloned().unwrap_or_default();
        (
            iroh::SecretKey::generate().to_bytes().to_vec(),
            relay,
            token.clone(),
            Arc::new(AuthPolicy::Static(token)),
            PathBuf::from(":memory:"),
            Limits::default(),
            None,
            Arc::new(NoopPushNotifier),
        )
    } else {
        let data = PathBuf::from(value("--data").unwrap_or_else(|| fail("--data <dir>")));
        std::fs::create_dir_all(&data).unwrap_or_else(|e| fail(&format!("the data directory: {e}")));
        let relay = value("--relay").unwrap_or_else(|| fail("--relay <url>"));
        let mut policies = Vec::new();
        let mut relay_token = String::new();
        if let Some(token_file) = value("--token-file") {
            let token = std::fs::read_to_string(&token_file)
                .unwrap_or_else(|e| fail(&format!("the token file: {e}")))
                .trim()
                .to_string();
            relay_token = token.clone();
            policies.push(AuthPolicy::Static(token));
        }
        if let Some(secret_file) = value("--jwt-secret-file") {
            let secret = std::fs::read_to_string(&secret_file)
                .unwrap_or_else(|e| fail(&format!("the jwt secret file: {e}")))
                .trim()
                .as_bytes()
                .to_vec();
            policies.push(AuthPolicy::JwtHmac { secret, audience: "mailbox".into() });
        }
        if let Some(pubkey_file) = value("--jwt-pubkey-file") {
            let raw = std::fs::read_to_string(&pubkey_file)
                .unwrap_or_else(|e| fail(&format!("the jwt pubkey file: {e}")))
                .trim()
                .to_string();
            let public_key = decode_base64url(&raw).unwrap_or_else(|| fail("invalid base64url jwt public key"));
            policies.push(AuthPolicy::JwtEd25519 { public_key, audience: "mailbox".into() });
        }
        if let Some(rt_file) = value("--relay-token-file") {
            relay_token = std::fs::read_to_string(&rt_file)
                .unwrap_or_else(|e| fail(&format!("the relay token file: {e}")))
                .trim()
                .to_string();
        }
        if policies.is_empty() {
            fail("one of --token-file, --jwt-secret-file, or --jwt-pubkey-file is required");
        }
        let auth_policy = Arc::new(if policies.len() == 1 { policies.pop().unwrap() } else { AuthPolicy::Any(policies) });
        let key = key_of(&value("--key-file").map(PathBuf::from).unwrap_or_else(|| data.join("key")));
        let mut limits = Limits::default();
        if let Some(days) = value("--retention-days").and_then(|d| d.parse::<i64>().ok()) {
            limits.retention_ms = days * 24 * 60 * 60 * 1000;
        }
        if let Some(bytes) = value("--max-bytes").and_then(|b| b.parse::<i64>().ok()) {
            limits.max_bytes = bytes;
        }
        if let Some(tenant_bytes) = value("--default-tenant-bytes").and_then(|b| b.parse::<i64>().ok()) {
            limits.default_tenant_bytes = Some(tenant_bytes);
        }
        let notifier: Arc<dyn PushNotifier> = match value("--push-webhook") {
            Some(url) => Arc::new(HttpWebhookNotifier::new(&url).unwrap_or_else(|e| fail(&format!("push webhook: {e}")))),
            None => Arc::new(NoopPushNotifier),
        };
        (key, relay, relay_token, auth_policy, data.join("mailboxes.db"), limits, value("--metrics"), notifier)
    };
    let store = Arc::new(StorePool::open(&database, limits, Box::new(now)).unwrap_or_else(|e| fail(&format!("the database: {e}"))));
    let endpoint = bridge::bind_with_limits(&key, &relay, &relay_token, mailbox::ALPN, max_connections).unwrap_or_else(|e| fail(&format!("the endpoint: {e:?}")));
    let address = bridge::address(endpoint, 30_000).unwrap_or_else(|e| fail(&format!("the relay: {e:?}")));
    println!("{address}");
    let _ = std::io::stdout().flush();
    let metrics = Arc::new(Metrics::default());
    // The metrics, on the loopback only
    if let Some(address) = metrics_address {
        let listener = TcpListener::bind(&address).unwrap_or_else(|e| fail(&format!("the metrics: {e}")));
        if !listener.local_addr().map(|a| a.ip().is_loopback()).unwrap_or(false) {
            fail("the metrics are on the loopback only");
        }
        let (store, metrics) = (store.clone(), metrics.clone());
        std::thread::spawn(move || {
            for mut client in listener.incoming().flatten() {
                let mut request = [0u8; 1024];
                let _ = client.read(&mut request);
                let totals = store.totals().unwrap_or((0, 0, 0));
                let body = metrics.text(totals);
                let _ = write!(client, "HTTP/1.0 200 OK\r\nContent-Type: text/plain; version=0.0.4\r\nContent-Length: {}\r\n\r\n{body}", body.len());
            }
        });
    }
    let dev = args.iter().any(|a| a == "--dev");
    let serving = {
        let store = store.clone();
        std::thread::spawn(move || mailbox::serve_with_options(endpoint, store, auth_policy, metrics, EXPIRE_INTERVAL, notifier))
    };
    if dev {
        // Until the process that started it closes the input
        let _ = std::io::stdin().read_to_end(&mut Vec::new());
        bridge::close_endpoint(endpoint);
    } else {
        let _ = serving.join();
    }
}
