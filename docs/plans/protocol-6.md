# Protocol 6: what travels, settled before the first release

The first release of PencilNotes puts devices in the hands of users, and from then on every change
of what travels between them splits the devices on two formats (`CLAUDE.md`: devices on different
formats cannot sync). Several plans left a change of the format for later. This plan gathers them
into one change of the protocol, made now, while there are no old devices to support
(`docs/plans/` "Left for later" of `agent-tools.md`, `agent-full-access.md`, `untrusted-members.md`,
`handwriting.md`, `trash.md`, and the note of `reliability-fixes.md`). The features themselves may
come later: the format carries what they need from the first release.

This document starts from the code as it is (main at 48cd16e3, 2026-11-27). It is one of three plans
of the work before the first release, with [api-before-release.md](api-before-release.md) and
[release-builds.md](release-builds.md).

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

1. **The protocol is at version 5**, not 4 as `CLAUDE.md` says: `PROTOCOL_VERSION` in `OpenFrame.kt`
   went to 5 with the font of the texts (869176d1). It is in the associated data of the secure
   channel and of every sealed operation (`SecureChannel`, `SealedOperation`): devices on another
   version cannot open a connection, nor read an operation.
2. **What a device cannot read fails the connection.** `SyncCodec` decodes with
   `ignoreUnknownKeys = true`: a field added later is dropped by a device that does not know it,
   a message or a change of a kind it does not know (`SyncMessage`, `DocumentChange`,
   `CatalogChange` are sealed and polymorphic) fails the connection. A field dropped still
   travels on: an operation of another device is given on with the bytes it was signed with
   (`OperationProof.content`), so a field added later reaches the devices after an old one; but
   the old device applies the operation without it.
3. **A stroke restyled is removed and drawn again.** No `DocumentChange` changes the style of a
   stroke: `restyle_stroke` of the external models is a `RemoveElements` plus an `AddElements` of a
   copy with a new id (decision 7 of `agent-full-access.md`), and the model reads the new id from the
   page. A `StrokeElement` already has an `updated` stamp (stored by both stores: the `strokes`
   table has it, `KeyValueDocumentStore` writes it), today unused by strokes.
4. **Nothing says who wrote a change, but its device.** `Operation(id, stamp, change)` is signed by
   the device of its replica (`OperationProof`), and `CommittedChange.origin` tells the session
   whether a change was made here, by undo, or received. A change proposed by an external model and
   accepted by the user (`pageboard-agent`, `AgentSession`) is an operation like the others.
5. **The presence is not signed** (`PresenceMessage`, `Presence`): it names its `replica` and
   `name` itself, and every device relays it to the others on the document (`SyncEngine.onPresence`).
   A member may show a cursor, a selection or ink for another member (`untrusted-members.md`).
6. **The items beside a document are not signed either.** `DocumentAttachments` (the lecture
   records, their audio and their page images: `LectureAttachments` of `pageboard-lecture`) offers
   items by key and version (`AttachmentVersions`), sent in parts (`AttachmentPart`) by the device
   asked. Nothing says which device made a version, nor proves its bytes: a member may give a wrong
   file for one missing. The lecture `Stamp(at, by)` inside a record names its device itself and is
   not bounded in time.
7. **The readings of the handwriting stay on each device** (`HandwritingSearch`, the `handwriting`
   table of the search index): each device reads the same strokes again. There is one
   `DocumentAttachments` per engine (`SyncEngine(attachments = …)`), the lectures'.
8. **The trash travels already, where it can.** The catalog of a shared folder, the whole library
   shared between the devices of the user included, has `TrashItem` and `RestoreItem` since
   `shared-folders.md` (protocol 3): an item put in the trash on a device is in the trash of the
   others, and deleting it for good (`purgeTrash`, after 30 days or by hand) deletes the copy of
   that device only. A page removed is hidden by `RemovePage` on every device. What stays local is
   the trash of a document shared alone, outside any shared folder: its sharing is the document, not
   where it is (`shared-folders.md` decision on documents shared apart).
9. **A clock far ahead is told on one side only** (`reliability-fixes.md`, in main since f7a78ea5):
   the device that refuses the changes stamped more than an hour ahead shows
   `RefusedChanges.Reason.CLOCK_AHEAD`; the device whose clock is ahead sees the connection close
   and learns nothing.

## Requirements

1. **One change of the protocol**: version 6, agreed with the maintainer, recorded by
   `ProtocolFormatTest`. No compatibility with version 5 (no old devices).
2. **A stroke restyled keeps its id**: its color and its width changed in place, last writer wins as
   every other piece, undone as the others, converging on every device.
3. **An operation may carry its author** when it is not the user of its device: an external model
   (its name, as the model gave it). The author is signed with the operation and kept in the log of
   both stores; the operations stored before have none.
4. **The presence is signed** by the device of its replica: a presence not signed by it, or of a
   device not a member, is dropped, and the connection that relayed it is not failed for it (a relay
   in the middle may be honest).
5. **Each version of an item beside a document is signed by the device that made it**, with the
   hash and the size of its bytes: the signature travels with the version when another device gives
   it on. A version whose signature is wrong, or whose bytes do not match, is not kept. The
   application decides which devices it takes an item from (`DocumentAttachments` is told the
   device).
6. **Several kinds of items beside a document**: the lectures and, later, the readings of the
   handwriting, each from its own `DocumentAttachments`, through one engine.
7. **The reason a connection is closed travels** when it is one the other side can act on (the
   clock ahead): the device closed on learns it.
8. Every rule on untrusted input of `CLAUDE.md` holds for what is new: bounded sizes, the CBOR
   nesting checked before decoding, anything not understood fails the connection, never the
   application.
9. **No note is lost**: the Room schema goes to version 29 with a migration tested by
   `MigrationTestHelper`; the operations stored by `KeyValueDocumentStore` before are read as they
   are (a test); nothing stored is rewritten.

## Design

### The stroke restyled in place

* **Information Expert, Polymorphism.** A new `DocumentChange`, `RestyleStrokes(pageId, styles:
  List<StrokeStyle>)`, `StrokeStyle(id, color, size)`, as `RestyleMarkups` for the marks: each
  stroke takes the style when its `updated` stamp is older than the change; its inverse is the
  style it had. A width changed models the stroke again from its inputs (`prepare` with the
  modeller of the document, as `AddElements`), a color changed only recolors its mesh.
* `isValid` bounds the width as a stroke drawn (`StrokeData` today) and the number of styles (as
  the other changes of a list).
* `ProposalItem.RestyleStroke` of `pageboard-agent` becomes one `RestyleStrokes`: the stroke keeps
  its id (decision 7 of `agent-full-access.md` reverted), the tool description says so.
* The stores save the stroke changed as any other (`ChangeEffects.saved`): no schema change, the
  `updated` column is there.

### The author of an operation

* **Information Expert.** `Operation` gains `author: ChangeAuthor? = null`; `ChangeAuthor` is a
  sealed interface of `pageboard-model` (`@Serializable`), with one kind today:
  `ChangeAuthor.Model(name)`, the name bounded (64 characters). Sealed and polymorphic, so a new
  kind later (e.g. a plug-in) is a change of the protocol, said so in its KDoc.
* **Controller.** `DocumentSession.submit` takes an optional author; `ExternalAgents` submits the
  proposals accepted with `ChangeAuthor.Model(proposal.client)`. Undo of such a change has no
  author (the user undid it).
* The author is in the content of the sealed operation, so signed by the device: a member cannot
  mark the change of another as written by a model.
* **Stored**: the `operations` table gains a nullable `author` column (JSON of `ChangeAuthor`),
  migration 28 → 29 adding it; `KeyValueDocumentStore` stores operations as JSON already, the field
  defaulting to `null` (a test reading the bytes of an operation of before).
* Shown nowhere yet: what shows it (a mark on the elements, the activity of `list_activity`) is a
  feature for later. The elements themselves carry no author: a snapshot does not say it.

### The presence signed

* **Information Expert.** `PresenceMessage` becomes `content` (the CBOR of `PresenceContent`: the
  presence and what of it was sent before), `device` (the public key) and `proof`: the signature,
  by the device, of `content` under the label `pageboard-sync/6/presence|<documentId>|`. A device relays the message as it came (it does
  today: `targets.forEach { it.trySend(message) }`), so the signature checks at every hop.
* **Protected Variations.** The check is where the operations are checked: the replica must be one
  of the device (`union.deviceOf(replica)`, as `WaitingChanges` does), the device a member of the
  document. A presence relayed that does not check is dropped; it does not fail the connection
  (the device relaying may be honest, the one that made it may not be connected). One the device at
  the other end made itself fails the connection, as every frame not understood.
* Signing costs one ECDSA P-256 signature per message (`DeviceIdentity`, well under a millisecond), at most as often as the
  presence is sent today (its rate is bounded by `SyncEngine`).

### The items beside a document signed

* **Information Expert.** A version of an item is offered as `ItemVersion(version, size, sha256,
  device, proof)` instead of a bare string in `AttachmentVersions` (a `Map<String, ItemVersion>`),
  the proof being the signature by `device` of `pageboard-sync/6/item|<documentId>|<key>|<version>|<size>|<sha256>`.
  The device that made a version signs it once (`DocumentAttachments` gives the bytes; the engine
  hashes and signs, and keeps the signed version beside it); a device giving on a version it
  received gives on its signature.
* **Controller.** The engine checks the signature and the device a member before asking for the
  item, and the size and the hash of the bytes received before `AttachmentReceiver.complete` (an
  item not matching is cancelled, and not asked for again from that device until it offers another
  version). `size` stays bounded by `MAX_ATTACHMENT_SIZE` before anything is allocated.
* **Indirection.** `DocumentAttachments.wants` and `receive` take the device that made the version:
  the lectures take an item from a member that may write the document (its role), and the audio
  and the page images, whose names are their hashes, only when the bytes match. The application
  decides, the engine proves.
* **Pure Fabrication.** `CombinedAttachments` (`pageboard-model`): several `DocumentAttachments`
  by the prefix of their keys (`lecture/`, `handwriting/`), joined with `+`, so that the readings of
  the handwriting can travel later as items of their own without a change of the protocol. The keys
  of the lectures keep their form (`LectureAttachments.Item`).
* **The lecture stamps** (`Stamp(at, by)` of `pageboard-lecture`): a record received with a stamp
  more than an hour ahead of the clock here is not merged (the same bound as
  `HybridClock.admits`). Nothing stored changes: the bound is applied when merging.
* **A version signed after a restart.** The signatures are kept in memory: after a restart, a
  version received is hashed and signed again by the device that has it, which then vouches for it
  (the format does not change when they are kept on disk later).

### The reason of a closing

* **Information Expert.** A new message `Closing(reason)`, `reason` one of an enum of the protocol
  (`CLOCK_AHEAD` today), sent before the connection is closed for a reason the other device can act
  on. The device closed on reports it as `RefusedChanges.Reason.CLOCK_AHEAD_THERE` with the device
  that refused, so the interface of `reliability-fixes.md` shows it on both sides. An unknown reason fails
  the connection as every frame not understood.

### What stays as it is

* **The trash**: the catalog carries it already (point 8). A document shared alone, put in the
  trash, stays in the trash of that device only, by the decision of `shared-folders.md`; deleting
  for good stays local everywhere (no note deleted for good on another device by this one).
* **Every message and change not named above**: unchanged.

## Phases

The version goes to 6 in the first phase; each phase re-records `ProtocolFormatTest` for what it
changes. The checks of `CLAUDE.md` before each commit, the iOS simulator tests of the four sync
modules included.

| Phase | Content | Status |
|---|---|---|
| 1 | `PROTOCOL_VERSION` 6; `RestyleStrokes` (model, both stores, convergence and undo tests); `restyle_stroke` of the models keeping the id; `CLAUDE.md` (version 6) | Done: `RestyleStrokes`/`StrokeStyle`, `StrokeElement.restyle` (its inputs modeled again); the random convergence test found that an `AddElements` of a stroke already there took the stamp of its style without its style: `writeContent` now writes the style of a stroke too; `checkRestyledStrokes` run by both stores; decision 7 of `agent-full-access.md` reverted. ABI of model and store-testing recorded on purpose |
| 2 | `ChangeAuthor` on `Operation`; `DocumentSession.submit(…, author)`; `AgentSession` marking the proposals accepted; Room 29 with the `author` column, `MigrationTestHelper` test 28 → 29; `KeyValueDocumentStore` reading the operations of before (test) | Done: `ChangeAuthor.Model(name)` (64 characters at most, checked by `DocumentSession.admits`); the proposals accepted through `ExternalAgents` carry the name of their client (`ProposalApplier.apply(…, author)`), the library items (`propose_library`) none; Room 29 (`Migration28To29`, tested from a database of version 28); the key-value store reads the operations written before (test). ABI of model and agent recorded on purpose |
| 3 | The presence signed and checked; tests: a presence forged for another replica dropped, a relayed one checked, the connection kept | Done: `PresenceMessage(content, device, proof)`, the content (`PresenceContent`) in the bytes signed, decoded after the signature checks and its CBOR nesting; a presence the device at the other end made itself and that does not check fails the connection, one it relays is dropped; `ProtocolFormatTest` describes `PresenceContent` too |
| 4 | The items signed (`ItemVersion`), hashed, checked; `DocumentAttachments` told the device; `CombinedAttachments`; the lecture stamps bounded; tests: a wrong hash, a wrong signer, a relayed version, a stamp ahead | Done: `ItemVersion` and `ItemSignatures` (hashed and signed the first time a version is offered, kept in memory; a version received kept with the signature of its device); an offer not signed, or of a reader, fails the connection; only a version offered is received, its bytes hashed as they come and dropped when they differ; a transfer interrupted goes on only with the hash of what came (else from the start); `DocumentAttachments.takesFrom` and `owns`, `CombinedAttachments` (`+`); `LectureRecords.isTimely`. Not done: the `by` of a lecture stamp checked against the signer (left for later). ABI of model recorded on purpose |
| 5 | `Closing(reason)` with `CLOCK_AHEAD`; the device closed on told (its `RefusedChanges`) | Done: `Closing(ClosingReason.CLOCK_AHEAD)`, sent alone and last on the channel once its sender stopped; the device closed on keeps `RefusedChanges.Reason.CLOCK_AHEAD_THERE` with the device that refused, shown by the share sheet (`sync_refused_clock_there`, seven languages) and by the notice on the canvas; forgotten once a change of that device is taken. ABI of sync recorded on purpose. The screenshots of the share sheet with the new notice not recorded (the existing ones unchanged) |

## Decisions

1. **Version 6**, one change for all (agreed with the maintainer, 2026-11-27).
2. **The author on the operation, not on the elements** (agreed with the maintainer, 2026-11-27): what is needed to say a change
   was written by a model, cheap to store; a mark on the elements (kept in snapshots and after
   compaction) would add a column to five tables and a field to every `ElementData`.
3. **The trash: nothing new travels** (agreed with the maintainer, 2026-11-27): the catalog carries it; deleting for good on
   every device at once is not added, so that no device deletes the notes of another.
4. **A presence relayed that does not check is dropped, not a failure of the connection**
   (revertible): the device relaying it may be honest; one made by the device at the other end fails it.
5. **The readings of the handwriting: only the way for them** (`CombinedAttachments` and the signed
   items); what is shared, when, and the format of a reading come with the feature, without a change
   of the protocol.
6. **The `Closing` of phase 5 reports to `RefusedChanges.Reason.CLOCK_AHEAD`** of `reliability-fixes.md`
   (this branch was rebased on main once it had it, 2026-11-27).

## Left for later

* A mark on the elements written by a model, and where it is shown.
* The trash of a document shared alone, outside any shared folder, across the devices.
* What a member received named by its operations (a version vector each, `untrusted-members.md`).
* Each entry of a lecture record signed by its author (today the version as a whole, by the device
  that made it), and the `by` of its stamps checked against it.
* The signatures of the items kept on disk beside them, so that a version received keeps the
  signature of its device after a restart.
* The readings of the handwriting shared: the feature, on the way made here.
