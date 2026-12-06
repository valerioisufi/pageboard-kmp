# The handwriting read while writing, and a scribble to erase

Two things done while the user writes, left for later by `docs/plans/archive/handwriting.md` ("The
handwriting read while the user writes (suggestions in the ink, a scratch to erase)"): the line just
written read and offered as text beside it, and a scribble over strokes erasing them. This document
starts from the code as it is (main at a77c1d8f, 2026-11-28).

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

1. **Converting** is done on a selection only: `handwritingEditorExtension` (`pageboard-handwriting-ui`)
   offers "Convert to text" in the context menu of a selection of strokes; `HandwritingConversion`
   reads them (`HandwritingReading.readText`, a line in about 100 ms with ML Kit, 140 ms with
   PencilKit), makes the text box at their place, their size and color, and replaces them in one
   change (`RemoveElements`, `AddElements`).
2. **A stroke ends** in `CanvasGestureHandler.onAllUp` (`Mode.INK`): the engine finishes the mesh,
   `controller.commitInkStroke` adds it. `ShapeSnapper` already turns a stroke held still into a
   shape there; its switch is `EditorPreferences.isShapeRecognitionEnabled`.
3. **An extension sees the changes** through `EditorDocument.addObserver` (`CommittedChange.origin`:
   `LOCAL`, `UNDO`, `REDO`, `REMOTE`, `MERGE`) and draws over the canvas (`canvasOverlay`, with
   `EditorPages.pageMmToScreen`).
4. **The blocks and the lines**: `groupStrokes`, `isHandwriting` (`pageboard-model`), `InkLines`
   (`pageboard-handwriting`).

## Requirements

### Read while writing

1. When the user stops writing for 0.8 s, the line they wrote last (the last line of the block of
   the last stroke) is read on the device, and its reading shown in a small chip under the line, in
   the color of the theme, never in the ink.
2. A tap on the chip converts the line into a text box, as "Convert to text" does (one change to
   undo); its arrow shows the other readings (up to three), a tap on one converts with it.
3. The chip goes when the user writes again (a new reading comes after the next pause), scrolls or
   zooms, selects, after 8 s, or when Escape is pressed. Nothing is changed unless the chip is
   tapped.
4. Off by default, a switch "Show my handwriting as text while I write" in the settings of the
   handwriting (`pageboard-search-ui`), kept across restarts; offered only where a reader of the
   language is there. Strokes from another device, undo and redo are never read.

### Scribble to erase

5. A stroke of the pen (not the highlighter) going back and forth over strokes (at least four
   turns, its path four times as long as its box is wide or more) erases the strokes it covers:
   those whose samples are inside its box for 60 % or more. The scribble itself is not added. One
   change to undo; a message "Erased N strokes" with Undo.
6. A scribble over nothing, or over strokes it does not cover enough, is a stroke as any other
   (shading a drawing stays shading).
7. A switch in the settings of the editor ("Scribble to erase"), kept with `EditorPreferences`,
   works with no reader on every platform.

### Both

8. **Stored preferences**: `EditorPreferences.isScribbleEraseEnabled` with a default (a fixture of
   the preferences of today read with its default); the switch of reading while writing a key of its
   own in the `PreferenceStore`, absent meaning off (tested). Nothing sent changes: the changes are
   `RemoveElements` and `AddElements`. The seven languages; the screenshots of the chip and of the
   settings.

## Design

| Responsibility | Class (module) | GRASP |
|---|---|---|
| Whether a stroke is a scribble: its turns, its length against its box | `Scribble` (`pageboard-model`, `model.ink`), from the points of the stroke | Pure Fabrication, Information Expert |
| Which strokes a scribble covers, and erasing them instead of adding it | `ScribbleEraser` (`pageboard-canvas`, `controller.scribbleEraser`), called by `CanvasGestureHandler` before `commitInkStroke`; its switch in `EditorPreferences` | Controller, Information Expert (it knows the page) |
| The message with Undo | `PageboardController.Message.SCRIBBLE_ERASED` shown by the editor as the others | Indirection |
| The line just written: the pause, the block of the last stroke, its last line, read once | `LiveReading` (`pageboard-handwriting-ui`): observes the local changes of strokes, debounces, reads with `HandwritingConversion` | Controller, Pure Fabrication |
| The chip under the line, its other readings, the tap converting | `LiveReadingChip` in the `canvasOverlay` of `handwritingEditorExtension` | High Cohesion |
| The switch of reading while writing | `HandwritingSearch.liveReading` (on/off, kept by its preferences, `pageboard-search`) and its row in the settings of the handwriting (`pageboard-search-ui`) | Information Expert, Controller |

```kotlin
/** A stroke going back and forth over its own box: a gesture to erase what it covers. */
public object Scribble {
    /** Whether [points] (page millimeters, in the order drawn) scribble. */
    public fun isScribble(points: List<StrokePoint>): Boolean
}

/** Erases the strokes a scribble covers, in one change; whether it did (the scribble is then not added). */
internal fun ScribbleEraser.erase(points: List<StrokePoint>, pageIndex: Int): Boolean
```

* **The turns** are counted along the main axis of the stroke (its longer side), ignoring the moves
  shorter than a tenth of the box, so a tremor is not a turn and a zigzag of a handwritten "w" or
  "m" (two or three turns, a path not four times the box) is not a scribble.
* **The live reading** reads only the last line, never the whole page, once per pause; the chip is
  placed in page millimeters (under the bounds of the line) and mapped to the screen as it draws.
  The reading runs on the thread of the controller's scope with the readers of the device; a pause
  ended by a new stroke cancels it.

## Plan

On `feat/live-handwriting`, one commit a phase.

| Phase | Content | Status |
|---|---|---|
| 1 | **Scribble to erase.** `Scribble`, `ScribbleEraser`, its switch in `EditorPreferences` (the fixture of today's preferences) and in the settings of the editor, the message with Undo, the strings in the seven languages; tests (`ScribbleTest`: a zigzag, a "w", a circle, a tremor; `ScribbleEraserTest`: the strokes covered erased in one undo, a scribble over nothing added as a stroke, a highlighter never erasing, a read-only document unchanged, the switch off); the ABI of `pageboard-model` and `pageboard-canvas` recorded on purpose; the screenshots of the settings | Done |
| 2 | **Read while writing.** `LiveReading`, `LiveReadingChip`, the switch of `HandwritingSearch` and its row in the settings; tests (`LiveReadingTest` with a reader of the tests: the last line read after the pause, once; a new stroke cancelling; strokes of another device and undo not read; the tap converting in one change; the switch off by default and kept); the ABI of `pageboard-search` and `pageboard-handwriting-ui` recorded on purpose; the screenshots of the chip; tried by hand on the desktop on Windows (the ink of Windows) or an emulator with Google Play services, on a scratch data directory | Done, not tried by hand |

### Phase 1 results

* `Scribble.isScribble` (`pageboard-model`, `model.ink`): at least 4 turns along the longer side of
  its box (a move back of a tenth of that side), a path 4 times that side or longer, a side of 3 mm
  or more.
* `ScribbleEraser` (`controller.scribbleEraser`): called by `CanvasGestureHandler` with the samples
  of the stroke ended (not a shape held still); a pen only (`StrokeTool.isHandwriting`), not in a
  document that may only be read; the strokes not locked with 60 % of their samples in the box of
  the scribble grown by 1 mm erased in one `RemoveElements`, the scribble not added. `erased` tells
  each erasure; `restore` puts the strokes back as a new change (the Undo of the message, so it never
  undoes something else done since). `EditorPreferences.isScribbleEraseEnabled`, on by default.
* The switch is the command `scribbleErase` (View, in the menu "more" of the editor and the menu
  bar), beside "Hold to draw shapes": the switches of the pen are there, not in a settings dialog.
  The message "N strokes erased" with Undo.
* Tests: `ScribbleTest` (zigzags of 4 and 6 turns, a back and forth, a "w", a circle, a tremor, a
  dot), `ScribbleEraserTest` (a word erased and the other kept, one undo, put back; over nothing or
  half a stroke; a highlighter, the switch off, a read-only document), `EditorPreferencesTest` (the
  preferences of before read with it on).

### Phase 2 results

* `LiveReading` (`pageboard-handwriting-ui`): follows the changes of the document of the editor
  (`attach`, `detach`); a change of this device adding strokes of writing starts the pause (0.8 s),
  any other change (an undo, another device, a text) takes the suggestion away; after the pause the
  line of the last stroke (`InkLayout.lineStrokes`, new: the indexes of the strokes of each line) is
  read once with `HandwritingConversion`; the suggestion stays 8 s. `accept(text)` converts the line
  as "Convert to text" does, in one change.
* `LiveReadingChip`: under the line, in the colors of the theme (`secondaryContainer`), its arrow
  showing up to three other readings; it goes when the page moves under it or a selection is shown.
  `LiveChip` is the chip alone (its screenshots `live-reading-chip`, light and dark).
* `HandwritingSearch.liveReading` and `setLiveReading`, kept at the key
  `pageboard.search.handwriting.live` in the format of the other switch, off when absent; the row
  "Show my handwriting as text while I write" in the settings of the handwriting, where the device
  reads the language (English and Italian, the languages of those settings).
  `handwritingEditorExtension(conversion, findSource, liveReading)`; PencilNotes gives it.
* Not done: Escape taking the chip away (the keys go to the canvas, which has no hook for it); the
  completion of the word being written (left for later).
* Tests: `LiveReadingTest` (the last line read once after the pause and gone after a while; writing
  again waits; an undo not read; a tap converting in one change; off), `HandwritingSearchTest` (off by
  default with the preferences of before, kept).
* Not tried by hand: no reader runs here for `gradlew run` (PencilKit reads for the packaged
  application only).

## Decisions

Taken alone, every one revertible until the maintainer approves the plan:

1. **The reading is offered, never applied**: the chip converts only when tapped; a word read wrong
   costs nothing.
2. **The last line only**, after a pause, rather than every stroke: what the user just wrote, read
   once, in the time of a line.
3. **Reading while writing is off by default**; scribble to erase is on by default (as the shapes
   held still), its message with Undo saying what it did.
4. **The scribble erases strokes only**, not text boxes, images or shapes.

## Left for later

* Completing the word being written from the vocabulary of the notes (`NoteVocabulary`), in the
  chip.
* The scribble erasing the other elements, and a scribble over typed words erasing them.
* A scratch through a word (a single line) to strike it, other gestures of editing in the ink.
