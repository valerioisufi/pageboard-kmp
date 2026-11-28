//! The store of the changes kept for the devices offline (`docs/plans/store-and-forward-relay.md`):
//! an iroh endpoint of its own (ALPN [ALPN]) taking sessions from the devices, each one a stream
//! of frames ([frame]): the token first, then records put, fetched and acknowledged in the
//! mailboxes ([store]). It reads none of the records. Built only with the feature `mailbox-store`,
//! never in the libraries.

pub mod cbor;
pub mod frame;
pub mod store;

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;

use subtle::ConstantTimeEq;

use crate::bridge::{self, Failure};
use frame::Frame;
use store::Store;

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

/// How long a connection lives after its last frame, as `SyncEngine` closes one.
pub const CLOSE_DELAY_MS: u64 = 500;

/// What the store did, for its metrics.
#[derive(Default)]
pub struct Metrics {
    pub sessions: AtomicU64,
    pub refused_sessions: AtomicU64,
    pub puts: AtomicU64,
    pub fetches: AtomicU64,
    pub acks: AtomicU64,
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
            line("sessions_closed_for_protocol_total", self.closed_for_protocol.load(Ordering::Relaxed)),
            line("mailboxes", totals.0 as u64),
            line("records", totals.1 as u64),
            line("bytes", totals.2 as u64),
        ]
        .concat()
    }
}

/// Serves the sessions of the connections of [endpoint] (bound with [ALPN]) until it is closed,
/// each on a thread of its own: the bridge takes 32 connections at once.
pub fn serve(endpoint: u64, store: Arc<Mutex<Store>>, token: String, metrics: Arc<Metrics>) {
    loop {
        let connection = match bridge::accept(endpoint, 60_000) {
            Ok(connection) => connection,
            Err(Failure::Timeout) => {
                // Now and then: what is older than the retention goes
                if let Ok(mut store) = store.lock() {
                    let _ = store.expire();
                }
                continue;
            }
            Err(_) => return,
        };
        let store = store.clone();
        let token = token.clone();
        let metrics = metrics.clone();
        thread::spawn(move || {
            metrics.sessions.fetch_add(1, Ordering::Relaxed);
            if let Ok(stream) = bridge::accept_stream(connection, OPEN_TIMEOUT_MS) {
                session(stream, &store, &token, &metrics);
                // The last frame (a refusal) sent before the connection closes
                bridge::close_stream(stream);
                thread::sleep(std::time::Duration::from_millis(CLOSE_DELAY_MS));
            }
            bridge::close_connection(connection);
        });
    }
}

/// One session: the token within [OPEN_TIMEOUT_MS] in [MAX_OPEN] bytes, then the frames of the
/// device answered one by one. A frame not understood ends it.
pub fn session(stream: u64, store: &Mutex<Store>, token: &str, metrics: &Metrics) {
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
            _ => 0,
        };
        let answer = {
            let Ok(mut store) = store.lock() else { return };
            match store.answer(frame) {
                Ok(Some(answer)) => answer,
                Ok(None) => {
                    metrics.closed_for_protocol.fetch_add(1, Ordering::Relaxed);
                    return;
                }
                Err(_) => Frame::Refused { reason: "the store failed".into() },
            }
        };
        if bridge::send(stream, answer.encode(), 30_000).is_err() {
            return;
        }
    }
}
