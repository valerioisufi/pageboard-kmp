//! The store of the changes kept for the devices offline (`docs/plans/store-and-forward-relay.md`):
//! an iroh endpoint of its own (ALPN [ALPN]) taking sessions from the devices, each one a stream
//! of frames ([frame]): the token first, then records put, fetched, acknowledged, and policies
//! enforced in the mailboxes ([store]). It reads none of the encrypted records. Built only with
//! the feature `mailbox-store`, never in the libraries.

pub mod frame;
pub mod store;

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::Duration;

use subtle::ConstantTimeEq;

use crate::bridge::{self, Failure};
use frame::Frame;
use store::StorePool;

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
        let token = token.clone();
        let metrics = metrics.clone();
        thread::spawn(move || {
            metrics.sessions.fetch_add(1, Ordering::Relaxed);
            if let Ok(stream) = bridge::accept_stream(connection, OPEN_TIMEOUT_MS) {
                session(stream, &store, &token, &metrics);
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

/// One session: the token within [OPEN_TIMEOUT_MS] in [MAX_OPEN] bytes, then the frames of the
/// device answered one by one. A frame not understood ends it.
pub fn session(stream: u64, store: &StorePool, token: &str, metrics: &Metrics) {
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
    // Compared in constant time
    if !bool::from(given.as_bytes().ct_eq(token.as_bytes())) {
        metrics.refused_sessions.fetch_add(1, Ordering::Relaxed);
        let _ = bridge::send(stream, Frame::Refused { reason: "token".into() }.encode(), 5_000);
        return;
    }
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
        match &frame {
            Frame::Put { .. } => metrics.puts.fetch_add(1, Ordering::Relaxed),
            Frame::Fetch { .. } => metrics.fetches.fetch_add(1, Ordering::Relaxed),
            Frame::Ack { .. } => metrics.acks.fetch_add(1, Ordering::Relaxed),
            Frame::Policy { .. } => metrics.policies.fetch_add(1, Ordering::Relaxed),
            _ => 0,
        };
        let answer = match store.answer(frame) {
            Ok(Some(answer)) => answer,
            Ok(None) => {
                metrics.closed_for_protocol.fetch_add(1, Ordering::Relaxed);
                return;
            }
            Err(_) => Frame::Refused { reason: "the store failed".into() },
        };
        if bridge::send(stream, answer.encode(), 30_000).is_err() {
            return;
        }
    }
}
