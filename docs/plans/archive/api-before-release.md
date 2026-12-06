# The public API before the first release

Once the libraries are on Maven Central, a public class changed breaks the binaries built on it.
This plan settles the shapes that several plans left to change "before the first release". It
starts from the code as it is (main at 48cd16e3, 2026-11-27), and is one of three plans of the work
before the first release, with [protocol-6.md](protocol-6.md) and
[release-builds.md](release-builds.md).

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

1. **`EditorExtension` is settled already.** It is an abstract class whose contributions are open
   members with defaults, with a builder (`docs/plans/archive/editor-ports.md`, phase 1 of `architecture.md`),
   and it has the hook of the text box (`textSuggestions: TextSuggester?`, `text-box-hook.md`, used
   by the suggestions while writing). A new hook is a new open member: no binary break.
   `CLAUDE.md` ("Planned work") still says it is a class of lambdas.
2. **`LibrarySearchMatch` (`pageboard-explorer`) is a data class** of four values (snippet,
   location, icon, `onOpen`). The words found highlighted in the snippet need their ranges in it
   (`library-search.md`); a value added to a data class changes its constructor, `copy` and
   `componentN`: a binary break, now and at every later addition.
3. **`InvitationLinks` (`pageboard-sync-ui`) is a global object** holding the `pageboard://join`
   link opened from the system, read by `CollaborationDialogs` (`JoinDocument.kt`); PencilNotes
   calls `InvitationLinks.open` from `openInvitation` (`PencilNotesApp.kt`), before any window
   exists (`document-window.md`). The rules of the libraries want no global mutable state.

## Requirements

1. Each class of the three can grow without a binary break after the release.
2. The words of the query found in a snippet of the library search are highlighted.
3. No global mutable state in `pageboard-sync-ui`: the application holds the invitations.
4. The ABI dumps updated on purpose (`./gradlew updateKotlinAbi`, said in each commit);
   `consumer-checks` passing.

## Design

* **`EditorExtension`: nothing to change.** Its KDoc already says how it grows; `CLAUDE.md` is
  updated to say so.
* **`LibrarySearchMatch`, Protected Variations.** A regular class (not data), with `equals`,
  `hashCode` and `toString` of its values, and a new value `highlights: List<IntRange>` (the ranges
  of the snippet to highlight, by character). A value added later comes with a new constructor and
  the old one kept (deprecated hidden), the way of the Kotlin libraries for their public values.
* **Information Expert.** `pageboard-search-ui`, which knows the query and the snippet, gives the
  ranges: the words of the query (as `searchWordsOf` splits them), found in the snippet ignoring
  case and accents, at the start of a word (`highlightsOf` of `pageboard-search`). `pageboard-explorer` draws them in bold with
  the accent color (`AnnotatedString`), in the row of the match.
* **`InvitationLinks`, Creator.** A class with a public constructor, made by the application beside
  its `Collaboration` (PencilNotes: in `PencilNotesData`, which exists before any window), and given to
  `CollaborationDialogs(collaboration, invitations)`. `openInvitation` of PencilNotes reaches the
  instance of the services of the application; the sample, without collaboration, does not use it.

## Phases

| Phase | Content | Status |
|---|---|---|
| 1 | `LibrarySearchMatch` as a regular class with `highlights`; the ranges from `pageboard-search-ui`; drawn in `pageboard-explorer`; tests of the ranges, the screenshots of a search with words highlighted (recorded by the workflow); ABI updated | Done: `highlightsOf(snippet, query)` in `pageboard-search` (the words of the query at the start of a word, ignoring case and the Latin diacritics, merged), given by `ContentSearch`; the explorer draws them semi-bold in the primary color. The existing screenshots unchanged (their matches have no highlights); a screenshot with highlights not added (references are recorded in Docker only). ABI of explorer and search recorded on purpose |
| 2 | `InvitationLinks` as an instance, PencilNotes holding it; ABI updated; `CLAUDE.md` on `EditorExtension` | Done: `InvitationLinks` a class, given to `CollaborationDialogs(collaboration, invitations)`; PencilNotes holds it in `PencilNotesData` (the object of the application that exists before any window, which `openInvitation` reaches from Android and iOS). ABI of sync-ui recorded on purpose |

## Decisions

1. **`EditorExtension` stays as it is** (its shape was decided in `editor-ports.md`).
2. **Public values that may grow are regular classes** (revertible): `LibrarySearchMatch` only in
   this plan.
3. **The ranges are computed in the search UI from the query**, not by the search index
   (revertible): the snippet is cut from the text there, and the index does not keep positions.

## Left for later

* A review of the other public data classes of the libraries that may grow (a plan of its own).
* The words found highlighted in the names of the documents.
