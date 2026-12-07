# Unified E2EE Sync: iroh, OpenMLS, and Modular Engine

This plan replaces the custom channel encryption, custom group key management, dual LAN/Internet transports, and monolithic `SyncEngine` internals with a two-layer standard security stack — **iroh (QUIC + TLS 1.3)** as the single unified transport for both LAN and Internet, and **OpenMLS (RFC 9420)** inside `native/iroh-bridge` for asynchronous group end-to-end encryption, membership epochs, and offline key rotation — paired with targeted `SyncEngine` modularization, a 5-function event-driven CBOR FFI boundary, decoupled three-level protocol versioning, explicit permission modeling, and a hardened `MailboxStore`.

Sync is currently in alpha and protocol version 8 has not been published in any release: no wire or sharing backwards compatibility with version 8 is required, while all local notes and Room storage remain completely preserved.

The responsibilities are assigned following the GRASP principles (Information Expert, Creator, Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected Variations).

## Starting point

Written on 2026-12-06 from the current codebase (`PROTOCOL_VERSION = 8` in `OpenFrame.kt`, `iroh = "=1.4.1"` and `rusqlite = "0.43"` in `native/iroh-bridge/Cargo.toml`).

Today, synchronization spans `pageboard-sync-protocol`, `pageboard-sync`, `pageboard-sync-lan`, `pageboard-sync-iroh`, `pageboard-sync-ui`, `pageboard-native-iroh`, and `native/iroh-bridge` (including the `mailbox_store` binary). A security, reliability, and maintainability audit identified four groups of issues:

### Cryptography and handshake

* **LAN reflection attack and missing session binding:** `SecureChannel` uses the raw static `DocumentKey` in both directions with static AAD (`"pageboard-sync/$PROTOCOL_VERSION"`), random 96-bit nonces, no direction bit, no monotonic sequence counter, and no ephemeral key exchange (no Perfect Forward Secrecy). `SyncEngine.onHello` and `authorize` do not reject `hello.device == device`, allowing an unauthenticated LAN MitM to reflect `Challenge` and `Hello` back to the sender and establish an authenticated session with itself. Frame replay, reordering, and selective suppression are also undetected on LAN.
* **Key reuse without domain separation:** `SecureChannel` and `OperationSeal` both use the raw 32-byte `DocumentKey` directly as an AES-256-GCM key instead of deriving subkeys via HKDF (unlike `MailboxKey`).
* **Pre-verification CBOR decode:** `SignedVersions.open` decodes CBOR via `Cbor.decodeFromByteArray` before verifying the `DeviceIdentity` signature and without calling `cborNestsWithin`, exposing any member or untrusted store to a remote stack overflow (`StackOverflowError` on JVM, uncatchable crash on iOS). `OpenFrame.decode` also omits `cborNestsWithin` (bounded only by `MAX_SIZE = 1024`).
* **Signature and admission gaps:** `Placement.bytes` omits `SpaceRef.writesUpTo` from the signed payload; `SignedMembership` signs raw JSON without a domain-separation prefix; `itemProof` and `DeviceAddress.signedBytes` concatenate fields with `|` without length-prefixing; `DeviceIdentity.fingerprint` truncates SHA-256 to 64 bits (16 hex chars); `DocumentSharing.admitted` does not check `epoch == membership.epoch`, `decodedKey.hash == membership.keyHash`, or `!membership.ended`; `broughtBy` snapshots in shared folders are accepted before owner confirmation without `HybridClock.admits` stamp bounds.

### Offline mailbox and reliability

* **Premature log deletion in `MailboxStore`:** `Store::ack` (`native/iroh-bridge/src/mailbox/store.rs`) and `InMemoryMailboxStore` delete log records up to `MIN(position)` of currently registered `readers`. When a sender writes operations while another member is offline (never registered in `readers`) and then makes a second visit, the sender fetches and `ack`s its own records, causing the store to delete them before the offline member ever visits. Meanwhile, `MailboxSync.operationsToLeave` and `snapshotToLeave` record uploaded items in `MailboxCursor` and never re-upload them after deletion or expiration.
* **No offline key rotation:** When a member is removed (`epoch` increments), offline members see `newKeyMissing = true` in `MailboxStatus` and cannot obtain the new epoch key until they connect directly to an online peer.
* **Server concurrency and DoS weaknesses:** `mailbox::serve` only invokes `store.expire()` when `bridge::accept(endpoint, 60_000)` times out (starved under continuous traffic); all sessions and metrics serialize on a single `Arc<Mutex<Store>>`; the server shares `MAX_INCOMING = 32` with client endpoints; frames exceeding `MAX_FRAME` (`4 MiB + 64 KiB`) stall `bridge::receive` for the full 60s `IDLE_MS` because the stream reader holds `holding` without waking `incoming.recv()`; `mailbox::serve` sleeps `500ms` per session before closing connections; any `READER` holding `MailboxKey.capability` can exhaust the 64 MiB mailbox quota, overwrite slots (`membership`, `versions`), or register 64 dummy readers pinned at position `0`.
* **Packing and reassembly bugs:** `MailboxSync.pack` overestimates entry size by `+32` bytes per operation and silently drops an entry if its encoded CBOR ends up `<= PART_SIZE` (`chunks.size < 2`); `MAX_PARTS` (69) exceeds `MAX_REREADS` (64), preventing reassembly of waiting entries near the 64 MiB limit.

### Runtime bugs, DoS, and platform safety

* **`READER` attachment restart loop:** `ItemSignatures` is kept in memory only. After an app restart, a `READER` holding a received attachment re-signs `AttachmentVersions` with its own identity during `catchUp`, causing recipients to fail `member.role == Role.READER` with `SyncException` in an infinite reconnect loop (similarly for attachments originally signed by a later-removed editor).
* **Unbounded queues and memory spikes:** `onResourceRequest` reads the entire resource (up to 512 MiB) into RAM and pushes all 256 KiB chunks into `Link.outbox` (`Channel.UNLIMITED`) without backpressure (unlike `sendAttachment`, which streams with a `Semaphore(4)`); `Link.pending` has no size cap while `Intake.take` persists proofs to the database before operations are contiguous/applicable; `updatePresence` pushes unbounded presence frames into `Link.outbox` on slow links.
* **Unauthenticated `otherVersionMet` poisoning:** Any unauthenticated stranger sending a 10-byte `OpenFrame` with `protocol != PROTOCOL_VERSION` permanently sets `SyncEngine.otherVersionMet` to `true` for the process lifetime.
* **Silent device identity loss on transient `SecureStore` errors:** `SecureStore.read` on iOS (`errSecInteractionNotAllowed` in background, etc.) and Android (transient Keystore exceptions) returns `null`, indistinguishable from an absent key. `DeviceIdentity.ofThisDevice` and `IrohSecret.ofThisDevice` then generate and overwrite the stored key, permanently losing ownership and membership across all shared documents.
* **FFI thread/runtime overhead and connection bugs:** `IrohChannel` uses `IrohDispatcher` (`limitedParallelism(256)`) with 250ms polling loops per stream; `bridge.rs` has no per-connection stream cap; `IrohTransport.connect` leaks `Opened.channels` on coroutine cancellation; `IrohMailboxStore.open` creates and destroys a new multi-thread Tokio runtime per visit; `LanSync.stop()` calls `engine.stop()` and tears down active `IrohSync` connections; `SyncEngine.workWith` deduplicates `twin` connections by `(documentId, device)` without `via`; `IrohSync.connect` tries only the latest epoch key; `Collaboration.setInternet` omits `library?.spaces()?.isNotEmpty()`.

### Maintainability and extensibility

* **`SyncEngine` God Class:** `SyncEngine.kt` is 2,806 lines combining 12 responsibilities across `Link` (30+ mutable fields, non-`@Volatile` cross-coroutine state) and 7+ locks.
* **Cross-cutting duplication:** Document and space catalog sync duplicate intake and mailbox logic; `LanSync` and `IrohSync` duplicate retry loops and tie-breaking; 18 FFI functions are duplicated across 7 files (`bridge.rs`, `ffi.rs`, `iroh_bridge.h`, `jni.rs`, `IrohBridge.kt`, `IrohJni.kt` on JVM/Android, `IrohCinterop.kt`) with legacy `dv_iroh_*` symbols; `native/iroh-bridge/src/mailbox/cbor.rs` (253 lines) maintains a hand-rolled CBOR codec alongside `kotlinx.serialization.cbor` and `kotlinx.serialization.json`.
* **Rigid protocol coupling:** `PROTOCOL_VERSION = 8` couples wire framing, cryptographic/mailbox key derivation (breaking offline mailboxes on every version bump), and CRDT model/change evolution. `Role.ordinal` encodes authorization precedence (`READER`/`EDITOR`/`OWNER`), making new roles fragile. Silent `catch (_: Exception)` blocks discard diagnostic context.

## Requirements

1. **Standard, audited E2EE cryptography:** Use `iroh` (QUIC + TLS 1.3) for all peer-to-peer and relay transport connections, and **OpenMLS (RFC 9420)** for asynchronous group E2EE, sender authentication, epochs, and offline key rotation. Remove all custom transport encryption (`SecureChannel`) and custom group key derivation/wrapping.
2. **Unified LAN + Internet transport without iOS multicast entitlement:** Run a single `iroh::Endpoint` for both LAN (`RelayMode::Disabled` when Internet sync is off) and Internet (`RelayMode::Custom` plus direct local paths when on). Keep platform-native LAN discovery (`Bonjour`, `NsdManager`, `JmDNS`) solely to discover local `EndpointAddr`s — advertising no plaintext document tags on Wi-Fi and requiring no `com.apple.developer.networking.multicast` entitlement on iOS.
3. **Offline-first parity:** Document edits, catalog edits, membership updates, role/grant changes, and member removals (MLS `Commit` + `Welcome`) work asynchronously through an untrusted `MailboxStore` without premature deletion of unread records, without server-side expiration starvation, and with bounded per-connection and per-mailbox resources.
4. **Bounded streaming for large files and safe attachment auth:** Stream resource chunks (256 KiB) with semaphore backpressure in `onResourceRequest` (matching `sendAttachment`), bound `Link.outbox`, and fix `ItemSignatures` so a `READER` never re-signs received attachments and persisted attachment proofs survive restarts — without introducing `iroh-blobs` or rewriting `DocumentSession`/`Intake`/`SpaceLibrary`.
5. **Decoupled three-level protocol evolution:** Wire transport framing + capability negotiation, MLS group security, and CRDT model/change envelopes version independently. Adding a CRDT operation or third-party `ElementType` never invalidates offline mailboxes or causes opaque QUIC handshake failures.
6. **Pragmatic, maintainable architecture:** Cleanly extract `ConnectionManager`, `MembershipCoordinator`, bounded/conflated `PresenceRelay`, and injectable `SyncDiagnostics` from `SyncEngine` while preserving existing `DocumentSession`, `Intake`, `SpaceLibrary`, and `Collaboration` contracts; replace the 18-function polling FFI with a 5-function event-driven CBOR command/event FFI; replace `Role.ordinal` with explicit `Permission` checks; unify wire serialization on CBOR.
7. **Library rules and user-data safety (`CLAUDE.md`):** Keep sync modules headless (no Compose); ship a single Rust `staticlib` on iOS; keep strict explicit API + ABI dumps; update `THIRD_PARTY_NOTICES.md`; preserve all local user notes across migrations without destructive fallbacks; distinguish "key missing" from "transient OS store error" in `SecureStore` so device identities are never silently overwritten.

## Design

### Responsibilities

| Responsibility | Class / Component (module) | GRASP |
|---|---|---|
| Unified QUIC/TLS 1.3 transport (LAN + Internet + relay) | `UnifiedTransport` (`pageboard-sync-iroh`), `bridge` (`native/iroh-bridge`) | Indirection, Protected Variations |
| Local peer address discovery without multicast entitlement | `LocalPeerDiscovery` (retained slim `pageboard-sync-lan`: `Bonjour`, `NsdManager`, `JmDNS`) | Polymorphism, Protected Variations |
| Group E2EE, epochs, `Welcome`/`Commit`, sender auth, `export_secret` | `MlsEngine` (`native/iroh-bridge`, `openmls` + `sew-mls-crypto`) | Information Expert, Protected Variations |
| Persistent MLS group and key-package state | `MlsStorage` (dedicated versioned `mls.db` via `rusqlite` in `native/iroh-bridge`) | Protected Variations |
| 5-function event-driven CBOR FFI boundary | `SyncNativeBridge` (`native/iroh-bridge` + Kotlin wrapper) | Pure Fabrication, Indirection |
| Peer connection & stream lifecycle, tie-breaking, route metrics | `ConnectionManager` (`pageboard-sync`) | Controller, High Cohesion |
| Explicit roles, permissions, grants, multi-access union | `Permission`, `AccessPolicy`, `MembershipCoordinator` (`pageboard-sync-protocol`, `pageboard-sync`) | Information Expert |
| Ephemeral real-time presence with bounded conflation | `PresenceRelay` (`pageboard-sync`) | High Cohesion |
| Bounded chunked resource & attachment streaming | `SyncEngine` transfer handlers + persisted `ItemSignatures` (`pageboard-sync`) | Information Expert |
| Offline mailbox sync & hardened store service | `MailboxSync` / `MailboxVisits` (`pageboard-sync`), `mailbox_store` (`native/iroh-bridge`) | Controller, Information Expert |
| Structured sync error & lifecycle observability | `SyncDiagnostics` (`pageboard-sync`) | Protected Variations, Low Coupling |
| Non-destructive secret lookup | `SecureStore.readResult` (`pageboard-platform`: `Found`, `NotFound`, `Error`) | Information Expert |

### Unified transport: iroh for LAN + Internet

* **Single `iroh::Endpoint`:** Bound once with the device's Ed25519 key (`IrohSecret`), serving both LAN and Internet traffic on QUIC + TLS 1.3 (native PFS, per-direction keys, anti-replay, stream multiplexing, and immunity to reflection attacks).
* **Relay configuration:** Runs with `RelayMode::Disabled` when Internet sync is off (strictly local traffic, no external servers contacted), and `RelayMode::Custom(relays)` when enabled. On the same Wi-Fi, `iroh` automatically upgrades relayed connections to direct LAN paths.
* **Platform-native local discovery:** `BonjourLanDiscovery` (iOS), `NsdLanDiscovery` (Android), and `JmdnsLanDiscovery` (Desktop) stay in `pageboard-sync-lan` and announce only a minimal service record containing the peer's `EndpointId` and local UDP socket address(es) — **never plaintext document tags**. Discovered `EndpointAddr`s are fed into `iroh`'s static/in-memory `AddressLookup` so QUIC dials peers directly on the LAN without `iroh-mdns-address-lookup` and without requiring `com.apple.developer.networking.multicast` on iOS.
* **Legacy removal:** `LanTransport`, `TcpChannel`, `LanSync`, and `SecureChannel` are retired once the unified transport is live.

### Group E2EE with OpenMLS (RFC 9420)

* **Ciphersuite:** `MLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519` using `openmls` + `sew-mls-crypto` (`MIT OR Apache-2.0`, pure Rust crypto without `MPL-2.0` `hpke-rs*`, cross-compiles cleanly to Android NDK, Desktop, and iOS `arm64`/`sim`).
* **One MLS group per sharing access:** Each document's own sharing and each shared folder (`Space`) maps to one MLS group.
* **Single-owner linearizer:** Because Pageboard already has a single `OWNER` per access, only the `OWNER` issues membership/role/grant `Commit`s for that group. This provides strict linear ordering of epochs `N -> N+1` without a centralized Delivery Service or MLS commit forks.
* **Application metadata in `GroupContextExtensions`:** `Role`s, explicit `Permission` grants (`Grant`), `SpaceRef`s, `writesUpTo` bounds, and `ended` state travel in a versioned CBOR extension inside the MLS `GroupContext`, cryptographically bound to each epoch and authenticated by every `Commit`.
* **Persistent MLS state (`mls.db`):** Stored in a dedicated versioned SQLite database (`PRAGMA user_version`, using `rusqlite` already in `native/iroh-bridge/Cargo.toml`) managed atomically inside Rust. Room schemas in `pageboard-store-room` do not need churn for internal MLS key trees.
* **Invitations and joining:** An invitation carries `(accessId, kind, ownerEndpointId, ownerIdentityFingerprint128, inviteToken, relayHint)`. When joining, the invitee connects to the owner over `iroh` (QUIC/TLS 1.3) and submits `(inviteToken, keyPackage)`. After optional owner approval, the owner commits the new leaf, replies with the MLS `Welcome`, and disseminates the `Commit` to online members and the `MailboxStore` for offline members.
* **Operation authenticity and relayability:**
  * Operations and catalog changes are encrypted for the group using epoch secrets derived from MLS (`PrivateMessage` or AEAD subkeys via `export_secret`).
  * Because offline peers or multi-hop relays may receive older operations after an epoch advance, each operation retains an inner Ed25519 `OperationProof` signed by the author's MLS credential key (checked against the group's leaf/removed-member history and `writesUpTo`), inside an MLS-encrypted envelope so operations can be relayed safely across epochs without retaining unbounded historical MLS decryption ratchet keys.
* **Offline mailbox key derivation and key rotation:**
  * `MailboxKey` (`capability`, `id`, record encryption subkey) is derived per epoch via MLS `export_secret("pageboard-mailbox-v1", ...)` — completely independent of CRDT model versions.
  * When removing a member or rotating keys, the owner posts the MLS `Commit` (`N -> N+1`) to the epoch-`N` mailbox (and/or dedicated commit slot). Offline members fetch the `Commit` from epoch `N`, advance their local MLS state to epoch `N+1` without requiring the owner online, and immediately derive the epoch-`N+1` mailbox credentials. The removed member cannot decrypt epoch-`N+1` traffic or mailbox records (TreeKEM Forward Secrecy and Post-Compromise Security).

### Five-function event-driven CBOR FFI and Rust architecture

* **Minimal FFI surface:** Replace the 18-function polling API (`IrohBridge` + `IrohDispatcher` 256-thread 250ms polling) with 5 coarse-grained CBOR command/event functions:
  1. `pb_sync_init_android` (Android context/JVM setup)
  2. `pb_sync_node_create` (binds node with `IrohSecret`, relay config, and `mls.db` path)
  3. `pb_sync_send_command` (encoded CBOR command: dial, send frame, add/remove MLS member, seal/open operation, export mailbox key, etc.)
  4. `pb_sync_poll_event` (event-driven / blocking wait woken immediately on incoming stream, frame, oversize error, or node close — eliminating 250ms polling loops)
  5. `pb_sync_node_destroy` (clean shutdown)
* **Single runtime and resource bounds:** One Tokio runtime per node serves P2P connections and ephemeral `MailboxStore` client connections (eliminating per-visit Tokio runtime creation). Enforce per-connection `max_concurrent_bidi_streams` limits, reject unauthenticated oversized frames before allocation, and wake receivers immediately when `bridge` detects an oversized frame.
* **Single wire format (CBOR):** Keep `kotlinx.serialization.cbor` in Kotlin and replace hand-rolled `native/iroh-bridge/src/mailbox/cbor.rs` with `serde` + `ciborium` (or `minicbor`), enforcing strict `cborNestsWithin` depth and size bounds before decoding on all untrusted payloads (including `SignedVersions.open` and `OpenFrame.decode`). Rename legacy `dv_iroh_*` C symbols to `pb_sync_*`.

### Hardened `MailboxStore` and bounded file streaming

* **Safe retention and cleanup:** Remove premature log deletion based on `MIN(registered_readers)`. Retain log records for `retention_ms` (30 days) and purge early only when an authenticated epoch/version watermark (or owner-signed purge) confirms delivery across all active group members, or via strict per-mailbox quota eviction only as configured.
* **Server hardening (`mailbox_store`):**
  * Run `store.expire()` on an independent periodic timer (e.g., every 5 minutes), never gated on `accept()` timeouts.
  * Replace the single global `Arc<Mutex<Store>>` with a SQLite WAL connection pool (concurrent readers + dedicated writer actor).
  * Decouple server connection limits from client `MAX_INCOMING = 32` and remove `thread::sleep(500ms)` from session teardown.
  * Enforce read vs. write/slot authorization (per-member write capability or signed slot ownership) so a `READER` cannot fill the mailbox or overwrite `membership`/`versions` slots.
  * Fix `MailboxSync.pack` (`chunks.size < 2` drop bug) and enforce `MAX_REREADS >= MAX_PARTS`.
* **Bounded resource streaming and attachment proofs:**
  * Stream resource chunks (256 KiB) with semaphore backpressure in `onResourceRequest` (matching `sendAttachment`) and bound `Link.outbox` instead of loading up to 512 MiB into RAM at once.
  * Persist original `ItemVersion` signatures in the store and prevent `READER` devices from re-signing received attachments after a restart, eliminating the `READER` disconnect loop without adopting `iroh-blobs` yet.

### Targeted `SyncEngine` cleanup and three-level versioning

* **Clean extractions from `SyncEngine.kt` (preserving `DocumentSession`, `Intake`, and `SpaceLibrary`):**
  * `ConnectionManager`: manages active links keyed by `(accessId, via, peerDevice)`, preventing cross-access `twin` collisions and exposing route/connection metrics.
  * `MembershipCoordinator`: owns `AccessPolicy`, explicit `Permission` checks (`MANAGE_MEMBERS`, `WRITE_OPERATIONS`, `CONFIRM_GIVERS`, `SHARE_INSIDE`, `BRING_SHARED`, `PLACE_IN_SPACES` — zero `Role.ordinal` comparisons), `UnionMembership`, `SpaceSharing`, and multi-access anchoring (fixing `Placement` to sign `SpaceRef.writesUpTo`).
  * `PresenceRelay`: sends real-time presence over a dedicated stream with bounded conflation (newest state wins) so slow peers never OOM `outbox`.
  * `SyncDiagnostics`: injectable structured sink for connection drops, decode errors, clock refusals, and epoch transitions.
  * Bound `Link.pending` (matching `MAX_DEFERRED`) and persist operation proofs only after sequence validation or within a tight cap.
* **Three-level versioning:**
  1. **Wire framing:** Stable ALPN (`pageboard/sync/v2`) + in-band `WireHello(minWireVersion, maxWireVersion, capabilities)` so peers negotiate features cleanly and `otherVersionMet` is triggered only from authenticated/valid peer handshakes (never from unauthenticated strangers).
  2. **Group security:** OpenMLS `Mls10` + versioned `GroupContextExtension`.
  3. **CRDT model / operations:** Versioned change envelope `(changeType, payloadVersion, payload)` preserving unknown third-party `ElementType`s and allowing forward-compatible optional fields without breaking sync.

### Module layout

* `pageboard-platform`: adds `SecureStore.readResult` (`Found`, `NotFound`, `Error`) so transient OS keystore/keychain errors never trigger key regeneration.
* `pageboard-sync-protocol`: wire framing (`WireHello`), explicit `Permission` / `AccessPolicy`, `Invitation`, `SyncTransport`/`SyncChannel` ports, `InMemoryTransport` for deterministic tests. Retires `SecureChannel`, `DocumentKey`, `OperationSeal`, `RecordSeal`.
* `pageboard-sync`: `SyncEngine` with extracted `ConnectionManager`, `MembershipCoordinator`, `PresenceRelay`, `SyncDiagnostics`, plus existing `Intake`, `MailboxSync`, `ChannelMailboxStore`, `InMemoryMailboxStore` — remains headless (no Compose).
* `pageboard-sync-lan`: slimmed to platform-native `LocalPeerDiscovery` (`Bonjour`, `NsdManager`, `JmDNS`) feeding local `EndpointAddr`s; `LanTransport` and `LanSync` removed once unified.
* `pageboard-sync-iroh` + `pageboard-native-iroh`: unified `iroh` + `OpenMLS` + `mls.db` engine behind the 5-function CBOR FFI; remains headless.
* `pageboard-sync-ui`: `Collaboration`, settings, diagnostics check, and `setInternet` fixes.

## Plan

| Phase | Content | Status |
|---|---|---|
| 0. Spike & safe `SecureStore` | Run Rust cross-compile spike in `native/iroh-bridge` (scratch validation) for `openmls` + `sew-mls-crypto` + `iroh = "=1.4.1"` + `rusqlite` across Desktop, Android (3 ABIs), and iOS (`arm64`/`sim`, iOS 15.0); measure binary sizes and verify `cargo-about` permissive licenses. Implement `SecureStore.readResult` (`Found` / `NotFound` / `Error`) on Android, iOS, and JVM so transient OS keystore/keychain errors never overwrite `DeviceIdentity` or `IrohSecret`. | done |
| 1. Rust unified node & CBOR FFI | Implement the 5-function command/event CBOR FFI (`pb_sync_*`), single Tokio runtime per node, per-connection stream caps, immediate oversize-frame wakeup, `openmls` group lifecycle (`create_group`, `key_package`, `add_member` -> `Welcome`+`Commit`, `remove_member` -> `Commit`, `process_message`, `encrypt_application`, `export_secret`), versioned `mls.db` SQLite persistence (`PRAGMA user_version`), and `serde`+`ciborium`/`minicbor` replacing hand-rolled `cbor.rs`; add Rust unit and multi-party tests. | done |
| 2. Unified transport | Wire `Bonjour`, `NsdManager`, and `JmDNS` discovery in `pageboard-sync-lan` into `iroh` local `AddressLookup` (no plaintext document tags, no iOS multicast entitlement); support `RelayMode::Disabled` vs `RelayMode::Custom`; add `WireHello` capability/version negotiation; retire `LanTransport`, `TcpChannel`, `SecureChannel`, and `LanSync`. | done |
| 3. OpenMLS integration & `SyncEngine` cleanup | Wire OpenMLS into `pageboard-sync` replacing `DocumentKey`/`KeyUpdate`/`OperationSeal`/`MailboxKey`; store roles, explicit `Permission` grants (replacing `Role.ordinal`), `SpaceRef`s, and `writesUpTo` in MLS `GroupContextExtensions`; extract `ConnectionManager`, `MembershipCoordinator`, bounded/conflated `PresenceRelay`, and `SyncDiagnostics` while keeping `DocumentSession`, `Intake`, and `SpaceLibrary` intact; fix `onResourceRequest` chunked streaming, `ItemSignatures` `READER` restart loop, bounded `Link.pending` + post-validation proof storage, `Placement` signing `SpaceRef.writesUpTo`, and `SignedVersions.open` `cborNestsWithin`; run JVM and iOS simulator convergence and untrusted-member suites. | done |
| 4. Hardened `MailboxStore`, offline rotation & UI validation | Harden `mailbox_store` (dedicated `expire()` timer, WAL SQLite pool, decoupled server limits without 500ms sleep, safe retention/watermark purge fixing premature `ack` deletion, per-member write/slot authorization, fixed `MailboxSync.pack` & `MAX_REREADS >= MAX_PARTS`); test offline removal + epoch advance via MLS `Commit`; update `pageboard-sync-ui` (`Collaboration`, diagnostics check, `setInternet` space check, 7-language strings, Roborazzi screenshots in Docker); refresh `THIRD_PARTY_NOTICES.md`, `api/` ABI dumps, `consumer-checks/check.sh`, and real-network tests. | done |
| 5. BLAKE3 blobs, multi-tenant JWT auth, silent push & LAN/UI polish | Keep LAN peers reconnecting across relay toggles (endpoint local address info + bound UDP port, stale peer cache eviction, relay-only dial skip); add content-addressed BLAKE3 blobs (`blobs.rs`), multi-tenant JWT auth (`auth.rs` + `SyncTokenProvider`), and silent push wakeup (`syncMailboxNow`, `activeMailboxIds`); refresh `ShareDialog` invitation link/QR live when device transport addresses or internet settings change. | done |

Every phase ends with the verification checks from `CLAUDE.md`:
* `./gradlew jvmTest checkKotlinAbi checkApiDependencies checkNoPrints`
* `./gradlew compileAndroidMain compileKotlinIosSimulatorArm64 :pencilnotes-android:assembleDebug :sample-android:assembleDebug`
* `CARGO_TARGET_DIR=native/build/rust cargo test --manifest-path native/iroh-bridge/Cargo.toml --features dev-relay,mailbox-store`
* `./gradlew :pageboard-sync-protocol:iosSimulatorArm64Test :pageboard-sync:iosSimulatorArm64Test :pageboard-sync-lan:iosSimulatorArm64Test :pageboard-sync-iroh:iosSimulatorArm64Test`
* `./consumer-checks/check.sh` when published APIs or dependencies change, plus running PencilNotes desktop on a scratch data directory (`-Dpageboard.dataDir=...`).

### Phase 0 results

* **Verified Rust crate stack:** `openmls 0.9.2`, `sew-mls-crypto 0.11.7` (`hpke 0.15.1`), `openmls_traits 0.6.0`, `iroh = "=1.4.1"`, `rusqlite 0.43.0` (`bundled`), `ciborium 0.2.2`, `serde 1.0.229`, with `libc 0.2.189` pinned for iOS `netdev` compatibility (alongside `mio 1.2.4`).
* **Permissive license check:** `cargo-about generate` against `native/iroh-bridge/about.toml` exited with `0` errors across all target platforms after replacing `openmls_rust_crypto` (`MPL-2.0` via `hpke-rs*`) with `sew-mls-crypto` (`MIT OR Apache-2.0`).
* **Host OpenMLS lifecycle test:** `two_party_openmls_add_message_export_remove_and_cbor_sqlite` passed (`MlsGroup::new`, `KeyPackage`, `add_members` -> `Commit` + `Welcome`, `StagedWelcome`, `PrivateMessage` exchange, `export_secret` parity, `remove_members` + epoch secret rotation, CBOR round-trip, SQLite `PRAGMA user_version`).
* **Release binary sizes across 6 targets (compiled with LTO, `opt-level = "z"`, iOS deployment target `15.0`):**
  * macOS `aarch64-apple-darwin` (`cdylib`): `1.6M`
  * iOS device `aarch64-apple-ios` (`staticlib`): `8.9M` raw -> `3.7M` after `strip -S`
  * iOS simulator `aarch64-apple-ios-sim` (`staticlib`): `8.8M` raw -> `3.7M` after `strip -S`
  * Android `aarch64-linux-android` (`cdylib`): `1.9M`
  * Android `armv7-linux-androideabi` (`cdylib`): `1.6M`
  * Android `x86_64-linux-android` (`cdylib`): `2.0M`
* **Non-destructive `SecureStore` lookup:** Added `SecureStoreResult` (`Found`, `NotFound`, `Error`) and `SecureStore.readResult` on `jvmMain`, `androidMain`, and `iosMain`; updated `DeviceIdentity.ofThisDevice` and `IrohSecret.ofThisDevice` to throw `IllegalStateException` on transient store errors or corrupt entries instead of overwriting stored identities.

## Decisions

### Taken by the maintainer (2026-12-06)

* **Wire format:** CBOR (`kotlinx.serialization.cbor` in Kotlin + `serde` with `ciborium`/`minicbor` in Rust), no Protobuf — avoids duplicating `.proto` schemas and mappers across CRDT models while keeping `cborNestsWithin` depth/size validation on every untrusted input.
* **Unified transport for LAN + Internet:** All sync runs over `iroh` (QUIC + TLS 1.3), retaining `pageboard-sync-lan` solely for platform-native local discovery (`Bonjour`, `NsdManager`, `JmDNS`). Eliminates dual transport maintenance and custom `SecureChannel` encryption.
* **MLS state persistence:** Dedicated versioned SQLite database (`mls.db`, `PRAGMA user_version`) owned by Rust via `rusqlite`, avoiding Room schema churn and cross-FFI transactional overhead while keeping local notes in Room untouched.
* **FFI mechanism:** Minimal 5-function command/event CBOR C/JNI bridge (`pb_sync_*`), no UniFFI — reuses the existing C/cinterop and `jni-sys` build pipeline while eliminating 250ms polling threads and per-function FFI boilerplate.
* **`iroh-blobs` deferred:** Keep large file transfer on bounded 256 KiB chunked streaming with semaphore backpressure (`onResourceRequest` matching `sendAttachment`) and persisted attachment signatures (`ItemSignatures`), deferring `iroh-blobs` to avoid unnecessary scope and binary growth during alpha.
* **Clean protocol cutover:** Sync is in alpha and protocol version 8 is unreleased, so no v8 wire/sharing backwards compatibility is maintained; all local notes in Room remain preserved untouched.

### Taken by me (revertible)

* **Keep platform-native mDNS (`Bonjour` / `NsdManager` / `JmDNS`) instead of `iroh-mdns-address-lookup`:** Avoids raw UDP multicast sockets and preserves zero new entitlements on iOS.
* **Single-owner MLS committer model:** Maps directly onto Pageboard's existing single-owner model and avoids needing a trusted central Delivery Service for commit ordering.
* **Inner `OperationProof` inside MLS-encrypted envelopes:** Allows multi-hop relaying and verification of historical operations across epoch boundaries without retaining unbounded historical MLS decryption ratchet keys.
* **Targeted `SyncEngine` cleanup rather than a full rewrite:** Preserves `DocumentSession`, `Intake`, `SpaceLibrary`, and `Collaboration` while removing the worst lock/coupling hazards.
* **`sew-mls-crypto` over `openmls_rust_crypto`:** `openmls_rust_crypto` pulls `hpke-rs*` under `MPL-2.0`, which violates `native/iroh-bridge/about.toml`'s permissive-only license policy; `sew-mls-crypto` (`MIT OR Apache-2.0`, built on the `hpke` crate and RustCrypto) implements the same ciphersuite (`MLS_128_DHKEMX25519_AES128GCM_SHA256_Ed25519`) cleanly and builds smaller binaries.

## Left for later

* **Decentralized / multi-owner commit ordering:** Evaluating Ink & Switch's Keyhive / BeeKEM once production-ready and security-audited.
* **PencilNotes backend & push integration:** Wiring `SyncTokenProvider`, APNs/FCM silent push triggers, and a multi-tenant `mailbox_store` deployment into PencilNotes once a hosted backend is introduced (the static relay address + access token UI stays unchanged until then).
