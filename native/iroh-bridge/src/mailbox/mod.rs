//! The store of the changes kept for the devices offline (`docs/plans/store-and-forward-relay.md`):
//! an iroh endpoint of its own (ALPN [ALPN]) taking sessions from the devices, each one a stream
//! of frames ([frame]): the token first, then records put, fetched, acknowledged, and policies
//! enforced in the mailboxes ([store]). It reads none of the encrypted records. Built only with
//! the feature `mailbox-store`, never in the libraries.

pub mod frame;
pub mod store;

use std::io::Write;
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, mpsc};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::auth::AuthPolicy;
use crate::bridge::{self, Failure};
use frame::Frame;
use store::{StorePool, hex_encode, mailbox_id};

/// The protocol between a device and a store, apart from the one of the synchronization.
pub const ALPN: &str = "pageboard/mailbox/1";

/// The first frame of a session (its token) at most, and how long it may take.
pub const MAX_OPEN: usize = 1024;
pub const OPEN_TIMEOUT_MS: i64 = 10_000;

/// A frame past the token at most: a put of 4 MiB of records, with their framing.
pub const MAX_FRAME: usize = 4 * 1024 * 1024 + 64 * 1024;

/// How long a session stays without a frame.
pub const IDLE_MS: i64 = 60_000;

/// The frames of a session at most (a device makes a few per mailbox in a visit).
pub const MAX_REQUESTS: u64 = 20_000;

/// Default maximum concurrent peer connections accepted by `mailbox_store`.
pub const MAX_SERVER_INCOMING: usize = 512;

/// Default interval between background store expirations (independent of `accept()` load).
pub const EXPIRE_INTERVAL: Duration = Duration::from_secs(5 * 60);

/// What the store did, for its metrics.
#[derive(Default)]
pub struct Metrics {
    pub sessions: AtomicU64,
    pub refused_sessions: AtomicU64,
    pub puts: AtomicU64,
    pub fetches: AtomicU64,
    pub acks: AtomicU64,
    pub policies: AtomicU64,
    pub expirations: AtomicU64,
    pub closed_for_protocol: AtomicU64,
}

impl Metrics {
    /// The metrics as text (the exposition format of Prometheus), with what the store holds.
    pub fn text(&self, totals: (i64, i64, i64)) -> String {
        let line = |name: &str, value: u64| format!("pageboard_mailbox_{name} {value}\n");
        [
            line("sessions_total", self.sessions.load(Ordering::Relaxed)),
            line("sessions_refused_total", self.refused_sessions.load(Ordering::Relaxed)),
            line("puts_total", self.puts.load(Ordering::Relaxed)),
            line("fetches_total", self.fetches.load(Ordering::Relaxed)),
            line("acks_total", self.acks.load(Ordering::Relaxed)),
            line("policies_total", self.policies.load(Ordering::Relaxed)),
            line("expirations_total", self.expirations.load(Ordering::Relaxed)),
            line("sessions_closed_for_protocol_total", self.closed_for_protocol.load(Ordering::Relaxed)),
            line("mailboxes", totals.0 as u64),
            line("records", totals.1 as u64),
            line("bytes", totals.2 as u64),
        ]
        .concat()
    }
}

/// Non-blocking zero-knowledge push wakeup sink triggered when new mailbox records are stored.
pub trait PushNotifier: Send + Sync {
    /// Emits a wakeup signal for the opaque 64-hex [mailbox_id_hex] at log [position].
    fn notify(&self, mailbox_id_hex: &str, position: u64);
}

/// Default [PushNotifier] performing no outbound notifications.
pub struct NoopPushNotifier;

impl PushNotifier for NoopPushNotifier {
    fn notify(&self, _mailbox_id_hex: &str, _position: u64) {}
}

/// Asynchronous HTTP/1.1 webhook [PushNotifier] backed by a bounded queue and dedicated worker thread.
pub struct HttpWebhookNotifier {
    tx: mpsc::SyncSender<(String, u64)>,
}

impl HttpWebhookNotifier {
    /// Parses an HTTP webhook URL (`http://host[:port][/path]`) and spawns its sender thread.
    pub fn new(url: &str) -> Result<Self, String> {
        let rest = url.strip_prefix("http://").ok_or_else(|| "webhook url must use http://".to_string())?;
        let (authority, path) = match rest.find('/') {
            Some(idx) => (&rest[..idx], &rest[idx..]),
            None => (rest, "/"),
        };
        if authority.is_empty() {
            return Err("webhook url missing host".into());
        }
        let target = if authority.contains(':') {
            authority.to_string()
        } else {
            format!("{authority}:80")
        };
        let host_header = authority.to_string();
        let path = path.to_string();
        let (tx, rx) = mpsc::sync_channel::<(String, u64)>(1024);
        thread::spawn(move || {
            while let Ok((mailbox_id_hex, position)) = rx.recv() {
                let Some(addr) = target.to_socket_addrs().ok().and_then(|mut it| it.next()) else {
                    continue;
                };
                let Ok(mut stream) = TcpStream::connect_timeout(&addr, Duration::from_secs(2)) else {
                    continue;
                };
                let _ = stream.set_write_timeout(Some(Duration::from_secs(2)));
                let body = format!("{{\"mailbox_id\":\"{mailbox_id_hex}\",\"position\":{position}}}");
                let req = format!(
                    "POST {path} HTTP/1.1\r\nHost: {host_header}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = stream.write_all(req.as_bytes());
            }
        });
        Ok(Self { tx })
    }
}

impl PushNotifier for HttpWebhookNotifier {
    fn notify(&self, mailbox_id_hex: &str, position: u64) {
        let _ = self.tx.try_send((mailbox_id_hex.to_string(), position));
    }
}

fn now_secs() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs() as i64).unwrap_or(0)
}

/// Serves the sessions of the connections of [endpoint] (bound with [ALPN]) until it is closed.
pub fn serve(endpoint: u64, store: Arc<StorePool>, token: String, metrics: Arc<Metrics>) {
    serve_with_expire_interval(endpoint, store, token, metrics, EXPIRE_INTERVAL);
}

/// Serves [endpoint] while running periodic store expiration every [expire_interval] on an independent timer.
pub fn serve_with_expire_interval(
    endpoint: u64,
    store: Arc<StorePool>,
    token: String,
    metrics: Arc<Metrics>,
    expire_interval: Duration,
) {
    serve_with_options(
        endpoint,
        store,
        Arc::new(AuthPolicy::Static(token)),
        metrics,
        expire_interval,
        Arc::new(NoopPushNotifier),
    );
}

/// Serves [endpoint] with configurable [auth] policy, expiration interval, and push [notifier].
pub fn serve_with_options(
    endpoint: u64,
    store: Arc<StorePool>,
    auth: Arc<AuthPolicy>,
    metrics: Arc<Metrics>,
    expire_interval: Duration,
    notifier: Arc<dyn PushNotifier>,
) {
    let expire_stop = Arc::new((Mutex::new(false), Condvar::new()));
    let expire_thread = {
        let store = store.clone();
        let metrics = metrics.clone();
        let stop = expire_stop.clone();
        thread::spawn(move || {
            let (lock, cvar) = &*stop;
            let mut stopped = lock.lock().unwrap();
            while !*stopped {
                let (guard, result) = cvar.wait_timeout(stopped, expire_interval).unwrap();
                stopped = guard;
                if *stopped {
                    break;
                }
                if result.timed_out() {
                    drop(stopped);
                    if store.expire().is_ok() {
                        metrics.expirations.fetch_add(1, Ordering::Relaxed);
                    }
                    stopped = lock.lock().unwrap();
                }
            }
        })
    };

    loop {
        let connection = match bridge::accept(endpoint, 60_000) {
            Ok(connection) => connection,
            Err(Failure::Timeout) => continue,
            Err(_) => break,
        };
        let store = store.clone();
        let auth = auth.clone();
        let metrics = metrics.clone();
        let notifier = notifier.clone();
        thread::spawn(move || {
            metrics.sessions.fetch_add(1, Ordering::Relaxed);
            if let Ok(stream) = bridge::accept_stream(connection, OPEN_TIMEOUT_MS) {
                session_with_auth(stream, &store, &auth, &metrics, &*notifier);
                // Flush queued outgoing frames (including Refused) without a fixed sleep.
                bridge::finish_stream(stream, 200);
            }
            bridge::close_connection(connection);
        });
    }

    *expire_stop.0.lock().unwrap() = true;
    expire_stop.1.notify_all();
    let _ = expire_thread.join();
}

/// One session using a static shared [token] within [OPEN_TIMEOUT_MS].
pub fn session(stream: u64, store: &StorePool, token: &str, metrics: &Metrics) {
    session_with_auth(stream, store, &AuthPolicy::Static(token.to_string()), metrics, &NoopPushNotifier);
}

/// One authenticated session: verifies the token against [auth], applies tenant quotas, and emits push notifications.
pub fn session_with_auth(
    stream: u64,
    store: &StorePool,
    auth: &AuthPolicy,
    metrics: &Metrics,
    notifier: &dyn PushNotifier,
) {
    let Ok(first) = bridge::receive(stream, OPEN_TIMEOUT_MS, MAX_OPEN) else {
        metrics.refused_sessions.fetch_add(1, Ordering::Relaxed);
        return;
    };
    let given = match Frame::decode(&first) {
        Some(Frame::Open { token }) => token,
        _ => {
            metrics.refused_sessions.fetch_add(1, Ordering::Relaxed);
            return;
        }
    };
    let Some(tenant) = auth.verify(&given, now_secs()) else {
        metrics.refused_sessions.fetch_add(1, Ordering::Relaxed);
        let _ = bridge::send(stream, Frame::Refused { reason: "token".into() }.encode(), 5_000);
        return;
    };
    if bridge::send(stream, Frame::Done.encode(), 10_000).is_err() {
        return;
    }
    for _ in 0..MAX_REQUESTS {
        let frame = match bridge::receive(stream, IDLE_MS, MAX_FRAME) {
            Ok(frame) => frame,
            Err(Failure::Error(_)) => {
                metrics.closed_for_protocol.fetch_add(1, Ordering::Relaxed);
                return;
            }
            Err(_) => return,
        };
        let Some(frame) = Frame::decode(&frame) else {
            metrics.closed_for_protocol.fetch_add(1, Ordering::Relaxed);
            return;
        };
        let put_mailbox_id = match &frame {
            Frame::Put { capability, .. } => {
                metrics.puts.fetch_add(1, Ordering::Relaxed);
                Some(hex_encode(&mailbox_id(capability)))
            }
            Frame::Fetch { .. } => {
                metrics.fetches.fetch_add(1, Ordering::Relaxed);
                None
            }
            Frame::Ack { .. } => {
                metrics.acks.fetch_add(1, Ordering::Relaxed);
                None
            }
            Frame::Policy { .. } => {
                metrics.policies.fetch_add(1, Ordering::Relaxed);
                None
            }
            _ => None,
        };
        let answer = match store.answer_for_tenant(frame, &tenant.subject, tenant.max_bytes) {
            Ok(Some(answer)) => answer,
            Ok(None) => {
                metrics.closed_for_protocol.fetch_add(1, Ordering::Relaxed);
                return;
            }
            Err(_) => Frame::Refused { reason: "the store failed".into() },
        };
        if let (Some(mailbox_id_hex), Frame::Stored { positions }) = (&put_mailbox_id, &answer)
            && let Some(&latest) = positions.last()
        {
            notifier.notify(mailbox_id_hex, latest);
        }
        if bridge::send(stream, answer.encode(), 30_000).is_err() {
            return;
        }
    }
}
