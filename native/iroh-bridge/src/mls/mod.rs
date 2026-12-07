//! OpenMLS (RFC 9420) group E2EE engine persisted in versioned `mls.db`.

pub mod storage;

use openmls::prelude::*;
use sew_mls_crypto::{MlsCrypto, SignatureKeyPair};
use tls_codec::{Deserialize as TlsDeserialize, Serialize as TlsSerialize};

use storage::SqliteStorage;

/// Pageboard's single supported ciphersuite: X25519 + AES-128-GCM + SHA-256 + Ed25519.
pub const CIPHERSUITE: Ciphersuite = Ciphersuite::MLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519;

/// Custom `GroupContextExtension` type carrying Pageboard group metadata (roles, grants, `SpaceRef`s, `writesUpTo`, `ended`).
pub const PAGEBOARD_EXTENSION_TYPE: u16 = 0xFF01;

/// Number of recent epochs whose decryption ratchets remain available for out-of-order/offline messages.
pub const MAX_PAST_EPOCHS: usize = 4;

const META_SIGNER_KEY: &str = "signer_key";
const META_CREDENTIAL_IDENTITY: &str = "credential_identity";

/// Summary of an MLS group's current state returned to callers.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GroupMemberInfo {
    pub identity: Vec<u8>,
    pub signature_key: Vec<u8>,
}

/// Summary of an MLS group's current epoch, extension bytes, and members.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GroupSummary {
    pub group_id: Vec<u8>,
    pub epoch: u64,
    pub extension: Vec<u8>,
    pub members: Vec<GroupMemberInfo>,
    pub active: bool,
}

/// Output of adding a member (and optionally updating group context extensions).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AddMemberResult {
    pub commit: Vec<u8>,
    pub welcome: Vec<u8>,
    pub summary: GroupSummary,
}

/// Output of a state-changing Commit (member removal or extension update).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CommitResult {
    pub commit: Vec<u8>,
    pub summary: GroupSummary,
}

/// Result of processing an incoming MLS protocol message.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ProcessedResult {
    Application {
        sender_identity: Vec<u8>,
        sender_key: Vec<u8>,
        epoch: u64,
        plaintext: Vec<u8>,
    },
    Commit {
        summary: GroupSummary,
        self_removed: bool,
    },
    IgnoredOwnMessage,
}

pub struct PageboardMlsProvider {
    crypto: MlsCrypto,
    storage: SqliteStorage,
}

impl OpenMlsProvider for PageboardMlsProvider {
    type CryptoProvider = MlsCrypto;
    type RandProvider = MlsCrypto;
    type StorageProvider = SqliteStorage;

    fn storage(&self) -> &Self::StorageProvider {
        &self.storage
    }

    fn crypto(&self) -> &Self::CryptoProvider {
        &self.crypto
    }

    fn rand(&self) -> &Self::RandProvider {
        &self.crypto
    }
}

pub struct MlsEngine {
    provider: PageboardMlsProvider,
    signer: SignatureKeyPair,
    credential_identity: Vec<u8>,
}

fn pageboard_capabilities() -> Capabilities {
    Capabilities::new(
        None,
        None,
        Some(&[ExtensionType::Unknown(PAGEBOARD_EXTENSION_TYPE)]),
        None,
        None,
    )
}

fn pageboard_gc_extensions(data: &[u8]) -> Result<Extensions<GroupContext>, String> {
    Extensions::from_vec(vec![
        Extension::Unknown(PAGEBOARD_EXTENSION_TYPE, UnknownExtension(data.to_vec())),
        Extension::RequiredCapabilities(RequiredCapabilitiesExtension::new(
            &[ExtensionType::Unknown(PAGEBOARD_EXTENSION_TYPE)],
            &[],
            &[],
        )),
    ])
    .map_err(|e| format!("mls group extensions: {e}"))
}

fn extract_extension(group: &MlsGroup) -> Vec<u8> {
    group
        .extensions()
        .iter()
        .find_map(|ext| match ext {
            Extension::Unknown(ty, UnknownExtension(data)) if *ty == PAGEBOARD_EXTENSION_TYPE => Some(data.clone()),
            _ => None,
        })
        .unwrap_or_default()
}

fn group_summary(group: &MlsGroup) -> GroupSummary {
    let members = group
        .members()
        .map(|m| GroupMemberInfo {
            identity: m.credential.serialized_content().to_vec(),
            signature_key: m.signature_key,
        })
        .collect();
    GroupSummary {
        group_id: group.group_id().as_slice().to_vec(),
        epoch: group.epoch().as_u64(),
        extension: extract_extension(group),
        members,
        active: group.is_active(),
    }
}

fn join_config() -> MlsGroupJoinConfig {
    MlsGroupJoinConfig::builder()
        .wire_format_policy(PURE_CIPHERTEXT_WIRE_FORMAT_POLICY)
        .use_ratchet_tree_extension(true)
        .max_past_epochs(MAX_PAST_EPOCHS)
        .build()
}

impl MlsEngine {
    /// Opens or initializes an MLS engine backed by [db_path] (`None`/empty uses in-memory SQLite).
    pub fn open(db_path: Option<&str>, credential_identity: Vec<u8>) -> Result<Self, String> {
        let storage = SqliteStorage::open(db_path).map_err(|e| format!("open mls storage: {e}"))?;

        let stored_identity = storage.get_meta(META_CREDENTIAL_IDENTITY).map_err(|e| format!("read meta identity: {e}"))?;
        let stored_signer = storage.get_meta(META_SIGNER_KEY).map_err(|e| format!("read meta signer: {e}"))?;

        let (signer, identity) = match (stored_signer, stored_identity) {
            (Some(signer_json), Some(saved_id)) => {
                if !credential_identity.is_empty() && saved_id != credential_identity {
                    return Err("mls database belongs to a different credential_identity".into());
                }
                let signer: SignatureKeyPair =
                    serde_json::from_slice(&signer_json).map_err(|e| format!("decode signer key: {e}"))?;
                signer.store(&storage).map_err(|e| format!("ensure signer stored: {e}"))?;
                (signer, saved_id)
            }
            _ => {
                if credential_identity.is_empty() {
                    return Err("credential_identity cannot be empty".into());
                }
                let signer = SignatureKeyPair::new(CIPHERSUITE.signature_algorithm())
                    .map_err(|e| format!("generate signer: {e:?}"))?;
                signer.store(&storage).map_err(|e| format!("store signer: {e}"))?;
                let signer_json = serde_json::to_vec(&signer).map_err(|e| format!("encode signer: {e}"))?;
                storage.set_meta(META_CREDENTIAL_IDENTITY, &credential_identity).map_err(|e| format!("save identity: {e}"))?;
                storage.set_meta(META_SIGNER_KEY, &signer_json).map_err(|e| format!("save signer: {e}"))?;
                (signer, credential_identity)
            }
        };

        Ok(Self {
            provider: PageboardMlsProvider { crypto: MlsCrypto::default(), storage },
            signer,
            credential_identity: identity,
        })
    }

    pub fn schema_version(&self) -> Result<i64, String> {
        self.provider.storage.schema_version().map_err(|e| format!("schema version: {e}"))
    }

    pub fn credential_identity(&self) -> &[u8] {
        &self.credential_identity
    }

    pub fn signature_public_key(&self) -> Vec<u8> {
        self.signer.to_public_vec()
    }

    fn credential_with_key(&self) -> CredentialWithKey {
        CredentialWithKey {
            credential: BasicCredential::new(self.credential_identity.clone()).into(),
            signature_key: self.signer.to_public_vec().into(),
        }
    }

    fn load_group(&self, group_id: &[u8]) -> Result<MlsGroup, String> {
        let gid = GroupId::from_slice(group_id);
        MlsGroup::load(self.provider.storage(), &gid)
            .map_err(|e| format!("load mls group: {e}"))?
            .ok_or_else(|| "unknown mls group".into())
    }

    pub fn create_group(&self, group_id: &[u8], extension_data: &[u8]) -> Result<GroupSummary, String> {
        if group_id.is_empty() {
            return Err("group_id cannot be empty".into());
        }
        let gid = GroupId::from_slice(group_id);
        if MlsGroup::load(self.provider.storage(), &gid).map_err(|e| format!("check mls group: {e}"))?.is_some() {
            return Err("mls group already exists".into());
        }
        let config = MlsGroupCreateConfig::builder()
            .ciphersuite(CIPHERSUITE)
            .wire_format_policy(PURE_CIPHERTEXT_WIRE_FORMAT_POLICY)
            .use_ratchet_tree_extension(true)
            .max_past_epochs(MAX_PAST_EPOCHS)
            .capabilities(pageboard_capabilities())
            .with_group_context_extensions(pageboard_gc_extensions(extension_data)?)
            .build();
        let group = MlsGroup::new_with_group_id(
            &self.provider,
            &self.signer,
            &config,
            gid,
            self.credential_with_key(),
        )
        .map_err(|e| format!("create mls group: {e}"))?;
        Ok(group_summary(&group))
    }

    pub fn generate_key_package(&self) -> Result<Vec<u8>, String> {
        let kp = KeyPackage::builder()
            .leaf_node_capabilities(pageboard_capabilities())
            .build(CIPHERSUITE, &self.provider, &self.signer, self.credential_with_key())
            .map_err(|e| format!("build key package: {e}"))?;
        kp.key_package().tls_serialize_detached().map_err(|e| format!("serialize key package: {e}"))
    }

    pub fn add_member(
        &self,
        group_id: &[u8],
        key_package_bytes: &[u8],
        new_extension_data: Option<&[u8]>,
    ) -> Result<AddMemberResult, String> {
        let mut group = self.load_group(group_id)?;
        let kp_in = KeyPackageIn::tls_deserialize_exact(key_package_bytes)
            .map_err(|e| format!("deserialize key package: {e}"))?;
        let kp = kp_in
            .validate(self.provider.crypto(), ProtocolVersion::Mls10)
            .map_err(|e| format!("validate key package: {e}"))?;

        let mut builder = group.commit_builder().propose_adds([kp]);
        if let Some(ext) = new_extension_data {
            builder = builder
                .propose_group_context_extensions(pageboard_gc_extensions(ext)?)
                .map_err(|e| format!("propose extension: {e}"))?;
        }
        let bundle = builder
            .load_psks(self.provider.storage())
            .map_err(|e| format!("load psks: {e}"))?
            .build(self.provider.rand(), self.provider.crypto(), &self.signer, |_| true)
            .map_err(|e| format!("build add commit: {e}"))?
            .stage_commit(&self.provider)
            .map_err(|e| format!("stage add commit: {e}"))?;

        let (commit_msg, welcome_opt, _) = bundle.into_messages();
        let welcome_msg = welcome_opt.ok_or_else(|| "openmls did not emit welcome for add".to_string())?;
        group.merge_pending_commit(&self.provider).map_err(|e| format!("merge pending commit: {e}"))?;

        Ok(AddMemberResult {
            commit: commit_msg.tls_serialize_detached().map_err(|e| format!("serialize commit: {e}"))?,
            welcome: welcome_msg.tls_serialize_detached().map_err(|e| format!("serialize welcome: {e}"))?,
            summary: group_summary(&group),
        })
    }

    pub fn remove_member(
        &self,
        group_id: &[u8],
        member_identity: &[u8],
        new_extension_data: Option<&[u8]>,
    ) -> Result<CommitResult, String> {
        let mut group = self.load_group(group_id)?;
        let leaf = group
            .members()
            .find(|m| m.credential.serialized_content() == member_identity)
            .map(|m| m.index)
            .ok_or_else(|| "member not found in mls group".to_string())?;

        let mut builder = group.commit_builder().propose_removals([leaf]);
        if let Some(ext) = new_extension_data {
            builder = builder
                .propose_group_context_extensions(pageboard_gc_extensions(ext)?)
                .map_err(|e| format!("propose extension: {e}"))?;
        }
        let bundle = builder
            .load_psks(self.provider.storage())
            .map_err(|e| format!("load psks: {e}"))?
            .build(self.provider.rand(), self.provider.crypto(), &self.signer, |_| true)
            .map_err(|e| format!("build remove commit: {e}"))?
            .stage_commit(&self.provider)
            .map_err(|e| format!("stage remove commit: {e}"))?;

        let (commit_msg, _, _) = bundle.into_messages();
        group.merge_pending_commit(&self.provider).map_err(|e| format!("merge pending commit: {e}"))?;

        Ok(CommitResult {
            commit: commit_msg.tls_serialize_detached().map_err(|e| format!("serialize commit: {e}"))?,
            summary: group_summary(&group),
        })
    }

    pub fn update_extension(&self, group_id: &[u8], new_extension_data: &[u8]) -> Result<CommitResult, String> {
        let mut group = self.load_group(group_id)?;
        let bundle = group
            .commit_builder()
            .propose_group_context_extensions(pageboard_gc_extensions(new_extension_data)?)
            .map_err(|e| format!("propose extension: {e}"))?
            .load_psks(self.provider.storage())
            .map_err(|e| format!("load psks: {e}"))?
            .build(self.provider.rand(), self.provider.crypto(), &self.signer, |_| true)
            .map_err(|e| format!("build extension commit: {e}"))?
            .stage_commit(&self.provider)
            .map_err(|e| format!("stage extension commit: {e}"))?;

        let (commit_msg, _, _) = bundle.into_messages();
        group.merge_pending_commit(&self.provider).map_err(|e| format!("merge pending commit: {e}"))?;

        Ok(CommitResult {
            commit: commit_msg.tls_serialize_detached().map_err(|e| format!("serialize commit: {e}"))?,
            summary: group_summary(&group),
        })
    }

    pub fn join_from_welcome(&self, welcome_bytes: &[u8]) -> Result<GroupSummary, String> {
        let msg_in = MlsMessageIn::tls_deserialize_exact(welcome_bytes)
            .map_err(|e| format!("deserialize welcome: {e}"))?;
        let welcome = match msg_in.extract() {
            MlsMessageBodyIn::Welcome(welcome) => welcome,
            _ => return Err("message is not an MLS Welcome".into()),
        };
        let staged = StagedWelcome::new_from_welcome(&self.provider, &join_config(), welcome, None)
            .map_err(|e| format!("stage welcome: {e}"))?;
        let group = staged.into_group(&self.provider).map_err(|e| format!("join group from welcome: {e}"))?;
        Ok(group_summary(&group))
    }

    pub fn encrypt_application(&self, group_id: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, String> {
        let mut group = self.load_group(group_id)?;
        if !group.is_active() {
            return Err("mls group is inactive".into());
        }
        let msg = group
            .create_message(&self.provider, &self.signer, plaintext)
            .map_err(|e| format!("encrypt application message: {e}"))?;
        msg.tls_serialize_detached().map_err(|e| format!("serialize application message: {e}"))
    }

    pub fn process_message(
        &self,
        group_id: &[u8],
        message_bytes: &[u8],
        expected_committer: Option<&[u8]>,
    ) -> Result<ProcessedResult, String> {
        let mut group = self.load_group(group_id)?;
        let msg_in = MlsMessageIn::tls_deserialize_exact(message_bytes)
            .map_err(|e| format!("deserialize mls message: {e}"))?;
        let protocol_msg: ProtocolMessage = msg_in
            .try_into_protocol_message()
            .map_err(|e| format!("not a protocol message: {e}"))?;
        let processed = group
            .process_message(&self.provider, protocol_msg)
            .map_err(|e| format!("process mls message: {e}"))?;

        let epoch = processed.epoch().as_u64();
        let sender_identity = processed.credential().serialized_content().to_vec();
        let sender_key = match processed.sender() {
            Sender::Member(leaf) => group
                .members()
                .find(|m| m.index == *leaf)
                .map(|m| m.signature_key)
                .unwrap_or_default(),
            _ => Vec::new(),
        };

        match processed.into_content() {
            ProcessedMessageContent::ApplicationMessage(app) => Ok(ProcessedResult::Application {
                sender_identity,
                sender_key,
                epoch,
                plaintext: app.into_bytes(),
            }),
            ProcessedMessageContent::StagedCommitMessage(staged) => {
                if let Some(expected) = expected_committer
                    && sender_identity != expected
                {
                    return Err("commit sender is not the group owner".into());
                }
                let self_removed = staged.self_removed();
                group.merge_staged_commit(&self.provider, *staged).map_err(|e| format!("merge staged commit: {e}"))?;
                Ok(ProcessedResult::Commit {
                    summary: group_summary(&group),
                    self_removed,
                })
            }
            ProcessedMessageContent::OwnPendingCommit | ProcessedMessageContent::OwnPrivateMessage => {
                Ok(ProcessedResult::IgnoredOwnMessage)
            }
            ProcessedMessageContent::ProposalMessage(_) | ProcessedMessageContent::ExternalJoinProposalMessage(_) => {
                Err("standalone MLS proposals are not accepted; send a signed Commit".into())
            }
        }
    }

    pub fn export_secret(&self, group_id: &[u8], label: &str, context: &[u8], len: usize) -> Result<Vec<u8>, String> {
        let group = self.load_group(group_id)?;
        if !group.is_active() {
            return Err("mls group is inactive".into());
        }
        group
            .export_secret(self.provider.crypto(), label, context, len)
            .map_err(|e| format!("export secret: {e}"))
    }

    pub fn group_info(&self, group_id: &[u8]) -> Result<Option<GroupSummary>, String> {
        let gid = GroupId::from_slice(group_id);
        let group = MlsGroup::load(self.provider.storage(), &gid).map_err(|e| format!("load mls group: {e}"))?;
        Ok(group.as_ref().map(group_summary))
    }

    pub fn delete_group(&self, group_id: &[u8]) -> Result<(), String> {
        let gid = GroupId::from_slice(group_id);
        if let Some(mut group) = MlsGroup::load(self.provider.storage(), &gid).map_err(|e| format!("load mls group: {e}"))? {
            group.delete(self.provider.storage()).map_err(|e| format!("delete mls group: {e}"))?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use std::time::{SystemTime, UNIX_EPOCH};

    struct TempDb(PathBuf);

    impl TempDb {
        fn new(name: &str) -> Self {
            let nanos = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
            let path = std::env::temp_dir().join(format!("pb_mls_test_{name}_{nanos}.db"));
            Self(path)
        }

        fn path_str(&self) -> &str {
            self.0.to_str().unwrap()
        }
    }

    impl Drop for TempDb {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(&self.0);
            let _ = std::fs::remove_file(format!("{}-wal", self.0.display()));
            let _ = std::fs::remove_file(format!("{}-shm", self.0.display()));
        }
    }

    #[test]
    fn sqlite_schema_version_and_newer_rejection() {
        let db = TempDb::new("schema");
        let engine = MlsEngine::open(Some(db.path_str()), b"alice".to_vec()).unwrap();
        assert_eq!(engine.schema_version().unwrap(), 1);
        let pk = engine.signature_public_key();
        drop(engine);

        // Reopen restores the same signer key and identity
        let reopened = MlsEngine::open(Some(db.path_str()), b"alice".to_vec()).unwrap();
        assert_eq!(reopened.signature_public_key(), pk);
        drop(reopened);

        // Reject mismatched credential identity on an existing DB
        assert!(MlsEngine::open(Some(db.path_str()), b"bob".to_vec()).is_err());

        // Bump user_version beyond supported and verify clean error without wiping
        let raw = rusqlite::Connection::open(db.path_str()).unwrap();
        raw.pragma_update(None, "user_version", 999i64).unwrap();
        drop(raw);
        let err = MlsEngine::open(Some(db.path_str()), b"alice".to_vec()).err().unwrap();
        assert!(err.contains("999"), "{err}");
    }

    #[test]
    fn three_party_mls_lifecycle_extensions_rotation_and_persistence() {
        let alice_db = TempDb::new("alice");
        let bob_db = TempDb::new("bob");
        let carol_db = TempDb::new("carol");
        let group_id = b"doc-123".to_vec();

        // 1. Alice creates group with initial GroupContextExtension
        let alice = MlsEngine::open(Some(alice_db.path_str()), b"alice".to_vec()).unwrap();
        let summary_0 = alice.create_group(&group_id, b"ext-v0").unwrap();
        assert_eq!(summary_0.epoch, 0);
        assert_eq!(summary_0.extension, b"ext-v0");
        assert_eq!(summary_0.members.len(), 1);

        // 2. Bob joins via Welcome with updated extension ext-v1
        let bob = MlsEngine::open(Some(bob_db.path_str()), b"bob".to_vec()).unwrap();
        let bob_kp = bob.generate_key_package().unwrap();
        let add_bob = alice.add_member(&group_id, &bob_kp, Some(b"ext-v1")).unwrap();
        assert_eq!(add_bob.summary.epoch, 1);
        assert_eq!(add_bob.summary.extension, b"ext-v1");
        assert_eq!(add_bob.summary.members.len(), 2);

        let bob_joined = bob.join_from_welcome(&add_bob.welcome).unwrap();
        assert_eq!(bob_joined.epoch, 1);
        assert_eq!(bob_joined.extension, b"ext-v1");

        // 3. Carol joins at epoch 2; Bob advances offline via Commit
        let carol = MlsEngine::open(Some(carol_db.path_str()), b"carol".to_vec()).unwrap();
        let carol_kp = carol.generate_key_package().unwrap();
        let add_carol = alice.add_member(&group_id, &carol_kp, Some(b"ext-v2")).unwrap();
        assert_eq!(add_carol.summary.epoch, 2);
        carol.join_from_welcome(&add_carol.welcome).unwrap();

        match bob.process_message(&group_id, &add_carol.commit, Some(b"alice")).unwrap() {
            ProcessedResult::Commit { summary, self_removed } => {
                assert!(!self_removed);
                assert_eq!(summary.epoch, 2);
                assert_eq!(summary.extension, b"ext-v2");
                assert_eq!(summary.members.len(), 3);
            }
            other => panic!("expected commit, got {other:?}"),
        }

        // 4. All three derive the same mailbox secret in epoch 2
        let secret_a2 = alice.export_secret(&group_id, "pageboard-mailbox-v1", b"epoch2", 32).unwrap();
        let secret_b2 = bob.export_secret(&group_id, "pageboard-mailbox-v1", b"epoch2", 32).unwrap();
        let secret_c2 = carol.export_secret(&group_id, "pageboard-mailbox-v1", b"epoch2", 32).unwrap();
        assert_eq!(secret_a2, secret_b2);
        assert_eq!(secret_a2, secret_c2);

        // 5. Reopen all three engines from mls.db on disk to verify persistence
        drop(alice);
        drop(bob);
        drop(carol);
        let alice = MlsEngine::open(Some(alice_db.path_str()), b"alice".to_vec()).unwrap();
        let bob = MlsEngine::open(Some(bob_db.path_str()), b"bob".to_vec()).unwrap();
        let carol = MlsEngine::open(Some(carol_db.path_str()), b"carol".to_vec()).unwrap();

        // Application message round-trip after restart
        let cipher = alice.encrypt_application(&group_id, b"hello after restart").unwrap();
        match carol.process_message(&group_id, &cipher, None).unwrap() {
            ProcessedResult::Application { sender_identity, sender_key, epoch, plaintext } => {
                assert_eq!(sender_identity, b"alice");
                assert_eq!(sender_key, alice.signature_public_key());
                assert_eq!(epoch, 2);
                assert_eq!(plaintext, b"hello after restart");
            }
            other => panic!("expected application message, got {other:?}"),
        }

        // 6. Alice removes Bob -> Carol advances via Commit, mailbox secret rotates, Bob cannot decrypt epoch 3
        let remove_bob = alice.remove_member(&group_id, b"bob", Some(b"ext-v3-no-bob")).unwrap();
        assert_eq!(remove_bob.summary.epoch, 3);
        assert_eq!(remove_bob.summary.members.len(), 2);

        match carol.process_message(&group_id, &remove_bob.commit, Some(b"alice")).unwrap() {
            ProcessedResult::Commit { summary, self_removed } => {
                assert!(!self_removed);
                assert_eq!(summary.epoch, 3);
                assert_eq!(summary.extension, b"ext-v3-no-bob");
            }
            other => panic!("expected commit, got {other:?}"),
        }
        match bob.process_message(&group_id, &remove_bob.commit, Some(b"alice")).unwrap() {
            ProcessedResult::Commit { self_removed, .. } => assert!(self_removed),
            other => panic!("expected self_removed commit, got {other:?}"),
        }
        // Bob is now inactive and cannot encrypt or export secrets
        assert!(bob.encrypt_application(&group_id, b"stale").is_err());

        let secret_a3 = alice.export_secret(&group_id, "pageboard-mailbox-v1", b"epoch2", 32).unwrap();
        let secret_c3 = carol.export_secret(&group_id, "pageboard-mailbox-v1", b"epoch2", 32).unwrap();
        assert_eq!(secret_a3, secret_c3);
        assert_ne!(secret_a2, secret_a3);

        // Epoch 3 message cannot be processed by Bob (removed)
        let secret_msg = alice.encrypt_application(&group_id, b"for carol only").unwrap();
        assert!(bob.process_message(&group_id, &secret_msg, None).is_err());
        match carol.process_message(&group_id, &secret_msg, None).unwrap() {
            ProcessedResult::Application { plaintext, .. } => assert_eq!(plaintext, b"for carol only"),
            other => panic!("expected app msg, got {other:?}"),
        }

        // 7. Standalone group extension update
        let ext_update = alice.update_extension(&group_id, b"ext-v4").unwrap();
        assert_eq!(ext_update.summary.epoch, 4);
        match carol.process_message(&group_id, &ext_update.commit, Some(b"alice")).unwrap() {
            ProcessedResult::Commit { summary, .. } => assert_eq!(summary.extension, b"ext-v4"),
            other => panic!("expected commit, got {other:?}"),
        }

        // 8. Clean delete
        alice.delete_group(&group_id).unwrap();
        assert!(alice.group_info(&group_id).unwrap().is_none());
    }

    #[test]
    fn non_owner_commit_is_rejected_without_mutating_state() {
        let group_id = b"doc-owner-only".to_vec();
        let alice = MlsEngine::open(None, b"alice".to_vec()).unwrap();
        alice.create_group(&group_id, b"ext-0").unwrap();
        let bob = MlsEngine::open(None, b"bob".to_vec()).unwrap();
        let bob_kp = bob.generate_key_package().unwrap();
        let add_bob = alice.add_member(&group_id, &bob_kp, Some(b"ext-1")).unwrap();
        bob.join_from_welcome(&add_bob.welcome).unwrap();

        let carol = MlsEngine::open(None, b"carol".to_vec()).unwrap();
        let carol_kp = carol.generate_key_package().unwrap();
        let add_carol = alice.add_member(&group_id, &carol_kp, Some(b"ext-2")).unwrap();
        carol.join_from_welcome(&add_carol.welcome).unwrap();
        bob.process_message(&group_id, &add_carol.commit, Some(b"alice")).unwrap();

        // Bob tries to commit a rogue group extension; Carol must reject and keep epoch 2
        let rogue = bob.update_extension(&group_id, b"rogue-ext").unwrap();
        let err = carol.process_message(&group_id, &rogue.commit, Some(b"alice")).err().unwrap();
        assert!(err.contains("owner"), "{err}");
        let info = carol.group_info(&group_id).unwrap().unwrap();
        assert_eq!(info.epoch, 2);
        assert_eq!(info.extension, b"ext-2");
    }
}
