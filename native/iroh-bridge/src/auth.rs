//! Multi-tenant token verification for `relay` and `mailbox_store`.
//!
//! Supports constant-time static shared tokens (single-tenant / legacy self-hosting) as well as
//! short-lived HS256 and Ed25519 (EdDSA) JWTs issued by any external application backend. Tokens
//! authorize transport/storage quotas only; document encryption and `MailboxAuth` remain
//! completely decoupled from user accounts.

use ring::hmac;
use ring::signature::{ED25519, Ed25519KeyPair, UnparsedPublicKey};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use subtle::ConstantTimeEq;

const CLOCK_SKEW_SECS: i64 = 60;

/// Verified caller identity and optional storage cap extracted from an accepted bearer token.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AuthenticatedTenant {
    /// Subject (`sub`) claim for JWTs, or empty string for static shared tokens.
    pub subject: String,
    /// Optional per-user storage quota override (`max_bytes` claim), in bytes.
    pub max_bytes: Option<i64>,
}

/// Token verification policy configured for `dev_relay` or `mailbox_store`.
#[derive(Debug, Clone)]
pub enum AuthPolicy {
    /// Legacy static shared secret checked in constant time.
    Static(String),
    /// HS256 JWT verified with a symmetric HMAC key and expected `aud` claim.
    JwtHmac { secret: Vec<u8>, audience: String },
    /// Ed25519 (EdDSA) JWT verified with a 32-byte raw public key and expected `aud` claim.
    JwtEd25519 { public_key: Vec<u8>, audience: String },
    /// Accepts a token if any child policy accepts it (e.g., JWT migration alongside static token).
    Any(Vec<AuthPolicy>),
}

#[derive(Deserialize, Serialize)]
struct JwtHeader<'a> {
    alg: &'a str,
    #[serde(default)]
    typ: Option<&'a str>,
}

#[derive(Deserialize)]
struct JwtClaims {
    sub: String,
    exp: i64,
    #[serde(default)]
    nbf: Option<i64>,
    aud: Value,
    #[serde(default)]
    max_bytes: Option<u64>,
}

impl AuthPolicy {
    /// Verifies [token] at Unix epoch timestamp [now_secs], returning the authenticated tenant.
    pub fn verify(&self, token: &str, now_secs: i64) -> Option<AuthenticatedTenant> {
        match self {
            AuthPolicy::Static(expected) => bool::from(token.as_bytes().ct_eq(expected.as_bytes())).then(|| AuthenticatedTenant {
                subject: String::new(),
                max_bytes: None,
            }),
            AuthPolicy::JwtHmac { secret, audience } => verify_jwt(token, "HS256", audience, now_secs, |input, sig| {
                hmac::verify(&hmac::Key::new(hmac::HMAC_SHA256, secret), input, sig).is_ok()
            }),
            AuthPolicy::JwtEd25519 { public_key, audience } => verify_jwt(token, "EdDSA", audience, now_secs, |input, sig| {
                UnparsedPublicKey::new(&ED25519, public_key).verify(input, sig).is_ok()
            }),
            AuthPolicy::Any(policies) => policies.iter().find_map(|p| p.verify(token, now_secs)),
        }
    }
}

fn verify_jwt(
    token: &str,
    expected_alg: &str,
    expected_aud: &str,
    now_secs: i64,
    verify_sig: impl FnOnce(&[u8], &[u8]) -> bool,
) -> Option<AuthenticatedTenant> {
    let mut parts = token.split('.');
    let header_b64 = parts.next()?;
    let payload_b64 = parts.next()?;
    let sig_b64 = parts.next()?;
    if parts.next().is_some() || header_b64.is_empty() || payload_b64.is_empty() || sig_b64.is_empty() {
        return None;
    }

    let sig = decode_base64url(sig_b64)?;
    let signing_input_len = header_b64.len() + 1 + payload_b64.len();
    let signing_input = &token.as_bytes()[..signing_input_len];
    if !verify_sig(signing_input, &sig) {
        return None;
    }

    let header_bytes = decode_base64url(header_b64)?;
    let header: JwtHeader<'_> = serde_json::from_slice(&header_bytes).ok()?;
    if header.alg != expected_alg {
        return None;
    }
    if let Some(typ) = header.typ
        && !typ.eq_ignore_ascii_case("JWT")
    {
        return None;
    }

    let payload_bytes = decode_base64url(payload_b64)?;
    let claims: JwtClaims = serde_json::from_slice(&payload_bytes).ok()?;
    if claims.sub.trim().is_empty() || claims.sub.len() > 256 {
        return None;
    }
    if claims.exp <= now_secs - CLOCK_SKEW_SECS {
        return None;
    }
    if let Some(nbf) = claims.nbf
        && nbf > now_secs + CLOCK_SKEW_SECS
    {
        return None;
    }
    let aud_ok = match &claims.aud {
        Value::String(s) => s == expected_aud,
        Value::Array(items) => items.iter().any(|item| item.as_str() == Some(expected_aud)),
        _ => false,
    };
    if !aud_ok {
        return None;
    }
    let max_bytes = claims.max_bytes.map(|b| i64::try_from(b).unwrap_or(i64::MAX));
    Some(AuthenticatedTenant {
        subject: claims.sub,
        max_bytes,
    })
}

/// Decodes unpadded URL-safe Base64 (`RFC 4648 §5`), rejecting non-canonical trailing bits.
pub fn decode_base64url(input: &str) -> Option<Vec<u8>> {
    let trimmed = input.trim_end_matches('=');
    let mut out = Vec::with_capacity(trimmed.len() * 3 / 4 + 1);
    let mut buf: u32 = 0;
    let mut bits: u8 = 0;
    for b in trimmed.bytes() {
        let val = match b {
            b'A'..=b'Z' => b - b'A',
            b'a'..=b'z' => b - b'a' + 26,
            b'0'..=b'9' => b - b'0' + 52,
            b'-' => 62,
            b'_' => 63,
            _ => return None,
        };
        buf = (buf << 6) | val as u32;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((buf >> bits) as u8);
            buf &= (1 << bits) - 1;
        }
    }
    if bits > 0 && buf != 0 {
        return None;
    }
    Some(out)
}

/// Encodes bytes as unpadded URL-safe Base64.
pub fn encode_base64url(bytes: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    let mut i = 0;
    while i + 3 <= bytes.len() {
        let n = ((bytes[i] as u32) << 16) | ((bytes[i + 1] as u32) << 8) | (bytes[i + 2] as u32);
        out.push(TABLE[((n >> 18) & 0x3F) as usize] as char);
        out.push(TABLE[((n >> 12) & 0x3F) as usize] as char);
        out.push(TABLE[((n >> 6) & 0x3F) as usize] as char);
        out.push(TABLE[(n & 0x3F) as usize] as char);
        i += 3;
    }
    match bytes.len() - i {
        1 => {
            let n = (bytes[i] as u32) << 16;
            out.push(TABLE[((n >> 18) & 0x3F) as usize] as char);
            out.push(TABLE[((n >> 12) & 0x3F) as usize] as char);
        }
        2 => {
            let n = ((bytes[i] as u32) << 16) | ((bytes[i + 1] as u32) << 8);
            out.push(TABLE[((n >> 18) & 0x3F) as usize] as char);
            out.push(TABLE[((n >> 12) & 0x3F) as usize] as char);
            out.push(TABLE[((n >> 6) & 0x3F) as usize] as char);
        }
        _ => {}
    }
    out
}

/// Signs an HS256 JWT token for tests and tooling.
pub fn sign_hs256_jwt(secret: &[u8], subject: &str, audience: &str, exp: i64, max_bytes: Option<u64>) -> String {
    let header = encode_base64url(br#"{"alg":"HS256","typ":"JWT"}"#);
    let payload_json = match max_bytes {
        Some(limit) => serde_json::json!({ "sub": subject, "aud": audience, "exp": exp, "max_bytes": limit }),
        None => serde_json::json!({ "sub": subject, "aud": audience, "exp": exp }),
    };
    let payload = encode_base64url(payload_json.to_string().as_bytes());
    let signing_input = format!("{header}.{payload}");
    let sig = hmac::sign(&hmac::Key::new(hmac::HMAC_SHA256, secret), signing_input.as_bytes());
    format!("{signing_input}.{}", encode_base64url(sig.as_ref()))
}

/// Signs an Ed25519 (EdDSA) JWT token using a ring [Ed25519KeyPair].
pub fn sign_ed25519_jwt(key_pair: &Ed25519KeyPair, subject: &str, audience: &str, exp: i64, max_bytes: Option<u64>) -> String {
    let header = encode_base64url(br#"{"alg":"EdDSA","typ":"JWT"}"#);
    let payload_json = match max_bytes {
        Some(limit) => serde_json::json!({ "sub": subject, "aud": audience, "exp": exp, "max_bytes": limit }),
        None => serde_json::json!({ "sub": subject, "aud": audience, "exp": exp }),
    };
    let payload = encode_base64url(payload_json.to_string().as_bytes());
    let signing_input = format!("{header}.{payload}");
    let sig = key_pair.sign(signing_input.as_bytes());
    format!("{signing_input}.{}", encode_base64url(sig.as_ref()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use ring::rand::SystemRandom;
    use ring::signature::KeyPair;

    #[test]
    fn verifies_hs256_and_ed25519_jwts_and_rejects_expired_wrong_aud_or_tampered() {
        let now = 1_700_000_000i64;
        let secret = b"super-secret-signing-key";
        let policy = AuthPolicy::JwtHmac {
            secret: secret.to_vec(),
            audience: "mailbox".into(),
        };

        let valid = sign_hs256_jwt(secret, "user-42", "mailbox", now + 300, Some(1024));
        assert_eq!(
            policy.verify(&valid, now),
            Some(AuthenticatedTenant {
                subject: "user-42".into(),
                max_bytes: Some(1024),
            })
        );

        // Tampered payload
        let mut tampered = valid.clone();
        tampered.replace_range(3..5, "AA");
        assert_eq!(policy.verify(&tampered, now), None);

        // Wrong audience
        let wrong_aud = sign_hs256_jwt(secret, "user-42", "relay", now + 300, None);
        assert_eq!(policy.verify(&wrong_aud, now), None);

        // Expired past clock skew
        let expired = sign_hs256_jwt(secret, "user-42", "mailbox", now - 120, None);
        assert_eq!(policy.verify(&expired, now), None);

        // Ed25519 (EdDSA)
        let rng = SystemRandom::new();
        let pkcs8 = Ed25519KeyPair::generate_pkcs8(&rng).unwrap();
        let kp = Ed25519KeyPair::from_pkcs8(pkcs8.as_ref()).unwrap();
        let ed_policy = AuthPolicy::JwtEd25519 {
            public_key: kp.public_key().as_ref().to_vec(),
            audience: "relay".into(),
        };
        let ed_jwt = sign_ed25519_jwt(&kp, "tenant-99", "relay", now + 120, None);
        assert_eq!(
            ed_policy.verify(&ed_jwt, now),
            Some(AuthenticatedTenant {
                subject: "tenant-99".into(),
                max_bytes: None,
            })
        );
        assert_eq!(ed_policy.verify(&valid, now), None);

        // Static fallback inside Any
        let combined = AuthPolicy::Any(vec![
            policy,
            AuthPolicy::Static("legacy-token".into()),
        ]);
        assert_eq!(
            combined.verify("legacy-token", now),
            Some(AuthenticatedTenant {
                subject: String::new(),
                max_bytes: None,
            })
        );
    }
}
