//! The part of CBOR the frames of the store use (RFC 8949): unsigned integers, byte and text
//! strings, arrays, maps, `null` and booleans, of definite or indefinite length. What a device
//! sends is untrusted: a length is never allocated before its bytes are there, and the nesting is
//! bounded.

/// A value read or written.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Value {
    Unsigned(u64),
    Bytes(Vec<u8>),
    Text(String),
    Array(Vec<Value>),
    Map(Vec<(Value, Value)>),
    Bool(bool),
    Null,
}

/// The deepest nesting read: the frames nest three levels.
const MAX_DEPTH: usize = 8;

/// The value of [bytes], all of them; `None` for anything that is not one value of this part of CBOR.
pub fn decode(bytes: &[u8]) -> Option<Value> {
    let mut reader = Reader { bytes, at: 0 };
    let value = reader.value(0)?;
    (reader.at == bytes.len()).then_some(value)
}

/// [value] as CBOR, every length definite and every number in its shortest form.
pub fn encode(value: &Value) -> Vec<u8> {
    let mut out = Vec::new();
    write(&mut out, value);
    out
}

fn head(out: &mut Vec<u8>, major: u8, n: u64) {
    let major = major << 5;
    if n < 24 {
        out.push(major | n as u8);
    } else if n <= u8::MAX as u64 {
        out.push(major | 24);
        out.push(n as u8);
    } else if n <= u16::MAX as u64 {
        out.push(major | 25);
        out.extend_from_slice(&(n as u16).to_be_bytes());
    } else if n <= u32::MAX as u64 {
        out.push(major | 26);
        out.extend_from_slice(&(n as u32).to_be_bytes());
    } else {
        out.push(major | 27);
        out.extend_from_slice(&n.to_be_bytes());
    }
}

fn write(out: &mut Vec<u8>, value: &Value) {
    match value {
        Value::Unsigned(n) => head(out, 0, *n),
        Value::Bytes(bytes) => {
            head(out, 2, bytes.len() as u64);
            out.extend_from_slice(bytes);
        }
        Value::Text(text) => {
            head(out, 3, text.len() as u64);
            out.extend_from_slice(text.as_bytes());
        }
        Value::Array(items) => {
            head(out, 4, items.len() as u64);
            items.iter().for_each(|item| write(out, item));
        }
        Value::Map(entries) => {
            head(out, 5, entries.len() as u64);
            for (key, value) in entries {
                write(out, key);
                write(out, value);
            }
        }
        Value::Bool(false) => out.push(0xf4),
        Value::Bool(true) => out.push(0xf5),
        Value::Null => out.push(0xf6),
    }
}

struct Reader<'a> {
    bytes: &'a [u8],
    at: usize,
}

impl Reader<'_> {
    fn byte(&mut self) -> Option<u8> {
        let byte = *self.bytes.get(self.at)?;
        self.at += 1;
        Some(byte)
    }

    fn take(&mut self, n: u64) -> Option<&[u8]> {
        // Never more than what is there
        let n = usize::try_from(n).ok()?;
        let end = self.at.checked_add(n)?;
        let part = self.bytes.get(self.at..end)?;
        self.at = end;
        Some(part)
    }

    /// The argument of a head of [info] (`None` for an indefinite length, `Some(None)` when it is not one).
    fn argument(&mut self, info: u8) -> Option<Option<u64>> {
        Some(Some(match info {
            0..=23 => info as u64,
            24 => self.byte()? as u64,
            25 => u16::from_be_bytes(self.take(2)?.try_into().ok()?) as u64,
            26 => u32::from_be_bytes(self.take(4)?.try_into().ok()?) as u64,
            27 => u64::from_be_bytes(self.take(8)?.try_into().ok()?),
            31 => return Some(None),
            _ => return None,
        }))
    }

    fn next_is_break(&mut self) -> bool {
        if self.bytes.get(self.at) == Some(&0xff) {
            self.at += 1;
            true
        } else {
            false
        }
    }

    /// The chunks of an indefinite string of [major], put together.
    fn chunks(&mut self, major: u8) -> Option<Vec<u8>> {
        let mut all = Vec::new();
        while !self.next_is_break() {
            let initial = self.byte()?;
            if initial >> 5 != major {
                return None;
            }
            let n = self.argument(initial & 0x1f)??;
            all.extend_from_slice(self.take(n)?);
        }
        Some(all)
    }

    fn value(&mut self, depth: usize) -> Option<Value> {
        if depth > MAX_DEPTH {
            return None;
        }
        let initial = self.byte()?;
        let major = initial >> 5;
        let info = initial & 0x1f;
        if major == 7 {
            return match info {
                20 => Some(Value::Bool(false)),
                21 => Some(Value::Bool(true)),
                22 | 23 => Some(Value::Null),
                _ => None,
            };
        }
        let argument = self.argument(info)?;
        match (major, argument) {
            (0, Some(n)) => Some(Value::Unsigned(n)),
            (2, Some(n)) => Some(Value::Bytes(self.take(n)?.to_vec())),
            (2, None) => Some(Value::Bytes(self.chunks(2)?)),
            (3, Some(n)) => Some(Value::Text(String::from_utf8(self.take(n)?.to_vec()).ok()?)),
            (3, None) => Some(Value::Text(String::from_utf8(self.chunks(3)?).ok()?)),
            (4, length) => {
                let mut items = Vec::new();
                match length {
                    Some(n) => {
                        // Each item is a byte at least: a length beyond what is left is a lie
                        if n > (self.bytes.len() - self.at) as u64 {
                            return None;
                        }
                        for _ in 0..n {
                            items.push(self.value(depth + 1)?);
                        }
                    }
                    None => {
                        while !self.next_is_break() {
                            items.push(self.value(depth + 1)?);
                        }
                    }
                }
                Some(Value::Array(items))
            }
            (5, length) => {
                let mut entries = Vec::new();
                match length {
                    Some(n) => {
                        if n > ((self.bytes.len() - self.at) / 2) as u64 {
                            return None;
                        }
                        for _ in 0..n {
                            let key = self.value(depth + 1)?;
                            entries.push((key, self.value(depth + 1)?));
                        }
                    }
                    None => {
                        while !self.next_is_break() {
                            let key = self.value(depth + 1)?;
                            entries.push((key, self.value(depth + 1)?));
                        }
                    }
                }
                Some(Value::Map(entries))
            }
            _ => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_value_is_read_back_as_it_was_written() {
        let value = Value::Map(vec![
            (Value::Text("t".into()), Value::Text("put".into())),
            (Value::Text("n".into()), Value::Unsigned(70_000)),
            (Value::Text("b".into()), Value::Bytes(vec![1, 2, 3])),
            (Value::Text("a".into()), Value::Array(vec![Value::Unsigned(1), Value::Null, Value::Bool(true)])),
        ]);
        assert_eq!(decode(&encode(&value)), Some(value));
    }

    #[test]
    fn indefinite_lengths_are_read() {
        // {_ "a": [_ 1, 2], "b": (_ h'01', h'02')}
        let bytes = [0xbf, 0x61, b'a', 0x9f, 0x01, 0x02, 0xff, 0x61, b'b', 0x5f, 0x41, 0x01, 0x41, 0x02, 0xff, 0xff];
        let expected = Value::Map(vec![
            (Value::Text("a".into()), Value::Array(vec![Value::Unsigned(1), Value::Unsigned(2)])),
            (Value::Text("b".into()), Value::Bytes(vec![1, 2])),
        ]);
        assert_eq!(decode(&bytes), Some(expected));
    }

    #[test]
    fn what_is_not_a_value_is_refused_without_allocating_its_length() {
        // A byte string announcing 2^64 - 1 bytes; an array of 4 billion items; too deep; trailing bytes
        assert_eq!(decode(&[0x5b, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff]), None);
        assert_eq!(decode(&[0x9a, 0xff, 0xff, 0xff, 0xff]), None);
        assert_eq!(decode(&[0x81; 64]), None);
        assert_eq!(decode(&[0x01, 0x02]), None);
        assert_eq!(decode(&[]), None);
        // Random bytes never fail otherwise
        let mut seed = 7u64;
        for size in 0..400 {
            let bytes: Vec<u8> = (0..size)
                .map(|_| {
                    seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
                    (seed >> 33) as u8
                })
                .collect();
            let _ = decode(&bytes);
        }
    }
}
