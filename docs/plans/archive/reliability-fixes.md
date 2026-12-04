# Small reliability fixes that protect the notes

Six small items left for later by other plans, each about the notes of the user being lost,
silently out of sync, or left behind. This plan starts from the code as it is (main at 48cd16e3,
2026-11-27), then gives the design and the phases. Each item names the plan it comes from.

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

1. **A save that fails is told to nobody** (`code-review-2026-11.md`, "Left for later").
   `PersistenceQueue.execute` (`pageboard-model`) tries a failed write again after 50 ms, 200 ms
   and 1 s, then prints it and drops it. `EditorSessions.close` (`pageboard-session`) prints a
   failure of the last flush. Every open document has one queue, made by `OpenDocuments.open`
   (`pageboard-store`), shared by the editor and the synchronization.
2. **A clock off by more than an hour stops the sync silently** (`untrusted-members.md`, "Left
   for later"). `SyncEngine.onOperations` (`pageboard-sync`) closes the connection carrying an
   operation that `DocumentSession.admits` refuses (stamped more than `MAX_AHEAD_MS`, an hour,
   ahead of the clock here, or carrying stamps after its own); the catalog of a shared folder does
   the same through `CatalogSession.admits`. The connection is made again and closed again until
   the clocks agree. Nothing reaches the interface. The engine already keeps, in memory, the
   changes it refused and why (`RefusedChanges`, `refusedOf`), and the share dialog tells them
   (`ShareSheet`, `SharingRefusal`).
3. **Windows** (`windows-paths.md`, "Left for later").
   * The names of the files a lecture is exported to (`LectureHeader`, once part of
     `LecturePanel`) are the title of the document and the date, with only `/` and `:` replaced
     in the date: a title with `\ : * ? " < > |` makes a name Windows refuses.
     `DocumentExport.sanitizeFileName` (`pageboard-export`) already cleans the names of the
     exports, without the names Windows reserves (`CON`, `NUL`, `COM1`…).
   * `lecture.json` is written by `writeAtomically` (`pageboard-lecture`), whose move over the
     old file is now tried 20 times 25 ms apart (`moveReplacing`, since 93edc50b). When it still
     fails, `Lecture.persist` keeps the record as saved anyway, and the last change of a lecture
     stays in memory until the next one.
4. **`.part` files left behind** (`sync-engine-split.md`, "Left for later"). A resource received
   from another device is written to `shared_<random>.<ext>.part` in the resources directory
   (`PartFileDownload`, `pageboard-sync`) and renamed once whole. An application stopped during a
   download leaves the `.part` file for good: the next download of the same resource takes a new
   random name.
5. **The place of a document deleted for good stays** (`last-place.md`, "Left for later"). The
   place is the preference `pageboard.place.<documentId>` (`pageboard-session`). Deleting a
   document for good (one item of the trash, the trash emptied, the items expired by
   `TrashKeeper`, a folder deleted with its documents) leaves it in the `PreferenceStore`.
6. **Choices forgotten at every launch.**
   * The switch "read the handwriting" of the search settings is on at every start
     (`handwriting.md`, phase 4: "Not done: the switch kept across restarts").
     `HandwritingSearch(reading, language, enabled = true)` keeps it in memory only.
   * The export sheet remembers its choices while the application runs only (`export-ux.md`,
     "Remembering the choices across launches"): `ExportPreferences` in `DocumentExportUi`.

## Requirements

1. **A save that fails after its retries is told** to the user, once per document and burst of
   failures, in the library and in the editor of both applications, with the name of the note.
   Nothing changes for a save that succeeds on a retry.
2. **A change refused because of a clock is told** on the device refusing it: "the date and time
   of this device or of <device> are off by more than an hour", in the share dialog of the
   document (or folder), and on the canvas of the document while it lasts. It is forgotten once a
   change of that device is taken again. **No change of what travels**: the device whose clock is
   ahead learns nothing new (that needs a reason sent with the closing, a protocol change: left
   for the batched protocol bump).
3. **Windows names**: every name of a file the applications propose (exports of documents,
   recordings and transcripts of lectures) is accepted by Windows, macOS, Linux, Android and iOS.
4. **`lecture.json` written in the end**: a write that fails is tried again until it succeeds or a
   newer write replaces it; the record is held as saved only once written.
5. **No `.part` file outlives its download** for long: the ones left by an application stopped
   are deleted, never one being written.
6. **The place goes with its document**: deleting a document for good forgets its place, through
   every path, also when it happens at the start (`TrashKeeper`).
7. **The handwriting switch and the export choices survive a restart.** New preferences, each a
   small tolerant format with a version: a value not understood gives the defaults, never fails.
   No existing stored format changes, so no migration; the decoding of each format is tested.
8. **Every platform**, common code; no web target; no Room schema change.

## Design

### 1. Save failures told

| Responsibility | Class (module) | GRASP |
|---|---|---|
| Knowing that a write failed for good | `PersistenceQueue` (`pageboard-model`), a new `onFailure: (Throwable) -> Unit` (default: none) called after the last retry | Information Expert |
| The failures of the documents of an application, by document, until the user saw them | `OpenDocuments.saveFailures: StateFlow<List<SaveFailure>>`, `reportSaveFailure`, `dismissSaveFailures` (`pageboard-store`) | Information Expert (it makes the queues and knows the documents), Indirection |
| A failure of the last flush of an editor | `EditorSessions.close` / `flushAll` report it to `session.documents` | Controller |
| Telling it | a dialog of `DocumentLibrary` (`pageboard-explorer`): "“Physics” could not be saved", the reason, OK | Controller of the screen, Low Coupling (the stores know no UI) |

`SaveFailure(documentId, title, message)`: one entry per document (a later failure updates it).
The dialog says that the note stays as it is on screen, that the changes since the failure may not
be kept if the application is closed, and to export the note to keep a copy.

### 2. Clocks off told

| Responsibility | Class (module) | GRASP |
|---|---|---|
| Telling a stamp ahead from a malformed operation | `SyncEngine.isAhead(stamp)`, the stamp against the wall clock and `HybridClock.MAX_AHEAD_MS` | Information Expert (the engine already reads the wall clock) |
| Keeping that changes were refused for a clock | `SyncEngine.refuse(itemId, Reason.CLOCK_AHEAD, ids)`; forgotten when a later operation of the same replica is taken | Information Expert (the engine already keeps the refusals) |
| The reason | `RefusedChanges.Reason.CLOCK_AHEAD` (local, never sent) | Protected Variations ("more reasons may be added") |
| Telling it | `ShareSheet` (a notice, as the other refusals) and a banner of `Collaboration.editorExtension` on the canvas | Controller of the screen |

The connection is still closed as today: only what is kept and told changes.

### 3. Windows

| Responsibility | Class (module) | GRASP |
|---|---|---|
| A file name valid everywhere | `FileNames.sanitize(name, fallback)` (`pageboard-platform`): the forbidden characters and the control characters to `_`, the spaces and dots at the end trimmed, the reserved names of Windows suffixed with `_`, at most 200 characters | Pure Fabrication, High Cohesion |
| The names of the exports | `DocumentExport.sanitizeFileName` delegates to it (same API) | Protected Variations |
| The names of a lecture exported | `LectureHeader` through `FileNames.sanitize` | Information Expert |
| Writing `lecture.json` in the end | `Lecture.persist` / `merge`: `saved` set only when written; a failed write tried again after 1 s, 5 s, 30 s, then at every later change; `persistNow` (exit) tries for up to 2 s | Information Expert (the lecture knows what it last wrote) |

### 4. `.part` files

`PlatformResourceFiles` (`pageboard-sync`, internal) deletes, once per process and before its first
download, the `shared_*.part` files of the resources directory that no download of the process has
open. The downloads of the process are the only ones writing there (one process per data
directory). Information Expert: the files of the resources know their own names.

### 5. The place forgotten with its document

| Responsibility | Class (module) | GRASP |
|---|---|---|
| The names of the preferences kept for one document | `DocumentPreferences` (`pageboard-store`): `PLACE = "pageboard.place"`, `key(name, documentId)` | Pure Fabrication, Protected Variations (the same key as today: no stored format changes) |
| Forgetting them when a document is deleted for good | `RoomDocumentStore` (`FileRepository.deleteDocument`) and `KeyValueDocumentStore.deleteDocumentLocked` | Information Expert (the store deletes the document and keeps the preferences), every path covered |
| The key of the place | `placeKey` (`pageboard-session`) from `DocumentPreferences` | Low Coupling |

A contract test in `pageboard-store-testing` (`TrashContract`): the place of a document deleted
for good, in a folder deleted, and of the trash emptied, is forgotten; the place of a document put
in the trash is kept.

### 6. Choices kept across launches

| Responsibility | Class (module) | GRASP |
|---|---|---|
| The handwriting switch kept | `HandwritingSearch(…, preferences: PreferenceStore? = null)` (`pageboard-search`): `suspend fun restore()` reads `pageboard.search.handwriting`, `setEnabled` writes it | Information Expert (it owns the switch) |
| Restored before the first indexing | PencilNotes calls `restore()` before `search.start` | Controller |
| The export choices kept | `ExportPreferences.encode()` / `decode()` (JSON with `"v":1`, unknown formats and fields ignored), loaded by `DocumentExportUi(…, preferenceStore: PreferenceStore? = documents.store as? PreferenceStore)` and written by `ExportSheetState.remember` under `pageboard.export` | Information Expert, Pure Fabrication (the format) |

## Phases

| # | Phase | Status |
|---|---|---|
| 0 | This plan | Done |
| 1 | Save failures told: `PersistenceQueue.onFailure`, `OpenDocuments.saveFailures`, `EditorSessions`, the dialog of `DocumentLibrary`, the strings in every language; tests (`PersistenceQueueTest`, `KeyValueDocumentStoreTest`) and a screenshot of the dialog (`SaveFailureScreenshotTest`) | Done: `PersistenceQueue(…, onFailure)`, `OpenDocuments.saveFailures` with `SaveFailure`, `EditorSessions` reporting a last flush that failed, `SaveFailureDialog` (`pageboard-explorer`) shown by `DocumentLibrary` (`showsSaveFailures`) and, in PencilNotes, by the window showing the dialogs of the application; ABI of model, store and explorer recorded again (additions, the constructor of `PersistenceQueue` and `DocumentLibrary` with one more parameter) |
| 2 | Clocks off told: `isAhead`, `Reason.CLOCK_AHEAD`, the notice of the share dialog and the banner of the editor; tests in `pageboard-sync` (a forged operation two hours ahead: refused, told, forgotten once one of that device is taken) and screenshots | Done: `RefusedChanges.Reason.CLOCK_AHEAD`, recorded by `SyncEngine` when the operation refused (of a document or of a shared folder) is stamped more than `HybridClock.MAX_AHEAD_MS` ahead of the wall clock, forgotten when a change of that replica is taken; told by the share dialog and by `ClockOffNotice` at the bottom of the canvas (looked at every 5 s). No helper of the model was needed: the engine compares the stamp with the wall clock itself. Nothing of what travels changes (`ProtocolFormatTest` untouched). Tests: `aClockTwoHoursOffIsToldUntilAChangeOfThatDeviceIsTaken`, `anOperationCarryingAStampAfterItsOwnIsNotToldAsAClock`, the screenshot `share-clock-off`; the sync tests on the iOS simulator. ABI of `pageboard-sync` recorded again (the new reason) |
| 3 | Windows: `FileNames.sanitize`, the lecture export names, `lecture.json` tried again; tests (`FileNamesTest`, the retry of a lecture record that fails to write) | Done: `FileNames.sanitize` (`pageboard-platform`, the reserved names of Windows, `COM¹`… too, and 200 characters at most), `DocumentExport.sanitizeFileName` delegating to it (same API), the names of the recording and the transcript of a lecture through it (`LectureHeader`); `Lecture.persist`, `merge` and `persistNow` keeping a write that failed and trying it again after 1 s, 5 s, 30 s (4 times 500 ms apart at the exit), `onChanged` only once written. Tests: `FileNamesTest`, `LectureRecordWriteTest` (a writer failing, given to the internal constructor). Not verified on Windows itself. ABI of `pageboard-platform` recorded again (`FileNames`) |
| 4 | `.part` files swept; test in `PartFileDownloadTest` | Done: `PartFiles` (`pageboard-sync`, internal) behind `PlatformResourceFiles`: before the first download of the process, the `shared_*.part` files of the resources directory that no download has open are deleted; each download leaves the set once finished or discarded. Test: `thePartFilesLeftByAStoppedApplicationAreDeletedBeforeTheFirstDownload`; the sync tests on the iOS simulator. No ABI change |
| 5 | The place forgotten with its document: `DocumentPreferences`, both stores; contract test | Done: `DocumentPreferences` (`pageboard-store`: `PLACE`, `key`, `keysOf`), the preferences of a document forgotten by `KeyValueDocumentStore.deleteDocumentLocked` and `FileRepository.deleteDocument` (Room: one `DELETE` by key, no schema change), `placeKey` built from it (the same key as before). Contract `checkDocumentPreferencesForgotten` (`pageboard-store-testing`), run on both stores. ABI of `pageboard-store` and `pageboard-store-testing` recorded again (additions) |
| 6 | The handwriting switch and the export choices kept; tests of the formats and of the restore | Done: `HandwritingSearch(…, preferences)` with `restore()` and `setEnabled` writing `pageboard.search.handwriting` (`{"v":1,"enabled":…}`), restored by PencilNotes before `search.start`; `ExportPreferences.encode`/`decode` (`{"v":1,…}`, unknown formats, parts and types ignored) loaded by `DocumentExportUi(…, preferenceStore)` and written at every export under `pageboard.export`. New keys only: no stored format changes. Tests: `HandwritingSearchTest`, `ExportSheetStateTest` (`theChoicesAreKeptAcrossLaunches`, `choicesNotUnderstoodGiveTheirDefaults`). ABI of `pageboard-search` and `pageboard-export-ui` recorded again (one more constructor parameter each) |

Each phase is one commit on `feat/reliability-fixes`, with this table updated in the same commit,
after `./gradlew jvmTest checkKotlinAbi` and the Android and iOS compiles; phases 1, 2 and 6
change the interface (screenshots verified in the Docker image of `tools/screenshots`), phase 2
changes the sync modules (their tests on the iOS simulator too). The ABI changes (all additions,
plus the new default parameters of `PersistenceQueue`, `HandwritingSearch` and `DocumentExportUi`)
are recorded with `updateKotlinAbi` and said in the commits.

## Decisions

Taken by me, revertible:

* **Told, not held.** A write that fails for good is told, not kept to be tried again: holding it
  would block the writes after it (they must stay in order) and make the closing and the exit of
  the desktop wait forever. Holding the document open with its changes until written is left for
  later.
* **Told on the refusing side only.** Telling the device whose clock is ahead needs a reason sent
  before the closing, a change of what travels (requirement 2).
* **The text of the clock notice names both devices** ("this device or <device>"): the refusing
  device cannot tell whose clock is wrong.
* **The place forgotten by the stores** rather than by a listener of the library: a listener
  misses what is deleted before it starts (the trash expired at launch).
* **The `.part` sweep without an age**: the files of kotlinx-io have no modification time, and one
  process writes a data directory.
* **`FileNames` in `pageboard-platform`**, the module every other depends on; `DocumentExport`
  keeps its function so that its API does not change.

## Left for later

* Holding a document whose write failed open, and trying its writes again, without blocking the
  exit.
* The reason of a closing sent to the other device (the clock ahead told there too): with the
  batched protocol bump before the first release.
* Deleting the folder of a lecture just finished on Windows while one of its files is still open
  (`windows-paths.md`), tried again.
* The preferences other modules keep for one document (none today besides the place) named through
  `DocumentPreferences` too.
* The model chosen for "Ask your notes" (`ContentSearch.answerModelSpec`), also forgotten at every
  launch.
