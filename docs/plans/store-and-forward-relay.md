# Store and forward: the changes kept for the devices offline

The devices of a shared note sync while they are online at the same time, on the local network or
through iroh. A device offline when another one changes the note misses the change until the two
are online together: a laptop closed while the phone is used, a classmate who opens the folder in
the evening. This plan adds a **store**: a service that keeps what the devices leave for each
other, sealed, without reading it, and gives it to a device when it comes back. It is the "Store
and forward" of the "Left for later" of [internet-sync.md](internet-sync.md), and it confirms the
constraint recorded by [shared-access.md](archive/shared-access.md): one document has several accesses, so
the store holds it under several of them.

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

Written on 2026-11-25 from `feat/shared-access` (`e7c24dd8`, protocol 4). Brought up to date on
2026-11-27 on `feat/store-and-forward`, from `feat/pre-release` (`39c538f7`): shared access, the
reliability fixes and protocol 6 are in, Room is at 29. Nothing of this plan is built.

**What changed since the first writing** (protocol 4 to 6, [protocol-6.md](archive/protocol-6.md)):

* `PROTOCOL_VERSION` is 6, and the ALPN of iroh `pageboard/sync/6`.
* An operation may carry an author (`Operation.author`, `ChangeAuthor.Model`): it is inside the
  sealed content, so the store sees nothing of it, and the checks of the intake take it as on a
  connection.
* `restyleStrokes` is a new operation: the same, sealed.
* The presence is signed by its device (`PresenceMessage(content, device, proof)`) and relayed as it
  came. It still never goes through the store.
* The versions of the items beside a document (`AttachmentVersions`) are signed with their size and
  SHA-256 by their maker (`ItemSignatures`, in memory only). The files of the items stay out of the
  store (left for later): what changes is that a device catching up through the store knows which
  version of an item to ask for when the maker is online.
* `Closing(reason)` is the last frame before a close for `CLOCK_AHEAD`: a connection only.
* `WaitingChanges` says why changes of another device wait (`UNKNOWN_DEVICE`, `DEVICES_DISAGREE`,
  `EARLIER_MISSING`). The changes taken from the store wait for the same reasons, and are told the
  same way.
* `SyncEngine` is 2,700 lines; the split of [sync-engine-split.md](archive/sync-engine-split.md) (steps 2
  and 3) is still to do, so phase 2 (one intake) comes first as planned.

* **What travels between two devices.**
  * `OpenFrame(protocol, tag)` in clear. The tag is an HMAC of the key of the access, 128 bits
    (`DocumentKey.tag`), new with each epoch. The local network announces the tags in clear (the
    mDNS entries of `LanSync`): anyone on the same Wi-Fi knows them.
  * Everything after is encrypted with the key of the access (`SecureChannel`).
  * `SealedOperation(replica, sequence, content, signature)`: the identity in clear, the content
    encrypted with the key of the access (`OperationSeal`, AES-256-GCM, the protocol version, the
    tag and the identity authenticated). The signature (`OperationProof`) is over the content in
    clear and holds no key: an operation sealed again under another key keeps the signature of its
    author. Its KDoc says that a relay could keep the operations "and give a device the ones after
    its version vector".
  * The changes of a shared folder (`CatalogOperations`) are sealed the same way, with the key of
    the folder, and signed apart (`OperationProof.signCatalog`).
  * The memberships are signed by their owners (`SignedMembership`). A removal gives the access a
    new epoch and a new key (`SharingState.keys` keeps every epoch, `match` takes them all), named
    by `Membership.keyHash`. The memberships of the other accesses of a document travel as
    `AccessMembership` (with its `Placement`), taken only anchored.
  * `KnownVersions`: what the sender has, taken for the sender only, merged with what was known
    (`DocumentSharing.recordVersions` keeps the largest). The log is compacted once every member
    of every access said it has the operations (`SyncEngine.compact`).
  * A document (`Snapshot`) comes from its owner only, or in a shared folder from its owner or the
    giver it confirmed, else the device that brought it (`mayGive`). The files of the resources
    and of the attachments travel apart (up to 512 MiB and 4 GiB).
* **The replica is one per device and store, the same in every document**
  ([shared-folders.md](archive/shared-folders.md)). In clear at a store, it would say which device writes
  in which document, across every document and every epoch.
* **How the devices meet.**
  * `LanSync` on the local network.
  * `IrohSync` connects to the members of each access with that access's key, every 10 s.
    `IrohTransport` binds one endpoint with one ALPN (`pageboard/sync/6`); the bridge connects
    with the ALPN of the endpoint.
  * `tools/relay` runs the `iroh-relay` 1.4.1 of n0. It carries the encrypted QUIC traffic of the
    endpoints online and keeps nothing. Access is by one shared token.
  * `RelayConfig(urls, token)`. PencilNotes keeps `InternetSettings` (on or off, relay, token;
    format 1) in the `SecureStore`. The user gives the relay and the token of their own.
* **What another device sends is bounded and checked** ([internet-sync.md](internet-sync.md),
  "Limits before authentication"; [untrusted-members.md](archive/untrusted-members.md)): the size of what
  is read before authorization, the CBOR nesting before decoding, the signatures, the roles, the
  stamps (an hour ahead at most). A frame, message or operation not understood closes the
  connection, never the application.
* **Shared access** ([shared-access.md](archive/shared-access.md)):
  * a document is reached through its own sharing and through each shared folder around it, up to
    `maxNesting` (8);
  * each access has its own key, epochs and membership, and a connection is about one access;
  * the operations are checked by the union of the memberships.

  Its decision, revertible: "The operations sealed for the relay under each tag a device has,
  rather than a per-document key for the relay: no new key to distribute. To be confirmed in the
  relay's plan."
* **What is missing.**
  * Nothing keeps a change for a device that is offline. Two devices of the user that are rarely
    online together meet only when both are on.
  * Until they meet, neither compacts its log.
  * The engine has no other source of operations than a connection: every check lives in the
    handling of the messages of a `Link` (`SyncEngine`, 2 500 lines; step 3 of
    [sync-engine-split.md](archive/sync-engine-split.md) is still to do).

## Requirements

1. **Changes reach a device offline.** A change made while a member's device is offline reaches it
   when it comes back, without the device that made it being online:
   * the operations of the documents;
   * the changes of the shared folders;
   * the memberships;
   * the documents new to it in a shared folder.
2. **Every access carries it.**
   * The store carries a document under its own sharing and under each shared folder around it.
   * A device removed from one access gets nothing new of that access from the store, even when
     another access still lets it in (requirement 4 of [shared-access.md](archive/shared-access.md)).
3. **The store reads nothing.** It never sees a content, a document or folder identifier, a title,
   a device, a replica, a name, a role or a membership. It cannot change or make anything a device
   takes.
4. **The store is not trusted.** It may drop, delay, replay, reorder or invent records. None of it
   makes a device take what a connection would refuse, loses a note, or stops the application.
   What it can do is said (see "The store is not trusted").
5. **Only the holders of an access's key use its mailbox.** Strangers cannot fill it, read it or
   empty it, with the access token of the application or without. A token shipped inside an
   application is no secret, and nothing depends on it.
6. **Bounded.** These are all bounded, and a device left behind the retention says so and catches
   up on a connection:
   * what a device reads from the store before checking it;
   * the size of a record;
   * what a mailbox and the whole store hold, and for how long;
   * how much one address may ask.
7. **Acknowledged.**
   * A device acknowledges what it took, and the store drops what every device reading a mailbox
     took.
   * The members compact their logs from what each device says it has, signed by it, also
     through the store.
8. **Optional, and beside the connections.**
   * An application without a store works as today.
   * The devices online keep connecting to each other: the store is not a path between devices
     online at the same time.
   * An application may bring a store of its own (another service, its own cloud).
9. **The rules of the libraries.**
   * Headless modules, no global state, explicit API, ABI recorded, `Module.md` updated.
   * The store is an application of its own, never shipped in the libraries.
10. **Nothing is lost.**
    * No change to the Room schema.
    * The new stored values are versioned from their first version.
    * The settings of the relay change with a tested migration (a value of format 1 read again).
    * The database of the store has a version and tested migrations: what it holds may be the only
      copy of a change in flight.
11. **Protocol.** What changes is listed, `ProtocolFormatTest` is re-recorded, and the version is
    agreed with the maintainer.

## Design

### Responsibilities

| Responsibility | Class (module) | GRASP |
|---|---|---|
| What an access's key gives for the store: the capability that opens its mailbox, the identifier the store keeps, the key of the records, the identifiers of its slots | `MailboxKey` (`pageboard-sync-protocol`, new), from `DocumentKey.mailbox()` | Information Expert |
| A record as the store keeps it: an envelope of entries, padded, encrypted, bound to its mailbox, its place and the protocol version | `RecordSeal` (`pageboard-sync-protocol`, new) | Information Expert, Pure Fabrication |
| What a device leaves for the others: operations, catalog changes, memberships, the memberships of other accesses, what it has, documents new to them, parts of a large entry | `MailboxEntry` (`pageboard-sync`, sealed, new) in a `MailboxRecord` | Polymorphism |
| What a device has, signed by it, for the compaction of the others' logs | `SignedVersions` (`pageboard-sync-protocol`, new) | Information Expert |
| A document given through the store, signed by its giver | `SignedSnapshot` (`pageboard-sync-protocol`, new) | Information Expert |
| A store records are left at and fetched from, unread | `MailboxStore` port (`pageboard-sync`, new): a session to `put`, `fetch` and `ack` | Protected Variations, Polymorphism |
| A store for the tests, honest or not | `InMemoryMailboxStore` (`pageboard-sync`, new): modes dropping, delaying, replaying, reordering, inventing | Pure Fabrication |
| Checking what comes from any source alike: signatures, roles, the union of the memberships, stamps, anchors, givers; saying what is taken, what waits and what is refused | `Intake` (`pageboard-sync`, taken out of `SyncEngine`) | Pure Fabrication, Information Expert, High Cohesion |
| What to leave in each mailbox, fetching what was missed, what waits, the acknowledgments | `MailboxSync` (`pageboard-sync`, new, inside the engine); `SyncEngine.visit(store)` | Controller |
| When to visit the store: the start, the foreground, a change of network, a period, changes waiting, before the background | `MailboxVisits` (`pageboard-sync`, new) | Controller |
| Where each mailbox was read up to, what waits there, what it has as far as this device knows | `MailboxCursors` port, `InMemoryMailboxCursors`, `PreferenceMailboxCursors` (`pageboard-sync`, new; a versioned value of the preferences) | Protected Variations, Information Expert |
| The protocol between a device and a store, over any channel | `StoreMessage` (internal), `ChannelMailboxStore : MailboxStore` (`pageboard-sync`, new) | Pure Fabrication, Indirection |
| Reaching the store over iroh | `IrohMailboxStore : MailboxStore` (`pageboard-sync-iroh`, new), with an endpoint of its own per session; `RelayConfig.store` | Polymorphism, Protected Variations |
| The service: capabilities checked, records appended and replaced, fetched, acknowledged, dropped; retention, quotas, rates, the token | the store service (see Decisions: `mailbox_store` in `native/iroh-bridge`), installed by `tools/relay` | Controller, Information Expert |
| What the user sees: the store in the settings, what waits for whom | `InternetSettings.store`, `Collaboration`, the sharing dialog (`pageboard-sync-ui`), from `SyncEngine.mailboxOf(itemId)` | Controller |

### Mailboxes

* **One mailbox per access and epoch.**
  * A document shared on its own has a mailbox for each epoch of its key.
  * A shared folder (or the shared library) has one for each epoch of its key. It holds the
    changes of its catalog and the operations of every document in it, the documents of the
    folders shared inside it too.
  * A document of a folder has no mailbox of its own: its operations go in the folder's, as on the
    connections they go with keys derived from the folder's.
  * So a device reads as many mailboxes as it has accesses (documents shared on their own, shared
    folders), not as it has documents: a shared library of 200 documents is one mailbox.
* **Derived from the key of the access, never from its tag** (`DocumentKey.mailbox()` gives a
  `MailboxKey`). Each one is an HMAC-SHA256 of the key at that epoch, like the tag, with its own
  label holding `PROTOCOL_VERSION`:
  * the capability `pageboard-sync/<version>/mailbox` (32 bytes): what opens the mailbox;
  * the identifier of the mailbox, the SHA-256 of the capability: what the store keeps it under;
  * the key of its records `pageboard-sync/<version>/mailbox-records`;
  * the identifier of a slot `pageboard-sync/<version>/mailbox-slot|<name>`.

  None of them comes from the tag, so knowing the tag (the local network, an `OpenFrame`) opens
  nothing. The identifier does not give the capability. Another version of the protocol opens
  other mailboxes, and the old ones expire.
* **What a mailbox holds: records.** A record is opaque bytes, `MAX_RECORD` (1 MiB) at most. The
  store gives each one a position (1, 2, 3…, in the order it took them) and keeps its time. A
  mailbox has two kinds of places:
  * its log: records appended;
  * its slots: one record each, the latest replacing the one before (the membership, what each
    device has). A slot written takes a new position, so fetching after a position gives the
    slots written since too.
* **A record** (`RecordSeal`):
  * a `MailboxRecord`: the CBOR of a list of `MailboxEntry`, with its length first;
  * padded to the next power of two from 1 KiB;
  * encrypted with the key of the records (AES-256-GCM, a random nonce);
  * the version of the protocol, the identifier of the mailbox and its place (the log, or the
    slot) authenticated with it.

  A record of another mailbox, place or version does not open.

### What a device leaves

| Entry | Place | What | Taken as |
|---|---|---|---|
| `operations(documentId, operations)` | log | `SealedOperation`s of a document, each sealed with the key that access gives the document and signed by its author: what a connection of that access carries | the `Operations` of a connection: the union of the memberships, the device of the replica, its role, the stamps |
| `catalogOperations(operations)` | log | changes of the catalog of the folder, sealed and signed as on a connection | the `CatalogOperations` of a connection: the membership of the folder, its grants, the stamps |
| `membership(signed)` | slot `membership` | the latest membership of the access | signed by the owner known here, more recent than the one here |
| `accessMembership(documentId, membership, owner, placement)` | slot `access\|<sharing>` | the membership of another access of a document | anchored, as an `AccessMembership` |
| `versions(signed)` | slot `versions\|<device>` | `SignedVersions`: what a device has of the documents of the access (and of its catalog) | signed by the device of a member, merged with what is known (the largest) |
| `snapshot(signed)` | log | `SignedSnapshot`: a document new to the others, left by its giver | the `Snapshot` of a connection: from a device that `mayGive` it |
| `part(entry, index, count, bytes)` | log | a part of an entry larger than a record (`MAX_ENTRY`, 64 MiB, at most) | the entry, once its parts are all here |

* **The operations of this device** go to the mailbox of every access of their document that this
  device is a member of, each once:
  * batched, once nothing new comes for 2 s (`QUIET_MS`), and at once before the application goes
    to the background;
  * only what a member of that access may lack: after what the mailbox has as far as this device
    knows (what it left and fetched there), and after what every member said it has
    (`KnownVersions`, `versions`);
  * nothing while every member device of the access is connected to this one: they have it
    directly.
* **The operations of the others** go to the mailbox of an access whose members do not include
  their author: a device in several accesses relays them between the accesses, as on the
  connections. An author leaves its own in its accesses itself.
* **The changes of a catalog** made here go to the folder's mailbox. The ones a device relays
  between nested folders are its own changes there, signed by it
  ([shared-access.md](archive/shared-access.md), "Folders inside shared folders").
* **The membership.**
  * The owner leaves each new membership in the slot of the mailbox of its epoch.
  * The membership that opens a new epoch also goes to the slot of the epoch before: a device
    still on the old key learns that a new one exists (see "Epochs").
  * A member who fetches an older membership from the slot than the one it has, or one that does
    not open, leaves its own.
* **The memberships of the other accesses** go to the slots of a mailbox when their version there
  is older, as a connection sends them after authorization.
* **What a device has** (`versions`): after each fetch, the vectors of the documents changed since
  it last left them.
* **A document new to the others** (`snapshot`): the device that brings a document into a shared
  folder leaves its snapshot there once, when it may give it. An entry larger than a record goes
  in parts.

### Fetching what was missed

* **When** (`MailboxVisits`):
  * the application starts, after the first round of direct connections;
  * it comes to the foreground, or the network changes (when `IrohSync.refresh` runs);
  * every 5 minutes in the foreground, and every 30 in the background service of Android, while a
    member of some access is not connected;
  * changes of this device wait for a member not connected (after `QUIET_MS`);
  * before the background, to leave what waits.
* **A visit** is one session with the store. For each mailbox this device reads, it asks for what
  came after its cursor, as much as it allows (`maxBytes`), again until it has the latest. The
  mailboxes read are those of the current epoch and of the one before of each access.
* **Taking a record.**
  * It is opened and decoded (`cborNestsWithin` first).
  * Each entry goes through the `Intake`, as the message it stands for would on a connection of
    that access.
  * Once the visit has read every mailbox, what waits is tried again: a membership that arrived
    later in the visit lets the operations of a device admitted meanwhile be taken, as
    `onMembership` takes the deferred ones.
  * The documents receiving operations are opened as for a connection and released after.
* **What waits** keeps its record's position, to be read again at the next visit (`rereads`, 64
  per mailbox at most; beyond, the oldest are left to the connections):
  * an operation of a replica not known yet, or that the accesses name for different devices;
  * an operation stamped ahead of the clock here, or following one of its replica not here yet;
  * a membership of another access not anchored yet;
  * a part whose other parts are missing;
  * the operations of a document whose snapshot is not here.
* **What is refused is dropped, and the visit goes on.** A record that does not open, an entry not
  understood, an operation not signed by the device of its replica, a reader's operation, a
  membership not signed by the owner: skipped and counted.
  * On a connection the same closes it, because the device that sent it is not to be worked with.
  * In a mailbox the sender is not known: any holder of the key, or the store. So the record is
    dropped, never the mailbox.
* **The store itself is held to its protocol.** A frame not understood, or larger than what was
  asked, closes the session (a `SyncException`), never the application.
* **Behind the retention.** The store gives the first position it still holds (`oldest`). When it
  comes after the cursor, records were dropped (expired, or dropped by the store).
  * The device says so: `mailboxOf(itemId).missed`.
  * It takes what it missed on a connection. Nothing is lost: the logs of the others keep every
    operation until every member has said it has it.

### Acknowledging

To two parties, each for its own purpose:

* **To the store, so that it drops what was taken.**
  * `ack(capability, reader, position)`: this device has taken everything up to that position,
    not merely read it. The position is the last one before the first record that waits.
  * The reader is 16 random bytes per mailbox, kept with the cursor. Another member cannot
    acknowledge in its name, as it could with a reader derived from the key.
  * The store drops a record of the log once every reader of the mailbox has acknowledged its
    position. A reader that acknowledged nothing for the retention is forgotten. The slots stay as
    long as the mailbox does.
  * Readers that never used the store hold nothing back: a device without a store, a member that
    has never fetched. A member never fetching misses what is dropped, and takes it on a
    connection.
* **To the members, so that they compact their logs.**
  * The `versions` slot of each device: `SignedVersions(sharing, device, vectors)`, signed by its
    `DeviceIdentity` (no connection authenticates who left it).
  * Taken as the `KnownVersions` of a connection: for that device only, merged with what was known
    (the largest).
  * So `compact` runs for two devices that are never online together.

### Retention, quotas, compaction

* **Retention.** A record of the log lives `retentionDays` (30) at most, and a mailbox not written
  for as long goes with its slots. A device away longer catches up on a connection.
* **Quotas.**
  * Per mailbox: 64 MiB and 20 000 records. Beyond, `put` answers `full`, and the device keeps its
    changes for the connections and leaves them at a later visit.
  * For the whole store: `maxBytes` of its configuration. Beyond it, `put` is refused, and the
    store never drops a record early: it cannot know which matter.
  * Per network address: 32 sessions at once, a rate of requests, a number of new mailboxes an
    hour, as the bridge limits the incoming connections today.
  * Readers: 64 per mailbox.
* **Compaction.**
  * By the acknowledgments: what every reader took goes.
  * By the slots: one record each, the latest.
  * The logs of the devices: from the signed versions, as from `KnownVersions`.
  * The store never merges records, since it cannot read them. A device never rewrites a mailbox
    either (see Decisions).

### Epochs and leaving

* **A removal gives a new mailbox.** The removed device keeps the old key and can read the old
  mailbox. Nothing new is left there but the membership that removed it, which it gets on a
  connection today too.
* **A member offline during a removal.**
  * Its device reads the old mailbox and finds the membership of the new epoch, signed by the
    owner, with the hash of the new key.
  * It cannot take the key from the store: a key left there would have to be sealed for each
    device, and the devices have no key to encrypt to (see Left for later). It waits for a
    connection with a member (`KeyUpdate`), and says so: `mailboxOf(itemId).newKeyMissing`.
  * Its changes made meanwhile go to the old mailbox. The members read the mailbox of the epoch
    before too, and take them as a connection on the old key would (`match` takes every epoch).
  * What a removed member leaves after its removal is taken up to its `writesUpTo` only, as on a
    connection.
* **The end.**
  * A sharing ended (`Membership.ended`): the owner leaves the membership, the devices leave
    nothing more there, and the mailbox expires.
  * A device leaving an access, or an item moved out of a folder: the device stops reading and
    leaving that mailbox for it.

### Several accesses: one copy each

The decision recorded by [shared-access.md](archive/shared-access.md) is confirmed, with mailboxes in
place of tags:

* **One copy per access, under its key, in its mailbox.** No key for the store per document.
* **Why:**
  * no new key to distribute;
  * the authorization stays per access. A member removed from one access loses that mailbox with
    its key, even while another access keeps it. A key per document would have to change with
    every removal from any of its accesses, and be given through all of them;
  * the store cannot tell from the mailboxes that two of them hold the same document.
* **What it costs:**
  * a document reached through k accesses is left k times by a device in all of them, k being at
    most `maxNesting` + 1;
  * the store may link two mailboxes from records of similar sizes left at the same moment from
    one address (see Privacy).
* **A device in one access only** leaves in that one. A device in several relays the operations
  of an author into the accesses that author is not in, as on the connections.

### The store is not trusted

It cannot read, make or change what a device takes: it has no key of an access, and the
operations, changes, memberships, versions and snapshots carry the signatures of their devices.
What it can do:

| The store | What happens |
|---|---|
| Drops records, or all of them | The devices miss them through the store and take them on a connection. Every operation stays in the logs of the devices that have it until every member said it has it, which only the member itself can say, signed. Nothing is lost. |
| Holds back a removal or a document | A delay. A device that has not learned a removal takes the later operations of the removed member, as it would on a connection with that member (see Left for later). The store can make that window longer. |
| Delays | As dropping, until it gives them. A change given late loses to the later ones by its stamp, like the change of a device that was offline. The bound on stamps ahead is not concerned: they are in the past. |
| Replays | Nothing changes: an operation or a catalog change applied already is dropped (`lastApplied`); a membership or another access's membership older than the one here is not taken; versions are merged (the largest); the snapshot of a document here is ignored. |
| Reorders | An operation waits for the ones before it of its replica, memberships go by version: the same result once everything is there. |
| Invents or changes records | They do not open: dropped, counted. |
| Gives the records of another mailbox | Its identifier is authenticated with each record: they do not open. |
| Says the wrong `oldest` | Either a wrong notice ("changes older than 30 days come from another device") or a device that thinks it is up to date: a delay. |
| Answers more than asked, or what is not its protocol | The session is closed, before anything larger than asked is read. |
| Shows different devices different records | Each takes a part; the connections bring the rest; the documents converge as they do. |
| Reads | What "Privacy" lists. |

A holder of the key (a member, a reader, or a member removed for the epochs before its removal)
can do more through the store than it could before:

* fill the mailbox up to its quota, so that `put` is refused for the others until the records
  expire. The connections go on, and the owner can remove it, which gives a new mailbox;
* leave records that do not check: dropped and counted;
* write a slot with an older membership, or with something that does not open: a delay, until a
  member writes the latest again at its next visit;
* add readers that never acknowledge, so that nothing is dropped before the retention: the same
  as filling.

None of it loses a note or makes a device take a change it would refuse.

### Access to the store

* **The token.**
  * The first frame of a session (1 KiB at most, within 10 s) holds it, and the store compares it
    in constant time.
  * It keeps out whoever does not have the application. An application shipped with a store of
    its publisher carries the token, and whoever unpacks the application has it: it is not a
    secret, and nothing below depends on it.
  * In PencilNotes the user gives the relay, its token and its store, as today: then the token is
    the secret of whoever runs that relay. One token serves the iroh relay and the store (see
    Decisions).
* **The capability.** Only the holders of an access's key open its mailbox. The store keeps the
  identifier (the SHA-256 of the capability), never the capability: a copy of its database opens
  nothing.
* **Bounds against anyone with the token:** the quotas, the rates, the new mailboxes an hour, the
  retention (see above). Anyone with the token can still make keys and use mailboxes as storage
  for themselves, up to those bounds. A store open to the public needs accounts or the
  attestation of the applications (see Left for later).
* **The device checks the store.** The application gives the endpoint identifier of the store
  (`RelayConfig.store`), and the TLS of iroh checks it: a capability is never sent to another
  endpoint.

### Privacy: what the store sees

| The store sees | It does not see |
|---|---|
| identifiers of mailboxes: not linked to tags, documents, folders, other epochs or other versions | contents, document and folder identifiers, titles, names |
| for each record: its padded size, its time, its position, whether it is in the log or which slot (by an identifier, not a name) | devices (their public keys), replicas, sequences, roles, memberships |
| the readers of a mailbox (random identifiers): how many devices read it, and when they acknowledge | which records are operations, changes of a catalog, memberships or snapshots |
| for each session: the network address, the iroh endpoint of the session, and the mailboxes read and written together | how many operations a record holds |
| the token | |

* So it can link the mailboxes of one device within a session, and the devices of one mailbox by
  their addresses and times.
* **Mitigations:**
  * the session uses an iroh endpoint of its own, made for it, not the endpoint of the
    synchronization, whose identifier the members and the iroh relay know;
  * the records are padded;
  * the mailboxes change with each epoch and each version.
* **What is left:** the addresses and the times. The iroh relay, often run by the same person,
  already sees which endpoints talk to each other ([internet-sync.md](internet-sync.md), "Left
  for later").

### The store service and the iroh relay

* **`iroh-relay`** (`tools/relay`) does not change. It brings the devices online together and
  keeps nothing.
* **The store** is a service of its own, next to the relay on the same machine or on another one:
  * an iroh endpoint with a key of its own (its identifier given to the applications with the
    relay), the ALPN `pageboard/mailbox/1`, the relay as its home relay, a UDP port of its own;
  * SQLite, with the version of its schema and tested migrations;
  * the retention, the quotas and the rates in its configuration, its metrics on the loopback;
  * installed by `tools/relay/install.sh` (an option), with a systemd unit of its own, an
    unprivileged user, and its key and the token in files, never in the configuration.
* **The devices reach it** with an endpoint of their own for each visit, bound with the ALPN of
  the store and closed after: the bridge binds one ALPN per endpoint already, so it does not
  change. The path is direct, or through the relay.
* **Without a store** in the settings, nothing changes. The public relays of n0 have none.
* **The tests:**
  * `InMemoryMailboxStore` in the tests of the engine, with the modes of a store not to be trusted;
  * `ChannelMailboxStore` against the store over an in-memory channel;
  * the real store as a process on the loopback in the JVM tests, as `dev_relay` is.

### The protocol between a device and a store

Frames of CBOR with their length, on one bidirectional stream per visit:

| Message | From | What |
|---|---|---|
| `open(token)` | device | the first frame |
| `put(capability, slot?, records)` | device | records for the log of a mailbox, or one for a slot; 4 MiB at most |
| `stored(positions)` / `full` / `refused(reason)` | store | the answer |
| `fetch(capability, after, maxBytes)` | device | what came after a position |
| `records(oldest, latest, records)` | store | records with their positions (and slots), `maxBytes` at most |
| `ack(capability, reader, position)` | device | what the reader took |
| `done` | store | the answer |

* **Its own version** in the ALPN (`pageboard/mailbox/1`), apart from `PROTOCOL_VERSION`. The store
  does not read the records, so the synchronization may change without it, and a store serves
  applications on different versions. Its format is recorded by a `StoreFormatTest`, and the
  store's tests read the same fixtures.
* **Bounds:**
  * the device reads at most what it asked for (`maxBytes`, plus the framing);
  * the store reads 1 KiB before the token and 4 MiB per frame after it;
  * a frame not understood closes the session, on either side.

### One intake for every source

* Today the checks of what a device takes are in the handling of the messages of a `Link`:
  `onOperations`, `applyCatalog`, `onMembership`, `onAccessMembership`, `onSnapshot`, `mayGive`.
* **`Intake`** takes them out (Pure Fabrication, High Cohesion):
  * it decides, for what came from one access, what is taken, what waits and why, and what is
    refused;
  * it applies what is taken.
* **The reaction stays with the source** (Polymorphism):
  * a `Link` closes the connection on a refusal and keeps what waits on the connection;
  * a visit drops the record and keeps the positions of what waits.
* It is a part of step 3 of [sync-engine-split.md](archive/sync-engine-split.md) ("`DocumentReplication`"),
  done first and without any change of behaviour (phase 2).

### What the user sees

* **The settings** of the internet: the store, beside the relay and its token. With one: "Changes
  are kept for the devices offline for 30 days". Without: "A device gets the changes while it is
  online with another one".
* **The sharing dialog**, from `SyncEngine.mailboxOf(itemId)`:
  * "Changes left for the devices offline", while a member is not connected;
  * "A new key is waiting: open the app on a device of the owner", when this device learned of a
    new epoch from the store (`newKeyMissing`);
  * "Changes older than 30 days come from another device when it is online", when records were
    missed (`missed`);
  * "The relay is full: changes wait for the devices to meet", when `put` was refused.
* `MailboxStatus` is not a data class, and its constructor is internal, as for `WaitingChanges`.

### Protocol

What travels changes: **a protocol change.**

| What changes | Before | After |
|---|---|---|
| Through a store | nothing | records of `MailboxEntry` (`operations`, `catalogOperations`, `membership`, `accessMembership`, `versions`, `snapshot`, `part`), sealed by `RecordSeal` |
| What a key gives | the tag; the keys of the documents of a folder | + the capability, the identifier, the key of the records and the slots of its mailbox |
| New signed values | | `SignedVersions`, `SignedSnapshot` |
| Between a device and a store | | its own protocol, `pageboard/mailbox/1` |

Not changed:

* the connections between devices: `OpenFrame`, the messages, their order and their bounds;
* `SealedOperation`, `OperationProof`, `OperationSeal`;
* the memberships, the invitations, the tags.

**The version.**

* What the devices leave for each other is part of the synchronization: a device reading a
  mailbox must read every entry the others leave.
* `PROTOCOL_VERSION` goes to 7 (proposed, see Decisions), after the 6 of `feat/pre-release`. If
  another protocol change reaches `main` first, the number is agreed again when phase 3 starts.
* The ALPN of iroh follows (`pageboard/sync/7`). The labels of the mailboxes hold the version, so
  the devices of 6 and 7 never read each other's mailboxes.
* `ProtocolFormats` records format 7 beside 1 to 6, with `MailboxRecord`, `MailboxEntry`,
  `SignedVersions` and `SignedSnapshot` among the roots of `ProtocolFormatTest`. The test also
  fixes the derivations of `MailboxKey` from a known key, and the padding.

### Storage

* **Room: no change.**
* **`MailboxCursors`** (new):
  * kept in the preferences of the store, as `PreferenceAddressBook`: one JSON value with the
    version of its format, 1 (`pageboard.sync.mailboxes`);
  * for each mailbox: the position read, the position acknowledged, the positions to read again,
    the reader, and what the mailbox has as far as this device knows (by document and replica,
    and for the catalog);
  * a value of a newer version, or damaged, is never written over: the cursors then stay in
    memory, and the visits read the mailboxes from their oldest record again (what was taken is
    dropped as applied);
  * a mailbox is forgotten with its access.
* **`InternetSettings`** gains `store` (the endpoint identifier of the store), format 2. A value of
  format 1 reads as before, without a store; a value of a newer version is never written over, as
  today.
* **`RelayConfig`** gains `store`. It is a public data class: a field changes its constructor,
  which `checkKotlinAbi` records (meant: not published yet).
* **The database of the store:** SQLite, its version in `user_version`, each migration tested from
  a database of the version before.
* **Tests of the formats:**
  * the cursors: format 1 written and read, a newer and a damaged value left as they are;
  * the settings: a value of format 1 read again, format 2 both ways;
  * the store: a database of each version migrated, with its records, slots and readers.

## Plan

| Phase | Content | Status |
|---|---|---|
| 0. This plan | Written, the decisions below for the maintainer | approved (2026-11-27) |
| 1. Keys and records | `DocumentKey.mailbox()` / `MailboxKey`, `RecordSeal` (padding; the mailbox, the place and the version authenticated), `SignedVersions`, `SignedSnapshot`; no change of behaviour. Tests: the derivations fixed from a known key and none of them derived from the tag; a record of another mailbox, place or version refused; bytes changed refused; the padding; random bytes to `open` and to the decoders | done |
| 2. One intake | `Intake` out of `SyncEngine` (operations, catalog changes, memberships, memberships of other accesses, snapshots), each source keeping its reaction; no change of behaviour. Tests: every test of the sync modules as before, on the JVM and the iOS simulator | done |
| 3. Mailboxes in the engine | `MailboxRecord` / `MailboxEntry`, `MailboxStore`, `InMemoryMailboxStore`, `MailboxCursors` (format 1), `SyncEngine.visit(store)` and `mailboxOf`: leaving the operations and the catalog changes, the relay between accesses, the slots of the memberships, the fetch, what waits and is read again, the epoch before; `PROTOCOL_VERSION` as decided, `ProtocolFormatTest` re-recorded. Tests listed below | done |
| 4. Acknowledged and compacted | `ack` with the reader of each mailbox, the store dropping what every reader took and forgetting a silent reader (in `InMemoryMailboxStore`); the `versions` slots and `compact` from them. Tests listed below | done |
| 5. Documents new to a device | The snapshot of a document brought into a shared folder, left once by its giver, signed, in parts beyond a record; taken from a device that `mayGive` it only. Tests listed below | done |
| 6. The store | The service (as decided), the protocol `pageboard/mailbox/1`, SQLite with its version, the retention, the quotas, the rates, the token; `ChannelMailboxStore`; `StoreFormatTest` and its fixtures read on both sides. Tests: the store's own (capabilities, slots, positions, acknowledgments, retention, quotas, rates, migrations); the client against the store started as a process; random bytes both ways | done |
| 7. Over iroh | `IrohMailboxStore` (an endpoint per visit), `RelayConfig.store`, `MailboxVisits`, the store given through `InternetSync`. Tests: on the JVM, two devices never online together through the dev relay and the store; on the iOS simulator, the client and its codec with the store in memory | done |
| 8. Applications | `InternetSettings.store` (format 2, format 1 read), the store in the settings, the sharing dialog (`mailboxOf`), the visits in the background service of Android and before the background on iOS; the strings in the 7 languages; the screenshots recorded in the Docker image; the desktop on a scratch data directory | done |
| 9. The machine | `tools/relay`: `install.sh` installs the store beside `iroh-relay` (a release checked by its SHA-256, its key made once, the same token), its unit, the guide; checked in a container of Ubuntu 24.04 | prepared; to check and run (the machine: the maintainer) |
| 10. Real devices | The MacBook and the iPhone never online together; a member removed while the phone is off; a shared folder with a third device; measures: what the store holds a day, its traffic, the time to catch up | prepared; to do (the maintainer) |

**Tests of phase 3** (devices through their engines, the store in memory):

* Ada changes a note and goes offline; Bob comes online later and has the change, the two never
  online together. The same with a shared folder: a folder made, a note moved, renamed, put in the
  trash.
* Three devices across the accesses (Ada in the folder and the note's own sharing, Bob in the
  folder, Carl in the note's own sharing): Carl's change reaches Bob through the mailboxes only,
  relayed by Ada between them, and Bob's reaches Carl. Without the relay between accesses, Bob
  never gets it (checked by removing it).
* A member removed while Bob is offline: Bob learns of the new epoch from the old mailbox and
  waits for the key; his changes made meanwhile are taken by Ada from the old mailbox. What the
  removed member left after its removal is not taken.
* A store dropping, delaying, replaying, reordering and inventing records: the documents end the
  same once the devices meet, nothing is taken that a connection refuses, and the engine goes on.
* A member leaving an operation for another replica, a reader's operation, an operation stamped
  ahead: not taken, the rest of the record taken, counted. A record of another mailbox; random
  bytes as records; an entry nested too deep.
* The operation of a device admitted meanwhile, taken once the membership comes in the same visit
  or a later one. What waits is read again after a restart (the cursors kept).
* A device behind the retention says so. A mailbox full: the changes wait, and are left at a
  later visit.
* Nothing left while every member is connected. Without a store, every test as before.

**Tests of phase 4:**

* Ada and Bob, never online together, compact their logs from the `versions` slots.
* `versions` signed by another device: refused. Old `versions` replayed: nothing changes.
* The store drops what every reader acknowledged, nothing before; a reader silent for the
  retention is forgotten; a record waiting on a device holds its acknowledgment back.

**Tests of phase 5:**

* Ada brings a note into the folder and goes offline; Bob gets it from the folder's mailbox.
* A snapshot signed by a member who may not give it: refused.
* A snapshot of 3 MB in parts; a part missing: the note waits for it.

Every phase ends with the checks of `CLAUDE.md`:

* the consumer checks for the phases changing a published API (1, 3, 4, 6, 7, 8);
* the tests of the sync modules on the iOS simulator;
* the Rust tests for phases 6 and 7.

One branch (`feat/store-and-forward`), one commit per phase, with the status updated in the same
commit.

## Decisions

### Taken by the maintainer (2026-11-27)

The plan approved with every decision below as proposed: `PROTOCOL_VERSION` 7, the store in Rust
in the crate of the bridge, one token, 30 days and 64 MiB per mailbox, the snapshots (phase 5) and
the compaction through the store (phase 4) in this plan, an endpoint of its own for each visit,
records padded, one copy per access.

### Proposed to the maintainer

1. **`PROTOCOL_VERSION` 7** for what the devices leave in the store, with the ALPN of iroh
   following (`pageboard/sync/7`). The alternative is to keep 6 and record the new entries under
   it, since the connections do not change: but then two builds on the same number would disagree
   on what a mailbox holds. Proposed: 7. The applications are not in production, so no device of 6
   needs to be served. `ProtocolFormatTest` is re-recorded in phase 3.
2. **What the store is written in.**
   * Proposed: Rust, a binary of `native/iroh-bridge` behind a feature (`mailbox-store`, as
     `dev-relay`), never in the libraries. It shares the version of iroh and the `Cargo.lock` of the
     bridge, and is one static binary next to `iroh-relay`, small enough for a machine of 1 GB. It
     is built for Linux x86_64 and aarch64 by the CI, which builds them already. Its protocol is
     written twice (Kotlin, Rust), and the shared fixtures keep the two the same.
   * The alternative: Kotlin on the JVM, with the formats once, the bridge through JNI and SQLite
     through the bundled driver of Room, but a JVM on the machine.
3. **One token for the iroh relay and the store** (proposed: one less thing to give), or one each.
4. **The retention and the quotas:**
   * 30 days;
   * 64 MiB and 20 000 records per mailbox;
   * a record of 1 MiB, an entry of 64 MiB in parts;
   * 64 readers per mailbox.

   They are parameters of the store and of the engine.
5. **Documents new to a device through the store** (phase 5) in this plan, rather than later.
   Without it, a note added to a shared folder reaches the others only when its giver is online,
   which is the main case of a shared folder.
6. **The compaction of the logs from what devices say through the store** (`versions`, phase 4),
   rather than from the connections only. Without it, two devices that never meet keep their logs
   whole.
7. **An endpoint of its own for each visit** (proposed), rather than the endpoint of the
   synchronization: the store cannot link the mailboxes to the identifier the members and the
   relay know. It costs a second endpoint for the few seconds of a visit (about half a second to be
   online).
8. **Records padded to powers of two** from 1 KiB (proposed): up to twice the size, for sizes that
   tell less.
9. **The confirmation of the decision of [shared-access.md](archive/shared-access.md):** one sealed copy per
   access, in that access's mailbox, rather than a key for the store per document.

### Taken by me (revertible)

* **Mailboxes derived from the key, never from the tag.** The tag is announced in clear on the
  local network: whoever is on the same Wi-Fi could otherwise read, fill and empty the mailbox.
* **The replica hidden in the record, and positions rather than version vectors.** In clear, the
  replica (one per device, in every document) would link every mailbox and every epoch of a
  device. The store cannot select "the operations after a vector" without it, so it gives the
  records after a position. The identity in clear of `SealedOperation` stays as it is on the
  connections, inside the record.
* **One mailbox per shared folder** for its catalog and all of its documents, rather than one per
  document: a visit reads as many mailboxes as there are accesses, and the store does not learn
  how many documents a folder has or which one changed.
* **The capability given to the store** over the TLS of iroh to the endpoint the application
  names, rather than requests signed with a key derived for the mailbox. The store keeps what it
  likes anyway, so knowing the capability gives it nothing more. A copy of its database holds only
  the identifiers, and no new kind of key is needed.
* **Slots** for what the latest replaces (memberships, versions), so that a mailbox does not grow
  with them.
* **A record that does not check is dropped, not the visit**: who left it is not known.
* **The current epoch and the one before are read.** A device offline across two removals waits
  for a connection.
* **What waits keeps its position** to be read again (64 at most per mailbox), rather than being
  kept on the device: no new storage for the operations.
* **Nothing is left while every member of the access is connected**, and only what a member may
  lack is left.
* **The author leaves its own operations, and a device in several accesses relays the others'**,
  as on the connections. A device does not leave again what another member already left.
* **The reader is random and kept with the cursor**, rather than derived from the key and the
  device: another member cannot acknowledge in its name.
* **No device rewrites a mailbox** (merging its records into fewer): what one device read of a
  mailbox may not be all of it, and the acknowledgments and the retention already bound it.
* **The visits are made by a controller of the engine's module** (`MailboxVisits`), given a store
  by the transport (`IrohMailboxStore`), so that another transport, or a store of an application,
  works the same.
* **No new published module.** The client is in `pageboard-sync` (any channel) and
  `pageboard-sync-iroh` (iroh). The store is an application.
* **`Intake` first, without any change of behaviour** (phase 2), so that the engine's tests check
  the refactor before the store uses it.
* **Visits every 5 minutes in the foreground and every 30 in the Android background service**,
  while a member is not connected.

### Phase 1 results

* `DocumentKey.mailbox()` gives a `MailboxKey`: `capability`, `id` (its SHA-256), the key of the
  records and `slot(name)`, each an HMAC-SHA256 of the key with a label holding
  `PROTOCOL_VERSION`. Their values for a known key are fixed by `MailboxTest`, and were checked by
  another implementation (Python, `hmac` and `hashlib`); they change with the version (phase 3).
* `RecordSeal` and `RecordPlace` (`Log`, `Slot(name)`): the payload with its length, padded with
  zeros to a power of two from 1 KiB to 1 MiB, AES-256-GCM with the version, the identifier of the
  mailbox and the place authenticated. Opening checks the size, the padding (zeros) and the length.
* `Versions` / `SignedVersions` (CBOR, signed by its device after a label of its own, taken for its
  access only) and `SignedSnapshot` (the document, the giver, the bytes of the snapshot, signed).
* No behaviour changes: nothing uses them yet.

### Phase 2 results

* `Intake` (`pageboard-sync`): `sort` (the operations of a known device, those waiting for their
  membership, whether a device is not known), `take` (signed by the device of the replica, a
  replica allowed to write, stamps; the proofs kept; the operations prepared), `takeCatalog` (the
  changes of a catalog checked, kept with their proofs and applied), `mayGive`, `versionsOf`.
  `Received` moved there.
* The handlers of a connection use it and keep their reaction: a refusal is a `SyncException`
  that closes the connection (a clock ahead tells its reason first, through a callback); what waits
  stays on the connection (`deferred`, `catalogPending`); the propagation to the other connections
  stays in the engine.
* The memberships of other accesses and the snapshots keep their checks in the engine for now
  (`isAnchored`, `ownerGivesInstead`): phase 3 calls them for the mailboxes as they are.
* Every test of the sync modules passes as before, on the JVM and the iOS simulator.

### Phase 3 results

* `PROTOCOL_VERSION` 7, the ALPN of iroh `pageboard/sync/7` with it. `ProtocolFormats` records
  format 7: `MailboxRecord` and its seven entries (all of them, the ones of phases 4 and 5 too, so
  that the format is recorded once), `SignedVersions` with its `Versions`, `SignedSnapshot`. The
  values of `MailboxTest` recorded again for 7 (checked with Python `hmac` and `hashlib`).
* **Revertible:** a slot is authenticated by its identifier (`RecordPlace.Slot(id)`, the
  `MailboxKey.slot(name)` the store keeps it under), not by its name: a device opens what the store
  gives with the identifier it comes with, then checks that its entry is of that slot (the
  membership in `membership`, the membership of an access `access|<document>|<sharing>` of that
  document and sharing). The store cannot move a record to another slot, and a device need not
  guess the names of the slots of a mailbox.
* `MailboxStore` / `MailboxSession` (`put`, `fetch`, `ack`, `close`), `PutResult`,
  `FetchedRecords`, `StoredRecord`; `InMemoryMailboxStore` with the retention, the quotas, the
  readers and `Dishonesty` (dropping, delaying, replaying, reordering, inventing).
* `MailboxSync` (inside the engine, through a `Host` the engine gives it): the mailboxes of the
  current epoch and of the one before of each access; the slots read before the log of each
  answer, so that a removal read in the same answer is applied before the operations it concerns;
  what waits tried again once every mailbox is read, then kept as positions to read again (64 at
  most); the store held to its answers (positions after the cursor, sizes, slots of the protocol).
* `Intake.takeEach` and `takeCatalogEach` check each change on its own: a change refused is left
  out and counted, never the others of its record; a change stamped ahead waits (and is told as
  `CLOCK_AHEAD`).
* Leaving: the membership in the slot of the current mailbox and of the one before; the
  memberships of the other accesses of the documents; the changes of the catalog made here; the
  operations of this device and of the authors not in the access, after what the mailbox has as far
  as this device knows and what each member not connected said it has. Entries of 256 KiB at most
  in records of 1 MiB, puts of 4 MiB at most; larger operations are left to the connections until
  phase 5 (parts).
* `MailboxCursors` / `InMemoryMailboxCursors` / `PreferenceMailboxCursors` (format 1, under
  `pageboard.sync.mailboxes`; the reader and the acknowledged position already in it for phase 4);
  `MailboxStatus` and `MailboxVisit`.
* `MailboxSyncTest`: the tests listed for this phase. Every test of the sync modules as before.

### Phase 4 results

* After reading a mailbox the device acknowledges to the store up to the record before the first
  that waits, with its reader (16 random bytes kept in the cursor), at every visit: a reader that
  visits is never forgotten as silent. `InMemoryMailboxStore` drops a record of a log once every
  reader acknowledged it, and forgets a reader silent for the retention; a member that never read
  the mailbox holds nothing back.
* The `versions|<device>` slot of each device: `SignedVersions` of what it has of the documents of
  the access, left when it changed (the vectors only grow: their sum says it). Taken signed by the
  device of that slot, a member of the access, for the documents of the access only, merged (the
  largest) and the logs compacted from it as from `KnownVersions`.
* `MailboxSyncTest`: two devices never online together compact their logs; versions in another
  device's slot or signed by another device refused, older ones change nothing; the store drops
  what every reader took and nothing before, a silent reader forgotten; a record waiting holds the
  acknowledgment back.

### Phase 5 results

* A device that may give a document of a shared folder (`Intake.mayGive`) leaves its snapshot once
  in the folder's mailbox (`SignedSnapshot` of the `Snapshot` a connection sends, with its base),
  when a member not connected has not said what it has of it; its operations follow. The cursor
  keeps that it was left (`snapshot|<document>` among its slots, no slot of the store).
* **Revertible:** a member that never said what it has of a document (no `KnownVersions`, no
  `versions` slot) may get its snapshot once even when it has the document: it is ignored there.
  The cost is the size of the snapshots of such documents, once per mailbox.
* Taken signed, of a document of the folder here (else it waits for the catalog), from a device
  that may give it; ignored when the document is here. Checked before that, so that a snapshot of a
  member who may not give it is refused even when the document came meanwhile.
* An entry larger than a record (a snapshot, an operation) goes in parts of nearly 1 MiB, a record
  each (`PartEntry`, a random identifier, 64 MiB at most together); the parts are held for the visit
  and the entry put together once every part is here; the parts of an entry that waits are read
  again with it at the next visit.
* `MailboxSyncTest`: a document brought into a folder by its owner and by a member reaches a device
  offline; a snapshot signed by a member who may not give it refused; a document of 3 MB in parts,
  one part missing: it waits, then comes.

### Phase 6 results

* `mailbox_store` (`native/iroh-bridge`, feature `mailbox-store`, never in the libraries): the
  endpoint is bound through the bridge (`bridge::bind` with the ALPN `pageboard/mailbox/1`), so
  that the framing and the limits of the connections are the ones of the devices (32 connections
  at once, the frames read as their bytes come); a session on a thread of its own: the token first
  (1 KiB, 10 s, compared in constant time), then the frames answered one by one (4 MiB and its
  framing at most, 20 000 per session, 60 s idle), a frame not understood ends it.
* `mailbox::cbor`: the part of CBOR the frames use, written by hand (no new dependency for it): no
  length allocated before its bytes are there, the nesting bounded. `mailbox::frame`: the frames,
  `tests/fixtures/mailbox-frames.txt` written and read the same by Rust and by `StoreFormatTest`
  (Kotlin), byte for byte.
* `mailbox::store`: SQLite (`rusqlite`, bundled), `user_version` 1, the mailboxes by the SHA-256 of
  their capability, their records, slots and readers (by the SHA-256 of the reader). The retention,
  the quotas of a mailbox and of the store, the new mailboxes an hour, the readers, as
  `InMemoryMailboxStore`. A database of a newer version is refused and left as it is.
* `mailbox_store --data <dir> --relay <url> --token-file <file> [--key-file] [--retention-days]
  [--max-bytes] [--metrics 127.0.0.1:<port>]`: the key made once (0600) and the token in files; the
  metrics in the format of Prometheus on the loopback only. `--dev <relay> <token>`: a database in
  memory for the tests, the address printed, until its input closes (as `dev_relay`).
* **Revertible:** the limits per network address are not there: the bridge does not give the
  address of a connection, and the endpoint of a visit is new each time. What bounds one client is
  the 32 connections of the endpoint, the frames of a session, the new mailboxes an hour of the
  whole store and the token; phase 10 measures whether more is needed. The UDP port is the one
  iroh picks (the bridge takes none); the store is reached through its relay anyway.
* `ChannelMailboxStore` (`pageboard-sync`): the client over any `SyncChannel`, a session a channel,
  the answers held to the protocol (their kind, what was asked, a fetch read up to what was asked
  and its framing).
* Tests: Rust, the codec (random bytes, lengths announced and not there, nesting), the frames
  (fixtures), the store (capabilities, slots, positions, acknowledgments, silent readers, retention,
  quotas, rates, the migration from an empty database, a database of version 1 opened again, a newer
  one left as it is), the service over the bridge (a session, a wrong token, a first frame too large,
  random bytes). Kotlin: `StoreFormatTest`; `MailboxSyncTest`, two devices through
  `ChannelMailboxStore` against a store over an in-memory channel, and a store answering random
  bytes, another kind, positions not asked for or more than asked: the visit ends, the engine goes
  on. The client against the store started as a process is phase 7 (over iroh).

### Phase 7 results

* `RelayConfig.store`: the endpoint identifier of the store (an address of iroh may follow it, for
  a store reached directly, the tests). `IrohTransport` binds with another ALPN through an internal
  constructor; `IrohMailboxStore` makes an endpoint with a new key for each session
  (`pageboard/mailbox/1`, the relays and the token of the synchronization), opens a
  `ChannelMailboxStore` session on it and closes the endpoint with the session.
* `InternetSync.mailboxStore(scope, relay, token, store)`, `null` by default; `IrohInternet` gives an
  `IrohMailboxStore`, none with the public relays of n0.
* `MailboxVisits` (`pageboard-sync`): a visit after the first round of connections (5 s), when the
  application asks (`visitSoon`: the foreground, a change of network), every 5 minutes in the
  foreground and 30 in the background (`inBackground`, the wait counted again when it changes) while
  a member was not connected at the last visit (`MailboxVisit.offline`), when the changes of the
  application settle (2 s) while a member is away, and `beforeBackground`. A failure is said
  (`failure`) and the next trigger visits again.
* `ChannelMailboxStore.serve`: a `MailboxStore` served on a channel as the service does (an
  application bringing a store of its own; the tests).
* Tests: on the JVM, two devices never online together through the relay of the tests and the
  store (`mailbox_store --dev`, built by `buildMailboxStore`) started as processes; on the JVM and
  the iOS simulator, the same through a store in memory served over iroh, a wrong token, no store,
  an endpoint that is not a store; `MailboxVisits` in virtual time.

### Phase 8 results

* `InternetSettings.store` (`pageboard-sync-ui`), format 2 in the `SecureStore`: a value of format
  1 reads as before, without a store (a `store` it might hold is not taken), and is written in
  format 2 at the next change; a value of a newer format is never written over. Tested both ways.
* `Collaboration`: the engine keeps its cursors with the preferences of the store
  (`PreferenceMailboxCursors`, `pageboard.sync.mailboxes`); once the internet starts with a store
  in the settings, `MailboxVisits` runs, given the changes of the library; `refresh` (the
  foreground, a change of network) visits soon; `inBackground` and `beforeBackground`, called by
  `CollaborationAccess` when the window is paused (a visit to leave what waits) and resumed.
* The sharing dialog: the field of the store under the relay and its token (a relay of one's own
  only, the public relays have none), with "Changes are kept for the devices offline for 30 days"
  or "A device gets the changes while it is online with another one"; the notices of `mailboxOf`:
  changes left for the devices offline, a new key waiting, changes older than 30 days missed, the
  relay full. In the 7 languages.
* **Revertible:** PencilNotes has no background service on Android (the plan assumed one): the
  visits run while the application runs, every 30 minutes once its window is paused, and one
  visit when it is paused; on iOS the same, the system suspending it soon after. A service of its
  own (WorkManager) is left for later.
* Screenshots: `share-internet` with the store, `share-store` (the four notices), recorded with
  `tools/screenshots/run.sh record`.

### Phases 9 and 10: prepared for the maintainer

Nothing is deployed. What is ready:

* `tools/relay/install.sh` installs the store beside the relay when given `STORE_BINARY` and
  `STORE_SHA256` (built for the machine with `cargo build --release --locked --features
  mailbox-store --bin mailbox_store`; no release of it is published yet): its user, its directory,
  the token of the relay in a file of its own, `mailbox-store.service` (hardened as the relay's,
  512 MB at most), its identifier printed for the settings. `tools/relay/README.md` says how to
  build, install and keep it.
* To check (phase 9): `install.sh` with a store in a container of Ubuntu 24.04 (amd64 and arm64),
  the unit under systemd, the store reaching its relay, a device reaching the store.
* To do on real devices (phase 10): the MacBook and the iPhone never online together (a change on
  each, the other offline); a member removed while the phone is off (the notice of the new key,
  then the key on a connection); a shared folder with a third device (a document brought in while
  the others are off); the measures: what the store holds a day (`curl 127.0.0.1:9091`), the
  traffic of the machine, the time a device takes to catch up after a day and after a week.

## Left for later

* **A key through the store.** A device offline during a removal needs a connection for the new
  key. Leaving it in the store needs a key to encrypt to for each device (ECDH beside the
  `DeviceIdentity`), a change of the identity of the devices.
* **Joining through the store**: invitations and admissions while the owner is offline.
* **The files of the resources and the attachments** (images, PDFs, the audio of the lectures)
  through the store: the operations come, the files when a device that has them is online.
* **Waking the devices** (push notifications): the store would have to know where to reach each
  device.
* **The addresses of the devices** (`DeviceAddress`) through the store.
* **Several stores** (one failing, Europe and the United States), or a store managed by others.
* **A store open to the public**: accounts, the attestation of the applications (Play Integrity,
  App Attest), payment.
* **Operations of a removed member taken before the removal is known**: on a connection too
  today, a device that has not learned of a removal takes the later operations of the removed
  member, and gives them on, where the others refuse them. Undoing them when the removal arrives
  needs a plan of its own. The store can make the window longer.
* **Hiding the times and the addresses** (cover traffic, mixing).
* **A replica bound to its device key** ([shared-access.md](archive/shared-access.md), "Left for later",
  planned apart): nothing here changes, since replicas never reach the store in clear.
* The presence (cursors, ink being drawn) never goes through the store: it is of the moment.
* **A background service on Android** visiting the store while the application is closed
  (WorkManager), and the background refresh of iOS.
* **The limits per network address** at the store: the bridge would have to give the address of a
  connection.
* **A release of `mailbox_store`** built by the CI for Linux x86_64 and aarch64, with its SHA-256,
  for `install.sh` to download as it does `iroh-relay`.

## Risks

* **The space and the traffic of the machine.** The snapshots are the largest entries. Measured in
  phase 10; the quotas are parameters.
* **The background on iOS.** The time an application has before it is suspended may not be enough
  to leave a large batch. What is not left stays for the next visit or a connection.
* **The store holds the only copy of a change in flight** when the device that made it is lost
  before any other one had it. It is never worse than without the store, but its database is then
  user data: migrations tested, the machine backed up by its owner.
* **The size of the engine.** The store adds a second source of everything a connection brings.
  The intake taken out first (phase 2) keeps the checks in one place.
* **A member filling its mailbox** leaves the others without the store until the records expire or
  the owner removes it.
