//! The store served over the bridge, as a device reaches it: the token first, then records put,
//! fetched and acknowledged; what is not of the protocol ends the session.
#![cfg(feature = "mailbox-store")]

use std::path::Path;
use std::sync::{Arc, Mutex};

use iroh_bridge::bridge::{self, MAX_FRAME};
use iroh_bridge::mailbox::frame::{Frame, Record};
use iroh_bridge::mailbox::store::{Limits, Store};
use iroh_bridge::mailbox::{self, ALPN, Metrics};

fn key(seed: u8) -> Vec<u8> {
    (0..32).map(|i| seed.wrapping_add(i)).collect()
}

/// A store on the loopback (no relay), its address and its metrics.
fn store(seed: u8) -> (u64, String, Arc<Metrics>) {
    let store = Store::open(Path::new(":memory:"), Limits::default(), Box::new(|| 1_000)).unwrap();
    let endpoint = bridge::bind(&key(seed), "", "", ALPN).unwrap();
    let address = bridge::address(endpoint, 10_000).unwrap();
    let metrics = Arc::new(Metrics::default());
    let served = metrics.clone();
    std::thread::spawn(move || mailbox::serve(endpoint, Arc::new(Mutex::new(store)), "secret".into(), served));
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
    assert_eq!(ask(stream, &Frame::Put { capability: cap.clone(), slot: None, records }), Some(Frame::Stored { positions: vec![1] }));
    match ask(stream, &Frame::Fetch { capability: cap.clone(), after: 0, max: 1 << 22 }) {
        Some(Frame::Records { oldest: 1, latest: 1, records }) => assert_eq!(records[0].bytes, vec![1; 1100]),
        other => panic!("{other:?}"),
    }
    assert_eq!(ask(stream, &Frame::Ack { capability: cap, reader: vec![3; 16], position: 1 }), Some(Frame::Done));
    bridge::close_endpoint(device);
    bridge::close_endpoint(store);
}

#[test]
fn a_session_without_the_token_or_off_the_protocol_ends() {
    let (store, address, metrics) = store(30);
    // Another token: refused, then closed
    let (one, stream) = session(&address, 40);
    assert!(matches!(ask(stream, &Frame::Open { token: "guess".into() }), Some(Frame::Refused { .. })));
    let after = bridge::receive(stream, 5_000, MAX_FRAME);
    assert!(after.is_err(), "{:?}", after.map(|f| Frame::decode(&f)));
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
