//! Integration tests for the unified `SyncNode` (5-function CBOR command/event interface).

use std::time::{Duration, Instant};

use serde_bytes::ByteBuf;

use iroh_bridge::cbor;
use iroh_bridge::node::{
    self, PollResult,
    protocol::{CommandRaw, CommandReplyRaw, NodeConfig, NodeCreateReply, NodeEventRaw},
};

const ALPN: &str = "pageboard/sync/v2";

fn key(seed: u8) -> Vec<u8> {
    (0..32).map(|i| seed.wrapping_add(i)).collect()
}

fn create_node(seed: u8, relays: &str, identity: &[u8]) -> (u64, String) {
    let config = NodeConfig {
        secret_key: ByteBuf::from(key(seed)),
        relays: relays.into(),
        token: String::new(),
        alpn: ALPN.into(),
        mls_db_path: None,
        credential_identity: ByteBuf::from(identity.to_vec()),
        initial_max_frame: Some(4096),
        blob_dir: None,
    };
    let reply_bytes = node::create(&cbor::encode(&config).unwrap());
    let reply: NodeCreateReply = cbor::decode_bounded(&reply_bytes, 8).unwrap();
    assert!(reply.ok, "{reply:?}");
    (reply.node.unwrap(), reply.endpoint_id.unwrap())
}

fn cmd(node_id: u64, c: CommandRaw) -> CommandReplyRaw {
    let reply_bytes = node::send_command(node_id, &cbor::encode(&c).unwrap());
    cbor::decode_bounded(&reply_bytes, 8).unwrap()
}

fn next_event(node_id: u64, timeout_ms: i64) -> NodeEventRaw {
    match node::poll_event(node_id, timeout_ms) {
        PollResult::Event(bytes) => cbor::decode_bounded(&bytes, 8).unwrap(),
        other => panic!("expected Event, got {other:?}"),
    }
}

#[test]
fn lan_mode_local_lookup_dial_and_bidirectional_frames() {
    let (node_a, _id_a) = create_node(11, "", b"alice");
    let (node_b, id_b) = create_node(22, "", b"bob");

    let addr_b = cmd(node_b, CommandRaw { t: "get_address".into(), timeout_ms: Some(1_000), ..Default::default() })
        .text
        .unwrap();
    // Register peer B in node A's MemoryLookup and dial by ID alone
    assert!(cmd(node_a, CommandRaw { t: "add_local_peer".into(), address: Some(addr_b), ..Default::default() }).ok);

    let dial = cmd(node_a, CommandRaw { t: "dial".into(), address: Some(id_b), timeout_ms: Some(10_000), ..Default::default() });
    assert!(dial.ok, "{dial:?}");
    let conn_a = dial.id.unwrap();

    let ev_conn = next_event(node_b, 5_000);
    assert_eq!(ev_conn.t, "incoming_connection");

    let stream_a = cmd(node_a, CommandRaw { t: "open_stream".into(), conn_id: Some(conn_a), ..Default::default() }).id.unwrap();
    assert!(cmd(node_a, CommandRaw {
        t: "send_frame".into(),
        stream_id: Some(stream_a),
        frame: Some(ByteBuf::from(b"ping-from-a".to_vec())),
        timeout_ms: Some(5_000),
        ..Default::default()
    }).ok);

    let ev_stream = next_event(node_b, 5_000);
    assert_eq!(ev_stream.t, "incoming_stream");
    let stream_b = ev_stream.stream_id.unwrap();

    let ev_frame = next_event(node_b, 5_000);
    assert_eq!(ev_frame.t, "frame");
    assert_eq!(ev_frame.stream_id, Some(stream_b));
    assert_eq!(ev_frame.bytes.unwrap().as_ref(), b"ping-from-a");

    assert!(cmd(node_b, CommandRaw {
        t: "send_frame".into(),
        stream_id: Some(stream_b),
        frame: Some(ByteBuf::from(b"pong-from-b".to_vec())),
        timeout_ms: Some(5_000),
        ..Default::default()
    }).ok);

    let ev_back = next_event(node_a, 5_000);
    assert_eq!(ev_back.t, "frame");
    assert_eq!(ev_back.bytes.unwrap().as_ref(), b"pong-from-b");

    node::destroy(node_a);
    node::destroy(node_b);
}

#[test]
fn oversize_frame_emits_immediate_stream_error_event() {
    let (node_a, _) = create_node(33, "", b"alice");
    let (node_b, _) = create_node(44, "", b"bob");
    let addr_b = cmd(node_b, CommandRaw { t: "get_address".into(), ..Default::default() }).text.unwrap();
    let conn_a = cmd(node_a, CommandRaw { t: "dial".into(), address: Some(addr_b), timeout_ms: Some(10_000), ..Default::default() })
        .id
        .unwrap();
    assert_eq!(next_event(node_b, 5_000).t, "incoming_connection");
    let stream_a = cmd(node_a, CommandRaw { t: "open_stream".into(), conn_id: Some(conn_a), ..Default::default() }).id.unwrap();

    // Node B's initial_max_frame is 4096; send 8192 bytes
    let started = Instant::now();
    assert!(cmd(node_a, CommandRaw {
        t: "send_frame".into(),
        stream_id: Some(stream_a),
        frame: Some(ByteBuf::from(vec![7u8; 8192])),
        timeout_ms: Some(5_000),
        ..Default::default()
    }).ok);
    assert_eq!(next_event(node_b, 5_000).t, "incoming_stream");
    let err_ev = next_event(node_b, 5_000);
    assert_eq!(err_ev.t, "stream_error");
    assert!(started.elapsed() < Duration::from_secs(2));

    node::destroy(node_a);
    node::destroy(node_b);
}

#[test]
fn destroy_wakes_blocked_poll_immediately() {
    let (node_a, _) = create_node(55, "", b"alice");
    let waiter = std::thread::spawn(move || {
        let started = Instant::now();
        let res = node::poll_event(node_a, 60_000);
        (res, started.elapsed())
    });
    std::thread::sleep(Duration::from_millis(80));
    node::destroy(node_a);
    let (res, elapsed) = waiter.join().unwrap();
    assert!(matches!(res, PollResult::Closed), "{res:?}");
    assert!(elapsed < Duration::from_secs(2), "took {elapsed:?}");
}

#[cfg(feature = "mailbox-store")]
#[test]
fn single_node_dials_mailbox_store_on_mailbox_alpn() {
    use std::path::Path;
    use std::sync::Arc;
    use iroh_bridge::bridge;
    use iroh_bridge::mailbox::{self, ALPN as MAILBOX_ALPN, Metrics, frame::Frame, store::{Limits, StorePool}};

    let store_ep = bridge::bind(&key(77), "", "", MAILBOX_ALPN).unwrap();
    let store_addr = bridge::address(store_ep, 5_000).unwrap();
    let store = Arc::new(StorePool::open(Path::new(":memory:"), Limits::default(), Box::new(|| 1_000)).unwrap());
    let metrics = Arc::new(Metrics::default());
    let server = std::thread::spawn({
        let store = store.clone();
        let metrics = metrics.clone();
        move || mailbox::serve(store_ep, store, "mailbox-secret".into(), metrics)
    });

    let (client_node, _) = create_node(88, "", b"client");
    let dial = cmd(client_node, CommandRaw {
        t: "dial".into(),
        address: Some(store_addr),
        alpn: Some(MAILBOX_ALPN.into()),
        timeout_ms: Some(10_000),
        ..Default::default()
    });
    assert!(dial.ok, "{dial:?}");
    let conn_id = dial.id.unwrap();
    let stream_id = cmd(client_node, CommandRaw { t: "open_stream".into(), conn_id: Some(conn_id), ..Default::default() })
        .id
        .unwrap();

    let open = Frame::Open { token: "mailbox-secret".into() }.encode();
    assert!(cmd(client_node, CommandRaw {
        t: "send_frame".into(),
        stream_id: Some(stream_id),
        frame: Some(ByteBuf::from(open)),
        timeout_ms: Some(5_000),
        ..Default::default()
    }).ok);

    let ev = next_event(client_node, 5_000);
    assert_eq!(ev.t, "frame");
    assert_eq!(Frame::decode(ev.bytes.unwrap().as_ref()), Some(Frame::Done));

    node::destroy(client_node);
    bridge::close_endpoint(store_ep);
    let _ = server.join();
}

#[test]
fn mls_only_node_disables_transport_and_enforces_committer() {
    fn create_mls_node(identity: &[u8]) -> u64 {
        let config = NodeConfig {
            secret_key: ByteBuf::from(Vec::new()),
            relays: String::new(),
            token: String::new(),
            alpn: String::new(),
            mls_db_path: None,
            credential_identity: ByteBuf::from(identity.to_vec()),
            initial_max_frame: None,
            blob_dir: None,
        };
        let reply_bytes = node::create(&cbor::encode(&config).unwrap());
        let reply: NodeCreateReply = cbor::decode_bounded(&reply_bytes, 8).unwrap();
        assert!(reply.ok, "{reply:?}");
        assert_eq!(reply.endpoint_id.as_deref(), Some(""));
        reply.node.unwrap()
    }

    let alice = create_mls_node(b"alice");
    let bob = create_mls_node(b"bob");
    let carol = create_mls_node(b"carol");

    // Transport commands fail cleanly on MLS-only nodes, and poll returns Closed
    let id_reply = cmd(alice, CommandRaw { t: "get_id".into(), ..Default::default() });
    assert!(!id_reply.ok);
    assert!(id_reply.error.unwrap_or_default().contains("disabled"));
    assert!(matches!(node::poll_event(alice, 100), PollResult::Closed));

    let gid = b"mls-only-doc".to_vec();
    assert!(cmd(alice, CommandRaw {
        t: "mls_create_group".into(),
        group_id: Some(ByteBuf::from(gid.clone())),
        extension: Some(ByteBuf::from(b"ext-0".to_vec())),
        ..Default::default()
    }).ok);

    let kp_b = cmd(bob, CommandRaw { t: "mls_key_package".into(), ..Default::default() }).bytes.unwrap();
    let add_b = cmd(alice, CommandRaw {
        t: "mls_add_member".into(),
        group_id: Some(ByteBuf::from(gid.clone())),
        key_package: Some(kp_b),
        extension: Some(ByteBuf::from(b"ext-1".to_vec())),
        ..Default::default()
    });
    assert!(add_b.ok);
    assert!(cmd(bob, CommandRaw { t: "mls_join_welcome".into(), welcome: add_b.welcome, ..Default::default() }).ok);

    let kp_c = cmd(carol, CommandRaw { t: "mls_key_package".into(), ..Default::default() }).bytes.unwrap();
    let add_c = cmd(alice, CommandRaw {
        t: "mls_add_member".into(),
        group_id: Some(ByteBuf::from(gid.clone())),
        key_package: Some(kp_c),
        extension: Some(ByteBuf::from(b"ext-2".to_vec())),
        ..Default::default()
    });
    assert!(add_c.ok);
    assert!(cmd(carol, CommandRaw { t: "mls_join_welcome".into(), welcome: add_c.welcome, ..Default::default() }).ok);
    assert!(cmd(bob, CommandRaw {
        t: "mls_process".into(),
        group_id: Some(ByteBuf::from(gid.clone())),
        message: add_c.commit,
        expected_committer: Some(ByteBuf::from(b"alice".to_vec())),
        ..Default::default()
    }).ok);

    // Rogue commit by Bob rejected when Carol expects Alice as committer
    let rogue = cmd(bob, CommandRaw {
        t: "mls_update_extension".into(),
        group_id: Some(ByteBuf::from(gid.clone())),
        extension: Some(ByteBuf::from(b"rogue".to_vec())),
        ..Default::default()
    });
    assert!(rogue.ok);
    let reject = cmd(carol, CommandRaw {
        t: "mls_process".into(),
        group_id: Some(ByteBuf::from(gid.clone())),
        message: rogue.commit,
        expected_committer: Some(ByteBuf::from(b"alice".to_vec())),
        ..Default::default()
    });
    assert!(!reject.ok);
    let sec_a = cmd(alice, CommandRaw {
        t: "mls_export_secret".into(),
        group_id: Some(ByteBuf::from(gid.clone())),
        label: Some("pageboard-epoch-v1".into()),
        context: Some(ByteBuf::new()),
        len: Some(32),
        ..Default::default()
    }).bytes.unwrap();
    let sec_c = cmd(carol, CommandRaw {
        t: "mls_export_secret".into(),
        group_id: Some(ByteBuf::from(gid)),
        label: Some("pageboard-epoch-v1".into()),
        context: Some(ByteBuf::new()),
        len: Some(32),
        ..Default::default()
    }).bytes.unwrap();
    assert_eq!(sec_a, sec_c);

    node::destroy(alice);
    node::destroy(bob);
    node::destroy(carol);
}
