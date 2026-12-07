//! The store served over the bridge, as a device reaches it: the token first, then records put,
//! fetched and acknowledged; what is not of the protocol ends the session.
#![cfg(feature = "mailbox-store")]

use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicI64, Ordering};
use std::time::{Duration, Instant};

use iroh_bridge::bridge::{self, MAX_FRAME};
use iroh_bridge::mailbox::frame::{Frame, Record};
use iroh_bridge::mailbox::store::{Limits, StorePool};
use iroh_bridge::mailbox::{self, ALPN, MAX_SERVER_INCOMING, Metrics};

fn key(seed: u8) -> Vec<u8> {
    (0..32).map(|i| seed.wrapping_add(i)).collect()
}

/// A store on the loopback (no relay), its address and its metrics.
fn store(seed: u8) -> (u64, String, Arc<Metrics>) {
    let pool = Arc::new(StorePool::open(Path::new(":memory:"), Limits::default(), Box::new(|| 1_000)).unwrap());
    let endpoint = bridge::bind_with_limits(&key(seed), "", "", ALPN, MAX_SERVER_INCOMING).unwrap();
    let address = bridge::address(endpoint, 10_000).unwrap();
    let metrics = Arc::new(Metrics::default());
    let served = metrics.clone();
    std::thread::spawn(move || mailbox::serve(endpoint, pool, "secret".into(), served));
    (endpoint, address, metrics)
}

/// A session of a device of its own endpoint: (endpoint, stream).
fn session(address: &str, seed: u8) -> (u64, u64) {
    let device = bridge::bind(&key(seed), "", "", ALPN).unwrap();
    let connection = bridge::connect(device, address, 15_000).unwrap();
    (device, bridge::open_stream(connection).unwrap())
}

fn ask(stream: u64, frame: &Frame) -> Option<Frame> {
    bridge::send(stream, frame.encode(), 5_000).ok()?;
    Frame::decode(&bridge::receive(stream, 10_000, MAX_FRAME).ok()?)
}

#[test]
fn a_device_puts_fetches_and_acknowledges_through_the_bridge() {
    let (store, address, _) = store(10);
    let (device, stream) = session(&address, 20);
    assert_eq!(ask(stream, &Frame::Open { token: "secret".into() }), Some(Frame::Done));
    let cap = vec![7u8; 32];
    let records = vec![Record { bytes: vec![1; 1100], position: None, slot: None }];
    assert_eq!(
        ask(stream, &Frame::Put { capability: cap.clone(), slot: None, records, key: None, sig: None }),
        Some(Frame::Stored { positions: vec![1] })
    );
    match ask(stream, &Frame::Fetch { capability: cap.clone(), after: 0, max: 1 << 22 }) {
        Some(Frame::Records { oldest: 1, latest: 1, records }) => assert_eq!(records[0].bytes, vec![1; 1100]),
        other => panic!("{other:?}"),
    }
    assert_eq!(
        ask(stream, &Frame::Ack { capability: cap, reader: vec![3; 16], position: 1, key: None, sig: None, members: None }),
        Some(Frame::Done)
    );
    bridge::close_endpoint(device);
    bridge::close_endpoint(store);
}

#[test]
fn a_session_without_the_token_or_off_the_protocol_ends() {
    let (store, address, metrics) = store(30);
    // Another token: refused, then closed rapidly (no 500ms sleep)
    let start = Instant::now();
    let (one, stream) = session(&address, 40);
    assert!(matches!(ask(stream, &Frame::Open { token: "guess".into() }), Some(Frame::Refused { .. })));
    let after = bridge::receive(stream, 5_000, MAX_FRAME);
    assert!(after.is_err(), "{:?}", after.map(|f| Frame::decode(&f)));
    assert!(start.elapsed() < Duration::from_secs(2));

    // A first frame larger than an open frame
    let (two, stream) = session(&address, 50);
    bridge::send(stream, vec![0xa1; 4096], 5_000).unwrap();
    assert!(bridge::receive(stream, 5_000, MAX_FRAME).is_err());
    // Random bytes after the token
    let (three, stream) = session(&address, 60);
    assert_eq!(ask(stream, &Frame::Open { token: "secret".into() }), Some(Frame::Done));
    bridge::send(stream, (0..300u32).map(|i| (i * 7919 % 251) as u8).collect(), 5_000).unwrap();
    assert!(bridge::receive(stream, 5_000, MAX_FRAME).is_err());
    assert!(metrics.refused_sessions.load(std::sync::atomic::Ordering::Relaxed) >= 1, "the wrong token counted");
    [one, two, three, store].into_iter().for_each(bridge::close_endpoint);
}

#[test]
fn periodic_expiration_runs_independently_of_accept_timeouts() {
    let now = Arc::new(AtomicI64::new(1_000));
    let clock = now.clone();
    let pool = Arc::new(StorePool::open(Path::new(":memory:"), Limits::default(), Box::new(move || clock.load(Ordering::SeqCst))).unwrap());
    let endpoint = bridge::bind_with_limits(&key(70), "", "", ALPN, MAX_SERVER_INCOMING).unwrap();
    let address = bridge::address(endpoint, 10_000).unwrap();
    let metrics = Arc::new(Metrics::default());

    let served_pool = pool.clone();
    let served_metrics = metrics.clone();
    std::thread::spawn(move || {
        mailbox::serve_with_expire_interval(endpoint, served_pool, "secret".into(), served_metrics, Duration::from_millis(50));
    });

    // Keep an active session open while advancing the clock past retention
    let (device, stream) = session(&address, 80);
    assert_eq!(ask(stream, &Frame::Open { token: "secret".into() }), Some(Frame::Done));
    let cap = vec![9u8; 32];
    let records = vec![Record { bytes: vec![1; 1100], position: None, slot: None }];
    assert!(matches!(
        ask(stream, &Frame::Put { capability: cap, slot: None, records, key: None, sig: None }),
        Some(Frame::Stored { .. })
    ));
    assert_eq!(pool.totals().unwrap().0, 1);

    now.fetch_add(31 * 24 * 60 * 60 * 1000, Ordering::SeqCst);
    // Periodic expiration timer cleans up without requiring accept() timeout (which is 60s)
    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline && pool.totals().unwrap().0 > 0 {
        std::thread::sleep(Duration::from_millis(25));
    }
    assert_eq!(pool.totals().unwrap().0, 0, "expired on independent timer while session stayed open");
    assert!(metrics.expirations.load(Ordering::Relaxed) >= 1);

    bridge::close_endpoint(device);
    bridge::close_endpoint(store_cleanup(endpoint));
}

fn store_cleanup(endpoint: u64) -> u64 {
    endpoint
}
