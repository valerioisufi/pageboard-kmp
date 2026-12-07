//! The relay of the tests: an iroh relay on the loopback over plain HTTP (as `iroh-relay --dev`).
//! It prints its address, then runs until its standard input is closed.
//!
//! Usage: dev_relay [port] [token]   (port 0 or nothing: any free port; with a token, only the
//! clients giving it are admitted, as with `access.shared_token`)

use std::io::Read;
use std::net::Ipv4Addr;
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use iroh_bridge::auth::{AuthPolicy, decode_base64url};
use iroh_relay::server::{Access, AccessControl, AllowAll, ClientRequest, RelayConfig, Server, ServerConfig};

/// Admits the clients accepted by [PolicyAccess.0].
#[derive(Debug)]
struct PolicyAccess(AuthPolicy);

impl AccessControl for PolicyAccess {
    async fn on_connect(&self, request: &ClientRequest) -> Access {
        let now = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs() as i64).unwrap_or(0);
        match request.auth_token() {
            Some(token) if self.0.verify(&token, now).is_some() => Access::Allow,
            _ => Access::Deny { reason: None },
        }
    }
}

#[tokio::main(flavor = "multi_thread", worker_threads = 2)]
async fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut port: u16 = 0;
    let mut policies = Vec::new();
    let mut idx = 0usize;
    while idx < args.len() {
        match args[idx].as_str() {
            "--jwt-secret" if idx + 1 < args.len() => {
                policies.push(AuthPolicy::JwtHmac { secret: args[idx + 1].as_bytes().to_vec(), audience: "relay".into() });
                idx += 2;
            }
            "--jwt-pubkey" if idx + 1 < args.len() => {
                if let Some(pk) = decode_base64url(&args[idx + 1]) {
                    policies.push(AuthPolicy::JwtEd25519 { public_key: pk, audience: "relay".into() });
                }
                idx += 2;
            }
            arg if idx == 0 && arg.parse::<u16>().is_ok() => {
                port = arg.parse().unwrap();
                idx += 1;
            }
            token => {
                policies.push(AuthPolicy::Static(token.to_string()));
                idx += 1;
            }
        }
    }
    let mut relay = RelayConfig::new((Ipv4Addr::LOCALHOST, port));
    relay.access = if policies.is_empty() {
        Arc::new(AllowAll)
    } else {
        let policy = if policies.len() == 1 { policies.pop().unwrap() } else { AuthPolicy::Any(policies) };
        Arc::new(PolicyAccess(policy))
    };
    let mut config = ServerConfig::default();
    config.relay = Some(relay);
    let server = Server::spawn(config).await.expect("relay");
    println!("http://{}", server.http_addr().expect("http address"));
    // Until the process that started it closes the input (or ends)
    tokio::task::spawn_blocking(|| {
        let _ = std::io::stdin().read_to_end(&mut Vec::new());
    })
    .await
    .ok();
    server.shutdown().await.ok();
}
