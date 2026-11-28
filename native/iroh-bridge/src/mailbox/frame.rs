//! The frames between a device and the store (`pageboard/mailbox/1`, see
//! `docs/plans/store-and-forward-relay.md`, "The protocol between a device and a store"): a CBOR
//! map each, its kind under `t`, its fields in the order `StoreFrame` of `pageboard-sync` writes
//! them, absent when they have no value. The fixtures of `tests/fixtures/mailbox-frames.txt` are
//! read by both sides.

use super::cbor::{self, Value};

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

/// The fields of a frame, in the order they are written.
#[derive(Default)]
struct Fields {
    t: String,
    token: Option<String>,
    cap: Option<Vec<u8>>,
    slot: Option<String>,
    records: Option<Vec<Record>>,
    positions: Option<Vec<u64>>,
    reason: Option<String>,
    after: Option<u64>,
    max: Option<u64>,
    oldest: Option<u64>,
    latest: Option<u64>,
    reader: Option<Vec<u8>>,
    position: Option<u64>,
}

fn text(key: &str) -> Value {
    Value::Text(key.into())
}

fn record_value(record: &Record) -> Value {
    let mut entries = vec![(text("b"), Value::Bytes(record.bytes.clone()))];
    if let Some(position) = record.position {
        entries.push((text("p"), Value::Unsigned(position)));
    }
    if let Some(slot) = &record.slot {
        entries.push((text("slot"), Value::Text(slot.clone())));
    }
    Value::Map(entries)
}

fn record_of(value: Value) -> Option<Record> {
    let Value::Map(entries) = value else { return None };
    let mut record = Record { bytes: Vec::new(), position: None, slot: None };
    let mut bytes = None;
    for (key, value) in entries {
        let Value::Text(key) = key else { return None };
        match (key.as_str(), value) {
            ("b", Value::Bytes(b)) => bytes = Some(b),
            ("p", Value::Unsigned(p)) => record.position = Some(p),
            ("slot", Value::Text(s)) => record.slot = Some(s),
            (_, Value::Null) => {}
            ("b" | "p" | "slot", _) => return None,
            _ => {}
        }
    }
    record.bytes = bytes?;
    Some(record)
}

impl Frame {
    fn fields(&self) -> Fields {
        let mut f = Fields::default();
        match self {
            Frame::Open { token } => {
                f.t = "open".into();
                f.token = Some(token.clone());
            }
            Frame::Put { capability, slot, records } => {
                f.t = "put".into();
                f.cap = Some(capability.clone());
                f.slot = slot.clone();
                f.records = Some(records.clone());
            }
            Frame::Stored { positions } => {
                f.t = "stored".into();
                f.positions = Some(positions.clone());
            }
            Frame::Full => f.t = "full".into(),
            Frame::Refused { reason } => {
                f.t = "refused".into();
                f.reason = Some(reason.clone());
            }
            Frame::Fetch { capability, after, max } => {
                f.t = "fetch".into();
                f.cap = Some(capability.clone());
                f.after = Some(*after);
                f.max = Some(*max);
            }
            Frame::Records { oldest, latest, records } => {
                f.t = "records".into();
                f.records = Some(records.clone());
                f.oldest = Some(*oldest);
                f.latest = Some(*latest);
            }
            Frame::Ack { capability, reader, position } => {
                f.t = "ack".into();
                f.cap = Some(capability.clone());
                f.reader = Some(reader.clone());
                f.position = Some(*position);
            }
            Frame::Done => f.t = "done".into(),
        }
        f
    }

    /// The frame as it is sent.
    pub fn encode(&self) -> Vec<u8> {
        let f = self.fields();
        let mut entries = vec![(text("t"), Value::Text(f.t))];
        let mut put = |key: &str, value: Option<Value>| {
            if let Some(value) = value {
                entries.push((text(key), value));
            }
        };
        put("token", f.token.map(Value::Text));
        put("cap", f.cap.map(Value::Bytes));
        put("slot", f.slot.map(Value::Text));
        put("records", f.records.map(|records| Value::Array(records.iter().map(record_value).collect())));
        put("positions", f.positions.map(|p| Value::Array(p.into_iter().map(Value::Unsigned).collect())));
        put("reason", f.reason.map(Value::Text));
        put("after", f.after.map(Value::Unsigned));
        put("max", f.max.map(Value::Unsigned));
        put("oldest", f.oldest.map(Value::Unsigned));
        put("latest", f.latest.map(Value::Unsigned));
        put("reader", f.reader.map(Value::Bytes));
        put("position", f.position.map(Value::Unsigned));
        cbor::encode(&Value::Map(entries))
    }

    /// The frame of [bytes], `None` for anything that is not one (the session is closed then).
    pub fn decode(bytes: &[u8]) -> Option<Frame> {
        let Value::Map(entries) = cbor::decode(bytes)? else { return None };
        let mut f = Fields::default();
        let mut t = None;
        for (key, value) in entries {
            let Value::Text(key) = key else { return None };
            if value == Value::Null {
                continue;
            }
            match (key.as_str(), value) {
                ("t", Value::Text(v)) => t = Some(v),
                ("token", Value::Text(v)) => f.token = Some(v),
                ("cap", Value::Bytes(v)) => f.cap = Some(v),
                ("slot", Value::Text(v)) => f.slot = Some(v),
                ("records", Value::Array(v)) => f.records = Some(v.into_iter().map(record_of).collect::<Option<_>>()?),
                ("positions", Value::Array(v)) => {
                    f.positions = Some(v.into_iter().map(|p| if let Value::Unsigned(p) = p { Some(p) } else { None }).collect::<Option<_>>()?)
                }
                ("reason", Value::Text(v)) => f.reason = Some(v),
                ("after", Value::Unsigned(v)) => f.after = Some(v),
                ("max", Value::Unsigned(v)) => f.max = Some(v),
                ("oldest", Value::Unsigned(v)) => f.oldest = Some(v),
                ("latest", Value::Unsigned(v)) => f.latest = Some(v),
                ("reader", Value::Bytes(v)) => f.reader = Some(v),
                ("position", Value::Unsigned(v)) => f.position = Some(v),
                // A field of a later version: skipped; a known one of another type: not a frame
                ("t" | "token" | "cap" | "slot" | "records" | "positions" | "reason" | "after" | "max" | "oldest" | "latest" | "reader" | "position", _) => {
                    return None;
                }
                _ => {}
            }
        }
        Some(match t?.as_str() {
            "open" => Frame::Open { token: f.token? },
            "put" => Frame::Put { capability: f.cap?, slot: f.slot, records: f.records? },
            "stored" => Frame::Stored { positions: f.positions? },
            "full" => Frame::Full,
            "refused" => Frame::Refused { reason: f.reason.unwrap_or_default() },
            "fetch" => Frame::Fetch { capability: f.cap?, after: f.after?, max: f.max? },
            "records" => Frame::Records { oldest: f.oldest?, latest: f.latest?, records: f.records? },
            "ack" => Frame::Ack { capability: f.cap?, reader: f.reader?, position: f.position? },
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
        assert_eq!(Frame::decode(&cbor::encode(&Value::Map(vec![(text("t"), Value::Text("open".into()))]))), None, "a field missing");
        assert_eq!(Frame::decode(&cbor::encode(&Value::Map(vec![(text("t"), Value::Text("other".into()))]))), None);
        assert_eq!(
            Frame::decode(&cbor::encode(&Value::Map(vec![(text("t"), Value::Text("open".into())), (text("token"), Value::Unsigned(3))]))),
            None,
            "a field of another type"
        );
        // A field of a later version is skipped
        assert_eq!(
            Frame::decode(&cbor::encode(&Value::Map(vec![(text("t"), Value::Text("done".into())), (text("later"), Value::Unsigned(3))]))),
            Some(Frame::Done)
        );
    }
}
