//! Content-addressed BLAKE3 blob storage and streaming transfer over iroh (`pageboard/blobs/1`).
//!
//! Blobs are stored and deduplicated strictly by their 32-byte BLAKE3 digest (64-char lowercase
//! hex), verified incrementally upon read and network fetch, and bound safely to [MAX_BLOB_SIZE].

use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use iroh::endpoint::Connection;
use iroh::{Endpoint, EndpointAddr};
use tokio::sync::Semaphore;

/// Dedicated iroh ALPN for content-addressed BLAKE3 blob transfers.
pub const BLOB_ALPN: &[u8] = b"pageboard/blobs/1";

/// Maximum size permitted for any single content-addressed blob (64 MiB).
pub const MAX_BLOB_SIZE: usize = 64 * 1024 * 1024;

const CHUNK_SIZE: usize = 64 * 1024;
const MAX_CONCURRENT_STREAMS: usize = 8;

/// Local content-addressed blob repository backed by an optional directory or in-memory map.
pub struct BlobStore {
    dir: Option<PathBuf>,
    memory: Mutex<HashMap<String, Vec<u8>>>,
}

impl BlobStore {
    /// Opens a blob store rooted at [dir] (creating it if absent) or in memory when `None`.
    pub fn new(dir: Option<PathBuf>) -> Result<Self, String> {
        if let Some(ref root) = dir {
            fs::create_dir_all(root).map_err(|e| format!("blob dir: {e}"))?;
        }
        Ok(Self {
            dir,
            memory: Mutex::new(HashMap::new()),
        })
    }

    /// Creates an in-memory blob store for nodes without persistent disk storage configured.
    pub fn in_memory() -> Self {
        Self {
            dir: None,
            memory: Mutex::new(HashMap::new()),
        }
    }

    /// Computes the lowercase 64-char hex BLAKE3 digest of [bytes].
    pub fn hash_bytes(bytes: &[u8]) -> String {
        blake3::hash(bytes).to_hex().to_string()
    }

    /// Stores [bytes] by content digest, deduplicating identical blobs and returning `(hash, len)`.
    pub fn put(&self, bytes: &[u8]) -> Result<(String, u64), String> {
        if bytes.len() > MAX_BLOB_SIZE {
            return Err(format!("blob size {} exceeds limit {MAX_BLOB_SIZE}", bytes.len()));
        }
        let hash = Self::hash_bytes(bytes);
        let len = bytes.len() as u64;
        if let Some(ref root) = self.dir {
            let final_path = root.join(format!("{hash}.blob"));
            if final_path.exists() {
                return Ok((hash, len));
            }
            let tmp_path = root.join(format!("{hash}.{}.tmp", std::process::id()));
            fs::write(&tmp_path, bytes).map_err(|e| format!("write blob: {e}"))?;
            if let Err(e) = fs::rename(&tmp_path, &final_path) {
                let _ = fs::remove_file(&tmp_path);
                if !final_path.exists() {
                    return Err(format!("commit blob: {e}"));
                }
            }
        } else {
            let mut guard = self.memory.lock().unwrap();
            guard.entry(hash.clone()).or_insert_with(|| bytes.to_vec());
        }
        Ok((hash, len))
    }

    /// Returns whether a blob with valid 64-char hex [hash] exists in this store.
    pub fn has(&self, hash: &str) -> bool {
        if parse_hash(hash).is_none() {
            return false;
        }
        if let Some(ref root) = self.dir {
            root.join(format!("{hash}.blob")).is_file()
        } else {
            self.memory.lock().unwrap().contains_key(hash)
        }
    }

    /// Reads and BLAKE3-verifies the blob identified by [hash], or `Ok(None)` if absent.
    pub fn get(&self, hash: &str) -> Result<Option<Vec<u8>>, String> {
        let Some(_) = parse_hash(hash) else {
            return Err("invalid blake3 hash".into());
        };
        let bytes = if let Some(ref root) = self.dir {
            let path = root.join(format!("{hash}.blob"));
            if !path.is_file() {
                return Ok(None);
            }
            fs::read(&path).map_err(|e| format!("read blob: {e}"))?
        } else {
            let Some(data) = self.memory.lock().unwrap().get(hash).cloned() else {
                return Ok(None);
            };
            data
        };
        if Self::hash_bytes(&bytes) != hash {
            return Err(format!("blob {hash} failed integrity check"));
        }
        Ok(Some(bytes))
    }

    /// Deletes the blob identified by [hash], returning whether it existed.
    pub fn delete(&self, hash: &str) -> Result<bool, String> {
        let Some(_) = parse_hash(hash) else {
            return Err("invalid blake3 hash".into());
        };
        if let Some(ref root) = self.dir {
            let path = root.join(format!("{hash}.blob"));
            if !path.exists() {
                return Ok(false);
            }
            fs::remove_file(&path).map_err(|e| format!("delete blob: {e}"))?;
            Ok(true)
        } else {
            Ok(self.memory.lock().unwrap().remove(hash).is_some())
        }
    }
}

/// Parses a strictly lowercase 64-char hex digest into raw 32 bytes.
pub fn parse_hash(hash: &str) -> Option<[u8; 32]> {
    if hash.len() != 64 || !hash.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
        return None;
    }
    let mut out = [0u8; 32];
    let bytes = hash.as_bytes();
    for i in 0..32 {
        let hi = hex_nibble(bytes[i * 2])?;
        let lo = hex_nibble(bytes[i * 2 + 1])?;
        out[i] = (hi << 4) | lo;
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

fn hex_lower(digest: &[u8; 32]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(64);
    for &b in digest {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

/// Serves incoming `pageboard/blobs/1` requests over [connection] from [store].
pub async fn serve_connection(connection: Connection, store: Arc<BlobStore>) {
    let limit = Arc::new(Semaphore::new(MAX_CONCURRENT_STREAMS));
    loop {
        let Ok((mut send, mut recv)) = connection.accept_bi().await else {
            break;
        };
        let Ok(permit) = limit.clone().acquire_owned().await else {
            break;
        };
        let store = store.clone();
        tokio::spawn(async move {
            let _permit = permit;
            let mut req = [0u8; 32];
            if recv.read_exact(&mut req).await.is_err() {
                return;
            }
            let hash = hex_lower(&req);
            match store.get(&hash) {
                Ok(Some(data)) => {
                    if send.write_all(&[1u8]).await.is_err() {
                        return;
                    }
                    let len = (data.len() as u64).to_be_bytes();
                    if send.write_all(&len).await.is_err() {
                        return;
                    }
                    for chunk in data.chunks(CHUNK_SIZE) {
                        if send.write_all(chunk).await.is_err() {
                            return;
                        }
                    }
                }
                _ => {
                    let _ = send.write_all(&[0u8]).await;
                }
            }
            let _ = send.finish();
        });
    }
}

/// Fetches and BLAKE3-verifies [hash] from [addr] (or returns immediately from local [store]).
pub async fn fetch_blob(
    endpoint: &Endpoint,
    addr: EndpointAddr,
    hash: &str,
    store: &BlobStore,
    timeout: Duration,
) -> Result<Vec<u8>, String> {
    let digest = parse_hash(hash).ok_or_else(|| "invalid blake3 hash".to_string())?;
    if let Some(existing) = store.get(hash)? {
        return Ok(existing);
    }

    let conn = tokio::time::timeout(timeout, endpoint.connect(addr, BLOB_ALPN))
        .await
        .map_err(|_| "blob connect timeout".to_string())?
        .map_err(|e| format!("blob connect: {e}"))?;

    let result = tokio::time::timeout(timeout, async {
        let (mut send, mut recv) = conn.open_bi().await.map_err(|e| format!("blob open stream: {e}"))?;
        send.write_all(&digest).await.map_err(|e| format!("blob request: {e}"))?;
        let _ = send.finish();

        let mut status = [0u8; 1];
        recv.read_exact(&mut status).await.map_err(|e| format!("blob status: {e}"))?;
        if status[0] != 1 {
            return Err("blob not found".to_string());
        }
        let mut len_buf = [0u8; 8];
        recv.read_exact(&mut len_buf).await.map_err(|e| format!("blob length: {e}"))?;
        let total = u64::from_be_bytes(len_buf) as usize;
        if total > MAX_BLOB_SIZE {
            return Err(format!("blob size {total} exceeds limit {MAX_BLOB_SIZE}"));
        }

        let mut data = Vec::with_capacity(total.min(CHUNK_SIZE * 4));
        let mut hasher = blake3::Hasher::new();
        let mut remaining = total;
        let mut buf = vec![0u8; CHUNK_SIZE.min(remaining.max(1))];
        while remaining > 0 {
            let take = remaining.min(buf.len());
            recv.read_exact(&mut buf[..take]).await.map_err(|e| format!("blob read: {e}"))?;
            hasher.update(&buf[..take]);
            data.extend_from_slice(&buf[..take]);
            remaining -= take;
        }
        if hasher.finalize().as_bytes() != &digest {
            return Err("downloaded blob failed blake3 verification".to_string());
        }
        store.put(&data)?;
        Ok(data)
    })
    .await
    .map_err(|_| "blob transfer timeout".to_string())?;

    conn.close(0u32.into(), b"done");
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use iroh::address_lookup::memory::MemoryLookup;
    use iroh::endpoint::presets;
    use iroh::{RelayMode, SecretKey};

    #[test]
    fn put_deduplicates_and_get_verifies_integrity_on_disk() {
        let dir = std::env::temp_dir().join(format!("pb-blobs-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let store = BlobStore::new(Some(dir.clone())).unwrap();

        let payload = b"content-addressed attachment bytes".to_vec();
        let (h1, len1) = store.put(&payload).unwrap();
        let (h2, len2) = store.put(&payload).unwrap();
        assert_eq!(h1, h2);
        assert_eq!(len1, payload.len() as u64);
        assert_eq!(len1, len2);
        assert!(store.has(&h1));
        assert_eq!(store.get(&h1).unwrap(), Some(payload.clone()));

        // Tampering with the backing blob file must fail BLAKE3 verification on read.
        fs::write(dir.join(format!("{h1}.blob")), b"corrupted payload").unwrap();
        assert!(store.get(&h1).is_err());

        assert!(store.delete(&h1).unwrap());
        assert!(!store.has(&h1));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn two_endpoints_transfer_blob_over_blob_alpn_and_cache_locally() {
        let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
        rt.block_on(async {
            let server_store = Arc::new(BlobStore::in_memory());
            let payload = vec![0x5Au8; 150_000];
            let (hash, _) = server_store.put(&payload).unwrap();

            let server_ep = Endpoint::builder(presets::Minimal)
                .secret_key(SecretKey::generate())
                .alpns(vec![BLOB_ALPN.to_vec()])
                .relay_mode(RelayMode::Disabled)
                .bind()
                .await
                .unwrap();

            let server_addr = server_ep.addr();
            let store_clone = server_store.clone();
            let ep_clone = server_ep.clone();
            let server_task = tokio::spawn(async move {
                if let Some(incoming) = ep_clone.accept().await
                    && let Ok(conn) = incoming.await
                {
                    serve_connection(conn, store_clone).await;
                }
            });

            let lookup = MemoryLookup::new();
            lookup.set_endpoint_info(server_addr.clone());
            let client_ep = Endpoint::builder(presets::Minimal)
                .secret_key(SecretKey::generate())
                .relay_mode(RelayMode::Disabled)
                .address_lookup(lookup)
                .bind()
                .await
                .unwrap();

            let client_store = BlobStore::in_memory();
            let fetched = fetch_blob(&client_ep, server_addr.clone(), &hash, &client_store, Duration::from_secs(5))
                .await
                .unwrap();
            assert_eq!(fetched, payload);
            assert!(client_store.has(&hash));

            // Subsequent fetch hits local store immediately even if peer is gone.
            server_ep.close().await;
            server_task.abort();
            let cached = fetch_blob(&client_ep, server_addr, &hash, &client_store, Duration::from_millis(200))
                .await
                .unwrap();
            assert_eq!(cached, payload);
            client_ep.close().await;
        });
    }
}
