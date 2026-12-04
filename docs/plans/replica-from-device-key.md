# A replica bound to its device

Every change of a document or of a shared folder is made by a replica, and a device takes an
operation only signed by the device of its replica. Today a replica is a random identifier of the
store, and which device it belongs to is said by the memberships: two memberships may say it
differently. This plan makes the replica a function of the device's key. A replica then says its
device by construction, and no membership can say otherwise.

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

Left for later by [shared-access.md](shared-access.md): "a replica bound to its device by
construction (derived from the device's key), which would make `deviceOf` conflicts impossible".
Originally drafted on 2026-11-25, then updated for `main` at `8ccc288b` (protocol 7, Room schema
29, after the first `0.1.0` release on Maven Central).

### How a replica is made and kept

* `OperationLog.replicaId()`, "this device in the changes of the documents", is made the first
  time it is asked, as a random UUID (`newElementId()`), and kept by the store. It is the one row
  of the table `replica` in Room (`ReplicaEntity`), and `StoredIndex.replicaId` in the key-value
  store. It never changes afterwards.
* It is read by `OpenDocuments` for every `DocumentSession` (the stamps and the sequences of its
  operations), by `SpaceLibrary` for the changes of the catalogs, by `SyncEngine.replica()`, and
  by `Collaboration` (`LanSync`) as the name of the device on the local network.
* It is written in:
  * `OperationId` and `Stamp` (`time.counter.replica`, the ties broken by the replica);
  * the version vectors, the versions of the texts, the stamps of every piece of a document and of
    a catalog;
  * the tables `operations`, `operation_bases`, `operation_proofs`, `catalog_operations` and
    `catalog_proofs`;
  * the pieces `broughtBy`, `giver` and `arrivals` of the catalog items, and `ConfirmGiver`.

### How a device is known

* `DeviceIdentity` is an ECDSA P-256 key pair. Its `publicKey` names the device in the
  memberships, and it signs the hellos, the operations, the presence, the versions, the snapshots,
  and the memberships it owns.
* `DeviceIdentity.ofThisDevice()` keeps it in the `SecureStore` under one name,
  `pageboard-sync-identity`: the Keychain on iOS, preferences encrypted by a key of the Android
  Keystore on Android, `<data directory>/secure` on the desktop.
* So each application has an identity of its own. The sample and PencilNotes are two devices, on
  one computer (two data directories) and on one phone (two sandboxes).
* The windows of an application share its one store per process ([instances.md](instances.md)),
  and PencilNotes desktop locks its data directory (`DataDirectoryLock`). Two windows are one
  replica and one device.
* On iOS the Keychain keeps its items when the application is deleted, and the database goes with
  the application. A PencilNotes installed again finds the identity of before and makes a new
  store, so a new replica.
* An application of another developer that opens two stores gets one identity for both from
  `ofThisDevice()`.

### How the memberships bind them

* `Member(device, replica, name, role, writesUpTo)`: the owner names the replica of each member.
  * `Membership.deviceOf(replica)`, `mayWrite`, `knows` and `holds` look the replica up among the
    members and the removed ones.
  * `writesUpTo` bounds the one replica of a member made reader or removed. `Grant.upTo` and
    `SpaceRef.writesUpTo` are by replica.
* `OperationProof` signs `pageboard-sync/operation|<document>|<replica>|<sequence>|` and the
  content. The device that must have signed it is `deviceOf(replica)`.
* With several accesses ([shared-access.md](shared-access.md)), `UnionMembership.deviceOf` takes
  the device every membership naming the replica agrees on.
  * When two name it for different devices (`disagreesOn`), its operations wait (decision 11
    there), told as `WaitingChanges.Reason.DEVICES_DISAGREE`.
  * An honest application never does it. The owner of one access can, to sign in the name of a
    member of another access.
* The catalogs map their replicas to devices the same way: `SpaceSharing.admitsChange`
  (`deviceOf(id.replica)`), `mayGive` (`deviceOf` of the giver, else of who brought the item),
  `mayShareItem` and `Placement.isAllowedBy` (`memberOf(device).replica`).

### Found while writing this plan

Both are on `main` too. Neither is fixed on its own: this plan removes both by construction (see
"What gets simpler").

* **A joiner chooses its replica.**
  * `SyncEngine.onJoinRequest` admits a device with the replica of its `Hello`
    (`DocumentSharing.admit(…, hello.replica, …)`). Nothing checks it against the device.
  * So a joiner can give the replica of a member. While both are members, `deviceOf` takes the
    member (the first), and the joiner's operations are refused.
  * Once the member is removed, the replica is the joiner's. It writes as that member, and the
    member's operations not yet given are refused everywhere, as not signed by the joiner.
* **A member whose store changed writes under a replica nobody names.**
  * PencilNotes installed again on the iPhone has the identity of before (the Keychain) and a new
    replica. Joining again admits it as it is, its replica of before kept (`onJoinRequest`, when
    `memberOf(hello.device)` is not `null`).
  * Its changes wait as `UNKNOWN_DEVICE` on every device, for good.

### What the maintainer's data has

The copy of the PencilNotes database of the MacBook, read in phase 1 of
[shared-access.md](shared-access.md), had 40 sharing states: 38 through the shared library and 2
shared on their own, none with several accesses. So no replica of before was named for two
devices there.

## Requirements

1. **Bound by construction.**
   * From a replica and a device key, any device tells whether that device makes the operations
     of that replica, with no membership.
   * No membership, and no union of memberships, can make a replica made after this plan another
     device's.
2. **One replica per store, never used twice.** A new store never takes a replica that another
   store used, even with an identity of before. This covers an application installed again, a
   database deleted and the second store of an application. Two stores never share a replica.
3. **Several stores on one device.** Each of these works as today:
   * the sample and PencilNotes on one device;
   * an application with several stores;
   * the windows of one application.

   Each store writes as one replica, and the windows of a process share it.
4. **The history is kept as it is.**
   * Nothing made under the replicas of before is rewritten or removed: the operations, their
     proofs, the stamps of the documents and of the catalogs, the pieces `broughtBy` and `giver`.
   * After the update they are given on and checked as before (both over live connections and through
     mailboxes).
   * What a device made before its update and had not given yet reaches the others after it.
5. **Every stored format it touches has a tested migration:**
   * Room with `MigrationTestHelper` (schema 29 -> 30);
   * the key-value store, with a value of before;
   * the memberships kept as their owners signed them.
6. **The members are not trusted** ([untrusted-members.md](untrusted-members.md),
   [shared-access.md](shared-access.md)).
   * An operation is taken only signed by the device of its replica.
   * Nothing a member sends makes it the device of another member's replica, of before or new.
7. **Protocol.** What travels changes:
   * the changes are listed, and `ProtocolFormatTest` is re-recorded;
   * the version is 8 (`PROTOCOL_VERSION = 8`, agreed with the maintainer for the next release);
   * devices on protocol 7 need not sync with it (`MailboxKey` and `RecordSeal` also follow
     `PROTOCOL_VERSION`).
8. **The rules of the libraries.**
   * The headless modules stay without Compose.
   * The ABI changes are meant and recorded, avoiding unnecessary breaking changes to `pageboard-store`,
     `pageboard-sync`, and `pageboard-sync-ui` after `0.1.0` so partial releases remain bounded.
   * The `Module.md` of `pageboard-sync` and `pageboard-sync-protocol` explain replicas and stores
     to other applications.
   * `consumer-checks` is updated.

## Design

### Responsibilities

| Responsibility | Class (module) | GRASP |
|---|---|---|
| The replica of a device key, its form, whether a replica is a device's | `Replica` (`pageboard-sync-protocol`, new): `of(publicKey)`, `isDerived(replica)`, `isOf(replica, device)` | Information Expert, Pure Fabrication |
| An identity kept under a name of its own | `DeviceIdentity.ofThisDevice(slot)` (`ofThisDevice()` keeps the default slot) | Information Expert |
| The identity of a store, one per store, and the binding of the store to it | `StoreIdentity.of(store)` (`pageboard-sync`, new): it sees the store and the identity, which do not know each other | Creator, Indirection, Pure Fabrication |
| Which replicas wrote in a store (the current one, the ones of before) and the slot of its identity | `OperationLog`: `replicaId`, `storedReplicaId`, `formerReplicaIds`, `identitySlot`, `bindReplica`; `RoomDocumentStore`, `KeyValueDocumentStore` | Information Expert |
| The device of a replica in one membership: by construction, else the replica of before its owner named | `Membership.deviceOf`, `knows`, `mayWrite`, `holds`; `Member.replica` (of before), `Member.writesUpTo`, `Member.deviceWritesUpTo` (new) | Information Expert, Protected Variations |
| The device of a replica across the accesses | `UnionMembership`, unchanged: its disagreement can only concern a replica of before | Information Expert |
| Signing what this store made, its operations of before included | `SyncEngine.seal`, catalog sealing, `Intake`, and `MailboxSync`, with `formerReplicaIds` | Controller |
| Admitting a device, its replica following from its key | `DocumentSharing.admit` without a replica, `SyncEngine.onJoinRequest` | Controller |
| Who gives a document of a space, who may share inside it | `SpaceSharing.mayGive`, `mayShareItem`, `Placement.isAllowedBy`, with `Replica.isOf` | Information Expert |
| Binding the stores before anything opens them | the applications: `PencilNotesData` / `PencilNotesServices`, `consumer-checks/sync-jvm` | Controller |

The model and the stores keep a replica as an opaque string, as today. Only
`pageboard-sync-protocol` and `pageboard-sync` (and `pageboard-sync-ui`) know that it comes from
a key (Low Coupling).

### The derivation

* `Replica.of(publicKey)`: the first 32 hexadecimal characters (128 bits) of the SHA-256 of
  `pageboard-sync/replica|` followed by the public key, as `DeviceIdentity.publicKey` writes it.
  * **128 bits.** Making a key whose replica is the one of another device is a second preimage,
    out of reach. The 64 bits of `DeviceIdentity.fingerprint` are a short name, not a binding.
  * **Lowercase hexadecimal.** It works as a name on the local network (DNS-SD compares names
    without case) and in the text order of the stamps, as a UUID does today.
  * **A form of its own.** A replica of before is a UUID (36 characters with hyphens). A derived
    replica is 32 hexadecimal characters with no hyphen. `Replica.isDerived` tells them apart.
  * **Shorter.** Every stamp written after the update is 4 characters shorter than with a UUID.
* `Replica.isOf(replica, device)` is `replica == Replica.of(device)`. A membership keeps maps
  from `Replica.of(device)` to the member/removed entry, made once, for its members and its
  removed ones.
* Ties between stamps are still broken by the replica. Every device compares the same strings,
  of before or new.

### One identity per store

The replica is the device's key alone, so a store and its identity go together: a store takes an
identity no other store took.

* **Why not the identity found in place?**
  * On iOS, PencilNotes installed again finds the identity of before in the Keychain and makes a
    new database. With that identity, its replica would be the one of the store of before, and
    its sequences would start again at 1.
  * An operation the store of before gave to one device and not to another would then come again
    with the same identity and another content. The two devices would keep different ones,
    without a word.
  * On the desktop, deleting `database.db` and keeping `secure/` does the same.
* **The slot.**
  * `DeviceIdentity.ofThisDevice(slot)` keeps an identity under a name of the `SecureStore`.
  * `ofThisDevice()` stays, with `DeviceIdentity.DEFAULT_SLOT` (`pageboard-sync-identity`). Its
    value keeps its format.
  * The store keeps the slot of its identity, written with its replica.
* **`StoreIdentity.of(store)`**, called by the application at start, before any document, catalog
  or engine uses the store:
  1. **The slot.** The one the store keeps, if any. Otherwise:
     * `DeviceIdentity.DEFAULT_SLOT` for a store of before (one that already has `storedReplicaId() != null`):
       the identity its memberships name;
     * a new slot `pageboard-sync-identity-<random>` for a new store (`storedReplicaId() == null`).
  2. **The identity** of that slot, made the first time.
  3. **The replica.** If `storedReplicaId()` is not `Replica.of(identity)` or `identitySlot()` is
     not `slot`, the store keeps any existing replica among its replicas of before and takes the
     new one with the slot, in one transaction (`bindReplica`).
* **What follows:**
  * A store of before keeps its device. The memberships name that device already, so they take its
    new replica as it is.
  * A new store is a new device, even on a phone that had the application before. It joins as any
    device. The identity of before stays in the Keychain, unused.
  * An identity lost (the Keychain reset, the database restored on another phone) is made again
    in the same slot, and the store takes its replica. It is a new device for the others, as it is
    today when the identity is lost.
  * Two stores of one application have two slots, two identities and two replicas. To the others
    they are two devices, as the sample and PencilNotes are already.
  * A store that never syncs (no `StoreIdentity`) makes a UUID as today. It is bound the day its
    application syncs, and the UUID becomes its replica of before.
* **The engine requires it.**
  * `SyncEngine` checks that its store's `replicaId()` equals `Replica.of(identity.publicKey)`,
    failing with an `IllegalStateException` naming `StoreIdentity` when it is not bound.
  * `SyncEngine`'s default `identity = DeviceIdentity.generate()` stays for binary compatibility;
    its own runtime check ensures any unbound store fails immediately when sync starts.

### The replicas of before

Every replica made before this plan is a UUID that says nothing of its device. Its operations are
in the logs of the members, with proofs signed over the UUID. Its stamps are in the documents and
the catalogs.

| Way | What it means | Taken? |
|---|---|---|
| Rewrite them under the new replicas | Change the operations, the proofs, the stamps and the version vectors of every store | No: the proofs of the other devices cannot be signed again, and stored notes are never rewritten |
| Map them: a table from each old replica to its device's new one, signed by that device | The new replica would vouch for the old one | No: a device's word that a UUID is its own proves nothing. Another device can say the same of the same UUID, and the conflict is back |
| Fold them into the snapshots: stop giving them after the update | They travel only inside the snapshot of a giver | No: what a device made before updating and had not given would stay on that device (requirement 4) |
| **Keep them, named as before** | Kept and given as they are. Each one's device is the one the memberships of before name (`Member.replica`), checked across the accesses as today | **Agreed** (decision 2): the conflict stays possible for them, and only for them |

So, with the agreed way:

* **`Member.replica` is the replica of before** of the member, as its owner named it, and `""`
  for a member that has none. A new member has none.
* **Who names one.**
  * Every member of the memberships signed before the update has one there, kept as it is.
  * After the update, an owner names one for itself only: when it shares a document, the replica
    of before of its own store, if it has one.
  * An owner never names one for another device: it could not know that it is that device's (the
    hole above).
* **The derived form is ignored there.** A `Member.replica` in the derived form is ignored: it
  could otherwise make a device's replica another device's.
* **The disagreement stays for them.** `UnionMembership.disagreesOn` and `DEVICES_DISAGREE` stay
  for the replicas of before. They cannot concern a replica made after.
* **The set is closed.** A bound store never makes a replica of before again. The only ones made
  after the update are the UUIDs of stores used without an identity, until their application
  syncs.
* **This device's own.**
  * The engine (both over live connections and in `MailboxSync`) signs the operations of the
    store's current replica, and of its replicas of before that a membership names for its identity
    (`formerReplicaIds`), and skips saving proofs for its own operations in `Intake`.
  * A replica of before that no membership of the document names for it (a document never shared
    before, brought into a shared folder by a member) is not given. Its changes travel in the
    snapshot of the giver, and nothing waits for them on the other devices.
* **The day of the update.**
  * The memberships of before need no new signature. They name the devices, and each device's new
    replica follows from its key.
  * An updated device gives the operations it made before and had not given, under its replica
    of before, as before. Its next operations go under its new replica.
* **They fade.** An operation leaves the logs once every member has it (the compaction). After
  that, only the stamps keep its replica.

### The memberships

* **The replica of a member** is `Replica.of(device)`. `Member.replica` holds the replica of
  before, and is not written when empty.
* **The bounds of a member made reader or removed.**
  * `writesUpTo` stays the bound of `replica` (the replica of before), as the memberships of
    before have it.
  * `deviceWritesUpTo` (new, not written when `null`) bounds `Replica.of(device)`. A reader or a
    removed member without it writes nothing under its new replica.
  * Why not one field: `writesUpTo` read with a new meaning in a membership of before would let a
    member made reader before the update write the first operations of its new replica.
* **`Membership.deviceOf(replica)`** is a member or removed device whose `Replica.of` is the
  replica (when `Replica.isDerived(replica)`), else the device whose replica of before it is.
  `knows`, `mayWrite` and `holds` read both accordingly, without letting `Member.replica` override
  a derived replica.
* **When the owner writes bounds** (a member made reader or removed, a grant taken back with
  `Grant.upTo`, an item leaving a folder with `SpaceRef.writesUpTo`), it writes the last sequence
  it has of both replicas of the device.
* **Compaction.** `SyncEngine.compact` checks quiescence against both `Replica.of(member.device)` and
  any non-empty `member.replica`.
* **Admission.** `admit(documentId, device, name, role)` takes no replica (preserving any
  existing non-derived replica of before if the device was already a member or removed).
* **The memberships kept** (`SharingState`, the learned ones too) are read as their owners signed
  them, with their meaning. Nothing is signed again at the update.

### Connections

* **`Hello`** loses `replica`, and `helloProof` loses it too. The device a hello proves has one
  replica, which follows from it. The twins of `workWith` and `surplusOf` are told apart by
  device.
* **`Peer.replica` and `Presence.replica`** are `Replica.of(device)`. `LanSync` names the device
  on the local network by its replica, as now.
* **Unchanged:** `SealedOperation` (the replica in clear, of before or new), `OperationProof`,
  `KnownVersions` (by device), `DocumentHeads`.

### The catalogs

* `CatalogItem.broughtBy`, `giver` and `arrivals`, and `ConfirmGiver.replica`, keep their form.
  The values written after the update are derived replicas.
* `SpaceSharing.admitsChange`, `mayGive` and `mayShareItem`, and `Placement.isAllowedBy`, find the
  device by construction, else through the membership for a replica of before.

### What gets simpler in the sync engine

1. **No replica made after the update can be named for two devices.** `deviceOf` cannot disagree
   on it, and `DEVICES_DISAGREE` concerns the replicas of before only.
2. **The memberships name devices only.**
   * The owner learns no replica from a joiner, so a joiner cannot take a member's.
   * A member whose store changed needs no new membership: it is a new device, admitted as one.
3. **`UNKNOWN_DEVICE` means one thing:** a device that is not a member of any access known here.
   It no longer also means a member's store that no owner named.
4. **One lookup instead of scans.** `Membership.deviceOf`, `mayWrite`, `knows` and `holds`,
   `Placement.isAllowedBy` and `SpaceSharing` go from the replica to the device by maps.
5. **The hello proves one thing less:** the device, whose replica follows.
6. **One device, one replica.** The twins, the peers, the versions each member says it has (by
   device, for the compaction) and the bounds of a member all speak of the same thing.

### Protocol

What travels changes, so **this is a protocol change**.

| What changes | Protocol 7 | After (Protocol 8) |
|---|---|---|
| The replica of a device | named by the owner of each sharing (`Member.replica`) | `Replica.of(device)`, with no naming |
| `Member` | `device`, `replica`, `name`, `role`, `writesUpTo` | `replica` (of before) optional and not written when empty; + `deviceWritesUpTo` |
| `Member.replica` in the derived form | taken | ignored |
| `Hello` | `replica`, signed in `helloProof` | without it |
| What a device takes | the operations of a replica a membership names | also those of `Replica.of(d)` for every device `d` a membership names |
| The replicas written by an updated device | UUIDs | derived; its operations of before still under their UUID |

Not changed:

* `OpenFrame` shape, the tags and the keys;
* `SealedOperation`, `OperationProof`, `KnownVersions`, `DocumentHeads`;
* the catalog changes;
* the invitations.

A device on protocol 7 receiving an operation of a new replica would keep it waiting for good, as
`UNKNOWN_DEVICE`. So the two must not meet on the same number:

* `PROTOCOL_VERSION` 8 (decision 4), so the ALPN of iroh becomes `pageboard/sync/8`, and
  `MailboxKey` / `RecordSeal` follow `PROTOCOL_VERSION` 8;
* `ProtocolFormats` records format 8 beside 1 to 7, and `CLAUDE.md` names protocol 8.

### Storage

| Stored | Change | Migration |
|---|---|---|
| Room, `replica` | + `identitySlot` (text, nullable): the slot of the store's identity | schema 30, `Migration29To30`: `ALTER TABLE \`replica\` ADD COLUMN \`identitySlot\` TEXT`; the row as it was |
| Room, `former_replicas` (new) | the replicas of before of the store (`replicaId`, `until`: when it stopped being the current one) | created empty by `Migration29To30` |
| Key-value, `StoredIndex` | + `identitySlot`, `formerReplicaIds` | not written when empty (`encodeDefaults = false`): an index of before reads as a store not bound yet |
| The memberships kept: `shared_documents.secret`, `sharingSecrets`, `spaces.sharing`, the learned ones | none in their bytes; `Member.replica` read as the replica of before | none: the signed bytes are kept and read as they are |
| `SecureStore` | new slots for new stores | none: the default slot and the format of its value are unchanged |
| Operations, proofs, bases, the stamps of the documents, the catalog items and their changes | none | none: never rewritten |

Nothing is rewritten at start beyond the binding: the replica of before goes into
`former_replicas`, and the derived one into `replica`.

Tests of the stored formats:

* **Room** (`MigrationTestHelper`, `PageboardDatabaseMigrationTest`): a database of schema 29 with
  * a replica row;
  * a document shared on its own and one of a shared folder;
  * operations of two replicas, their proofs and bases;
  * a space with catalog items (`broughtBy`, `giver`) and catalog operations.

  Migrated to 30, every row is as it was, `identitySlot` is `null` and `former_replicas` is empty.
  Then `StoreIdentity.of` binds it:
  * the UUID is kept as a replica of before, the derived replica is the current one, and the slot
    is the default one;
  * `operationsAfter` still gives the operations of the UUID;
  * after a new operation, `versionVector` has both replicas.
* **Both stores** (a contract `checkReplicas(store, reopened)` in `pageboard-store-testing`, as
  `checkOperationProofs`):
  * a store bound, then read again after a restart;
  * bound again with another identity, keeping both replicas of before;
  * never removing one.
* **The key-value store:** an index written by the build of before (a fixture), read as a store
  not bound yet, then bound.
* **The memberships:** memberships of before (fixtures) are opened, their signatures checked on
  their bytes of before. `deviceOf` gives the device of their UUIDs, and of the derived replicas
  of their devices. A reader of before writes nothing under its new replica.
* **The identities:** an identity of before is read from the default slot, and is the one a store
  of before binds. A new store takes a new slot, even when the default slot holds an identity.
* **A copy of the maintainer's database** (a check never run by `jvmTest`, as
  `ReplicaOfACopyCheck`), the original untouched:
  * the copy is migrated in a scratch directory, and bound with a scratch identity standing for
    the MacBook's (no key of `~/.pencilnotes` is read);
  * every replica of before in its logs is named in a membership, or is the store's own;
  * how many operations each replica of before still has to give.

## Plan

| Phase | Content | Status |
|---|---|---|
| 0. This plan | Written, decisions agreed with the maintainer and updated for `main` (protocol 7 -> 8, Room 29 -> 30, post-`0.1.0` ABI compatibility) | done |
| 1. The replica of a key, the identity of a store | `Replica`; `DeviceIdentity.ofThisDevice(slot)`; the stores keeping the slot and the replicas of before (`storedReplicaId`, `identitySlot`, `bindReplica`, `formerReplicaIds` with defaults on `OperationLog`); Room schema 30 with `Migration29To30`; the key-value index; `StoreIdentity.of`. Used by nobody yet, so nothing changes on the devices. Tests: the migration, both stores, the index of before, the slots, the identities of before | to do |
| 2. The engine and the protocol | `Membership` by construction (`deviceOf`, `knows`, `mayWrite`, `holds`, `deviceWritesUpTo`, the derived form ignored in `replica`); `admit` without a replica; `Hello` without one; the owner writing the bounds of both replicas; the operations of before signed by their device (live and in `MailboxSync`), and the ones named nowhere not given; `mayGive`, `mayShareItem` and `Placement` by construction; `SyncEngine` refusing a store not bound; `Collaboration` overload and avatar color by derived replica; `PROTOCOL_VERSION` 8 and `ProtocolFormatTest` re-recorded; `MailboxTest` updated for 8; the `Module.md` of `-sync` and `-sync-protocol`; the ABI recorded. Tests below | to do |
| 3. The applications | PencilNotes (`PencilNotesData`, `PencilNotesServices`) and `consumer-checks/sync-jvm` calling `StoreIdentity.of` before the documents open; `ReplicaOfACopyCheck` on a copy of the maintainer's database; full verification & `releasePlan` check | to do |
| 4. Real devices | By the maintainer, the MacBook and the iPhone: changes made on the iPhone offline before updating reach the MacBook after both are updated; a change made after the update taken at once, with no new membership; the shared library and the documents shared on their own | to do |

Tests of phase 2 (`SyncEngineTest`, `SharedAccessTest`, `MailboxSyncTest`, `MembershipTest`/`GrantsTest`):

* **The update.** Ada and Bob share a document under memberships of before (UUID replicas), and Bob
  has operations not given yet. Both stores are bound. Bob's operations of before reach Ada,
  signed as before, and his new ones are taken with no new membership. The document is the same on
  both (live and via mailbox).
* **A joiner cannot take a member's replica.** Its hello has no replica, and a membership naming
  a device's derived replica in another member's `replica` gives that member nothing.
* **The replicas of before still disagree, the new ones cannot.** The owner of a second access
  names Bob's UUID for Mallory: Bob's operations of before wait as `DEVICES_DISAGREE`, as today.
  Bob's new operations are taken.
* **A store installed again.** A new store, with the identity of before in the default slot,
  takes a new slot and a new identity. It joins as a new device, and its changes are taken. The
  operations of the store of before are still given by the others.
* **Two stores in one process** are two devices, both members, and the compaction waits for both.
* **The bounds.** A reader made before the update writes nothing under its new replica. A member
  removed after it is held to the bounds of both its replicas.
* **A document never shared,** with operations of the store's replica of before, brought into a
  shared folder by a member: the members get it from the snapshot, and nothing waits on them.
* **A document shared after the update** by an owner with operations of its replica of before:
  the members take them.
* **What a device sends:** `whatADeviceSendsNeverMakesTheDecodingFail` with the new hello and
  members.

Every phase ends with the checks of `CLAUDE.md`, with `./consumer-checks/check.sh` for phases 1
to 3 (published APIs) and the tests of the sync modules on the iOS simulator. One commit per
phase on `feat/replica-from-device-key`, the status updated with it.

## Decisions

### Agreed with the maintainer

1. **One identity per store** (agreed). A device is a store, and the engine has one replica per
   device. A PencilNotes installed again is a new device: it joins again, and the owner removes the
   device of before.
2. **The operations of before: kept and named as before** (agreed). Historical UUID operations,
   proofs, stamps, and version vectors are never rewritten or removed.
3. **Legacy UUID support kept through `0.x`** (agreed, updated post-`0.1.0`). Because `0.1.0` is
   already published on Maven Central, `Member.replica`, `writesUpTo`, `disagreesOn`, and
   `DEVICES_DISAGREE` stay through `0.x` so existing notes and sync histories stay intact. Removal
   can happen in a later dedicated minor/major release once all legacy operations have compacted.
4. **`PROTOCOL_VERSION` 8** (agreed), with iroh ALPN `pageboard/sync/8`, planned for the next
   coordinated release after `0.1.0`.
5. **`Hello.replica` dropped** (agreed), and removed from `helloProof`.
6. **Binary compatibility of `OperationLog` and `SyncEngine` preserved** (agreed, updated
   post-`0.1.0`):
   * the new methods of `OperationLog` (`storedReplicaId`, `identitySlot`, `formerReplicaIds`,
     `bindReplica`) have safe default implementations (`bindReplica` throws
     `UnsupportedOperationException` if a non-binding store is passed to `StoreIdentity.of`),
     avoiding a breaking ABI change for consumers on `pageboard-store`;
   * `DeviceIdentity.ofThisDevice()` remains alongside `ofThisDevice(slot: String)`;
   * `SyncEngine` keeps its default `identity` parameter (enforcing binding at runtime via
     `replica()`), and `createCollaboration` keeps its existing overload while adding one that
     accepts `identity`.

### Taken while designing (revertible)

* 128 bits of SHA-256 in hexadecimal, with a label of its own (`pageboard-sync/replica|`): long
  enough to bind, short enough for every stamp, and in a form no UUID has.
* The store keeps the slot of its identity. A new store takes a random slot, never the default
  one, so that no two stores can take one at once and nothing global is needed. Only a store of
  before binds the default slot.
* A column and a table in Room (`identitySlot`, `former_replicas`), rather than more rows in
  `replica`, whose one row the code reads as "this device".
* The replicas of before are never removed from a store: they say which operations this device
  signs.
* An owner names only its own replica of before, never another device's.
* The operations of a replica of before that no membership names are not given, rather than sent
  to wait on the others: their changes are in the snapshot of the giver, and they would count
  against `MAX_DEFERRED` and close the connection.
* `UnionMembership` keeps its code. Its disagreement can no longer happen for a new replica, so
  nothing in it needs to know which replicas are new.

## Left for later

* **The end of the replicas of before** (decision 3, once legacy operations have compacted).
* **A device installed again taking the place of the one before.** The identity of before, still
  in the Keychain on iOS, could sign that the new one replaces it. The owner would then swap them,
  with the role and the grants, the device of before removed with its bounds.
* **A database copied with its identity** (the desktop data directory copied to another
  computer): the same device twice, as today. A device could notice its identity connected from
  elsewhere (two hellos at once).
* **A database restored on another phone without its identity.** The operations it made and had
  not given cannot be signed by the new identity. Keeping the proofs of this device's operations
  as they are made would let them travel.
* **A lost device holds the compaction back** until the owner removes it. Telling the owner which
  devices have not been seen for long.
* **Privacy.** In clear, a replica now says the hash of a device key, where it said a UUID of the
  store. With one identity per store, it links no more than before.
