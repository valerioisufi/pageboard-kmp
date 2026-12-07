//! Flat CBOR command, reply, and event envelopes exchanged across the 5-function FFI boundary.
//!
//! Designed for wire compatibility between Rust (`serde` + `ciborium`) and Kotlin
//! (`kotlinx.serialization.cbor` with `@ByteString` for binary payloads).

use serde::{Deserialize, Serialize};
use serde_bytes::ByteBuf;

use crate::mls::{GroupMemberInfo, GroupSummary};

/// Configuration CBOR passed to `pb_sync_node_create` / `SyncNativeJni.nodeCreate`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NodeConfig {
    pub secret_key: ByteBuf,
    pub relays: String,
    pub token: String,
    pub alpn: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mls_db_path: Option<String>,
    pub credential_identity: ByteBuf,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub initial_max_frame: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub blob_dir: Option<String>,
}

/// Reply CBOR returned by `pb_sync_node_create` / `SyncNativeJni.nodeCreate`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NodeCreateReply {
    pub ok: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub node: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub endpoint_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl NodeCreateReply {
    pub fn ok(node: u64, endpoint_id: String) -> Self {
        Self { ok: true, node: Some(node), endpoint_id: Some(endpoint_id), error: None }
    }

    pub fn err(message: impl Into<String>) -> Self {
        Self { ok: false, node: None, endpoint_id: None, error: Some(message.into()) }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MemberCbor {
    pub identity: ByteBuf,
    pub signature_key: ByteBuf,
}

impl From<GroupMemberInfo> for MemberCbor {
    fn from(info: GroupMemberInfo) -> Self {
        Self {
            identity: ByteBuf::from(info.identity),
            signature_key: ByteBuf::from(info.signature_key),
        }
    }
}

/// Flat CBOR command payload passed to `pb_sync_send_command`.
#[derive(Debug, Default, Clone, Serialize, Deserialize)]
pub struct CommandRaw {
    pub t: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub timeout_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub address: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub peer_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub alpn: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub conn_id: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stream_id: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub frame: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max_size: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub group_id: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub extension: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub key_package: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub member_identity: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub welcome: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub plaintext: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub message: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub expected_committer: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub context: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub len: Option<u64>,
}

/// Flat CBOR command reply returned by `pb_sync_send_command`.
#[derive(Debug, Default, Clone, Serialize, Deserialize)]
pub struct CommandReplyRaw {
    pub ok: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub text: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub bytes: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub commit: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub welcome: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub epoch: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub extension: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub members: Option<Vec<MemberCbor>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub active: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sender_identity: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sender_key: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub self_removed: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub relay_sent: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub relay_received: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub direct_sent: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub direct_received: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rtt_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub path_kind: Option<i32>,
}

impl CommandReplyRaw {
    pub fn ok_empty() -> Self {
        Self { ok: true, ..Default::default() }
    }

    pub fn err(message: impl Into<String>) -> Self {
        Self { ok: false, error: Some(message.into()), ..Default::default() }
    }

    pub fn from_group(summary: GroupSummary) -> Self {
        Self {
            ok: true,
            bytes: Some(ByteBuf::from(summary.group_id)),
            epoch: Some(summary.epoch),
            extension: Some(ByteBuf::from(summary.extension)),
            members: Some(summary.members.into_iter().map(MemberCbor::from).collect()),
            active: Some(summary.active),
            ..Default::default()
        }
    }
}

/// Flat CBOR event emitted by `pb_sync_poll_event`.
#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NodeEventRaw {
    pub t: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub conn_id: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stream_id: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub remote_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub bytes: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
}

impl NodeEventRaw {
    pub fn incoming_connection(conn_id: u64, remote_id: String) -> Self {
        Self { t: "incoming_connection".into(), conn_id: Some(conn_id), remote_id: Some(remote_id), ..Default::default() }
    }

    pub fn incoming_stream(conn_id: u64, stream_id: u64) -> Self {
        Self { t: "incoming_stream".into(), conn_id: Some(conn_id), stream_id: Some(stream_id), ..Default::default() }
    }

    pub fn frame(stream_id: u64, bytes: Vec<u8>) -> Self {
        Self { t: "frame".into(), stream_id: Some(stream_id), bytes: Some(ByteBuf::from(bytes)), ..Default::default() }
    }

    pub fn stream_error(stream_id: u64, reason: impl Into<String>) -> Self {
        Self { t: "stream_error".into(), stream_id: Some(stream_id), reason: Some(reason.into()), ..Default::default() }
    }

    pub fn stream_closed(stream_id: u64) -> Self {
        Self { t: "stream_closed".into(), stream_id: Some(stream_id), ..Default::default() }
    }

    pub fn connection_closed(conn_id: u64) -> Self {
        Self { t: "connection_closed".into(), conn_id: Some(conn_id), ..Default::default() }
    }

    pub fn node_closed() -> Self {
        Self { t: "node_closed".into(), ..Default::default() }
    }
}
