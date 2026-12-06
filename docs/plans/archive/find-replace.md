# Find and replace in the document

The bar of `docs/plans/archive/find-in-document.md` grown into a find and replace: the places in the
handwriting and in the sources of the formulas found too, a list of the places with their context,
and the typed text replaced, one place or all of them. Its "Left for later" asked for all four. This
document starts from the code as it is (main at a77c1d8f, 2026-11-28).

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

1. **`DocumentFind`** (`pageboard-canvas`, `controller.find`) finds a text, without capitals and
   accents (`fold`), in the words of the texts as they are shown (`ShownWords`, from
   `TextTileAdapter.layout`) and in the text of the PDF pages (`PdfTextLayout`). A `Match` holds its
   page, element, source (`TEXT`, `PDF`), its range in what the element shows and its rectangles in
   page millimeters; `FindOverlay` draws them in the live layer; `FindBar` (`pageboard-ui`) says
   "3 of 12", next, previous, close (⌘F).
2. **What is shown is not the source.** A text holds Markdown with formulas (`TextElement.text`,
   `RichTextParser`); the adapter of the texts (`ComposeTextTileAdapter`) lays out the text
   presented by `RichTextPresenter`, whose `SourceMapping` maps each shown character to the source,
   but the words it gives (`TextWord`) keep no offset of the source, and the formulas
   (`TextFormula`) keep their LaTeX and their box only. The formulas are not searched.
3. **A text is changed** by `UpdateTexts(pageId, texts)`, the change the text box makes when its
   editing ends; `EditorDocument.group` makes several changes one step to undo.
4. **The handwriting read** lives in the search index (`pageboard-search`, the table `handwriting`
   by block key: `StoredHandwriting.text`, `searchText`), filled by `HandwritingSearchSource`; the
   blocks of a page are `groupStrokes` of its strokes of writing and their key `blockKey`
   (`pageboard-model`, `model.ink`). A reading is the readings of the lines of the block
   (`InkLines`), one under the other (`\n`). `DocumentFind` knows nothing of it, and
   `pageboard-canvas` must not depend on the search.
5. **The extensions** reach the editor through `EditorExtension` (open members with defaults:
   adding one breaks no binary) and its ports (`EditorContext`).

## Requirements

1. **Found**: the words of the texts (as today), the sources of the formulas (`x^2` finds `$x^2$`),
   the text of the PDF pages (as today), and the handwriting read by the device, the most likely
   reading and the other candidates (`searchText`), on the pages of the open note.
2. **Marked**: a place of the handwriting is marked on the line of the block it was read in (the
   word itself is `docs/plans/archive/handwriting-highlight.md`), a formula on its box.
3. **A list of the places**, opened from the bar: each row its page, its kind (text, formula,
   PDF, handwriting) and its context (about 30 characters each side, the words found in bold); a tap
   shows the place; the current one selected; it follows the places found while the pages are read.
4. **Replace** (not in a document that may only be read): a second field under the one of the
   search, opened by a button of the bar or ⌥⌘F (Ctrl+Alt+F elsewhere); Replace changes the current
   place and goes to the next; Replace all changes every place in one step to undo, and says how many
   (and how many could not be replaced).
   * Only the typed texts and the sources of the formulas are replaced; the PDF and the handwriting
     are found, never replaced (their rows say it).
   * A place is replaced only where its characters are one run of the source: a place across the
     notation (`te**ore**ma` found by `teorema`) or inside a table, a link address, a block of code
     shown with its numbers, is found and not replaced.
   * The replacement is written as typed, Markdown included, as a text box takes it.
   * A text being written is finished first (its editing ended), so nothing typed is lost.
5. **Nothing stored or sent changes**: the changes are `UpdateTexts`, as editing a text box; the
   readings are read from the index, never written by the bar. The seven languages; every platform
   (keyboard and touch).

## Design

| Responsibility | Class (module) | GRASP |
|---|---|---|
| Where each shown word and each formula is in the source | `TextWord.sourceStart`, `TextFormula.sourceStart`/`sourceEnd` (`pageboard-canvas`), given by `ComposeTextTileAdapter` from the `SourceMapping` of the text presented (`-1`: not known, as in a table or for an adapter of a third party) | Information Expert (the adapter presented the text), Protected Variations |
| The shown text of a block mapped to the source, and whether a range of it is one run of the source | `ShownWords` (`pageboard-canvas`), grown with `sourceRange(start, end)` | Pure Fabrication |
| The places of the formulas: their LaTeX folded, the box of the formula | `DocumentFind` (`Source.FORMULA`) | Information Expert |
| Places found by others, by page | `FindSource` (`pageboard-canvas`, `controller.find.sources`): a port giving the places of a page for a query | Polymorphism, Protected Variations, Indirection |
| The sources of the extensions given to the editor | `EditorExtension.findSources` (`pageboard-ui`, a new open member, default none), set on `controller.find` by `DocumentScreen` | Indirection, Low Coupling |
| The places of the handwriting of a page: the blocks of its strokes, their readings from the index, the lines of a block where the words are | `HandwritingFindSource` (`pageboard-handwriting-ui`), given the readings by the application | Polymorphism, Information Expert |
| The readings of the blocks of a document | `HandwritingSearch.readings(documentId)` (`pageboard-search`), from the table `handwriting` | Information Expert |
| The context of a place | `Match.context` (`DocumentFind.Context`: before, found, after) | Information Expert |
| Replacing: the current place, every place, as `UpdateTexts` in one group, the places found again after | `DocumentFind.replace(text)`, `replaceAll(text)` | Controller, Creator (it makes the change) |
| The bar, the field of the replacement, the list | `FindBar`, `FindResultsList` (`pageboard-ui`), `EditorCommands.findReplace` | Controller, High Cohesion |

```kotlin
/** What a place found is in. */
public enum class Source { TEXT, FORMULA, PDF, HANDWRITING, OTHER }

public class Match(
    public val pageId: String,
    public val pageIndex: Int,
    public val elementId: String,  // the text, the PDF page, or the key of the block of handwriting
    public val source: Source,
    public val start: Int,
    public val end: Int,
    public val rects: List<Rect>,
    /** The range of the source of a text this place replaces, `null` when it cannot be replaced. */
    public val sourceRange: IntRange? = null,
    public val context: Context = Context.NONE
)

/** Gives the places of [query] (folded, see [DocumentFind.fold]) on a page: e.g. its handwriting. */
public interface FindSource {
    public suspend fun matches(page: Page, pageIndex: Int, query: String): List<DocumentFind.Match>
}

/** Replaces the place shown with [replacement] and shows the next one. */
public fun replace(replacement: String)

/** Replaces every place that can be, in one change to undo; how many were replaced. */
public fun replaceAll(replacement: String): Int
```

* **Mapping a place to the source.** `ShownWords` keeps for each shown character the source offset
  of its word plus its place in the word, when the word is the same characters in the source (a
  word made by the presenter, a number of a list, a check box, is not). A place is replaceable when
  its offsets go one after the other, the spaces between lines standing for the line breaks of the
  source. A formula place maps to its source by its offset in the LaTeX, the formula written as it is
  (`\$` is not escaped in a formula).
* **Replacing.** The places of a text are replaced from the last to the first, so the offsets before
  stay true; each text changed is one `TextData` of an `UpdateTexts` of its page, with the height of
  the text measured again (`EditorRendering.measureText`). Replace all submits them in one
  `group`. Then the places are found again without moving the view (`refresh(jump = false)`), as
  after any change.
* **The handwriting.** `HandwritingFindSource` groups the strokes of writing of the page
  (`groupStrokes`), keys the blocks (`blockKey`), takes their readings (`readings`, a block not
  read yet is not found: the bar never reads), and finds the query in the folded `searchText`. The
  line of the block holding it (the line of the reading, `\n`) is the line of `InkLines.split` of the
  samples when their numbers agree, else the whole block. A place whose word is among the other
  candidates only is found as well, its row saying "maybe".
* **The list** is a panel under the bar (a sheet in a compact window), lazy, with at most the 1,000
  first places (the bar still counts them all).

## Plan

On `feat/find-replace`, one commit a phase, the status here in the same commit.

| Phase | Content | Status |
|---|---|---|
| 1 | **Sources and formulas.** `TextWord.sourceStart`, `TextFormula.sourceStart`/`sourceEnd` from `ComposeTextTileAdapter`; `ShownWords` mapped to the source; `Source.FORMULA`; `Match.sourceRange`, `Match.context`; tests (`DocumentFindTest`: a formula found by its source, a place across the notation not replaceable, a place over two lines replaceable, the context); the ABI of `pageboard-canvas` recorded on purpose | Done |
| 2 | **Replace.** `DocumentFind.replace`, `replaceAll`; the field of the replacement in `FindBar`, ⌥⌘F / Ctrl+Alt+F, Replace and Replace all, hidden in a document that may only be read; the strings in the seven languages; tests (one place, all of them in one undo, the places after a replacement, nothing replaced in a PDF, a text being written finished first, a read-only document unchanged); the screenshots of the bar recorded in the Docker image | Done |
| 3 | **The list.** `FindResultsList` beside the bar: page, kind, context; a tap shows the place; tests of the context and the screenshots | Done |
| 4 | **The handwriting.** `FindSource`, `EditorExtension.findSources`; `HandwritingSearch.readings`; `HandwritingFindSource` in `pageboard-handwriting-ui`, added by PencilNotes with the readings of the search; tests (`HandwritingFindSourceTest`: a block read found on its line, a word among the candidates found as "maybe", a block not read not found, the lines not agreeing give the block); the ABI of `pageboard-canvas`, `-ui`, `-search`, `-handwriting-ui` recorded on purpose | Done |

### Phase 1 results

* `TextWord.sourceStart` from the `SourceMapping` of the text presented, when the source there is
  the same characters (not a number or bullet of a list, not an escaped character); the words of the
  tables and of the blocks of code keep `-1`. `TextFormula.sourceStart`/`sourceEnd` for the formulas
  of the text (the spaces around the LaTeX left out), `-1` in a table.
* `ShownWords.sourceRange`: one run of the source, a space put between two lines standing for the
  line break; `Match.sourceRange` (inclusive), `isReplaceable`, `context` (`Context.of`, 30
  characters each side cut at a word), `isCandidate` (for phase 4); `Source` has `FORMULA`,
  `HANDWRITING`, `OTHER`.
* Tests: `DocumentFindTest` (the adapter of the tests now gives the offsets of its words and
  formulas: a formula found on its box with its range, a place across `**` not replaceable and one
  inside it replaceable, a place over two lines one run, the context), `ComposeTextTileAdapterTest`
  (the offsets of the words of a text with bold, a list and an escape).

### Phase 2 results

* `DocumentFind.replace`: the place shown found again in its text as it is now (a text being
  written is finished first), replaced, then the next place shown: after the replacement in the
  same text, so a replacement holding what is looked for is not found first. `replaceAll`: the places
  of every text found again and replaced from the last to the first of each text, an `UpdateTexts` a
  page, in one `group` (one undo); it returns how many. `isReplaceShown`, `showReplace`,
  `canReplace` (never in a document that may only be read).
* `FindBar`: the button of the replacement (the icon `Replace`, Lucide), the field under the bar,
  Replace (also Enter) and Replace all, "N replaced" after Replace all and "N can't be replaced"
  otherwise; in a compact window the bars take the width of the window, the fields what the buttons
  leave, without the count of what cannot be replaced. The command `findReplace` (Edit, ⌥⌘F, Ctrl+Alt+F
  elsewhere: ⌘H hides the application on macOS).
* Tests (`DocumentFindTest`): Replace and the next place, inside the bold, one undo; a replacement
  holding the query; Replace all in one undo leaving a place across `**`, a formula replaced in its
  source; a text being written finished first; a read-only document. The screenshots
  `editor-find-replace` (desktop and phone, `AdaptiveScreenshotTest`).
* Not done: on a phone the place shown may be under the bars (the camera centers it in the whole
  canvas, as before this plan).

### Phase 3 results

* `FindResultsList` (`pageboard-ui`): under the bars, opened by the button with the icon `List`; a
  row a place (at most 1,000): its page and kind ("p. 3 · Formula", "maybe" for a candidate of the
  handwriting, "can't be replaced" while the field of the replacement shows) and its context, the
  words found in bold; a tap shows the place; the current one selected and scrolled to. 360 dp wide,
  the width of the window in a compact one, 320 dp high at most.
* The context of a text is of what the page shows: a formula is not in it (it has a row of its own).
* The screenshots `editor-find-results` (desktop and phone); the context tested in phase 1. The
  references of `editor-find-replace` (phase 2) and `editor-find-results` recorded here, in the Docker
  image, the bar having the button of the list from this phase.

### Phase 4 results

* `FindSource` (`pageboard-canvas`, a `fun interface`; `FindSource.fold` and `occurrences` for the
  sources of others), `DocumentFind.sources`: their places after those of the texts and the PDF of
  each page; a source failing finds nothing. `EditorExtension.findSources`, set on the search by
  `EditorScreen` while the editor is shown.
* `HandwritingSearchSource.readings` and `HandwritingSearch.readings(documentId)`: the readings of
  the index made by the reader and in the language of now, nothing read.
* `HandwritingFindSource`: the blocks of the page from the strokes in memory (the same groups and
  keys as the search of the library), the line of the reading marked when its lines are as many as
  those of `InkLines`, else the block; a word among the other readings only found once a block, as
  "maybe" (`isCandidate`). `handwritingEditorExtension(conversion, findSource)`; PencilNotes gives it
  the readings of its `HandwritingSearch`.
* Tests: `HandwritingFindSourceTest`, `HandwritingSearchSourceTest` (the readings kept given without
  reading, by the reader of now only, none when turned off), `DocumentFindTest` (the places of the
  sources after the texts, a failing source, the handwriting never replaced).
* Not tried by hand: a reader of the device in PencilNotes (the ink of Windows, ML Kit, PencilKit).

## Decisions

Taken alone, every one revertible until the maintainer approves the plan:

1. **Replacing what is shown, in the source**: the user replaces what they read; a place the source
   cannot take as one run is left as it is and counted, never replaced half.
2. **The replacement is Markdown**, as typed in a text box: `**x**` replaces with a bold x.
3. **No options** in the bar (case, whole words), as before; the replacement keeps no capitals of
   what it replaces.
4. **The handwriting is never replaced** (converting it is the conversion of a selection); it is
   found from the readings already in the index, so the bar costs no reading.
5. **The tables, the addresses of the links and the code** are found and not replaced in this plan.
6. **The list is a panel of the bar**, not a panel of the editor (`EditorPanel`): it lives and dies
   with the bar.

## Left for later

* Replacing in the cells of the tables and in the blocks of code.
* The places in the custom elements of other types (a `FindSource` of their own).
* Options: capitals, whole words, regular expressions.
* Replace in every note of the library.
