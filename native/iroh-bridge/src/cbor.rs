//! Bounded CBOR encoding and decoding over `ciborium` + `serde`.
//!
//! Untrusted CBOR payloads are scanned for structural validity and nesting depth
//! ([nests_within]) before allocating containers or calling `serde`.

use serde::Serialize;
use serde::de::DeserializeOwned;

/// Checks that [bytes] is one complete CBOR item whose container/tag nesting does not exceed
/// [max_depth] and whose declared lengths never exceed remaining bytes (never allocates).
pub fn nests_within(bytes: &[u8], max_depth: usize) -> bool {
    let mut scanner = Scanner { bytes, at: 0 };
    scanner.item(0, max_depth).is_some() && scanner.at == bytes.len()
}

/// Encodes [value] as definite-length CBOR.
pub fn encode<T: Serialize>(value: &T) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    ciborium::into_writer(value, &mut out).map_err(|e| format!("cbor encode: {e}"))?;
    Ok(out)
}

/// Decodes [bytes] after validating nesting and bounds ([nests_within]), refusing trailing bytes.
pub fn decode_bounded<T: DeserializeOwned>(bytes: &[u8], max_depth: usize) -> Result<T, String> {
    if !nests_within(bytes, max_depth) {
        return Err("cbor exceeds bounds or is malformed".into());
    }
    let mut cursor = bytes;
    let value = ciborium::from_reader(&mut cursor).map_err(|e| format!("cbor decode: {e}"))?;
    if !cursor.is_empty() {
        return Err("trailing cbor bytes".into());
    }
    Ok(value)
}

struct Scanner<'a> {
    bytes: &'a [u8],
    at: usize,
}

impl Scanner<'_> {
    fn byte(&mut self) -> Option<u8> {
        let b = *self.bytes.get(self.at)?;
        self.at += 1;
        Some(b)
    }

    fn skip(&mut self, n: u64) -> Option<()> {
        let n = usize::try_from(n).ok()?;
        let end = self.at.checked_add(n)?;
        if end > self.bytes.len() {
            return None;
        }
        self.at = end;
        Some(())
    }

    /// Reads the unsigned argument for additional-info [info].
    /// `Ok(Some(n))` = definite argument, `Ok(None)` = indefinite (31), `Err` = malformed.
    fn argument(&mut self, info: u8) -> Result<Option<u64>, ()> {
        match info {
            0..=23 => Ok(Some(info as u64)),
            24 => self.byte().map(|b| Some(b as u64)).ok_or(()),
            25 => {
                let start = self.at;
                self.skip(2).ok_or(())?;
                Ok(Some(u16::from_be_bytes(self.bytes[start..start + 2].try_into().unwrap()) as u64))
            }
            26 => {
                let start = self.at;
                self.skip(4).ok_or(())?;
                Ok(Some(u32::from_be_bytes(self.bytes[start..start + 4].try_into().unwrap()) as u64))
            }
            27 => {
                let start = self.at;
                self.skip(8).ok_or(())?;
                Ok(Some(u64::from_be_bytes(self.bytes[start..start + 8].try_into().unwrap())))
            }
            31 => Ok(None),
            _ => Err(()),
        }
    }

    fn consume_break(&mut self) -> bool {
        if self.bytes.get(self.at) == Some(&0xff) {
            self.at += 1;
            true
        } else {
            false
        }
    }

    fn skip_indefinite_string(&mut self, major: u8) -> Option<()> {
        while !self.consume_break() {
            let initial = self.byte()?;
            if (initial >> 5) != major {
                return None;
            }
            let n = self.argument(initial & 0x1f).ok()??;
            self.skip(n)?;
        }
        Some(())
    }

    fn item(&mut self, depth: usize, max_depth: usize) -> Option<()> {
        if depth > max_depth {
            return None;
        }
        let initial = self.byte()?;
        let major = initial >> 5;
        let info = initial & 0x1f;
        if major == 7 {
            return match info {
                0..=23 => Some(()),
                24 => {
                    let simple = self.byte()?;
                    // Reserved 0..=31 in 1-byte simple value are invalid RFC 8949
                    (simple >= 32).then_some(())
                }
                25 => self.skip(2),
                26 => self.skip(4),
                27 => self.skip(8),
                _ => None, // 31 (break) outside indefinite container is invalid
            };
        }
        let arg = self.argument(info).ok()?;
        match (major, arg) {
            (0 | 1, Some(_)) => Some(()),
            (2 | 3, Some(n)) => self.skip(n),
            (2 | 3, None) => self.skip_indefinite_string(major),
            (4, Some(n)) => {
                if n > (self.bytes.len() - self.at) as u64 {
                    return None;
                }
                for _ in 0..n {
                    self.item(depth + 1, max_depth)?;
                }
                Some(())
            }
            (4, None) => {
                while !self.consume_break() {
                    self.item(depth + 1, max_depth)?;
                }
                Some(())
            }
            (5, Some(n)) => {
                if n > ((self.bytes.len() - self.at) / 2) as u64 {
                    return None;
                }
                for _ in 0..n {
                    self.item(depth + 1, max_depth)?;
                    self.item(depth + 1, max_depth)?;
                }
                Some(())
            }
            (5, None) => {
                while !self.consume_break() {
                    self.item(depth + 1, max_depth)?;
                    self.item(depth + 1, max_depth)?;
                }
                Some(())
            }
            (6, Some(_)) => self.item(depth + 1, max_depth),
            _ => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde::{Deserialize, Serialize};
    use serde_bytes::ByteBuf;

    #[derive(Debug, PartialEq, Eq, Serialize, Deserialize)]
    struct Sample {
        t: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        bytes: Option<ByteBuf>,
        items: Vec<u64>,
    }

    #[test]
    fn encode_and_decode_bounded_round_trip() {
        let value = Sample {
            t: "ping".into(),
            bytes: Some(ByteBuf::from(vec![1, 2, 3, 4])),
            items: vec![1, 70_000],
        };
        let encoded = encode(&value).unwrap();
        let decoded: Sample = decode_bounded(&encoded, 4).unwrap();
        assert_eq!(decoded, value);
    }

    #[test]
    fn nests_within_enforces_max_depth_and_bounds() {
        // Depth 0: unsigned int 1
        assert!(nests_within(&[0x01], 0));
        // Depth 1: [1]
        assert!(!nests_within(&[0x81, 0x01], 0));
        assert!(nests_within(&[0x81, 0x01], 1));
        // Depth 64 nested 1-element arrays
        assert!(!nests_within(&[0x81; 64], 8));
        // Huge declared byte string length rejected without allocation
        assert!(!nests_within(&[0x5b, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff], 8));
        // Huge declared array length
        assert!(!nests_within(&[0x9a, 0xff, 0xff, 0xff, 0xff], 8));
        // Trailing bytes rejected
        assert!(!nests_within(&[0x01, 0x02], 8));
        assert!(decode_bounded::<u64>(&[0x01, 0x02], 8).is_err());
        assert!(!nests_within(&[], 8));
        // Indefinite array + indefinite bytes
        let indef = [0xbf, 0x61, b'a', 0x9f, 0x01, 0x02, 0xff, 0x61, b'b', 0x5f, 0x41, 0x01, 0x41, 0x02, 0xff, 0xff];
        assert!(nests_within(&indef, 3));
        assert!(!nests_within(&indef, 1));
    }
}
