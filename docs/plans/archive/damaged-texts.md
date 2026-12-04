# Texts damaged by the database, and files gone from a device

Two fixes of `feat/iphone-library-sync` (2026-11-24), never merged, taken again on `main` at
527edae8 (2026-12-03). The rest of that branch is not taken (see "Not taken").

The responsibilities are assigned following the GRASP principles.

## Starting point

### A text can make a change unreadable

* Some letters (𝐢, an emoji) are kept as two halves, a UTF-16 surrogate pair. A text can hold one
  half alone: the branch found it at the end of a text selected in a PDF.
* `BundledSQLiteDriver` (2.6.2, the version of the branch too) joins that half with the character
  after it, and that character is lost.
* In the JSON of a change the lost character can be the quote that closes a string. The row then
  no longer reads, and `DocumentRepository.operationsAfter` fails for the document. On 2026-11-24
  this stopped the sync of one document at every connection.
* `SpaceRepository` skips the rows it cannot read: a document can be missing from a shared folder,
  with only a line in the log.

Checked on `main` (2026-12-03, JVM): the three tests of the branch were added for one run, and all
three fail as described. They were then removed.

| Test | On `main` |
|---|---|
| `aTextCutInTheMiddleOfACharacterIsReadBack` | `JsonDecodingException`: the closing quote is lost |
| `aHalfOfALetterAloneIsStoredWithoutTheCharacterAfterIt` | a half and the space after it are read back as one other letter |
| `aChangeDamagedByTheDriverBeforeIsReadBack` | `JsonDecodingException`: the row is not repaired |

### A signature can be made of two contents

`ownProof` signs an operation as it is in memory, and keeps the proof of the last ones only. Later
it signs again, from the operation read from the store. If the store replaces a half alone, the two
signed contents may differ for one operation. So the text should be clean before it becomes a
change. Read in the code, not reproduced.

### A file gone is not asked for again

`SyncEngine.requestResources` asks only for the resources whose path is empty. A PDF or image with
a path whose file is gone stays missing.

## Requirements

1. A text with a half alone never damages what is stored after it.
2. A change already damaged, with its closing quote lost, reads again. The stored row is not
   rewritten. A row that cannot be repaired fails as today.
3. A text made by selecting in a PDF is clean before it is a change, so it is signed and stored the
   same.
4. A resource whose file is gone is asked for from the devices that have it.
5. No change of the Room schema (29), of the stored formats or of the protocol (7).

## Design

| Responsibility | Class (module) | GRASP |
|---|---|---|
| Replacing a half alone with U+FFFD | `wellFormed` (`pageboard-model`, `@InternalPageboardApi`) | Information Expert, Pure Fabrication |
| Binding every text clean | `WellFormedTextDriver`, around `BundledSQLiteDriver` in `createPageboardDatabase` (`pageboard-store-room`) | Protected Variations |
| Reading a row damaged before | `Json.decodeStored` (`pageboard-store-room`) | Pure Fabrication |
| A clean text in a mark | `TextMarkupManager.addMarkup` (`pageboard-canvas`), `MarkupItems.markOf` (`pageboard-agent`) | Creator |
| The files to ask for | `SyncEngine.requestResources`, with `ResourceFiles.exists` (`pageboard-sync`) | Information Expert |

* **The repair.** It runs only when the JSON does not read. It puts back U+FFFD and the quote in the
  letters whose second half is `\uDC22` (the quote in the bits kept), the fewest first. With more
  than 10 such letters it gives up.
* **Where it reads.** The changes of the documents (`operationsAfter`), and the items and changes of
  the shared folders (`SpaceRepository`).
* **Its limit.** It cannot know a lost character other than that quote: that character stays lost.
  More than one repair may read; the one with the fewest letters is taken.
* **The files.** A path is checked outside the thread of the document, only for PDFs and images
  (a color keeps its value in the path). What already bounds the downloads stays.

## Plan

| Phase | Content | Status |
|---|---|---|
| 1 | This plan | Done, approved 2026-12-03 |
| 2 | No new damage: `wellFormed`, `WellFormedTextDriver`, the marks made clean. Tests: the first two above, a whole pair kept, a mark cut in a letter; its signed content the same before and after a reload | Done: the four tests of the store, of the canvas and of the agent fail without the fix and pass with it; a clean mark is read back as the operation written (the signature itself is not tested); `wellFormed` recorded in the ABI of `pageboard-model`. The checks of `CLAUDE.md` pass, the tests of `pageboard-store-room` on the iOS simulator too; `check.sh` without the link of iOS (phase 5) |
| 3 | Damaged rows read: `decodeStored`. Tests: the third above, an item and a change of a shared folder, a row with several candidates, one beyond repair, the stored row unchanged | Done: the two tests of the repair fail without it and pass with it; a row beyond repair (no letter, letters that do not mend it, more than 10) fails as before; the stored rows are unchanged. The checks of `CLAUDE.md` pass, the tests of `pageboard-store-room` on the iOS simulator too |
| 4 | Files asked for again. Tests: `aFileGoneFromWhereItWasIsReceivedAgain`, a file that is there not asked for, a color never asked for | Done: `aFileGoneFromWhereItWasIsReceivedAgain` and `aColorResourceIsNeverAskedFor` fail without the fix and pass with it; `aResourceWhoseFileIsThereIsNotAskedForAgain` passes; `:pageboard-sync:jvmTest`, `:pageboard-sync:iosSimulatorArm64Test`, `checkKotlinAbi`, `checkApiDependencies`, and `checkNoPrints` pass |
| 5 | The checks of `CLAUDE.md`, the sync modules and `pageboard-store-room` on the iOS simulator, `consumer-checks/check.sh`, the desktop on a scratch directory | Done: `jvmTest`, `checkKotlinAbi`, `checkApiDependencies`, `checkNoPrints`, `compileAndroidMain`, `compileKotlinIosSimulatorArm64`, `:pencilnotes-android:assembleDebug`, `:sample-android:assembleDebug`, iOS simulator tests (`pageboard-store-room`, `pageboard-sync-protocol`, `pageboard-sync`, `pageboard-sync-lan`, `pageboard-sync-iroh`), full `consumer-checks/check.sh` (with iOS link), and `:pencilnotes-desktop:classes` all pass |

Each test of a fix is seen failing without it.

## Decisions

### Of the maintainer

* **A damaged row stays as it is and is repaired at each reading** (2026-12-03), rather than
  rewritten once by a migration, because a wrong repair can then be corrected later.

### Taken alone (revertible)

* A half alone becomes U+FFFD: what it was cannot be known.
* The whole driver is covered, not single columns: a new column is safe too.
* `SearchIndex` keeps its own driver: its content is made again from the notes.

## Not taken

* **The paths of a moved container:** `main` stores relative paths, with a migration
  ([relative-resource-paths.md](relative-resource-paths.md)).
* **Why a connection stopped**, the "nobody found" diagnostics and the announcements made only when
  they change: useful, each in a plan of its own.

## Left for later

* Where else a half alone can come from (typing, pasting, importing): the driver protects what is
  stored, but the signature is protected for the marks only.
* Damage other than a lost closing quote, which cannot be told from a text as it was written.
* `Migration20To21` reads the JSON of the changes too, without the repair: a database of schema 20
  with a damaged row is not opened. Read in the code, not reproduced.
