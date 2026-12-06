# A handwritten page converted into a text box

The handwriting of a whole page converted into one text box, its text and formulas in the order
they were written: left for later by `docs/plans/archive/handwriting.md` ("A whole page converted into a text
box, text and formulas in their order"). This document starts from the code as it is (main at
a77c1d8f, 2026-11-28).

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

1. **A selection is converted** (`HandwritingConversion`, `pageboard-handwriting-ui`): read with the
   readers of the device, a dialog with the reading editable and its other readings, the text box
   at the place of the strokes, one change to undo.
2. **A page is many blocks**: `groupStrokes` groups the strokes of writing closer than 12 mm,
   `InkLines.split` gives the lines of a block and leaves out its drawing.
3. **No reader of formulas ships**: `MathInkRecognizer` is a port with no implementation
   (`HandwritingEngines.math` is `null` everywhere; phase 0 of `handwriting.md` measured PencilKit and
   Gemma 4, none reads half the formulas). Text and formulas are told apart by the user
   (`handwriting.md`, "What is writing").
4. **The menus of a page**: the context menu of a page on the canvas (`CanvasOverlays.kt`) shows
   nothing of the extensions; the menu of a card in the grid shows `EditorExtension.pageGridActions`.
5. **A text box holds formulas** as `$…$` and `$$…$$` (`RichTextParser`), drawn by MicroTeX.

## Requirements

1. **"Convert page to text"** in the context menu of a page and in the menu of its card, offered
   when the page has strokes of writing and the device reads the language; not in a document that
   may only be read.
2. **A preview** before anything changes: the blocks of the page in reading order, each with its
   reading editable, its other readings, and a choice: **Text**, **Formula** (its LaTeX editable, read
   by the reader of formulas when there is one, empty otherwise, the formula drawn under the field)
   or **Keep as ink**; a block read as nothing is kept as ink unless the user types it. The block
   chosen is outlined on a thumbnail of the page.
3. **The reading order**: the blocks by rows, a row being the blocks that overlap vertically, left
   to right in a row; two columns of a page (blocks side by side the whole height, not lined up in
   rows across the gutter) the left one first.
4. **One text box** with a paragraph per block in that order (a formula a display formula `$$…$$` on
   its own line), at the top left of the strokes converted, as wide as they are (the width of the
   page less its margins at least 60 % of it), at the size of the handwriting (the median of the
   blocks, as a selection is); the strokes converted removed, the strokes kept as ink and every other
   element left where they are. One change to undo.
5. **It degrades**: without a reader of the language the action is not offered; without a reader of
   formulas, a block made a formula is typed by the user.
6. **Nothing stored or sent changes**: `RemoveElements` and `AddElements` as a selection converted.
   The seven languages; the screenshots of the preview.

## Design

| Responsibility | Class (module) | GRASP |
|---|---|---|
| The blocks of a page in reading order | `ReadingOrder` (`pageboard-handwriting`), from the bounds of the blocks | Pure Fabrication |
| Reading a page: each block read, its kind proposed, the text box of what is kept as text, the replacement | `PageConversion` (`pageboard-handwriting-ui`), on `HandwritingConversion` | Controller, Creator (the text box), Information Expert |
| A block of the preview: its strokes, reading, other readings, kind | `ConvertedBlock` (`pageboard-handwriting-ui`) | Information Expert |
| The actions of an extension on a page, in the context menu of the page and in the menu of its card | `EditorExtension.pageActions` (`pageboard-ui`, a new open member with a default: `(context, pageIndex) -> List<Command>`), shown by `CanvasOverlays` and `PageGridOverlay` | Indirection, Protected Variations |
| The preview | `PageConversionDialog` (`pageboard-handwriting-ui`) | Controller, High Cohesion |

```kotlin
/** The blocks given by their [bounds] in reading order: rows top to bottom, left to right in a row. */
public object ReadingOrder {
    public fun of(bounds: List<Rect>): List<Int>
}

public class ConvertedBlock(
    public val strokes: List<StrokeElement>,
    public val reading: InkReading?,
    public val kind: Kind
) { public enum class Kind { TEXT, FORMULA, INK } }

/** The blocks of the page at [pageIndex] read, in reading order. */
public suspend fun PageConversion.read(document: Document, pageIndex: Int): List<ConvertedBlock>

/** Replaces the blocks made text or formula with one text box holding [texts] (their order), in one change. */
public fun PageConversion.replace(document: EditorDocument, pageId: String, blocks: List<ConvertedBlock>, texts: List<String>): TextElement?
```

* **The kind proposed**: a block is proposed as a formula only when a reader of formulas is there and
  its reading of the block has operators or letters on several levels; else as text. The user
  decides.
* **Reading a page** reads the blocks one after the other (a page of 20 lines in 2–3 s), the
  dialog showing them as they come; closing the dialog cancels it.
* **The conversion of a selection** stays as it is; both share `HandwritingConversion.textBox`.

## Plan

On `feat/page-to-text`, one commit a phase.

| Phase | Content | Status |
|---|---|---|
| 1 | `ReadingOrder`; `PageConversion` (read, the text box, the replacement); tests (`ReadingOrderTest`: rows, two columns, a block across the columns; `PageConversionTest` with a reader of the tests: the paragraphs in order, a formula block as `$$…$$`, a block kept as ink left, the drawings left, one undo, a read-only document unchanged); the ABI of `pageboard-handwriting` and `-handwriting-ui` recorded on purpose | Done |
| 2 | `EditorExtension.pageActions` in the two menus; `PageConversionDialog`; the action added by `handwritingEditorExtension`; the strings in the seven languages; tests of the menus; the screenshots of the preview recorded in the Docker image; the ABI of `pageboard-ui` recorded on purpose; tried by hand on a scratch data directory where a reader runs | Done, not tried by hand |

### Phase 1 results

* `ReadingOrder.of` (`pageboard-handwriting`): rows (blocks overlapping by half of the lower one),
  left to right; two columns at the first gutter whose sides each cover 60 % of the height of the
  writing, unless half or more of the blocks of the smaller side line up in rows with the other side
  (a term and its definition are rows). A 2 by 2 grid of short blocks is read by rows.
* `PageConversion` (`pageboard-handwriting-ui`): `read` gives the blocks in that order, each its
  strokes of writing (the strokes `InkLines` leaves out as drawing stay ink), its reading, its reading
  as a formula when a reader of formulas is there, and the kind proposed (a formula when that reading
  has operators, levels or commands); `textOf` the paragraphs, a formula as `$$…$$`; `replace` the one
  text box at the top left of the strokes converted, as wide as they are and 60 % of the page at
  least (within the page), in one change through `HandwritingConversion.replace`.
* Tests: `ReadingOrderTest` (rows, two columns, a term and its definition, a block across the
  columns, a date in a corner, none or one), `PageConversionTest` (three blocks in order into one
  text box at their place, one undo; a formula and a block kept as ink; a block not read; a read-only
  document).

### Phase 2 results

* `EditorExtension.pageActions` (`(context, pageIndex) -> List<Command>`, a new open member, combined
  as the others): after "Edit background" in the context menu of a page on the canvas, and in the
  menu of a card of the grid; `EditorScreen` and `DocumentScreen` give them to both.
* `handwritingEditorExtension` adds "Convert page to text" (enabled when the device reads the
  language, the page has strokes of writing and the document may be changed);
  `PageConversionSheet` reads the page as the preview shows (`PageConversionDialog`): the blocks as
  they are read, each with Text, Formula or Keep as ink and its text or LaTeX to edit; Convert makes
  the one text box. The strings in the seven languages.
* Not done: the formula drawn under its field (no composable of `pageboard-ui` draws a formula
  alone: the text box shows it once converted, and one undo takes it back), and the block outlined
  on a thumbnail of the page (the preview names the blocks by their number, in reading order).
* Tests: `AdaptiveScreenshotTest.editorContextMenuPageActions` (the action of an extension in the
  context menu of a page, its screenshot), `ConversionScreenshotTest.thePreviewOfAPage` (the
  screenshots `convert-page`, light and dark).
* Not tried by hand: no reader runs here for `gradlew run`.

## Decisions

Taken alone, every one revertible until the maintainer approves the plan:

1. **One text box for the page**, not one per block: what the user asked for, and a note easier to
   edit; the place of each block is lost (the reading order keeps their sense).
2. **The formulas are the user's to tell** (Formula in the preview), as `handwriting.md` decided;
   without a reader of formulas their LaTeX is typed.
3. **What is not converted stays**: drawings, blocks kept as ink, typed texts, images.

To be decided by the maintainer:

* **Gemma 4 as the reader of formulas** where it runs (the model of the lecture, E4B: 15–16 % of the
  formulas of `FormulaBench` exact, 4–6 s each): a `MathInkRecognizer` on the device models, or the
  user types the formulas until a reader is planned. The plan does the second.

## Left for later

* A reader of formulas (the plan of the formulas, after phase 0 of `handwriting.md`).
* Every page of a note converted at once.
* The text boxes placed where their blocks were (one per block), as an option.
