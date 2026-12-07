//! What the store keeps (GRASP Information Expert): the mailboxes by the SHA-256 of their
//! capability (never the capability: a copy of the database opens nothing), their records with
//! their positions, their slots, their access policies, and their readers, in SQLite. What it holds
//! may be the only copy of a change in flight: the schema has a version (`user_version`) and each
//! migration is tested from a database of the version before; a database of a newer version is
//! never written over.

use std::collections::{BTreeMap, HashSet};
use std::path::Path;
use std::sync::{Condvar, Mutex};

use ring::signature::{ECDSA_P256_SHA256_FIXED, UnparsedPublicKey};
use rusqlite::{Connection, OpenFlags, OptionalExtension, params};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;

use super::frame::{Frame, Record};

/// The version of the schema written.
pub const SCHEMA_VERSION: i64 = 3;

/// Number of read-only pooled SQLite connections for concurrent WAL reads.
const READER_POOL_SIZE: usize = 8;

/// Maximum policy entries per role list to bound validation and SQLite writes.
const MAX_POLICY_ENTRIES: usize = 256;

/// Expected DER X.509 SPKI prefix for NIST P-256 uncompressed public keys (26 bytes header + 65 bytes point = 91 bytes).
const P256_SPKI_PREFIX: [u8; 26] = [
    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a,
    0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
];

/// The retention, the quotas and the rates of a store (see the plan, "Retention, quotas, compaction").
#[derive(Clone, Debug)]
pub struct Limits {
    /// How long a record of a log is kept, and a mailbox not written (30 days).
    pub retention_ms: i64,
    /// The records of a mailbox at most (its log and its slots).
    pub max_records: i64,
    /// The bytes of a mailbox at most (64 MiB).
    pub max_mailbox_bytes: i64,
    /// The bytes of the whole store at most.
    pub max_bytes: i64,
    /// The readers of a mailbox at most.
    pub max_readers: i64,
    /// The mailboxes made in an hour at most.
    pub new_mailboxes_per_hour: i64,
    /// Optional default per-tenant aggregate storage limit across all mailboxes created by a tenant.
    pub default_tenant_bytes: Option<i64>,
}

impl Default for Limits {
    fn default() -> Self {
        Limits {
            retention_ms: 30 * 24 * 60 * 60 * 1000,
            max_records: 20_000,
            max_mailbox_bytes: 64 * 1024 * 1024,
            max_bytes: 8 * 1024 * 1024 * 1024,
            max_readers: 64,
            new_mailboxes_per_hour: 2_000,
            default_tenant_bytes: None,
        }
    }
}

/// The largest record (1 MiB and the overhead of AES-GCM), as `RecordSeal.MAX_RECORD`.
pub const MAX_RECORD: usize = 1024 * 1024 + 28;

/// What a fetch answers at most: 4 MiB of records, and as many records as the framing of 4 MiB of
/// the smallest ones (1 KiB padded) holds.
pub const MAX_FETCH: u64 = 4 * 1024 * 1024;
pub const MAX_FETCH_RECORDS: usize = 4096;

/// A capability is 32 bytes, a reader 16.
pub const CAPABILITY_SIZE: usize = 32;
pub const READER_SIZE: usize = 16;

#[derive(Debug)]
pub enum OpenError {
    /// A database of a newer version of the store: left as it is.
    Newer(i64),
    Sqlite(rusqlite::Error),
}

impl std::fmt::Display for OpenError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            OpenError::Newer(version) => write!(f, "a database of version {version}, newer than {SCHEMA_VERSION}: left as it is"),
            OpenError::Sqlite(e) => write!(f, "{e}"),
        }
    }
}

impl From<rusqlite::Error> for OpenError {
    fn from(e: rusqlite::Error) -> Self {
        OpenError::Sqlite(e)
    }
}

/// Single-writer SQLite mailbox store.
pub struct Store {
    db: Connection,
    limits: Limits,
    /// The time now, in milliseconds (given by the tests).
    clock: Box<dyn Fn() -> i64 + Send>,
}

/// Concurrent WAL read pool paired with a serialized writer [Store].
pub struct StorePool {
    writer: Mutex<Store>,
    readers: Option<ReaderPool>,
}

struct ReaderPool {
    available: Mutex<Vec<Connection>>,
    notify: Condvar,
}

impl ReaderPool {
    fn open(path: &Path, count: usize) -> rusqlite::Result<Self> {
        let mut connections = Vec::with_capacity(count);
        let flags = OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX;
        for _ in 0..count {
            let db = Connection::open_with_flags(path, flags)?;
            db.pragma_update(None, "query_only", "ON")?;
            db.pragma_update(None, "busy_timeout", 5000)?;
            connections.push(db);
        }
        Ok(Self { available: Mutex::new(connections), notify: Condvar::new() })
    }

    fn with_conn<T>(&self, f: impl FnOnce(&Connection) -> rusqlite::Result<T>) -> rusqlite::Result<T> {
        let conn = {
            let mut guard = self.available.lock().unwrap();
            loop {
                if let Some(conn) = guard.pop() {
                    break conn;
                }
                guard = self.notify.wait(guard).unwrap();
            }
        };
        let result = f(&conn);
        let mut guard = self.available.lock().unwrap();
        guard.push(conn);
        self.notify.notify_one();
        result
    }
}

impl StorePool {
    /// Opens a WAL connection pool for file databases or a single writer for `:memory:`.
    pub fn open(path: &Path, limits: Limits, clock: Box<dyn Fn() -> i64 + Send>) -> Result<Self, OpenError> {
        let store = Store::open(path, limits, clock)?;
        let readers = if path == Path::new(":memory:") {
            None
        } else {
            Some(ReaderPool::open(path, READER_POOL_SIZE)?)
        };
        Ok(Self { writer: Mutex::new(store), readers })
    }

    /// Dispatches reads concurrently through the WAL reader pool and writes through the serialized writer.
    pub fn answer(&self, frame: Frame) -> rusqlite::Result<Option<Frame>> {
        self.answer_for_tenant(frame, "", None)
    }

    /// Dispatches reads through the WAL pool and writes with optional [tenant] attribution and quota.
    pub fn answer_for_tenant(&self, frame: Frame, tenant: &str, tenant_max_bytes: Option<i64>) -> rusqlite::Result<Option<Frame>> {
        if let Frame::Fetch { capability, after, max } = &frame
            && let Some(readers) = &self.readers
        {
            return readers.with_conn(|db| fetch_with_conn(db, capability, *after, *max)).map(Some);
        }
        self.writer.lock().unwrap().answer_for_tenant(frame, tenant, tenant_max_bytes)
    }

    /// Expires log records and inactive mailboxes older than retention.
    pub fn expire(&self) -> rusqlite::Result<()> {
        self.writer.lock().unwrap().expire()
    }

    /// Returns `(mailboxes, records, bytes)` totals using the reader pool when available.
    pub fn totals(&self) -> rusqlite::Result<(i64, i64, i64)> {
        if let Some(readers) = &self.readers {
            return readers.with_conn(totals_with_conn);
        }
        self.writer.lock().unwrap().totals()
    }
}

/// The identifier a mailbox is kept under.
pub fn mailbox_id(capability: &[u8]) -> Vec<u8> {
    Sha256::digest(capability).to_vec()
}

/// Formats the lowercase 64-char hex representation of [bytes].
pub fn hex_encode(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

fn is_lower_hex_64(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

fn hex_decode_32(s: &str) -> Option<Vec<u8>> {
    if !is_lower_hex_64(s) {
        return None;
    }
    let mut out = Vec::with_capacity(32);
    let bytes = s.as_bytes();
    for i in (0..64).step_by(2) {
        let hi = hex_nibble(bytes[i])?;
        let lo = hex_nibble(bytes[i + 1])?;
        out.push((hi << 4) | lo);
    }
    Some(out)
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        _ => None,
    }
}

fn decode_base64url(input: &str) -> Option<Vec<u8>> {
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

fn verify_p256(public_key_b64url: &str, message: &[u8], sig: &[u8]) -> bool {
    let Some(der) = decode_base64url(public_key_b64url) else {
        return false;
    };
    if der.len() != 91 || der[..26] != P256_SPKI_PREFIX || der[26] != 0x04 || sig.len() != 64 {
        return false;
    }
    UnparsedPublicKey::new(&ECDSA_P256_SHA256_FIXED, &der[26..]).verify(message, sig).is_ok()
}

fn put_payload(mailbox_id_hex: &str, slot: Option<&str>, records: &[Record]) -> Vec<u8> {
    let mut digest = Sha256::new();
    for record in records {
        digest.update((record.bytes.len() as u32).to_be_bytes());
        digest.update(&record.bytes);
    }
    let records_hex = hex_encode(&digest.finalize());
    let slot_str = slot.unwrap_or("");
    format!("pageboard-mailbox-put-v1|{mailbox_id_hex}|{slot_str}|{records_hex}").into_bytes()
}

fn ack_payload(mailbox_id_hex: &str, reader: &[u8], position: u64) -> Vec<u8> {
    format!("pageboard-mailbox-ack-v1|{mailbox_id_hex}|{}|{position}", hex_encode(reader)).into_bytes()
}

fn policy_payload(
    mailbox_id_hex: &str,
    version: u64,
    owner: &str,
    writers: &[String],
    member_hashes: &[String],
    slot_owners: &BTreeMap<String, String>,
) -> Vec<u8> {
    let mut sorted_writers = writers.to_vec();
    sorted_writers.sort();
    sorted_writers.dedup();
    let mut sorted_members = member_hashes.to_vec();
    sorted_members.sort();
    sorted_members.dedup();
    let slots_csv: Vec<String> = slot_owners.iter().map(|(k, v)| format!("{k}={v}")).collect();
    format!(
        "pageboard-mailbox-policy-v1|{mailbox_id_hex}|{version}|{owner}|{}|{}|{}",
        sorted_writers.join(","),
        sorted_members.join(","),
        slots_csv.join(",")
    )
    .into_bytes()
}

fn migrate(db: &mut Connection) -> Result<(), OpenError> {
    let version: i64 = db.query_row("PRAGMA user_version", [], |row| row.get(0))?;
    if version > SCHEMA_VERSION {
        return Err(OpenError::Newer(version));
    }
    if version < 1 {
        let tx = db.transaction()?;
        tx.execute_batch(
            "CREATE TABLE mailboxes (
                id BLOB PRIMARY KEY,
                next INTEGER NOT NULL,
                dropped INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                written_at INTEGER NOT NULL,
                count INTEGER NOT NULL,
                bytes INTEGER NOT NULL
            );
            CREATE TABLE records (
                mailbox BLOB NOT NULL,
                position INTEGER NOT NULL,
                slot TEXT,
                at INTEGER NOT NULL,
                bytes BLOB NOT NULL,
                PRIMARY KEY (mailbox, position)
            );
            CREATE INDEX records_slot ON records (mailbox, slot);
            CREATE TABLE readers (
                mailbox BLOB NOT NULL,
                reader BLOB NOT NULL,
                position INTEGER NOT NULL,
                at INTEGER NOT NULL,
                PRIMARY KEY (mailbox, reader)
            );
            PRAGMA user_version = 1;",
        )?;
        tx.commit()?;
    }
    if version < 2 {
        let tx = db.transaction()?;
        tx.execute_batch(
            "ALTER TABLE mailboxes ADD COLUMN min_readers INTEGER NOT NULL DEFAULT 2;
            ALTER TABLE mailboxes ADD COLUMN policy_version INTEGER NOT NULL DEFAULT 0;
            ALTER TABLE mailboxes ADD COLUMN owner_hash BLOB;
            CREATE TABLE mailbox_writers (
                mailbox BLOB NOT NULL,
                member_hash BLOB NOT NULL,
                PRIMARY KEY (mailbox, member_hash)
            );
            CREATE TABLE mailbox_members (
                mailbox BLOB NOT NULL,
                member_hash BLOB NOT NULL,
                PRIMARY KEY (mailbox, member_hash)
            );
            CREATE TABLE slot_owners (
                mailbox BLOB NOT NULL,
                slot TEXT NOT NULL,
                owner_hash BLOB NOT NULL,
                PRIMARY KEY (mailbox, slot)
            );
            PRAGMA user_version = 2;",
        )?;
        tx.commit()?;
    }
    if version < 3 {
        let tx = db.transaction()?;
        tx.execute_batch(
            "ALTER TABLE mailboxes ADD COLUMN tenant TEXT NOT NULL DEFAULT '';
            CREATE INDEX mailboxes_tenant ON mailboxes (tenant);
            PRAGMA user_version = 3;",
        )?;
        tx.commit()?;
    }
    Ok(())
}

impl Store {
    /// The store of the database at [path] (`:memory:` for one in memory), migrated to [SCHEMA_VERSION].
    pub fn open(path: &Path, limits: Limits, clock: Box<dyn Fn() -> i64 + Send>) -> Result<Store, OpenError> {
        let mut db = Connection::open(path)?;
        db.pragma_update(None, "journal_mode", "WAL").ok();
        db.pragma_update(None, "synchronous", "NORMAL")?;
        db.pragma_update(None, "busy_timeout", 5000)?;
        migrate(&mut db)?;
        Ok(Store { db, limits, clock })
    }

    fn now(&self) -> i64 {
        (self.clock)()
    }

    /// Drops what is older than the retention: the records of the logs, and the mailboxes not written.
    pub fn expire(&mut self) -> rusqlite::Result<()> {
        let before = self.now() - self.limits.retention_ms;
        let tx = self.db.transaction()?;
        tx.execute("DELETE FROM records WHERE mailbox IN (SELECT id FROM mailboxes WHERE written_at < ?1)", params![before])?;
        tx.execute("DELETE FROM readers WHERE mailbox IN (SELECT id FROM mailboxes WHERE written_at < ?1)", params![before])?;
        tx.execute("DELETE FROM mailbox_writers WHERE mailbox IN (SELECT id FROM mailboxes WHERE written_at < ?1)", params![before])?;
        tx.execute("DELETE FROM mailbox_members WHERE mailbox IN (SELECT id FROM mailboxes WHERE written_at < ?1)", params![before])?;
        tx.execute("DELETE FROM slot_owners WHERE mailbox IN (SELECT id FROM mailboxes WHERE written_at < ?1)", params![before])?;
        tx.execute("DELETE FROM mailboxes WHERE written_at < ?1", params![before])?;
        // The records of the logs expired: the mailbox says it dropped them
        tx.execute(
            "UPDATE mailboxes SET dropped = MAX(dropped, (SELECT MAX(position) FROM records WHERE mailbox = mailboxes.id AND slot IS NULL AND at < ?1))
             WHERE EXISTS (SELECT 1 FROM records WHERE mailbox = mailboxes.id AND slot IS NULL AND at < ?1)",
            params![before],
        )?;
        tx.execute("DELETE FROM records WHERE slot IS NULL AND at < ?1", params![before])?;
        recount(&tx)?;
        tx.commit()
    }

    /// The answer to a frame of a session past its token; `None` for a frame a device does not send.
    pub fn answer(&mut self, frame: Frame) -> rusqlite::Result<Option<Frame>> {
        self.answer_for_tenant(frame, "", None)
    }

    /// The answer to a frame attributed to [tenant] with optional [tenant_max_bytes] storage cap.
    pub fn answer_for_tenant(&mut self, frame: Frame, tenant: &str, tenant_max_bytes: Option<i64>) -> rusqlite::Result<Option<Frame>> {
        Ok(Some(match frame {
            Frame::Put { capability, slot, records, key, sig } => {
                let auth = match (&key, &sig) {
                    (Some(k), Some(s)) => Some((k.as_str(), s.as_slice())),
                    (None, None) => None,
                    _ => return Ok(Some(Frame::Refused { reason: "invalid auth".into() })),
                };
                self.put_for_tenant(&capability, slot, records, auth, tenant, tenant_max_bytes)?
            }
            Frame::Fetch { capability, after, max } => self.fetch(&capability, after, max)?,
            Frame::Ack { capability, reader, position, key, sig, members } => {
                let auth = match (&key, &sig) {
                    (Some(k), Some(s)) => Some((k.as_str(), s.as_slice())),
                    (None, None) => None,
                    _ => return Ok(Some(Frame::Refused { reason: "invalid auth".into() })),
                };
                self.ack_auth(&capability, &reader, position, auth, members)?
            }
            Frame::Policy { capability, base_cap, version, owner, writers, member_hashes, slot_owners, sig } => {
                self.set_policy(&capability, &base_cap, version, &owner, &writers, &member_hashes, &slot_owners, &sig)?
            }
            _ => return Ok(None),
        }))
    }

    /// Publishes or updates the owner-signed access policy for a mailbox.
    #[allow(clippy::too_many_arguments)]
    pub fn set_policy(
        &mut self,
        capability: &[u8],
        base_cap: &[u8],
        version: u64,
        owner: &str,
        writers: &[String],
        member_hashes: &[String],
        slot_owners: &BTreeMap<String, String>,
        sig: &[u8],
    ) -> rusqlite::Result<Frame> {
        if capability.len() != CAPABILITY_SIZE || base_cap.len() != CAPABILITY_SIZE || version == 0 {
            return Ok(Frame::Refused { reason: "invalid policy".into() });
        }
        if writers.len() > MAX_POLICY_ENTRIES || member_hashes.len() > MAX_POLICY_ENTRIES || slot_owners.len() > MAX_POLICY_ENTRIES * 2 {
            return Ok(Frame::Refused { reason: "policy too large".into() });
        }
        let mut expected_cap = Sha256::new();
        expected_cap.update(base_cap);
        expected_cap.update(owner.as_bytes());
        if !bool::from(expected_cap.finalize().as_slice().ct_eq(capability)) {
            return Ok(Frame::Refused { reason: "capability mismatch".into() });
        }
        let mut writer_bytes = Vec::with_capacity(writers.len());
        for w in writers {
            let Some(decoded) = hex_decode_32(w) else {
                return Ok(Frame::Refused { reason: "invalid writer hash".into() });
            };
            writer_bytes.push(decoded);
        }
        let mut member_bytes = Vec::with_capacity(member_hashes.len());
        for m in member_hashes {
            let Some(decoded) = hex_decode_32(m) else {
                return Ok(Frame::Refused { reason: "invalid member hash".into() });
            };
            member_bytes.push(decoded);
        }
        let mut slot_entries = Vec::with_capacity(slot_owners.len());
        for (slot, holder) in slot_owners {
            if !is_lower_hex_64(slot) {
                return Ok(Frame::Refused { reason: "invalid slot in policy".into() });
            }
            let Some(decoded) = hex_decode_32(holder) else {
                return Ok(Frame::Refused { reason: "invalid slot owner hash".into() });
            };
            slot_entries.push((slot.clone(), decoded));
        }

        let id = mailbox_id(capability);
        let id_hex = hex_encode(&id);
        let payload = policy_payload(&id_hex, version, owner, writers, member_hashes, slot_owners);
        if !verify_p256(owner, &payload, sig) {
            return Ok(Frame::Refused { reason: "invalid policy signature".into() });
        }

        let owner_hash = Sha256::digest(owner.as_bytes()).to_vec();
        let now = self.now();
        let limits = self.limits.clone();
        let unique_members: HashSet<&Vec<u8>> = member_bytes.iter().collect();
        let min_readers = (unique_members.len() as i64).max(1);
        let version_i64 = i64::try_from(version).unwrap_or(i64::MAX);

        let tx = self.db.transaction()?;
        let existing: Option<(i64, Option<Vec<u8>>)> = tx
            .query_row("SELECT policy_version, owner_hash FROM mailboxes WHERE id = ?1", params![id], |row| Ok((row.get(0)?, row.get(1)?)))
            .optional()?;
        match existing {
            Some((existing_ver, existing_owner)) => {
                if let Some(prev_owner) = existing_owner
                    && prev_owner != owner_hash
                {
                    return Ok(Frame::Refused { reason: "not the owner".into() });
                }
                if version_i64 <= existing_ver {
                    return Ok(Frame::Refused { reason: "stale policy".into() });
                }
            }
            None => {
                let made: i64 = tx.query_row("SELECT COUNT(*) FROM mailboxes WHERE created_at > ?1", params![now - 60 * 60 * 1000], |row| row.get(0))?;
                if made >= limits.new_mailboxes_per_hour {
                    return Ok(Frame::Refused { reason: "too many new mailboxes".into() });
                }
                tx.execute(
                    "INSERT INTO mailboxes (id, next, dropped, created_at, written_at, count, bytes, min_readers, policy_version, owner_hash)
                     VALUES (?1, 1, 0, ?2, ?2, 0, 0, ?3, ?4, ?5)",
                    params![id, now, min_readers, version_i64, owner_hash],
                )?;
            }
        }
        tx.execute(
            "UPDATE mailboxes SET owner_hash = ?2, policy_version = ?3, min_readers = ?4, written_at = MAX(written_at, ?5) WHERE id = ?1",
            params![id, owner_hash, version_i64, min_readers, now],
        )?;
        tx.execute("DELETE FROM mailbox_writers WHERE mailbox = ?1", params![id])?;
        for w in &writer_bytes {
            tx.execute("INSERT OR IGNORE INTO mailbox_writers (mailbox, member_hash) VALUES (?1, ?2)", params![id, w])?;
        }
        tx.execute("DELETE FROM mailbox_members WHERE mailbox = ?1", params![id])?;
        for m in &member_bytes {
            tx.execute("INSERT OR IGNORE INTO mailbox_members (mailbox, member_hash) VALUES (?1, ?2)", params![id, m])?;
        }
        tx.execute("DELETE FROM slot_owners WHERE mailbox = ?1", params![id])?;
        for (slot, holder) in &slot_entries {
            tx.execute("INSERT OR REPLACE INTO slot_owners (mailbox, slot, owner_hash) VALUES (?1, ?2, ?3)", params![id, slot, holder])?;
        }
        // Evict stale or removed readers whose identity hash is no longer in the member set
        tx.execute(
            "DELETE FROM readers WHERE mailbox = ?1 AND reader NOT IN (SELECT member_hash FROM mailbox_members WHERE mailbox = ?1)",
            params![id],
        )?;
        tx.commit()?;
        Ok(Frame::Done)
    }

    pub fn put(&mut self, capability: &[u8], slot: Option<String>, records: Vec<Record>) -> rusqlite::Result<Frame> {
        self.put_auth(capability, slot, records, None)
    }

    /// Writes log or slot records after validating capability, optional policy authorization, and quotas.
    pub fn put_auth(&mut self, capability: &[u8], slot: Option<String>, records: Vec<Record>, auth: Option<(&str, &[u8])>) -> rusqlite::Result<Frame> {
        self.put_for_tenant(capability, slot, records, auth, "", None)
    }

    /// Writes log or slot records attributed to [tenant], enforcing optional per-tenant quotas.
    pub fn put_for_tenant(
        &mut self,
        capability: &[u8],
        slot: Option<String>,
        records: Vec<Record>,
        auth: Option<(&str, &[u8])>,
        tenant: &str,
        tenant_max_bytes: Option<i64>,
    ) -> rusqlite::Result<Frame> {
        if capability.len() != CAPABILITY_SIZE {
            return Ok(Frame::Refused { reason: "not a capability".into() });
        }
        if records.is_empty() || records.iter().any(|r| r.bytes.len() > MAX_RECORD) {
            return Ok(Frame::Refused { reason: "a record too large".into() });
        }
        if let Some(slot) = &slot {
            if records.len() != 1 || !is_lower_hex_64(slot) {
                return Ok(Frame::Refused { reason: "not a slot".into() });
            }
        }
        let id = mailbox_id(capability);
        let id_hex = hex_encode(&id);
        let caller_hash = if let Some((key, sig)) = auth {
            let payload = put_payload(&id_hex, slot.as_deref(), &records);
            if !verify_p256(key, &payload, sig) {
                return Ok(Frame::Refused { reason: "invalid signature".into() });
            }
            Some(Sha256::digest(key.as_bytes()).to_vec())
        } else {
            None
        };

        let now = self.now();
        let limits = self.limits.clone();
        let tx = self.db.transaction()?;
        let mailbox: Option<(i64, i64, i64, i64, String)> = tx
            .query_row("SELECT next, count, bytes, policy_version, tenant FROM mailboxes WHERE id = ?1", params![id], |row| {
                Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?, row.get(4)?))
            })
            .optional()?;
        let (next, count, bytes, policy_version, mailbox_tenant) = match mailbox {
            Some(m) => m,
            None => {
                let made: i64 = tx.query_row("SELECT COUNT(*) FROM mailboxes WHERE created_at > ?1", params![now - 60 * 60 * 1000], |row| row.get(0))?;
                if made >= limits.new_mailboxes_per_hour {
                    return Ok(Frame::Refused { reason: "too many new mailboxes".into() });
                }
                tx.execute(
                    "INSERT INTO mailboxes (id, next, dropped, created_at, written_at, count, bytes, min_readers, policy_version, owner_hash, tenant)
                     VALUES (?1, 1, 0, ?2, ?2, 0, 0, 2, 0, NULL, ?3)",
                    params![id, now, tenant],
                )?;
                (1, 0, 0, 0, tenant.to_string())
            }
        };

        if policy_version > 0 {
            let Some(caller) = &caller_hash else {
                return Ok(Frame::Refused { reason: "unauthorized".into() });
            };
            if let Some(slot_id) = &slot {
                let slot_owner: Option<Vec<u8>> = tx
                    .query_row("SELECT owner_hash FROM slot_owners WHERE mailbox = ?1 AND slot = ?2", params![id, slot_id], |row| row.get(0))
                    .optional()?;
                if let Some(expected_owner) = slot_owner {
                    if &expected_owner != caller {
                        return Ok(Frame::Refused { reason: "slot not owned".into() });
                    }
                } else {
                    let is_writer: bool = tx.query_row(
                        "SELECT EXISTS(SELECT 1 FROM mailbox_writers WHERE mailbox = ?1 AND member_hash = ?2)",
                        params![id, caller],
                        |row| row.get(0),
                    )?;
                    if !is_writer {
                        return Ok(Frame::Refused { reason: "not a writer".into() });
                    }
                }
            } else {
                let is_writer: bool = tx.query_row(
                    "SELECT EXISTS(SELECT 1 FROM mailbox_writers WHERE mailbox = ?1 AND member_hash = ?2)",
                    params![id, caller],
                    |row| row.get(0),
                )?;
                if !is_writer {
                    return Ok(Frame::Refused { reason: "not a writer".into() });
                }
            }
        }

        let (replaced_count, replaced_bytes): (i64, i64) = match &slot {
            Some(slot) => tx.query_row(
                "SELECT COUNT(*), COALESCE(SUM(LENGTH(bytes)), 0) FROM records WHERE mailbox = ?1 AND slot = ?2",
                params![id, slot],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )?,
            None => (0, 0),
        };
        let added: i64 = records.iter().map(|r| r.bytes.len() as i64).sum();
        if count - replaced_count + records.len() as i64 > limits.max_records || bytes - replaced_bytes + added > limits.max_mailbox_bytes {
            return Ok(Frame::Full);
        }
        let total: i64 = tx.query_row("SELECT COALESCE(SUM(bytes), 0) FROM mailboxes", [], |row| row.get(0))?;
        if total - replaced_bytes + added > limits.max_bytes {
            // Never dropping a record early: it cannot know which matter
            return Ok(Frame::Refused { reason: "the store is full".into() });
        }
        let tenant_cap = tenant_max_bytes.or(limits.default_tenant_bytes);
        if !tenant.is_empty()
            && let Some(quota) = tenant_cap
        {
            let tenant_bytes: i64 = tx.query_row(
                "SELECT COALESCE(SUM(bytes), 0) FROM mailboxes WHERE tenant = ?1",
                params![tenant],
                |row| row.get(0),
            )?;
            let tenant_replaced = if mailbox_tenant == tenant { replaced_bytes } else { 0 };
            if tenant_bytes - tenant_replaced + added > quota {
                return Ok(Frame::Refused { reason: "tenant quota".into() });
            }
        }
        if let Some(slot) = &slot {
            tx.execute("DELETE FROM records WHERE mailbox = ?1 AND slot = ?2", params![id, slot])?;
        }
        let mut positions = Vec::with_capacity(records.len());
        for (i, record) in records.iter().enumerate() {
            let position = next + i as i64;
            tx.execute(
                "INSERT INTO records (mailbox, position, slot, at, bytes) VALUES (?1, ?2, ?3, ?4, ?5)",
                params![id, position, slot, now, record.bytes],
            )?;
            positions.push(position as u64);
        }
        tx.execute(
            "UPDATE mailboxes SET next = ?2, written_at = ?3, count = ?4, bytes = ?5,
                    tenant = CASE WHEN tenant = '' THEN ?6 ELSE tenant END
             WHERE id = ?1",
            params![id, next + records.len() as i64, now, count - replaced_count + records.len() as i64, bytes - replaced_bytes + added, tenant],
        )?;
        tx.commit()?;
        Ok(Frame::Stored { positions })
    }

    pub fn fetch(&mut self, capability: &[u8], after: u64, max: u64) -> rusqlite::Result<Frame> {
        fetch_with_conn(&self.db, capability, after, max)
    }

    pub fn ack(&mut self, capability: &[u8], reader: &[u8], position: u64) -> rusqlite::Result<Frame> {
        self.ack_auth(capability, reader, position, None, None)
    }

    /// Records a reader's progress watermark and drops log entries only once all expected readers have acked.
    pub fn ack_auth(
        &mut self,
        capability: &[u8],
        reader: &[u8],
        position: u64,
        auth: Option<(&str, &[u8])>,
        members: Option<u32>,
    ) -> rusqlite::Result<Frame> {
        if capability.len() != CAPABILITY_SIZE || reader.len() != READER_SIZE {
            return Ok(Frame::Refused { reason: "not a reader".into() });
        }
        let id = mailbox_id(capability);
        let id_hex = hex_encode(&id);
        let caller_hash = if let Some((key, sig)) = auth {
            let payload = ack_payload(&id_hex, reader, position);
            if !verify_p256(key, &payload, sig) {
                return Ok(Frame::Refused { reason: "invalid signature".into() });
            }
            Some(Sha256::digest(key.as_bytes()).to_vec())
        } else {
            None
        };

        let now = self.now();
        let limits = self.limits.clone();
        let tx = self.db.transaction()?;
        let row: Option<(i64, i64, i64)> = tx
            .query_row("SELECT next, min_readers, policy_version FROM mailboxes WHERE id = ?1", params![id], |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })
            .optional()?;
        let Some((next, mut min_readers, policy_version)) = row else { return Ok(Frame::Done) };

        let reader_key = if policy_version > 0 {
            let Some(caller) = caller_hash else {
                return Ok(Frame::Refused { reason: "unauthorized".into() });
            };
            let is_member: bool = tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM mailbox_members WHERE mailbox = ?1 AND member_hash = ?2)",
                params![id, caller],
                |row| row.get(0),
            )?;
            if !is_member {
                return Ok(Frame::Refused { reason: "not a member".into() });
            }
            caller
        } else {
            if let Some(count) = members {
                let bounded = (count as i64).clamp(2, limits.max_readers);
                if bounded > min_readers {
                    min_readers = bounded;
                    tx.execute("UPDATE mailboxes SET min_readers = ?2 WHERE id = ?1", params![id, min_readers])?;
                }
            }
            Sha256::digest(reader).to_vec()
        };

        // Readers silent beyond retention are forgotten and lower the active minimum accordingly
        let expired = tx.execute("DELETE FROM readers WHERE mailbox = ?1 AND at < ?2", params![id, now - limits.retention_ms])? as i64;
        if expired > 0 {
            min_readers = (min_readers - expired).max(1);
            tx.execute("UPDATE mailboxes SET min_readers = ?2 WHERE id = ?1", params![id, min_readers])?;
        }

        let known: bool = tx.query_row("SELECT COUNT(*) FROM readers WHERE mailbox = ?1 AND reader = ?2", params![id, reader_key], |row| row.get::<_, i64>(0))? > 0;
        let readers: i64 = tx.query_row("SELECT COUNT(*) FROM readers WHERE mailbox = ?1", params![id], |row| row.get(0))?;
        if !known && readers >= limits.max_readers {
            tx.commit()?;
            return Ok(Frame::Done);
        }
        let position = (i64::try_from(position).unwrap_or(i64::MAX)).min(next - 1);
        tx.execute(
            "INSERT INTO readers (mailbox, reader, position, at) VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT (mailbox, reader) DO UPDATE SET position = MAX(position, ?3), at = ?4",
            params![id, reader_key, position, now],
        )?;
        let active_readers: i64 = tx.query_row("SELECT COUNT(*) FROM readers WHERE mailbox = ?1", params![id], |row| row.get(0))?;
        if active_readers >= min_readers {
            // Only purge once every active/expected reader has checked in
            let taken: i64 = tx.query_row("SELECT MIN(position) FROM readers WHERE mailbox = ?1", params![id], |row| row.get(0))?;
            let last: Option<i64> = tx
                .query_row("SELECT MAX(position) FROM records WHERE mailbox = ?1 AND slot IS NULL AND position <= ?2", params![id, taken], |row| row.get(0))?;
            if let Some(last) = last {
                tx.execute("DELETE FROM records WHERE mailbox = ?1 AND slot IS NULL AND position <= ?2", params![id, taken])?;
                tx.execute("UPDATE mailboxes SET dropped = MAX(dropped, ?2) WHERE id = ?1", params![id, last])?;
                recount_one(&tx, &id)?;
            }
        }
        tx.commit()?;
        Ok(Frame::Done)
    }

    /// What the store holds: mailboxes, records, bytes (the metrics).
    pub fn totals(&self) -> rusqlite::Result<(i64, i64, i64)> {
        totals_with_conn(&self.db)
    }
}

fn fetch_with_conn(db: &Connection, capability: &[u8], after: u64, max: u64) -> rusqlite::Result<Frame> {
    if capability.len() != CAPABILITY_SIZE {
        return Ok(Frame::Refused { reason: "not a capability".into() });
    }
    let id = mailbox_id(capability);
    let mailbox: Option<(i64, i64)> = db
        .query_row("SELECT next, dropped FROM mailboxes WHERE id = ?1", params![id], |row| Ok((row.get(0)?, row.get(1)?)))
        .optional()?;
    let Some((next, dropped)) = mailbox else {
        return Ok(Frame::Records { oldest: 1, latest: 0, records: Vec::new() });
    };
    let after = i64::try_from(after).unwrap_or(i64::MAX);
    // At most what a device asks for: the frame stays within what it reads
    let max = max.min(MAX_FETCH);
    let mut statement = db.prepare_cached("SELECT position, slot, bytes FROM records WHERE mailbox = ?1 AND position > ?2 ORDER BY position")?;
    let mut rows = statement.query(params![id, after])?;
    let mut records = Vec::new();
    let mut size = 0u64;
    while let Some(row) = rows.next()? {
        let bytes: Vec<u8> = row.get(2)?;
        if !records.is_empty() && size + bytes.len() as u64 > max {
            break;
        }
        size += bytes.len() as u64;
        // With the framing of each record (its position, its slot)
        if records.len() >= MAX_FETCH_RECORDS {
            break;
        }
        records.push(Record { position: Some(row.get::<_, i64>(0)? as u64), slot: row.get(1)?, bytes });
    }
    Ok(Frame::Records { oldest: (dropped + 1) as u64, latest: (next - 1) as u64, records })
}

fn totals_with_conn(db: &Connection) -> rusqlite::Result<(i64, i64, i64)> {
    db.query_row("SELECT COUNT(*), COALESCE(SUM(count), 0), COALESCE(SUM(bytes), 0) FROM mailboxes", [], |row| {
        Ok((row.get(0)?, row.get(1)?, row.get(2)?))
    })
}

fn recount(tx: &rusqlite::Transaction) -> rusqlite::Result<()> {
    tx.execute(
        "UPDATE mailboxes SET count = (SELECT COUNT(*) FROM records WHERE mailbox = mailboxes.id),
                              bytes = (SELECT COALESCE(SUM(LENGTH(bytes)), 0) FROM records WHERE mailbox = mailboxes.id)",
        [],
    )?;
    Ok(())
}

fn recount_one(tx: &rusqlite::Transaction, id: &[u8]) -> rusqlite::Result<()> {
    tx.execute(
        "UPDATE mailboxes SET count = (SELECT COUNT(*) FROM records WHERE mailbox = ?1),
                              bytes = (SELECT COALESCE(SUM(LENGTH(bytes)), 0) FROM records WHERE mailbox = ?1) WHERE id = ?1",
        params![id],
    )?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ring::rand::SystemRandom;
    use ring::signature::{ECDSA_P256_SHA256_FIXED_SIGNING, EcdsaKeyPair, KeyPair};
    use std::sync::Arc;
    use std::sync::atomic::{AtomicI64, Ordering};

    const DAY: i64 = 24 * 60 * 60 * 1000;

    fn store(limits: Limits) -> (Store, Arc<AtomicI64>) {
        let now = Arc::new(AtomicI64::new(1_000_000));
        let clock = now.clone();
        (Store::open(Path::new(":memory:"), limits, Box::new(move || clock.load(Ordering::SeqCst))).unwrap(), now)
    }

    fn record(bytes: &[u8]) -> Record {
        Record { bytes: bytes.to_vec(), position: None, slot: None }
    }

    fn positions(frame: Frame) -> Vec<u64> {
        match frame {
            Frame::Stored { positions } => positions,
            other => panic!("{other:?}"),
        }
    }

    fn fetched(frame: Frame) -> (u64, u64, Vec<(u64, Option<String>, Vec<u8>)>) {
        match frame {
            Frame::Records { oldest, latest, records } => (oldest, latest, records.into_iter().map(|r| (r.position.unwrap(), r.slot, r.bytes)).collect()),
            other => panic!("{other:?}"),
        }
    }

    fn b64url_encode(data: &[u8]) -> String {
        const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        let mut out = String::new();
        for chunk in data.chunks(3) {
            let b0 = chunk[0] as u32;
            let b1 = *chunk.get(1).unwrap_or(&0) as u32;
            let b2 = *chunk.get(2).unwrap_or(&0) as u32;
            let triple = (b0 << 16) | (b1 << 8) | b2;
            out.push(TABLE[((triple >> 18) & 0x3f) as usize] as char);
            out.push(TABLE[((triple >> 12) & 0x3f) as usize] as char);
            if chunk.len() > 1 {
                out.push(TABLE[((triple >> 6) & 0x3f) as usize] as char);
            }
            if chunk.len() > 2 {
                out.push(TABLE[(triple & 0x3f) as usize] as char);
            }
        }
        out
    }

    struct TestIdentity {
        key_pair: EcdsaKeyPair,
        public_key: String,
        hash_hex: String,
    }

    impl TestIdentity {
        fn generate() -> Self {
            let rng = SystemRandom::new();
            let pkcs8 = EcdsaKeyPair::generate_pkcs8(&ECDSA_P256_SHA256_FIXED_SIGNING, &rng).unwrap();
            let key_pair = EcdsaKeyPair::from_pkcs8(&ECDSA_P256_SHA256_FIXED_SIGNING, pkcs8.as_ref(), &rng).unwrap();
            let mut spki = P256_SPKI_PREFIX.to_vec();
            spki.extend_from_slice(key_pair.public_key().as_ref());
            let public_key = b64url_encode(&spki);
            let hash = Sha256::digest(public_key.as_bytes()).to_vec();
            let hash_hex = hex_encode(&hash);
            Self { key_pair, public_key, hash_hex }
        }

        fn sign(&self, message: &[u8]) -> Vec<u8> {
            let rng = SystemRandom::new();
            self.key_pair.sign(&rng, message).unwrap().as_ref().to_vec()
        }
    }

    fn owner_cap(base_cap: &[u8], owner_pub: &str) -> Vec<u8> {
        let mut h = Sha256::new();
        h.update(base_cap);
        h.update(owner_pub.as_bytes());
        h.finalize().to_vec()
    }

    const CAP: [u8; 32] = [1; 32];
    const OTHER: [u8; 32] = [2; 32];
    const SLOT: &str = "9310c432532701ca59ec6273478adeb1e61f28b58f90dac4a6fb787fafbe3015";
    const OTHER_SLOT: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    #[test]
    fn records_are_kept_by_capability_with_their_positions_and_slots() {
        let (mut store, _) = store(Limits::default());
        assert_eq!(positions(store.put(&CAP, None, vec![record(b"a"), record(b"b")]).unwrap()), vec![1, 2]);
        assert_eq!(positions(store.put(&CAP, Some(SLOT.into()), vec![record(b"m1")]).unwrap()), vec![3]);
        // A slot written again takes a new position, the one before replaced
        assert_eq!(positions(store.put(&CAP, Some(SLOT.into()), vec![record(b"m2")]).unwrap()), vec![4]);
        let (oldest, latest, records) = fetched(store.fetch(&CAP, 0, 1 << 20).unwrap());
        assert_eq!((oldest, latest), (1, 4));
        assert_eq!(records, vec![(1, None, b"a".to_vec()), (2, None, b"b".to_vec()), (4, Some(SLOT.into()), b"m2".to_vec())]);
        assert_eq!(fetched(store.fetch(&CAP, 2, 1 << 20).unwrap()).2.len(), 1);
        // Another capability, another mailbox; at most what was asked, one record at least
        assert_eq!(fetched(store.fetch(&OTHER, 0, 1 << 20).unwrap()).2, vec![]);
        assert_eq!(fetched(store.fetch(&CAP, 0, 1).unwrap()).2.len(), 1);
        // The store keeps the identifier, never the capability
        let kept: Vec<u8> = store.db.query_row("SELECT id FROM mailboxes", [], |row| row.get(0)).unwrap();
        assert_eq!(kept, mailbox_id(&CAP));
        assert_ne!(kept, CAP.to_vec());
    }

    #[test]
    fn what_is_not_of_the_protocol_is_refused() {
        let (mut store, _) = store(Limits::default());
        assert!(matches!(store.put(&[1; 5], None, vec![record(b"a")]).unwrap(), Frame::Refused { .. }));
        assert!(matches!(store.put(&CAP, None, vec![record(&vec![0; MAX_RECORD + 1])]).unwrap(), Frame::Refused { .. }));
        assert!(matches!(store.put(&CAP, Some("membership".into()), vec![record(b"a")]).unwrap(), Frame::Refused { .. }));
        assert!(matches!(store.put(&CAP, Some(SLOT.into()), vec![record(b"a"), record(b"b")]).unwrap(), Frame::Refused { .. }));
        assert!(matches!(store.ack(&CAP, &[1; 3], 1).unwrap(), Frame::Refused { .. }));
    }

    #[test]
    fn the_store_drops_what_every_reader_took_and_forgets_a_silent_reader() {
        let (mut store, now) = store(Limits::default());
        store.put(&CAP, None, vec![record(b"a"), record(b"b")]).unwrap();
        store.put(&CAP, Some(SLOT.into()), vec![record(b"m")]).unwrap();
        // One reader acking alone must NOT purge unread records before a second reader arrives
        store.ack(&CAP, &[1; 16], 2).unwrap();
        assert_eq!(fetched(store.fetch(&CAP, 0, 1 << 20).unwrap()).2.len(), 3, "a single reader cannot purge for offline members");

        // Second reader arrives: both took 1..=2, so log records 1..=2 drop (slot stays)
        store.ack(&CAP, &[2; 16], 2).unwrap();
        let (oldest, _, records) = fetched(store.fetch(&CAP, 0, 1 << 20).unwrap());
        assert_eq!(oldest, 3);
        assert_eq!(records.len(), 1);

        store.put(&CAP, None, vec![record(b"c")]).unwrap();
        store.ack(&CAP, &[2; 16], 2).unwrap();
        store.ack(&CAP, &[1; 16], 4).unwrap();
        assert_eq!(fetched(store.fetch(&CAP, 0, 1 << 20).unwrap()).2.len(), 2, "the second reader holds it back");

        // The second reader silent for the retention: forgotten, and min_readers adjusts so records drop
        now.fetch_add(20 * DAY, Ordering::SeqCst);
        store.put(&CAP, None, vec![record(b"d")]).unwrap();
        now.fetch_add(11 * DAY, Ordering::SeqCst);
        store.ack(&CAP, &[1; 16], 5).unwrap();
        assert_eq!(fetched(store.fetch(&CAP, 0, 1 << 20).unwrap()).2.len(), 1, "only the slot");
    }

    #[test]
    fn policy_enforces_writers_slot_owners_and_single_reader_per_member() {
        let (mut store, _) = store(Limits::default());
        let owner = TestIdentity::generate();
        let editor = TestIdentity::generate();
        let reader = TestIdentity::generate();
        let stranger = TestIdentity::generate();
        let base_cap = vec![7u8; 32];
        let cap = owner_cap(&base_cap, &owner.public_key);
        let id_hex = hex_encode(&mailbox_id(&cap));

        let membership_slot = SLOT.to_string();
        let reader_versions_slot = OTHER_SLOT.to_string();
        let writers = vec![owner.hash_hex.clone(), editor.hash_hex.clone()];
        let members = vec![owner.hash_hex.clone(), editor.hash_hex.clone(), reader.hash_hex.clone()];
        let slots = BTreeMap::from([
            (membership_slot.clone(), owner.hash_hex.clone()),
            (reader_versions_slot.clone(), reader.hash_hex.clone()),
        ]);

        // Forged policy signed by stranger is refused
        let p_payload = policy_payload(&id_hex, 1, &owner.public_key, &writers, &members, &slots);
        assert!(matches!(
            store.set_policy(&cap, &base_cap, 1, &owner.public_key, &writers, &members, &slots, &stranger.sign(&p_payload)).unwrap(),
            Frame::Refused { .. }
        ));
        // Wrong base_cap is refused
        assert!(matches!(
            store.set_policy(&cap, &[9u8; 32], 1, &owner.public_key, &writers, &members, &slots, &owner.sign(&p_payload)).unwrap(),
            Frame::Refused { .. }
        ));
        // Valid owner policy succeeds
        assert_eq!(
            store.set_policy(&cap, &base_cap, 1, &owner.public_key, &writers, &members, &slots, &owner.sign(&p_payload)).unwrap(),
            Frame::Done
        );
        // Stale version refused
        assert!(matches!(
            store.set_policy(&cap, &base_cap, 1, &owner.public_key, &writers, &members, &slots, &owner.sign(&p_payload)).unwrap(),
            Frame::Refused { .. }
        ));

        let recs = vec![record(b"payload")];
        let log_hash_payload = |recs: &[Record]| put_payload(&id_hex, None, recs);
        // Unauthenticated put refused once policy active
        assert!(matches!(store.put(&cap, None, recs.clone()).unwrap(), Frame::Refused { .. }));
        // Reader cannot write log
        assert!(matches!(
            store.put_auth(&cap, None, recs.clone(), Some((&reader.public_key, &reader.sign(&log_hash_payload(&recs))))).unwrap(),
            Frame::Refused { .. }
        ));
        // Reader cannot overwrite membership slot
        let slot_recs = vec![record(b"mem")];
        let mem_payload = put_payload(&id_hex, Some(&membership_slot), &slot_recs);
        assert!(matches!(
            store.put_auth(&cap, Some(membership_slot.clone()), slot_recs.clone(), Some((&reader.public_key, &reader.sign(&mem_payload)))).unwrap(),
            Frame::Refused { .. }
        ));
        // Reader CAN write its own versions slot
        let ver_recs = vec![record(b"ver")];
        let ver_payload = put_payload(&id_hex, Some(&reader_versions_slot), &ver_recs);
        assert!(matches!(
            store.put_auth(&cap, Some(reader_versions_slot), ver_recs, Some((&reader.public_key, &reader.sign(&ver_payload)))).unwrap(),
            Frame::Stored { .. }
        ));
        // Editor CAN write log and owner CAN write membership slot
        assert!(matches!(
            store.put_auth(&cap, None, recs.clone(), Some((&editor.public_key, &editor.sign(&log_hash_payload(&recs))))).unwrap(),
            Frame::Stored { .. }
        ));
        assert!(matches!(
            store.put_auth(&cap, Some(membership_slot), slot_recs, Some((&owner.public_key, &owner.sign(&mem_payload)))).unwrap(),
            Frame::Stored { .. }
        ));

        // Reader acks multiple times with different random 16-byte nonces: still pinned to 1 reader row, stranger refused
        let ack_pos = 2;
        assert!(matches!(
            store.ack_auth(&cap, &[1; 16], ack_pos, Some((&stranger.public_key, &stranger.sign(&ack_payload(&id_hex, &[1; 16], ack_pos)))), None).unwrap(),
            Frame::Refused { .. }
        ));
        for nonce in [[1u8; 16], [2u8; 16], [3u8; 16]] {
            assert_eq!(
                store.ack_auth(&cap, &nonce, ack_pos, Some((&reader.public_key, &reader.sign(&ack_payload(&id_hex, &nonce, ack_pos)))), None).unwrap(),
                Frame::Done
            );
        }
        let reader_rows: i64 = store.db.query_row("SELECT COUNT(*) FROM readers WHERE mailbox = ?1", params![mailbox_id(&cap)], |r| r.get(0)).unwrap();
        assert_eq!(reader_rows, 1, "each authenticated member maps to one reader row");
        // Since min_readers is 3 and only reader has acked, log record is still kept
        assert!(fetched(store.fetch(&cap, 0, 1 << 20).unwrap()).2.iter().any(|r| r.1.is_none()));
    }

    #[test]
    fn the_retention_and_the_quotas_hold() {
        let limits = Limits { max_records: 3, max_mailbox_bytes: 10, max_bytes: 12, new_mailboxes_per_hour: 2, ..Limits::default() };
        let (mut store, now) = store(limits);
        store.put(&CAP, None, vec![record(b"aaaa")]).unwrap();
        assert_eq!(store.put(&CAP, None, vec![record(b"bbbbbbb")]).unwrap(), Frame::Full, "the bytes of a mailbox");
        store.put(&CAP, None, vec![record(b"b"), record(b"c")]).unwrap();
        assert_eq!(store.put(&CAP, None, vec![record(b"d")]).unwrap(), Frame::Full, "the records of a mailbox");
        assert!(matches!(store.put(&OTHER, None, vec![record(b"123456789")]).unwrap(), Frame::Refused { .. }), "the bytes of the store");
        store.put(&OTHER, None, vec![record(b"1")]).unwrap();
        assert!(matches!(store.put(&[3; 32], None, vec![record(b"1")]).unwrap(), Frame::Refused { .. }), "new mailboxes an hour");
        // Past the retention: the records of the log go, and the mailbox not written
        now.fetch_add(10 * DAY, Ordering::SeqCst);
        store.put(&OTHER, None, vec![record(b"2")]).unwrap();
        now.fetch_add(25 * DAY, Ordering::SeqCst);
        store.expire().unwrap();
        assert_eq!(store.totals().unwrap().0, 1, "the mailbox not written for 30 days went");
        let (oldest, _, records) = fetched(store.fetch(&OTHER, 0, 1 << 20).unwrap());
        assert_eq!((oldest, records.len()), (2, 1), "the record older than the retention dropped");
    }

    #[test]
    fn v1_database_migrates_to_v2_and_a_newer_one_is_left_as_it_is() {
        let dir = std::env::temp_dir().join(format!("mailbox-store-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("store.db");
        let _ = std::fs::remove_file(&path);
        // Explicitly populate a v1 schema database
        {
            let db = Connection::open(&path).unwrap();
            db.execute_batch(
                "CREATE TABLE mailboxes (
                    id BLOB PRIMARY KEY,
                    next INTEGER NOT NULL,
                    dropped INTEGER NOT NULL,
                    created_at INTEGER NOT NULL,
                    written_at INTEGER NOT NULL,
                    count INTEGER NOT NULL,
                    bytes INTEGER NOT NULL
                );
                CREATE TABLE records (
                    mailbox BLOB NOT NULL,
                    position INTEGER NOT NULL,
                    slot TEXT,
                    at INTEGER NOT NULL,
                    bytes BLOB NOT NULL,
                    PRIMARY KEY (mailbox, position)
                );
                CREATE INDEX records_slot ON records (mailbox, slot);
                CREATE TABLE readers (
                    mailbox BLOB NOT NULL,
                    reader BLOB NOT NULL,
                    position INTEGER NOT NULL,
                    at INTEGER NOT NULL,
                    PRIMARY KEY (mailbox, reader)
                );
                PRAGMA user_version = 1;",
            )
            .unwrap();
            let id = mailbox_id(&CAP);
            db.execute("INSERT INTO mailboxes (id, next, dropped, created_at, written_at, count, bytes) VALUES (?1, 3, 0, 1000, 1000, 2, 8)", params![id]).unwrap();
            db.execute("INSERT INTO records (mailbox, position, slot, at, bytes) VALUES (?1, 1, NULL, 1000, ?2)", params![id, b"kept".to_vec()]).unwrap();
            db.execute("INSERT INTO records (mailbox, position, slot, at, bytes) VALUES (?1, 2, ?2, 1000, ?3)", params![id, SLOT, b"slot".to_vec()]).unwrap();
            db.execute("INSERT INTO readers (mailbox, reader, position, at) VALUES (?1, ?2, 0, 1000)", params![id, vec![1u8; 32]]).unwrap();
        }
        // Opening with v2 migrates safely without losing v1 records or readers
        {
            let pool = StorePool::open(&path, Limits::default(), Box::new(|| 2_000)).unwrap();
            let (_, _, records) = fetched(pool.answer(Frame::Fetch { capability: CAP.to_vec(), after: 0, max: 1 << 20 }).unwrap().unwrap());
            assert_eq!(records.len(), 2);
            assert_eq!(pool.totals().unwrap().1, 2);
        }
        // Verify PRAGMA user_version == 2
        {
            let db = Connection::open(&path).unwrap();
            let version: i64 = db.query_row("PRAGMA user_version", [], |row| row.get(0)).unwrap();
            assert_eq!(version, SCHEMA_VERSION);
            db.pragma_update(None, "user_version", SCHEMA_VERSION + 1).unwrap();
        }
        // A newer version: refused, not written over
        assert!(matches!(Store::open(&path, Limits::default(), Box::new(|| 0)), Err(OpenError::Newer(_))));
        let db = Connection::open(&path).unwrap();
        let version: i64 = db.query_row("PRAGMA user_version", [], |row| row.get(0)).unwrap();
        assert_eq!(version, SCHEMA_VERSION + 1);
        let kept: i64 = db.query_row("SELECT COUNT(*) FROM records", [], |row| row.get(0)).unwrap();
        assert_eq!(kept, 2);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn store_pool_handles_concurrent_wal_reads_and_writes() {
        let dir = std::env::temp_dir().join(format!("mailbox-store-pool-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("pool.db");
        let _ = std::fs::remove_file(&path);

        let pool = Arc::new(StorePool::open(&path, Limits::default(), Box::new(|| 5_000)).unwrap());
        pool.answer(Frame::Put {
            capability: CAP.to_vec(),
            slot: None,
            records: vec![record(b"initial")],
            key: None,
            sig: None,
        })
        .unwrap();

        let threads: Vec<_> = (0..12)
            .map(|i| {
                let pool = pool.clone();
                std::thread::spawn(move || {
                    for j in 0..25 {
                        if j % 5 == 0 {
                            let res = pool
                                .answer(Frame::Put {
                                    capability: CAP.to_vec(),
                                    slot: None,
                                    records: vec![record(format!("t{i}-{j}").as_bytes())],
                                    key: None,
                                    sig: None,
                                })
                                .unwrap();
                            assert!(matches!(res, Some(Frame::Stored { .. })));
                        }
                        let fetched = pool.answer(Frame::Fetch { capability: CAP.to_vec(), after: 0, max: 1 << 20 }).unwrap();
                        assert!(matches!(fetched, Some(Frame::Records { .. })));
                        assert!(pool.totals().unwrap().1 >= 1);
                    }
                })
            })
            .collect();
        for t in threads {
            t.join().unwrap();
        }
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn v2_database_migrates_to_v3_and_enforces_tenant_quotas() {
        let dir = std::env::temp_dir().join(format!("mailbox-store-v2-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("v2.db");

        {
            let db = Connection::open(&path).unwrap();
            db.execute_batch(
                "CREATE TABLE mailboxes (
                    id BLOB PRIMARY KEY,
                    next INTEGER NOT NULL,
                    dropped INTEGER NOT NULL,
                    created_at INTEGER NOT NULL,
                    written_at INTEGER NOT NULL,
                    count INTEGER NOT NULL,
                    bytes INTEGER NOT NULL,
                    min_readers INTEGER NOT NULL DEFAULT 2,
                    policy_version INTEGER NOT NULL DEFAULT 0,
                    owner_hash BLOB
                );
                CREATE TABLE records (
                    mailbox BLOB NOT NULL,
                    position INTEGER NOT NULL,
                    slot TEXT,
                    at INTEGER NOT NULL,
                    bytes BLOB NOT NULL,
                    PRIMARY KEY (mailbox, position)
                );
                CREATE INDEX records_slot ON records (mailbox, slot);
                CREATE TABLE readers (
                    mailbox BLOB NOT NULL,
                    reader BLOB NOT NULL,
                    position INTEGER NOT NULL,
                    at INTEGER NOT NULL,
                    PRIMARY KEY (mailbox, reader)
                );
                CREATE TABLE mailbox_writers (mailbox BLOB NOT NULL, member_hash BLOB NOT NULL, PRIMARY KEY (mailbox, member_hash));
                CREATE TABLE mailbox_members (mailbox BLOB NOT NULL, member_hash BLOB NOT NULL, PRIMARY KEY (mailbox, member_hash));
                CREATE TABLE slot_owners (mailbox BLOB NOT NULL, slot TEXT NOT NULL, owner_hash BLOB NOT NULL, PRIMARY KEY (mailbox, slot));
                PRAGMA user_version = 2;",
            )
            .unwrap();
        }

        let limits = Limits { default_tenant_bytes: Some(10), ..Limits::default() };
        let pool = StorePool::open(&path, limits, Box::new(|| 1_000)).unwrap();
        let ok_put = pool
            .answer_for_tenant(
                Frame::Put {
                    capability: CAP.to_vec(),
                    slot: None,
                    records: vec![record(b"12345678")],
                    key: None,
                    sig: None,
                },
                "tenant-a",
                None,
            )
            .unwrap()
            .unwrap();
        assert!(matches!(ok_put, Frame::Stored { .. }));

        // Exceeds tenant-a 10-byte quota even on a second mailbox
        let denied = pool
            .answer_for_tenant(
                Frame::Put {
                    capability: OTHER.to_vec(),
                    slot: None,
                    records: vec![record(b"1234")],
                    key: None,
                    sig: None,
                },
                "tenant-a",
                None,
            )
            .unwrap()
            .unwrap();
        assert_eq!(denied, Frame::Refused { reason: "tenant quota".into() });

        // Another tenant has its own independent quota
        let other_ok = pool
            .answer_for_tenant(
                Frame::Put {
                    capability: OTHER.to_vec(),
                    slot: None,
                    records: vec![record(b"123456")],
                    key: None,
                    sig: None,
                },
                "tenant-b",
                Some(20),
            )
            .unwrap()
            .unwrap();
        assert!(matches!(other_ok, Frame::Stored { .. }));
        let _ = std::fs::remove_dir_all(&dir);
    }
}
