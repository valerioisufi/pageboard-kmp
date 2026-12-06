# The plans

Every feature, refactor or change of the interface of Pageboard and PencilNotes starts with a plan
here, written before the code and kept up to date while the work goes on (see
[CONTRIBUTING.md](../../CONTRIBUTING.md)). Each plan holds:

* the starting point: the code as it was when the work began;
* the requirements;
* the design, with the responsibilities assigned by the GRASP patterns;
* the phases, with a table of their status;
* the decisions, the ones agreed with the maintainer and the ones taken alone as revertible;
* what is left for later.

Active plans and standing reference documents live directly in `docs/plans/`. Completed plans are
archived in [archive/](archive/); older KDoc comments in the source code referencing
`docs/plans/<name>.md` for completed plans resolve under `docs/plans/archive/<name>.md`.

They are records, not the reference: a plan describes the code of its time, and later work may
have changed it. What holds today is the code, [docs/reference.md](../reference.md) and the
`Module.md` of each library. The status of a phase is the one written when the phase was done.
The libraries were named DrawView until November 2026 ([archive/pageboard.md](archive/pageboard.md)):
the plans written before keep the names of their time (`drawview-*`, `DrawViewController`,
`DrawDocument`).

The plans were written with the help of an AI coding assistant, following these same rules, and
reviewed by the maintainer. "The maintainer" is the author of the project; "the user" is a person
who uses the applications or the libraries.

## Active and standing plans

| Plan | Title |
|---|---|
| [ci-pr-wait](ci-pr-wait.md) | The wait for the checks of a pull request |
| [ci-screenshots](ci-screenshots.md) | Screenshots that anyone can verify and record |
| [ci-time](ci-time.md) | The time of the GitHub workflows |
| [deterministic-tests](deterministic-tests.md) | Tests that do not depend on the speed of the runner |
| [html-paste](html-paste.md) | Pasting formatted text |
| [internet-sync](internet-sync.md) | Synchronization over the internet |
| [local-models](local-models.md) | Local models: one runtime on every device |
| [modularization](modularization.md) | Modularization and publishing |
| [partial-releases](partial-releases.md) | Releases of the changed modules only |
| [real-network-tests](real-network-tests.md) | Tests on real networks |
| [release-readiness](release-readiness.md) | The libraries ready for their first release |
| [repo-organization](repo-organization.md) | Repository organization |
| [store-and-forward-relay](store-and-forward-relay.md) | Store and forward: the changes kept for the devices offline |
| [sync-mls-unified](sync-mls-unified.md) | Unified E2EE sync: iroh, OpenMLS, and modular engine |

## Completed plans (archived)

### Architecture, modularization, and storage

| Plan | Title |
|---|---|
| [architecture](archive/architecture.md) | The architecture after the cleanup |
| [cleanup](archive/cleanup.md) | Cleanup |
| [code-review-2026-11](archive/code-review-2026-11.md) | Review of the codebase, November 2026 |
| [damaged-texts](archive/damaged-texts.md) | Texts damaged by the database, and files gone from a device |
| [editor-ports](archive/editor-ports.md) | The editor ports |
| [engine-instances](archive/engine-instances.md) | The engines as instances |
| [instances](archive/instances.md) | The store and the sessions as instances |
| [ios-stability](archive/ios-stability.md) | The crashes and the lag of the iPhone |
| [pageboard](archive/pageboard.md) | The libraries named Pageboard |
| [performance](archive/performance.md) | Performance |
| [relative-resource-paths](archive/relative-resource-paths.md) | Relative paths for stored document resources |
| [reliability-fixes](archive/reliability-fixes.md) | Small reliability fixes that protect the notes |
| [small-cleanups](archive/small-cleanups.md) | The smaller ones: duplicates and translations |
| [store-explorer-split](archive/store-explorer-split.md) | The key-value store and the library view model, by responsibility |
| [test-data](archive/test-data.md) | Test data |
| [windows-paths](archive/windows-paths.md) | Paths on Windows |

### Editor, canvas, ink, and shapes

| Plan | Title |
|---|---|
| [auto-placement](archive/auto-placement.md) | Automatic placement |
| [camera-bounds](archive/camera-bounds.md) | Camera bounds |
| [ink-antialiasing](archive/ink-antialiasing.md) | Antialiased ink |
| [ink-latency](archive/ink-latency.md) | Ink latency |
| [ink-rendering-camera](archive/ink-rendering-camera.md) | Ink Latency, Antialiasing Memory/Cache, Tiles, Camera Bounds & Quick Pan |
| [last-place](archive/last-place.md) | The last place of a document |
| [new-page-format](archive/new-page-format.md) | The format of a new page |
| [page-actions](archive/page-actions.md) | Duplicating pages, adding a page before another |
| [page-cut](archive/page-cut.md) | Cut on pages |
| [page-grid-updates](archive/page-grid-updates.md) | The page grid following the document |
| [page-selection](archive/page-selection.md) | Selecting several pages |
| [placement-text-size](archive/placement-text-size.md) | The size of the text placed |
| [shape-adjust](archive/shape-adjust.md) | Shapes: following the pen after the snap, lines joined to the boxes |
| [shape-insertion](archive/shape-insertion.md) | Inserting shapes |
| [shapes](archive/shapes.md) | Geometric shapes |
| [shapes-advanced](archive/shapes-advanced.md) | Advanced Shapes: Labels, Conversion, Live Connectors, Free Vertices, Geometry Tools & Collaborator Presence |
| [tile-sharpness](archive/tile-sharpness.md) | Tile sharpness |
| [tile-zoom-out](archive/tile-zoom-out.md) | Tiles after a large zoom out |
| [touch-gestures](archive/touch-gestures.md) | Touch and two-finger gestures |
| [z-order](archive/z-order.md) | Z-order |
| [z-order-layers](archive/z-order-layers.md) | Z-Order: Stack Cycling, Element Locking & Per-Page Layers |

### Text editing and formulas

| Plan | Title |
|---|---|
| [boxes-tables-quotes](archive/boxes-tables-quotes.md) | Boxes, chains, tables and quotes |
| [checklists](archive/checklists.md) | Checklists and the levels of the headings |
| [checklists-and-lists](archive/checklists-and-lists.md) | Checklists and lists: numbered checklists, boxes on the page, numbers by level, lists that go on |
| [code-blocks](archive/code-blocks.md) | Code blocks |
| [code-blocks-more](archive/code-blocks-more.md) | Blocks of code: copying, indenting, languages, first line |
| [cross-document-paste](archive/cross-document-paste.md) | Copy and paste between documents |
| [find-in-document](archive/find-in-document.md) | Find in the document |
| [find-replace](archive/find-replace.md) | Find and replace in the document |
| [import-and-clipboard](archive/import-and-clipboard.md) | Texts from elsewhere: files, the clipboard, copies to other applications |
| [linear-parsing](archive/linear-parsing.md) | Linear parsing of the notation |
| [list-numbering](archive/list-numbering.md) | Numbered lists: numbers that follow, styles to choose, lists in lists |
| [pointer-selection](archive/pointer-selection.md) | Selecting with a pointer at the ends of a format |
| [selection-formatting](archive/selection-formatting.md) | Formatting a selection |
| [text-autosave](archive/text-autosave.md) | Text saved while written |
| [text-blocks](archive/text-blocks.md) | Quotes, heading levels, headings with their text, symbols |
| [text-box-fixes](archive/text-box-fixes.md) | Text boxes: large boxes, pasting, flowing across pages |
| [text-box-hook](archive/text-box-hook.md) | The text box hook |
| [text-boxes](archive/text-boxes.md) | Text boxes: lists, tables, backgrounds, boxes across pages |
| [text-editing](archive/text-editing.md) | Text editing |
| [text-editor-enhancements](archive/text-editor-enhancements.md) | Text editor enhancements: emphasis, links, fonts, LaTeX completion, snapping, and lasso formatting |
| [text-editor-pages](archive/text-editor-pages.md) | Moving the text being written to another page |
| [text-fidelity](archive/text-fidelity.md) | Text fidelity: written as the page draws it |
| [text-fidelity-more](archive/text-fidelity-more.md) | The text written: formats at the caret, the whole source, the strip, selections, deletions |
| [text-heights](archive/text-heights.md) | The box of a text, laid out |
| [text-import](archive/text-import.md) | Importing text |
| [text-parity](archive/text-parity.md) | Text parity |
| [vector-formulas](archive/vector-formulas.md) | The vectors of the formulas through the formula port |
| [writing-suggestions](archive/writing-suggestions.md) | Writing suggestions in PencilNotes |
| [writing-suggestions-more](archive/writing-suggestions-more.md) | Writing suggestions: the lecture, a local model, the lines of a text |

### Handwriting and search

| Plan | Title |
|---|---|
| [ask-citations](archive/ask-citations.md) | Citations of "Ask your notes" |
| [handwriting](archive/handwriting.md) | Handwriting recognition |
| [handwriting-highlight](archive/handwriting-highlight.md) | The word found in the handwriting, highlighted on the page |
| [library-search](archive/library-search.md) | The search inside the library |
| [live-handwriting](archive/live-handwriting.md) | The handwriting read while writing, and a scribble to erase |
| [page-to-text](archive/page-to-text.md) | A handwritten page converted into a text box |
| [search](archive/search.md) | Search in the notes: words, meaning, and questions |
| [search-snippet-latex](archive/search-snippet-latex.md) | Search snippets without the LaTeX source |

### Sync and collaboration

| Plan | Title |
|---|---|
| [brought-by](archive/brought-by.md) | Who brought a document into a shared folder |
| [collaboration](archive/collaboration.md) | Multi-user collaboration |
| [lan-announce-once](archive/lan-announce-once.md) | Announcing on the local network only when it changes |
| [protocol-6](archive/protocol-6.md) | Protocol 6: what travels, settled before the first release |
| [quiescent-compaction](archive/quiescent-compaction.md) | Compaction while connected |
| [replica-from-device-key](archive/replica-from-device-key.md) | A replica bound to its device |
| [shared-access](archive/shared-access.md) | Shared access: an item shared on its own and through a folder |
| [shared-folders](archive/shared-folders.md) | Shared folders and library |
| [sync-diagnostics](archive/sync-diagnostics.md) | Sync diagnostics |
| [sync-engine-split](archive/sync-engine-split.md) | The sync engine split, the resources received on disk |
| [untrusted-members](archive/untrusted-members.md) | Members not trusted |

### Lecture assistant and local models

| Plan | Title |
|---|---|
| [lecture-assistant](archive/lecture-assistant.md) | Lecture assistant: the transcription model chosen, the review on request |
| [lecture-backends](archive/lecture-backends.md) | The lecture models behind one backend per provider |
| [lecture-cost](archive/lecture-cost.md) | The cost of the lecture assistant |
| [lecture-ui-split](archive/lecture-ui-split.md) | The lecture panel and the editor toolbar, by section |
| [local-notes](archive/local-notes.md) | The live notes of a local model: measured on more lectures, filtered before the student sees them |
| [transcription-queue](archive/transcription-queue.md) | Transcriptions in a queue, and a window that stays smooth |

### External agents and export

| Plan | Title |
|---|---|
| [agent-coverage](archive/agent-coverage.md) | What the application does and the models cannot yet |
| [agent-ergonomics](archive/agent-ergonomics.md) | The tools of external models, after a real session |
| [agent-full-access](archive/agent-full-access.md) | Full access for external models |
| [agent-placement](archive/agent-placement.md) | Where the text of a model goes |
| [agent-preview](archive/agent-preview.md) | What a model proposes, shown on the page |
| [agent-tools](archive/agent-tools.md) | External models on the documents |
| [archive](archive/archive.md) | The archive of the application: export and import |
| [document-tools](archive/document-tools.md) | The tools of the external models, by group |
| [export](archive/export.md) | Export of the documents |
| [export-metadata](archive/export-metadata.md) | The dates of the notes exported |
| [export-ux](archive/export-ux.md) | The experience of the export |
| [markdown-export](archive/markdown-export.md) | Markdown export of a note, with the notes of its lectures |
| [recordings-export](archive/recordings-export.md) | Batch recordings export and export concurrency |

### Library, UI, and windowing

| Plan | Title |
|---|---|
| [adaptive-ui](archive/adaptive-ui.md) | Adaptive interface |
| [app-icon](archive/app-icon.md) | Application icon on desktop platforms |
| [app-identity](archive/app-identity.md) | The visual identity of PencilNotes |
| [document-window](archive/document-window.md) | The secondary window of PencilNotes |
| [focus-mode](archive/focus-mode.md) | Focus mode |
| [header-fit](archive/header-fit.md) | Bars that fit their window |
| [pane-bottom-room](archive/pane-bottom-room.md) | The room at the bottom of the navigation pane |
| [phone-toolbar](archive/phone-toolbar.md) | The floating tools of a phone |
| [small-screen-modals](archive/small-screen-modals.md) | Dialogs and sheets on small screens |
| [title-bar](archive/title-bar.md) | The title bar: renaming and the window controls |
| [trash](archive/trash.md) | The trash |
| [trash-actions](archive/trash-actions.md) | The Trash: a preview, several items at once, ⌘Z |
| [ui-design](archive/ui-design.md) | Interface design |
| [ui-fit](archive/ui-fit.md) | Dialogs at their width and hovers in their shape |
| [ui-ux-review](archive/ui-ux-review.md) | A review of the interface: what gets in the way |
| [window-integration](archive/window-integration.md) | System window integration |

### Releases and CI

| Plan | Title |
|---|---|
| [android-release](archive/android-release.md) | The release of PencilNotes on Google Play |
| [api-before-release](archive/api-before-release.md) | The public API before the first release |
| [build-speed](archive/build-speed.md) | The speed of the build |
| [ci-check-time](archive/ci-check-time.md) | The time of the checks of a pull request |
| [ci-fixes](archive/ci-fixes.md) | The workflows after the rename |
| [open-source](archive/open-source.md) | Opening the repository and the first release of the libraries |
| [play-console](archive/play-console.md) | PencilNotes on Google Play: the answers of the Play Console |
| [release-builds](archive/release-builds.md) | The builds of a release: the BOM and the applications |
| [store-listing](archive/store-listing.md) | The store listing of PencilNotes and the images of the repository |
