//! Unified Pageboard sync node combining `iroh` (QUIC + TLS 1.3), local address lookup, and
//! OpenMLS (RFC 9420) behind a 5-function event-driven CBOR command/event interface.

pub mod protocol;

use std::collections::HashMap;
use std::path::PathBuf;
use std::str::FromStr;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, LazyLock, Mutex, Weak};
use std::time::Duration;

use iroh::address_lookup::memory::MemoryLookup;
use iroh::endpoint::{Connection, PathId, QuicTransportConfig, RecvStream, SendStream, VarInt, presets};
use iroh::{Endpoint, EndpointId, RelayMap, RelayMode, RelayUrl, SecretKey};
use serde_bytes::ByteBuf;
use tokio::runtime::Runtime;
use tokio::sync::{Notify, mpsc};
use tokio::task::AbortHandle;

use crate::address;
use crate::blobs::{self, BlobStore};
use crate::cbor;
use crate::mls::{MlsEngine, ProcessedResult};
use protocol::{CommandRaw, CommandReplyRaw, NodeConfig, NodeCreateReply, NodeEventRaw};

/// Maximum CBOR container depth allowed on control commands/configs.
const MAX_CONTROL_DEPTH: usize = 8;

/// Maximum incoming frame size enforced on any sync stream.
pub const MAX_FRAME: usize = 256 * 1024 * 1024;

/// Default initial per-stream frame size cap until increased via `set_stream_max_frame`.
const DEFAULT_INITIAL_MAX_FRAME: usize = 64 * 1024;

const FIRST_PART: usize = 64 * 1024;
const STREAM_QUEUE: usize = 8;
const EVENT_QUEUE: usize = 1024;
const MAX_INCOMING_CONNECTIONS: usize = 32;
const MAX_CONCURRENT_STREAMS: u32 = 16;
const RECEIVE_WINDOW: u32 = 4 * 1024 * 1024;
const CLOSE_TIMEOUT: Duration = Duration::from_secs(2);
const OPEN_TIMEOUT: Duration = Duration::from_secs(10);

/// Result of polling for the next event on a [SyncNode].
#[derive(Debug)]
pub enum PollResult {
    Event(Vec<u8>),
    Timeout,
    Closed,
}

struct NodeIncomingSlot(Arc<AtomicUsize>);

impl Drop for NodeIncomingSlot {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

struct NodeConnection {
    connection: Connection,
    acceptor: AbortHandle,
    _slot: Option<NodeIncomingSlot>,
    paths: Mutex<HashMap<PathId, (bool, u64, u64)>>,
}

struct NodeStream {
    outgoing: Mutex<Option<mpsc::Sender<Vec<u8>>>>,
    max_frame: Arc<AtomicUsize>,
    reader: AbortHandle,
    writer: AbortHandle,
}

struct NodeState {
    runtime: Option<Runtime>,
    endpoint: Option<Endpoint>,
    alpn: Vec<u8>,
    relays: bool,
    local_lookup: Option<MemoryLookup>,
    mls: Mutex<MlsEngine>,
    blobs: Arc<BlobStore>,
    initial_max_frame: usize,
    connections: Mutex<HashMap<u64, Arc<NodeConnection>>>,
    streams: Mutex<HashMap<u64, Arc<NodeStream>>>,
    accept_task: Mutex<Option<AbortHandle>>,
    events_tx: mpsc::Sender<NodeEventRaw>,
    events_rx: tokio::sync::Mutex<mpsc::Receiver<NodeEventRaw>>,
    closed: AtomicBool,
    close_notify: Arc<Notify>,
}

impl Drop for NodeState {
    fn drop(&mut self) {
        // Guaranteed not to run on a Tokio runtime thread because tasks only hold Weak<NodeState>.
        if let Some(runtime) = self.runtime.take() {
            runtime.shutdown_background();
        }
    }
}

impl NodeState {
    fn runtime(&self) -> &Runtime {
        self.runtime.as_ref().expect("node runtime")
    }
}

static NODES: LazyLock<Mutex<HashMap<u64, Arc<NodeState>>>> = LazyLock::new(|| Mutex::new(HashMap::new()));
static NEXT_NODE_ID: AtomicU64 = AtomicU64::new(1);
static NEXT_RESOURCE_ID: AtomicU64 = AtomicU64::new(1);

fn next_resource_id() -> u64 {
    NEXT_RESOURCE_ID.fetch_add(1, Ordering::Relaxed)
}

fn node(id: u64) -> Option<Arc<NodeState>> {
    NODES.lock().unwrap().get(&id).cloned()
}

fn relay_mode(relays: &str, token: &str) -> Result<RelayMode, String> {
    let words: Vec<&str> = relays.split_whitespace().collect();
    if words.is_empty() {
        return Ok(RelayMode::Disabled);
    }
    if words == ["n0"] {
        return Ok(RelayMode::Default);
    }
    let urls = words
        .iter()
        .map(|word| word.parse::<RelayUrl>().map_err(|e| format!("relay {word}: {e}")))
        .collect::<Result<Vec<_>, _>>()?;
    let mut map = RelayMap::from_iter(urls);
    if !token.is_empty() {
        map = map.with_auth_token(token);
    }
    Ok(RelayMode::Custom(map))
}

async fn read_frame(recv: &mut RecvStream, length: usize) -> Option<Vec<u8>> {
    let mut frame = vec![0u8; length.min(FIRST_PART)];
    let mut read = 0;
    loop {
        recv.read_exact(&mut frame[read..]).await.ok()?;
        read = frame.len();
        if read == length {
            return Some(frame);
        }
        frame.resize(length.min(read * 2), 0);
    }
}

fn register_stream(node: &Arc<NodeState>, mut send: SendStream, mut recv: RecvStream) -> u64 {
    let stream_id = next_resource_id();
    let max_frame = Arc::new(AtomicUsize::new(node.initial_max_frame));
    let (outgoing_tx, mut outgoing_rx) = mpsc::channel::<Vec<u8>>(STREAM_QUEUE);

    let weak_writer = Arc::downgrade(node);
    let writer = node.runtime().spawn(async move {
        while let Some(frame) = outgoing_rx.recv().await {
            let length = (frame.len() as u32).to_be_bytes();
            if send.write_all(&length).await.is_err() || send.write_all(&frame).await.is_err() {
                if let Some(state) = weak_writer.upgrade() {
                    state.streams.lock().unwrap().remove(&stream_id);
                    let _ = state.events_tx.send(NodeEventRaw::stream_closed(stream_id)).await;
                }
                return;
            }
        }
        let _ = send.finish();
    });

    let max_frame_reader = max_frame.clone();
    let weak_reader = Arc::downgrade(node);
    let events_tx = node.events_tx.clone();
    let reader = node.runtime().spawn(async move {
        loop {
            let mut len_buf = [0u8; 4];
            if recv.read_exact(&mut len_buf).await.is_err() {
                break;
            }
            let length = u32::from_be_bytes(len_buf) as usize;
            let allowed = max_frame_reader.load(Ordering::Acquire).min(MAX_FRAME);
            if length > allowed {
                let _ = events_tx.send(NodeEventRaw::stream_error(stream_id, format!("a frame of {length} bytes exceeds limit {allowed}"))).await;
                if let Some(state) = weak_reader.upgrade() {
                    state.streams.lock().unwrap().remove(&stream_id);
                }
                return;
            }
            let Some(frame) = read_frame(&mut recv, length).await else {
                break;
            };
            if events_tx.send(NodeEventRaw::frame(stream_id, frame)).await.is_err() {
                break;
            }
        }
        if let Some(state) = weak_reader.upgrade() {
            state.streams.lock().unwrap().remove(&stream_id);
            let _ = state.events_tx.send(NodeEventRaw::stream_closed(stream_id)).await;
        }
    });

    let entry = Arc::new(NodeStream {
        outgoing: Mutex::new(Some(outgoing_tx)),
        max_frame,
        reader: reader.abort_handle(),
        writer: writer.abort_handle(),
    });
    node.streams.lock().unwrap().insert(stream_id, entry);
    stream_id
}

fn register_connection(node: &Arc<NodeState>, connection: Connection, slot: Option<NodeIncomingSlot>) -> u64 {
    let conn_id = next_resource_id();
    let source = connection.clone();
    let weak_node: Weak<NodeState> = Arc::downgrade(node);
    let acceptor = node.runtime().spawn(async move {
        loop {
            match source.accept_bi().await {
                Ok((send, recv)) => {
                    let Some(state) = weak_node.upgrade() else { break };
                    let stream_id = register_stream(&state, send, recv);
                    let _ = state.events_tx.send(NodeEventRaw::incoming_stream(conn_id, stream_id)).await;
                }
                Err(_) => break,
            }
        }
        if let Some(state) = weak_node.upgrade() {
            state.connections.lock().unwrap().remove(&conn_id);
            let _ = state.events_tx.send(NodeEventRaw::connection_closed(conn_id)).await;
        }
    });
    let entry = Arc::new(NodeConnection {
        connection,
        acceptor: acceptor.abort_handle(),
        _slot: slot,
        paths: Mutex::new(HashMap::new()),
    });
    node.connections.lock().unwrap().insert(conn_id, entry);
    conn_id
}

fn create_inner(config_cbor: &[u8]) -> Result<(u64, String), String> {
    let config: NodeConfig = cbor::decode_bounded(config_cbor, MAX_CONTROL_DEPTH)?;
    let initial_max_frame = config
        .initial_max_frame
        .and_then(|v| usize::try_from(v).ok())
        .filter(|&v| v > 0)
        .unwrap_or(DEFAULT_INITIAL_MAX_FRAME);
    let mls = MlsEngine::open(config.mls_db_path.as_deref(), config.credential_identity.into_vec())?;
    let blobs = Arc::new(BlobStore::new(config.blob_dir.map(PathBuf::from))?);
    let (events_tx, events_rx) = mpsc::channel(EVENT_QUEUE);

    if config.alpn.is_empty() {
        let state = Arc::new(NodeState {
            runtime: None,
            endpoint: None,
            alpn: Vec::new(),
            relays: false,
            local_lookup: None,
            mls: Mutex::new(mls),
            blobs,
            initial_max_frame,
            connections: Mutex::new(HashMap::new()),
            streams: Mutex::new(HashMap::new()),
            accept_task: Mutex::new(None),
            events_tx,
            events_rx: tokio::sync::Mutex::new(events_rx),
            closed: AtomicBool::new(false),
            close_notify: Arc::new(Notify::new()),
        });
        let node_id = NEXT_NODE_ID.fetch_add(1, Ordering::Relaxed);
        NODES.lock().unwrap().insert(node_id, state);
        return Ok((node_id, String::new()));
    }

    let key: [u8; 32] = config
        .secret_key
        .as_ref()
        .try_into()
        .map_err(|_| "a secret key of 32 bytes".to_string())?;
    let mode = relay_mode(&config.relays, &config.token)?;
    let has_relays = !matches!(mode, RelayMode::Disabled);

    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .thread_name("pb-sync")
        .enable_all()
        .build()
        .map_err(|e| format!("runtime: {e}"))?;

    let local_lookup = MemoryLookup::new();
    let transport = QuicTransportConfig::builder()
        .receive_window(VarInt::from_u32(RECEIVE_WINDOW))
        .max_concurrent_bidi_streams(VarInt::from_u32(MAX_CONCURRENT_STREAMS))
        .max_concurrent_uni_streams(VarInt::from_u32(0))
        .build();

    let endpoint = runtime
        .block_on(
            Endpoint::builder(presets::Minimal)
                .secret_key(SecretKey::from_bytes(&key))
                .alpns(vec![config.alpn.as_bytes().to_vec(), blobs::BLOB_ALPN.to_vec()])
                .relay_mode(mode)
                .address_lookup(local_lookup.clone())
                .transport_config(transport)
                .bind(),
        )
        .map_err(|e| format!("bind: {e}"))?;

    let endpoint_id = endpoint.id().to_string();

    let state = Arc::new(NodeState {
        runtime: Some(runtime),
        endpoint: Some(endpoint.clone()),
        alpn: config.alpn.into_bytes(),
        relays: has_relays,
        local_lookup: Some(local_lookup),
        mls: Mutex::new(mls),
        blobs,
        initial_max_frame,
        connections: Mutex::new(HashMap::new()),
        streams: Mutex::new(HashMap::new()),
        accept_task: Mutex::new(None),
        events_tx,
        events_rx: tokio::sync::Mutex::new(events_rx),
        closed: AtomicBool::new(false),
        close_notify: Arc::new(Notify::new()),
    });

    let weak_accept = Arc::downgrade(&state);
    let incoming_count = Arc::new(AtomicUsize::new(0));
    let listener = endpoint;
    let accept_task = state.runtime().spawn(async move {
        while let Some(incoming) = listener.accept().await {
            let weak_conn = weak_accept.clone();
            let count = incoming_count.clone();
            tokio::spawn(async move {
                let Ok(connection) = incoming.await else { return };
                if count.fetch_add(1, Ordering::AcqRel) >= MAX_INCOMING_CONNECTIONS {
                    count.fetch_sub(1, Ordering::AcqRel);
                    connection.close(1u32.into(), b"too many connections");
                    return;
                }
                let Some(state) = weak_conn.upgrade() else {
                    count.fetch_sub(1, Ordering::AcqRel);
                    return;
                };
                if state.closed.load(Ordering::Acquire) {
                    count.fetch_sub(1, Ordering::AcqRel);
                    connection.close(0u32.into(), b"closed");
                    return;
                }
                if connection.alpn() == blobs::BLOB_ALPN {
                    let _slot = NodeIncomingSlot(count);
                    blobs::serve_connection(connection, state.blobs.clone()).await;
                    return;
                }
                let remote_id = connection.remote_id().to_string();
                let conn_id = register_connection(&state, connection, Some(NodeIncomingSlot(count)));
                let _ = state.events_tx.send(NodeEventRaw::incoming_connection(conn_id, remote_id)).await;
            });
        }
    });
    *state.accept_task.lock().unwrap() = Some(accept_task.abort_handle());

    let node_id = NEXT_NODE_ID.fetch_add(1, Ordering::Relaxed);
    NODES.lock().unwrap().insert(node_id, state);
    Ok((node_id, endpoint_id))
}

/// Creates a unified [SyncNode] from [config_cbor] and returns an encoded [NodeCreateReply].
pub fn create(config_cbor: &[u8]) -> Vec<u8> {
    let reply = match create_inner(config_cbor) {
        Ok((id, endpoint_id)) => NodeCreateReply::ok(id, endpoint_id),
        Err(msg) => NodeCreateReply::err(msg),
    };
    cbor::encode(&reply).unwrap_or_default()
}

fn require_field<T>(opt: Option<T>, name: &str) -> Result<T, String> {
    opt.ok_or_else(|| format!("missing field: {name}"))
}

fn run_command(state: &Arc<NodeState>, cmd: CommandRaw) -> Result<CommandReplyRaw, String> {
    if state.closed.load(Ordering::Acquire) {
        return Err("node closed".into());
    }
    let require_endpoint = || state.endpoint.as_ref().ok_or_else(|| "transport disabled on mls-only node".to_string());
    match cmd.t.as_str() {
        "get_id" => {
            let endpoint = require_endpoint()?;
            Ok(CommandReplyRaw { text: Some(endpoint.id().to_string()), ..CommandReplyRaw::ok_empty() })
        }
        "get_address" => {
            let endpoint = require_endpoint()?;
            let timeout_ms = cmd.timeout_ms.unwrap_or(5_000).max(0) as u64;
            if state.relays {
                let _ = state.runtime().block_on(async {
                    tokio::time::timeout(Duration::from_millis(timeout_ms), endpoint.online()).await
                });
            }
            let bound = endpoint.bound_sockets();
            let bound_port = bound
                .iter()
                .find(|a| a.is_ipv4())
                .or_else(|| bound.first())
                .map(|a| a.port() as u64);
            Ok(CommandReplyRaw {
                id: bound_port,
                text: Some(address::format(&endpoint.addr())),
                ..CommandReplyRaw::ok_empty()
            })
        }
        "network_change" => {
            let endpoint = require_endpoint()?;
            state.runtime().block_on(async { endpoint.network_change().await });
            Ok(CommandReplyRaw::ok_empty())
        }
        "add_local_peer" => {
            let lookup = state.local_lookup.as_ref().ok_or_else(|| "transport disabled on mls-only node".to_string())?;
            let text = require_field(cmd.address, "address")?;
            let addr = address::parse(&text).ok_or_else(|| format!("not an address: {text}"))?;
            // Replace previous socket addresses so a peer restarting on a new port never keeps stale ports.
            lookup.set_endpoint_info(addr);
            Ok(CommandReplyRaw::ok_empty())
        }
        "remove_local_peer" => {
            let lookup = state.local_lookup.as_ref().ok_or_else(|| "transport disabled on mls-only node".to_string())?;
            let text = require_field(cmd.peer_id, "peer_id")?;
            let id = EndpointId::from_str(&text).map_err(|e| format!("not a peer id: {e}"))?;
            lookup.remove_endpoint_info(id);
            Ok(CommandReplyRaw::ok_empty())
        }
        "dial" => {
            let endpoint = require_endpoint()?;
            let text = require_field(cmd.address, "address")?;
            let addr = address::parse(&text).ok_or_else(|| format!("not an address: {text}"))?;
            let alpn = cmd.alpn.map(String::into_bytes).unwrap_or_else(|| state.alpn.clone());
            let timeout = Duration::from_millis(cmd.timeout_ms.unwrap_or(15_000).max(0) as u64);
            let conn = state
                .runtime()
                .block_on(async { tokio::time::timeout(timeout, endpoint.connect(addr, &alpn)).await })
                .map_err(|_| "connect timeout".to_string())?
                .map_err(|e| format!("connect: {e}"))?;
            let remote_id = conn.remote_id().to_string();
            let conn_id = register_connection(state, conn, None);
            Ok(CommandReplyRaw { id: Some(conn_id), text: Some(remote_id), ..CommandReplyRaw::ok_empty() })
        }
        "open_stream" => {
            let _ = require_endpoint()?;
            let conn_id = require_field(cmd.conn_id, "conn_id")?;
            let conn = state
                .connections
                .lock()
                .unwrap()
                .get(&conn_id)
                .cloned()
                .ok_or_else(|| "unknown connection".to_string())?;
            let (send, recv) = state
                .runtime()
                .block_on(async { tokio::time::timeout(OPEN_TIMEOUT, conn.connection.open_bi()).await })
                .map_err(|_| "open stream timeout".to_string())?
                .map_err(|e| format!("open stream: {e}"))?;
            let stream_id = register_stream(state, send, recv);
            Ok(CommandReplyRaw { id: Some(stream_id), ..CommandReplyRaw::ok_empty() })
        }
        "send_frame" => {
            let _ = require_endpoint()?;
            let stream_id = require_field(cmd.stream_id, "stream_id")?;
            let frame = require_field(cmd.frame, "frame")?.into_vec();
            if frame.len() > MAX_FRAME {
                return Err(format!("frame of {} bytes exceeds MAX_FRAME", frame.len()));
            }
            let stream = state
                .streams
                .lock()
                .unwrap()
                .get(&stream_id)
                .cloned()
                .ok_or_else(|| "unknown stream".to_string())?;
            let outgoing = stream
                .outgoing
                .lock()
                .unwrap()
                .clone()
                .ok_or_else(|| "stream closed".to_string())?;
            let timeout = Duration::from_millis(cmd.timeout_ms.unwrap_or(5_000).max(0) as u64);
            state
                .runtime()
                .block_on(async { tokio::time::timeout(timeout, outgoing.send(frame)).await })
                .map_err(|_| "send timeout".to_string())?
                .map_err(|_| "stream closed".to_string())?;
            Ok(CommandReplyRaw::ok_empty())
        }
        "set_stream_max_frame" => {
            let _ = require_endpoint()?;
            let stream_id = require_field(cmd.stream_id, "stream_id")?;
            let max_size = require_field(cmd.max_size, "max_size")? as usize;
            let stream = state
                .streams
                .lock()
                .unwrap()
                .get(&stream_id)
                .cloned()
                .ok_or_else(|| "unknown stream".to_string())?;
            stream.max_frame.store(max_size, Ordering::Release);
            Ok(CommandReplyRaw::ok_empty())
        }
        "close_stream" => {
            let _ = require_endpoint()?;
            let stream_id = require_field(cmd.stream_id, "stream_id")?;
            if let Some(stream) = state.streams.lock().unwrap().remove(&stream_id) {
                // Dropping outgoing lets the writer flush already-queued frames and finish cleanly;
                // abort the reader immediately so no more frames are delivered.
                stream.outgoing.lock().unwrap().take();
                stream.reader.abort();
            }
            Ok(CommandReplyRaw::ok_empty())
        }
        "close_connection" => {
            let _ = require_endpoint()?;
            let conn_id = require_field(cmd.conn_id, "conn_id")?;
            if let Some(conn) = state.connections.lock().unwrap().remove(&conn_id) {
                conn.acceptor.abort();
                conn.connection.close(0u32.into(), b"closed");
            }
            Ok(CommandReplyRaw::ok_empty())
        }
        "connection_stats" => {
            let _ = require_endpoint()?;
            let conn_id = require_field(cmd.conn_id, "conn_id")?;
            let conn = state
                .connections
                .lock()
                .unwrap()
                .get(&conn_id)
                .cloned()
                .ok_or_else(|| "unknown connection".to_string())?;
            let mut seen = conn.paths.lock().unwrap();
            let mut path_kind = 0i32;
            let mut rtt_ms = 0i64;
            for path in conn.connection.paths().iter() {
                let stats = path.stats();
                seen.insert(path.id(), (path.is_relay(), stats.udp_tx.bytes, stats.udp_rx.bytes));
                if path.is_selected() {
                    path_kind = if path.is_relay() { 2 } else { 1 };
                    rtt_ms = stats.rtt.as_millis() as i64;
                }
            }
            let (mut relay_sent, mut relay_received, mut direct_sent, mut direct_received) = (0, 0, 0, 0);
            for (relay, sent, received) in seen.values() {
                if *relay {
                    relay_sent += sent;
                    relay_received += received;
                } else {
                    direct_sent += sent;
                    direct_received += received;
                }
            }
            Ok(CommandReplyRaw {
                relay_sent: Some(relay_sent),
                relay_received: Some(relay_received),
                direct_sent: Some(direct_sent),
                direct_received: Some(direct_received),
                rtt_ms: Some(rtt_ms),
                path_kind: Some(path_kind),
                ..CommandReplyRaw::ok_empty()
            })
        }
        "mls_create_group" => {
            let group_id = require_field(cmd.group_id, "group_id")?;
            let extension = cmd.extension.unwrap_or_default();
            let summary = state.mls.lock().unwrap().create_group(&group_id, &extension)?;
            Ok(CommandReplyRaw::from_group(summary))
        }
        "mls_key_package" => {
            let kp = state.mls.lock().unwrap().generate_key_package()?;
            Ok(CommandReplyRaw { bytes: Some(ByteBuf::from(kp)), ..CommandReplyRaw::ok_empty() })
        }
        "mls_add_member" => {
            let group_id = require_field(cmd.group_id, "group_id")?;
            let key_package = require_field(cmd.key_package, "key_package")?;
            let res = state
                .mls
                .lock()
                .unwrap()
                .add_member(&group_id, &key_package, cmd.extension.as_deref().map(Vec::as_slice))?;
            let mut reply = CommandReplyRaw::from_group(res.summary);
            reply.commit = Some(ByteBuf::from(res.commit));
            reply.welcome = Some(ByteBuf::from(res.welcome));
            Ok(reply)
        }
        "mls_remove_member" => {
            let group_id = require_field(cmd.group_id, "group_id")?;
            let member_identity = require_field(cmd.member_identity, "member_identity")?;
            let res = state
                .mls
                .lock()
                .unwrap()
                .remove_member(&group_id, &member_identity, cmd.extension.as_deref().map(Vec::as_slice))?;
            let mut reply = CommandReplyRaw::from_group(res.summary);
            reply.commit = Some(ByteBuf::from(res.commit));
            Ok(reply)
        }
        "mls_update_extension" => {
            let group_id = require_field(cmd.group_id, "group_id")?;
            let extension = require_field(cmd.extension, "extension")?;
            let res = state.mls.lock().unwrap().update_extension(&group_id, &extension)?;
            let mut reply = CommandReplyRaw::from_group(res.summary);
            reply.commit = Some(ByteBuf::from(res.commit));
            Ok(reply)
        }
        "mls_join_welcome" => {
            let welcome = require_field(cmd.welcome, "welcome")?;
            let summary = state.mls.lock().unwrap().join_from_welcome(&welcome)?;
            Ok(CommandReplyRaw::from_group(summary))
        }
        "mls_encrypt" => {
            let group_id = require_field(cmd.group_id, "group_id")?;
            let plaintext = require_field(cmd.plaintext, "plaintext")?;
            let cipher = state.mls.lock().unwrap().encrypt_application(&group_id, &plaintext)?;
            Ok(CommandReplyRaw { bytes: Some(ByteBuf::from(cipher)), ..CommandReplyRaw::ok_empty() })
        }
        "mls_process" => {
            let group_id = require_field(cmd.group_id, "group_id")?;
            let message = require_field(cmd.message, "message")?;
            match state.mls.lock().unwrap().process_message(&group_id, &message, cmd.expected_committer.as_deref().map(Vec::as_slice))? {
                ProcessedResult::Application { sender_identity, sender_key, epoch, plaintext } => Ok(CommandReplyRaw {
                    kind: Some("application".into()),
                    sender_identity: Some(ByteBuf::from(sender_identity)),
                    sender_key: Some(ByteBuf::from(sender_key)),
                    epoch: Some(epoch),
                    bytes: Some(ByteBuf::from(plaintext)),
                    ..CommandReplyRaw::ok_empty()
                }),
                ProcessedResult::Commit { summary, self_removed } => {
                    let mut reply = CommandReplyRaw::from_group(summary);
                    reply.kind = Some("commit".into());
                    reply.self_removed = Some(self_removed);
                    Ok(reply)
                }
                ProcessedResult::IgnoredOwnMessage => Ok(CommandReplyRaw {
                    kind: Some("ignored".into()),
                    ..CommandReplyRaw::ok_empty()
                }),
            }
        }
        "mls_export_secret" => {
            let group_id = require_field(cmd.group_id, "group_id")?;
            let label = require_field(cmd.label, "label")?;
            let context = cmd.context.unwrap_or_default();
            let len = cmd.len.unwrap_or(32) as usize;
            let secret = state.mls.lock().unwrap().export_secret(&group_id, &label, &context, len)?;
            Ok(CommandReplyRaw { bytes: Some(ByteBuf::from(secret)), ..CommandReplyRaw::ok_empty() })
        }
        "mls_group_info" => {
            let group_id = require_field(cmd.group_id, "group_id")?;
            match state.mls.lock().unwrap().group_info(&group_id)? {
                Some(summary) => Ok(CommandReplyRaw::from_group(summary)),
                None => Err("unknown mls group".into()),
            }
        }
        "mls_delete_group" => {
            let group_id = require_field(cmd.group_id, "group_id")?;
            state.mls.lock().unwrap().delete_group(&group_id)?;
            Ok(CommandReplyRaw::ok_empty())
        }
        "blob_hash" => {
            let data = cmd.frame.or(cmd.plaintext).ok_or_else(|| "missing field: frame".to_string())?;
            Ok(CommandReplyRaw {
                text: Some(BlobStore::hash_bytes(&data)),
                ..CommandReplyRaw::ok_empty()
            })
        }
        "blob_put" => {
            let data = cmd.frame.or(cmd.plaintext).ok_or_else(|| "missing field: frame".to_string())?;
            let (hash, len) = state.blobs.put(&data)?;
            Ok(CommandReplyRaw {
                text: Some(hash),
                id: Some(len),
                ..CommandReplyRaw::ok_empty()
            })
        }
        "blob_has" => {
            let hash = require_field(cmd.label, "label")?;
            Ok(CommandReplyRaw {
                active: Some(state.blobs.has(&hash)),
                ..CommandReplyRaw::ok_empty()
            })
        }
        "blob_get" => {
            let hash = require_field(cmd.label, "label")?;
            match state.blobs.get(&hash)? {
                Some(data) => Ok(CommandReplyRaw {
                    bytes: Some(ByteBuf::from(data)),
                    active: Some(true),
                    ..CommandReplyRaw::ok_empty()
                }),
                None => Ok(CommandReplyRaw {
                    active: Some(false),
                    ..CommandReplyRaw::ok_empty()
                }),
            }
        }
        "blob_fetch" => {
            let endpoint = require_endpoint()?;
            let addr_text = require_field(cmd.address, "address")?;
            let hash = require_field(cmd.label, "label")?;
            let addr = address::parse(&addr_text).ok_or_else(|| format!("not an address: {addr_text}"))?;
            let timeout = Duration::from_millis(cmd.timeout_ms.unwrap_or(15_000).max(0) as u64);
            let data = state
                .runtime()
                .block_on(blobs::fetch_blob(endpoint, addr, &hash, &state.blobs, timeout))?;
            let len = data.len() as u64;
            Ok(CommandReplyRaw {
                text: Some(hash),
                bytes: Some(ByteBuf::from(data)),
                id: Some(len),
                ..CommandReplyRaw::ok_empty()
            })
        }
        other => Err(format!("unknown command: {other}")),
    }
}

/// Executes one CBOR command on [node_id] and returns an encoded [CommandReplyRaw].
pub fn send_command(node_id: u64, cmd_cbor: &[u8]) -> Vec<u8> {
    let reply = match node(node_id) {
        None => CommandReplyRaw::err("unknown or closed node"),
        Some(state) => match cbor::decode_bounded::<CommandRaw>(cmd_cbor, MAX_CONTROL_DEPTH) {
            Ok(cmd) => match run_command(&state, cmd) {
                Ok(r) => r,
                Err(msg) => CommandReplyRaw::err(msg),
            },
            Err(e) => CommandReplyRaw::err(e),
        },
    };
    cbor::encode(&reply).unwrap_or_default()
}

/// Polls for the next event on [node_id], waking immediately on incoming events or [destroy].
pub fn poll_event(node_id: u64, timeout_ms: i64) -> PollResult {
    let Some(state) = node(node_id) else {
        return PollResult::Closed;
    };
    let Some(runtime) = state.runtime.as_ref() else {
        return PollResult::Closed;
    };
    let timeout = Duration::from_millis(timeout_ms.max(0) as u64);
    runtime.block_on(async {
        let deadline = tokio::time::Instant::now() + timeout;
        let mut rx = state.events_rx.lock().await;
        loop {
            if let Ok(event) = rx.try_recv() {
                return match cbor::encode(&event) {
                    Ok(bytes) => PollResult::Event(bytes),
                    Err(_) => PollResult::Closed,
                };
            }
            if state.closed.load(Ordering::Acquire) {
                return PollResult::Closed;
            }
            let notified = state.close_notify.notified();
            tokio::pin!(notified);
            tokio::select! {
                _ = tokio::time::sleep_until(deadline) => return PollResult::Timeout,
                _ = &mut notified => return PollResult::Closed,
                ev = rx.recv() => match ev {
                    Some(event) => match cbor::encode(&event) {
                        Ok(bytes) => return PollResult::Event(bytes),
                        Err(_) => return PollResult::Closed,
                    },
                    None => return PollResult::Closed,
                }
            }
        }
    })
}

/// Destroys [node_id], waking any blocked [poll_event] immediately and closing the endpoint cleanly.
pub fn destroy(node_id: u64) {
    let Some(state) = NODES.lock().unwrap().remove(&node_id) else {
        return;
    };
    state.closed.store(true, Ordering::Release);
    state.close_notify.notify_waiters();
    if let Some(handle) = state.accept_task.lock().unwrap().take() {
        handle.abort();
    }
    let streams: Vec<_> = state.streams.lock().unwrap().drain().map(|(_, s)| s).collect();
    for stream in streams {
        stream.outgoing.lock().unwrap().take();
        stream.reader.abort();
        stream.writer.abort();
    }
    let connections: Vec<_> = state.connections.lock().unwrap().drain().map(|(_, c)| c).collect();
    for conn in &connections {
        conn.acceptor.abort();
        conn.connection.close(0u32.into(), b"closed");
    }
    if let (Some(endpoint), Some(_)) = (state.endpoint.as_ref(), state.runtime.as_ref()) {
        let endpoint = endpoint.clone();
        std::thread::spawn(move || {
            let _ = state
                .runtime()
                .block_on(async { tokio::time::timeout(CLOSE_TIMEOUT, endpoint.close()).await });
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_config() -> Vec<u8> {
        let config = NodeConfig {
            secret_key: ByteBuf::from(SecretKey::generate().to_bytes().to_vec()),
            relays: String::new(),
            token: String::new(),
            alpn: "pageboard-test".into(),
            mls_db_path: None,
            credential_identity: ByteBuf::from(b"test-device".to_vec()),
            initial_max_frame: Some(64 * 1024),
            blob_dir: None,
        };
        cbor::encode(&config).unwrap()
    }

    #[test]
    fn get_address_returns_bound_port_and_add_local_peer_overwrites_previous_port() {
        let create_reply: NodeCreateReply = cbor::decode_bounded(&create(&test_config()), MAX_CONTROL_DEPTH).unwrap();
        assert!(create_reply.ok);
        let node_id = create_reply.node.unwrap();

        let addr_reply: CommandReplyRaw = cbor::decode_bounded(
            &send_command(
                node_id,
                &cbor::encode(&CommandRaw { t: "get_address".into(), timeout_ms: Some(0), ..Default::default() }).unwrap(),
            ),
            MAX_CONTROL_DEPTH,
        )
        .unwrap();
        assert!(addr_reply.ok);
        assert!(addr_reply.id.unwrap_or(0) > 0, "expected non-zero bound UDP port");

        let peer = SecretKey::generate().public();
        let first_cmd = CommandRaw {
            t: "add_local_peer".into(),
            address: Some(format!("{peer} 127.0.0.1:41001")),
            ..Default::default()
        };
        let first_reply: CommandReplyRaw = cbor::decode_bounded(
            &send_command(node_id, &cbor::encode(&first_cmd).unwrap()),
            MAX_CONTROL_DEPTH,
        )
        .unwrap();
        assert!(first_reply.ok);

        let second_cmd = CommandRaw {
            t: "add_local_peer".into(),
            address: Some(format!("{peer} 127.0.0.1:41002")),
            ..Default::default()
        };
        let second_reply: CommandReplyRaw = cbor::decode_bounded(
            &send_command(node_id, &cbor::encode(&second_cmd).unwrap()),
            MAX_CONTROL_DEPTH,
        )
        .unwrap();
        assert!(second_reply.ok);

        let state = node(node_id).unwrap();
        let stored = state.local_lookup.as_ref().unwrap().get_endpoint_info(peer).unwrap();
        let ips: Vec<String> = stored.data.ip_addrs().map(|a| a.to_string()).collect();
        assert_eq!(ips, vec!["127.0.0.1:41002".to_string()]);
        drop(state);

        destroy(node_id);
    }
}
