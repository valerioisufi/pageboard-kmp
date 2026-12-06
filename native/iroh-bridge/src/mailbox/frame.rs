//! The frames between a device and the store (`pageboard/mailbox/1`, see
//! `docs/plans/store-and-forward-relay.md`, "The protocol between a device and a store"): a CBOR
//! map each, its kind under `t`, its fields in the order `StoreFrame` of `pageboard-sync` writes
//! them, absent when they have no value. The fixtures of `tests/fixtures/mailbox-frames.txt` are
//! read by both sides.

use serde::{Deserialize, Serialize};
use serde_bytes::ByteBuf;

use crate::cbor;

/// Maximum CBOR container depth allowed on an untrusted mailbox frame.
const MAX_FRAME_DEPTH: usize = 8;

/// A record in a frame: its bytes, its position and its slot (in `records` and `put`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Record {
    pub bytes: Vec<u8>,
    pub position: Option<u64>,
    pub slot: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Frame {
    /// The first frame of a session: the token of the store.
    Open { token: String },
    /// Records for the log of a mailbox, or one for a slot.
    Put { capability: Vec<u8>, slot: Option<String>, records: Vec<Record> },
    Stored { positions: Vec<u64> },
    Full,
    Refused { reason: String },
    /// What came after a position, [max] bytes of records at most.
    Fetch { capability: Vec<u8>, after: u64, max: u64 },
    Records { oldest: u64, latest: u64, records: Vec<Record> },
    /// What a reader took.
    Ack { capability: Vec<u8>, reader: Vec<u8>, position: u64 },
    Done,
}

#[derive(Serialize, Deserialize)]
struct RawRecord {
    b: ByteBuf,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    p: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    slot: Option<String>,
}

/// Exact field declaration order matching `StoreFrame` and `tests/fixtures/mailbox-frames.txt`.
#[derive(Default, Serialize, Deserialize)]
struct RawFrame {
    t: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    token: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    cap: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    slot: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    records: Option<Vec<RawRecord>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    positions: Option<Vec<u64>>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    reason: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    after: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    max: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    oldest: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    latest: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    reader: Option<ByteBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    position: Option<u64>,
}

impl From<&Record> for RawRecord {
    fn from(record: &Record) -> Self {
        Self {
            b: ByteBuf::from(record.bytes.clone()),
            p: record.position,
            slot: record.slot.clone(),
        }
    }
}

impl From<RawRecord> for Record {
    fn from(raw: RawRecord) -> Self {
        Self { bytes: raw.b.into_vec(), position: raw.p, slot: raw.slot }
    }
}

impl Frame {
    fn to_raw(&self) -> RawFrame {
        match self {
            Frame::Open { token } => RawFrame { t: "open".into(), token: Some(token.clone()), ..Default::default() },
            Frame::Put { capability, slot, records } => RawFrame {
                t: "put".into(),
                cap: Some(ByteBuf::from(capability.clone())),
                slot: slot.clone(),
                records: Some(records.iter().map(RawRecord::from).collect()),
                ..Default::default()
            },
            Frame::Stored { positions } => RawFrame { t: "stored".into(), positions: Some(positions.clone()), ..Default::default() },
            Frame::Full => RawFrame { t: "full".into(), ..Default::default() },
            Frame::Refused { reason } => RawFrame { t: "refused".into(), reason: Some(reason.clone()), ..Default::default() },
            Frame::Fetch { capability, after, max } => RawFrame {
                t: "fetch".into(),
                cap: Some(ByteBuf::from(capability.clone())),
                after: Some(*after),
                max: Some(*max),
                ..Default::default()
            },
            Frame::Records { oldest, latest, records } => RawFrame {
                t: "records".into(),
                records: Some(records.iter().map(RawRecord::from).collect()),
                oldest: Some(*oldest),
                latest: Some(*latest),
                ..Default::default()
            },
            Frame::Ack { capability, reader, position } => RawFrame {
                t: "ack".into(),
                cap: Some(ByteBuf::from(capability.clone())),
                reader: Some(ByteBuf::from(reader.clone())),
                position: Some(*position),
                ..Default::default()
            },
            Frame::Done => RawFrame { t: "done".into(), ..Default::default() },
        }
    }

    /// The frame as it is sent.
    pub fn encode(&self) -> Vec<u8> {
        cbor::encode(&self.to_raw()).unwrap_or_default()
    }

    /// The frame of [bytes], `None` for anything that is not one (the session is closed then).
    pub fn decode(bytes: &[u8]) -> Option<Frame> {
        let raw: RawFrame = cbor::decode_bounded(bytes, MAX_FRAME_DEPTH).ok()?;
        Some(match raw.t.as_str() {
            "open" => Frame::Open { token: raw.token? },
            "put" => Frame::Put {
                capability: raw.cap?.into_vec(),
                slot: raw.slot,
                records: raw.records?.into_iter().map(Record::from).collect(),
            },
            "stored" => Frame::Stored { positions: raw.positions? },
            "full" => Frame::Full,
            "refused" => Frame::Refused { reason: raw.reason.unwrap_or_default() },
            "fetch" => Frame::Fetch { capability: raw.cap?.into_vec(), after: raw.after?, max: raw.max? },
            "records" => Frame::Records {
                oldest: raw.oldest?,
                latest: raw.latest?,
                records: raw.records?.into_iter().map(Record::from).collect(),
            },
            "ack" => Frame::Ack { capability: raw.cap?.into_vec(), reader: raw.reader?.into_vec(), position: raw.position? },
            "done" => Frame::Done,
            _ => return None,
        })
    }
}

/// The frames of the fixtures shared with `pageboard-sync` (`StoreFormatTest`), by name.
pub fn fixtures() -> Vec<(&'static str, Frame)> {
    let cap = (0u8..32).collect::<Vec<u8>>();
    let slot = "9310c432532701ca59ec6273478adeb1e61f28b58f90dac4a6fb787fafbe3015".to_string();
    vec![
        ("open", Frame::Open { token: "secret".into() }),
        (
            "put",
            Frame::Put {
                capability: cap.clone(),
                slot: None,
                records: vec![Record { bytes: vec![1, 2, 3], position: None, slot: None }, Record { bytes: vec![4], position: None, slot: None }],
            },
        ),
        ("putSlot", Frame::Put { capability: cap.clone(), slot: Some(slot.clone()), records: vec![Record { bytes: vec![5, 6], position: None, slot: None }] }),
        ("stored", Frame::Stored { positions: vec![1, 2, 300] }),
        ("full", Frame::Full),
        ("refused", Frame::Refused { reason: "too many".into() }),
        ("fetch", Frame::Fetch { capability: cap.clone(), after: 41, max: 4 * 1024 * 1024 }),
        (
            "records",
            Frame::Records {
                oldest: 3,
                latest: 70_000,
                records: vec![
                    Record { bytes: vec![7, 8], position: Some(42), slot: None },
                    Record { bytes: vec![9], position: Some(43), slot: Some(slot) },
                ],
            },
        ),
        ("ack", Frame::Ack { capability: cap, reader: (16u8..32).collect(), position: 42 }),
        ("done", Frame::Done),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;

    fn hex(bytes: &[u8]) -> String {
        bytes.iter().map(|b| format!("{b:02x}")).collect()
    }

    fn unhex(text: &str) -> Vec<u8> {
        (0..text.len()).step_by(2).map(|i| u8::from_str_radix(&text[i..i + 2], 16).unwrap()).collect()
    }

    /// The fixtures as recorded, read and written the same as `pageboard-sync` does.
    #[test]
    fn the_frames_have_the_format_of_the_fixtures() {
        let recorded = include_str!("../../tests/fixtures/mailbox-frames.txt");
        let lines: Vec<(&str, &str)> = recorded
            .lines()
            .filter(|l| !l.is_empty() && !l.starts_with('#'))
            .map(|l| l.split_once(' ').unwrap())
            .collect();
        let fixtures = fixtures();
        let written: Vec<String> = fixtures.iter().map(|(name, frame)| format!("{name} {}", hex(&frame.encode()))).collect();
        assert_eq!(lines.len(), fixtures.len(), "the fixtures now:\n{}", written.join("\n"));
        for ((name, frame), (recorded_name, recorded_hex)) in fixtures.iter().zip(lines) {
            assert_eq!(*name, recorded_name);
            assert_eq!(hex(&frame.encode()), recorded_hex, "{name}: the fixtures now:\n{}", written.join("\n"));
            assert_eq!(Frame::decode(&unhex(recorded_hex)).as_ref(), Some(frame), "{name}");
        }
    }

    #[test]
    fn what_is_not_a_frame_is_refused() {
        assert_eq!(Frame::decode(&[]), None);
        assert_eq!(Frame::decode(&cbor::encode(&BTreeMap::from([("t", "open")])).unwrap()), None, "a field missing");
        assert_eq!(Frame::decode(&cbor::encode(&BTreeMap::from([("t", "other")])).unwrap()), None);
        assert_eq!(
            Frame::decode(
                &cbor::encode(&ciborium::Value::Map(vec![
                    (ciborium::Value::Text("t".into()), ciborium::Value::Text("open".into())),
                    (ciborium::Value::Text("token".into()), ciborium::Value::Integer(3.into())),
                ]))
                .unwrap()
            ),
            None,
            "a field of another type"
        );
        // A field of a later version is skipped
        assert_eq!(
            Frame::decode(
                &cbor::encode(&ciborium::Value::Map(vec![
                    (ciborium::Value::Text("t".into()), ciborium::Value::Text("done".into())),
                    (ciborium::Value::Text("later".into()), ciborium::Value::Integer(3.into())),
                ]))
                .unwrap()
            ),
            Some(Frame::Done)
        );
    }
}
