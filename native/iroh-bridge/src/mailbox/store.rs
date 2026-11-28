//! What the store keeps (GRASP Information Expert): the mailboxes by the SHA-256 of their
//! capability (never the capability: a copy of the database opens nothing), their records with
//! their positions, their slots and their readers, in SQLite. What it holds may be the only copy of
//! a change in flight: the schema has a version (`user_version`) and each migration is tested from
//! a database of the version before; a database of a newer version is never written over.

use std::path::Path;

use rusqlite::{Connection, OptionalExtension, params};
use sha2::{Digest, Sha256};

use super::frame::{Frame, Record};

/// The version of the schema written.
pub const SCHEMA_VERSION: i64 = 1;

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

pub struct Store {
    db: Connection,
    limits: Limits,
    /// The time now, in milliseconds (given by the tests).
    clock: Box<dyn Fn() -> i64 + Send>,
}

/// The identifier a mailbox is kept under.
pub fn mailbox_id(capability: &[u8]) -> Vec<u8> {
    Sha256::digest(capability).to_vec()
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
    Ok(())
}

impl Store {
    /// The store of the database at [path] (`:memory:` for one in memory), migrated to [SCHEMA_VERSION].
    pub fn open(path: &Path, limits: Limits, clock: Box<dyn Fn() -> i64 + Send>) -> Result<Store, OpenError> {
        let mut db = Connection::open(path)?;
        db.pragma_update(None, "journal_mode", "WAL").ok();
        db.pragma_update(None, "synchronous", "NORMAL")?;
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
        Ok(Some(match frame {
            Frame::Put { capability, slot, records } => self.put(&capability, slot, records)?,
            Frame::Fetch { capability, after, max } => self.fetch(&capability, after, max)?,
            Frame::Ack { capability, reader, position } => self.ack(&capability, &reader, position)?,
            _ => return Ok(None),
        }))
    }

    pub fn put(&mut self, capability: &[u8], slot: Option<String>, records: Vec<Record>) -> rusqlite::Result<Frame> {
        if capability.len() != CAPABILITY_SIZE {
            return Ok(Frame::Refused { reason: "not a capability".into() });
        }
        if records.is_empty() || records.iter().any(|r| r.bytes.len() > MAX_RECORD) {
            return Ok(Frame::Refused { reason: "a record too large".into() });
        }
        if let Some(slot) = &slot {
            if records.len() != 1 || slot.len() != 64 || !slot.bytes().all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase()) {
                return Ok(Frame::Refused { reason: "not a slot".into() });
            }
        }
        let id = mailbox_id(capability);
        let now = self.now();
        let limits = self.limits.clone();
        let tx = self.db.transaction()?;
        let mailbox: Option<(i64, i64, i64)> = tx
            .query_row("SELECT next, count, bytes FROM mailboxes WHERE id = ?1", params![id], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))
            .optional()?;
        let (next, count, bytes) = match mailbox {
            Some(m) => m,
            None => {
                let made: i64 = tx.query_row("SELECT COUNT(*) FROM mailboxes WHERE created_at > ?1", params![now - 60 * 60 * 1000], |row| row.get(0))?;
                if made >= limits.new_mailboxes_per_hour {
                    return Ok(Frame::Refused { reason: "too many new mailboxes".into() });
                }
                tx.execute("INSERT INTO mailboxes (id, next, dropped, created_at, written_at, count, bytes) VALUES (?1, 1, 0, ?2, ?2, 0, 0)", params![id, now])?;
                (1, 0, 0)
            }
        };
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
            "UPDATE mailboxes SET next = ?2, written_at = ?3, count = ?4, bytes = ?5 WHERE id = ?1",
            params![id, next + records.len() as i64, now, count - replaced_count + records.len() as i64, bytes - replaced_bytes + added],
        )?;
        tx.commit()?;
        Ok(Frame::Stored { positions })
    }

    pub fn fetch(&mut self, capability: &[u8], after: u64, max: u64) -> rusqlite::Result<Frame> {
        if capability.len() != CAPABILITY_SIZE {
            return Ok(Frame::Refused { reason: "not a capability".into() });
        }
        let id = mailbox_id(capability);
        let mailbox: Option<(i64, i64)> = self
            .db
            .query_row("SELECT next, dropped FROM mailboxes WHERE id = ?1", params![id], |row| Ok((row.get(0)?, row.get(1)?)))
            .optional()?;
        let Some((next, dropped)) = mailbox else {
            return Ok(Frame::Records { oldest: 1, latest: 0, records: Vec::new() });
        };
        let after = i64::try_from(after).unwrap_or(i64::MAX);
        // At most what a device asks for: the frame stays within what it reads
        let max = max.min(MAX_FETCH);
        let mut statement = self.db.prepare_cached("SELECT position, slot, bytes FROM records WHERE mailbox = ?1 AND position > ?2 ORDER BY position")?;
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

    pub fn ack(&mut self, capability: &[u8], reader: &[u8], position: u64) -> rusqlite::Result<Frame> {
        if capability.len() != CAPABILITY_SIZE || reader.len() != READER_SIZE {
            return Ok(Frame::Refused { reason: "not a reader".into() });
        }
        let id = mailbox_id(capability);
        let now = self.now();
        let limits = self.limits.clone();
        let tx = self.db.transaction()?;
        let next: Option<i64> = tx.query_row("SELECT next FROM mailboxes WHERE id = ?1", params![id], |row| row.get(0)).optional()?;
        let Some(next) = next else { return Ok(Frame::Done) };
        let reader = Sha256::digest(reader).to_vec();
        // The readers silent for the retention forgotten first
        tx.execute("DELETE FROM readers WHERE mailbox = ?1 AND at < ?2", params![id, now - limits.retention_ms])?;
        let known: bool = tx.query_row("SELECT COUNT(*) FROM readers WHERE mailbox = ?1 AND reader = ?2", params![id, reader], |row| row.get::<_, i64>(0))? > 0;
        let readers: i64 = tx.query_row("SELECT COUNT(*) FROM readers WHERE mailbox = ?1", params![id], |row| row.get(0))?;
        if !known && readers >= limits.max_readers {
            tx.commit()?;
            return Ok(Frame::Done);
        }
        let position = (i64::try_from(position).unwrap_or(i64::MAX)).min(next - 1);
        tx.execute(
            "INSERT INTO readers (mailbox, reader, position, at) VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT (mailbox, reader) DO UPDATE SET position = MAX(position, ?3), at = ?4",
            params![id, reader, position, now],
        )?;
        // What every reader took leaves the log
        let taken: i64 = tx.query_row("SELECT MIN(position) FROM readers WHERE mailbox = ?1", params![id], |row| row.get(0))?;
        let last: Option<i64> = tx
            .query_row("SELECT MAX(position) FROM records WHERE mailbox = ?1 AND slot IS NULL AND position <= ?2", params![id, taken], |row| row.get(0))?;
        if let Some(last) = last {
            tx.execute("DELETE FROM records WHERE mailbox = ?1 AND slot IS NULL AND position <= ?2", params![id, taken])?;
            tx.execute("UPDATE mailboxes SET dropped = MAX(dropped, ?2) WHERE id = ?1", params![id, last])?;
            recount_one(&tx, &id)?;
        }
        tx.commit()?;
        Ok(Frame::Done)
    }

    /// What the store holds: mailboxes, records, bytes (the metrics).
    pub fn totals(&self) -> rusqlite::Result<(i64, i64, i64)> {
        self.db.query_row("SELECT COUNT(*), COALESCE(SUM(count), 0), COALESCE(SUM(bytes), 0) FROM mailboxes", [], |row| {
            Ok((row.get(0)?, row.get(1)?, row.get(2)?))
        })
    }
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

    const CAP: [u8; 32] = [1; 32];
    const OTHER: [u8; 32] = [2; 32];
    const SLOT: &str = "9310c432532701ca59ec6273478adeb1e61f28b58f90dac4a6fb787fafbe3015";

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
        store.ack(&CAP, &[1; 16], 2).unwrap();
        // One reader only, who took both: dropped (the slot stays)
        let (oldest, _, records) = fetched(store.fetch(&CAP, 0, 1 << 20).unwrap());
        assert_eq!(oldest, 3);
        assert_eq!(records.len(), 1);
        store.put(&CAP, None, vec![record(b"c")]).unwrap();
        store.ack(&CAP, &[2; 16], 0).unwrap();
        store.ack(&CAP, &[1; 16], 4).unwrap();
        assert_eq!(fetched(store.fetch(&CAP, 0, 1 << 20).unwrap()).2.len(), 2, "the second reader holds it back");
        // The second reader silent for the retention: forgotten
        now.fetch_add(20 * DAY, Ordering::SeqCst);
        store.put(&CAP, None, vec![record(b"d")]).unwrap();
        now.fetch_add(11 * DAY, Ordering::SeqCst);
        store.ack(&CAP, &[1; 16], 5).unwrap();
        assert_eq!(fetched(store.fetch(&CAP, 0, 1 << 20).unwrap()).2.len(), 1, "only the slot");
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
    fn a_database_of_each_version_is_migrated_and_a_newer_one_left_as_it_is() {
        let dir = std::env::temp_dir().join(format!("mailbox-store-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("store.db");
        let _ = std::fs::remove_file(&path);
        // Version 0: an empty database
        {
            let mut store = Store::open(&path, Limits::default(), Box::new(|| 1_000)).unwrap();
            store.put(&CAP, None, vec![record(b"kept")]).unwrap();
            store.put(&CAP, Some(SLOT.into()), vec![record(b"slot")]).unwrap();
            store.ack(&CAP, &[1; 16], 0).unwrap();
        }
        // Version 1 opened again: its records, slots and readers kept
        {
            let mut store = Store::open(&path, Limits::default(), Box::new(|| 2_000)).unwrap();
            let (_, _, records) = fetched(store.fetch(&CAP, 0, 1 << 20).unwrap());
            assert_eq!(records.len(), 2);
            let readers: i64 = store.db.query_row("SELECT COUNT(*) FROM readers", [], |row| row.get(0)).unwrap();
            assert_eq!(readers, 1);
        }
        // A newer version: refused, not written over
        {
            let db = Connection::open(&path).unwrap();
            db.pragma_update(None, "user_version", SCHEMA_VERSION + 1).unwrap();
        }
        assert!(matches!(Store::open(&path, Limits::default(), Box::new(|| 0)), Err(OpenError::Newer(_))));
        let db = Connection::open(&path).unwrap();
        let version: i64 = db.query_row("PRAGMA user_version", [], |row| row.get(0)).unwrap();
        assert_eq!(version, SCHEMA_VERSION + 1);
        let kept: i64 = db.query_row("SELECT COUNT(*) FROM records", [], |row| row.get(0)).unwrap();
        assert_eq!(kept, 2);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
