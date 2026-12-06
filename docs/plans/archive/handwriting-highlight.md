# The word found in the handwriting, highlighted on the page

The words looked for marked where they are written, in the find bar of the note and when a result
of the library opens it: left for later by `docs/plans/archive/handwriting.md` ("The word found highlighted
on the page") and `docs/plans/archive/search.md` ("The search inside the open document, with the words
highlighted on the page"). It builds on `docs/plans/archive/find-replace.md` (branch `feat/find-replace`).
This document starts from the code as it is (main at a77c1d8f, 2026-11-28).

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

1. **A reading is a block's**: the index keeps a reading per block of strokes (its key), its lines
   one under the other; no reader's places of the words are kept. ML Kit gives none; PencilKit gives
   the bounds of a word it is asked for (`search(_:)`), Windows the strokes of each word, both only
   while reading, which the editor does not do.
2. **`HandwritingFindSource`** (find-replace, phase 4) marks the line of a block where a word is
   found.
3. **A result of the library** (`ContentSearch.openAnchor`) opens the note and centers the camera on
   the bounds of its chunk: a block of handwriting is shown whole, nothing marked.
4. **The strokes are in memory** when the note is open, with their samples (`StrokeMesh.points`,
   page millimeters).

## Requirements

1. In the find bar, a word found in the handwriting is marked on that word (the strokes it is
   written with), the place of a word that cannot be told falling back to its line.
2. A result of the library from the handwriting (and from a text or a PDF page) opens the note with
   the find bar holding the words looked for (when they are found literally in it), the place of the
   result the current one; a result found by its meaning only opens as today.
3. It works with every reader (no reader is asked again: the readings of the index and the strokes
   of the page are enough), and with nothing stored or sent changed.

## Design

| Responsibility | Class (module) | GRASP |
|---|---|---|
| The words of a line of handwriting: its strokes split at the largest gaps between them, as many parts as the reading has words | `InkWords` (`pageboard-handwriting`) | Pure Fabrication, High Cohesion |
| The place of a match in a reading: its line, its words, their rectangles | `HandwritingFindSource` (`pageboard-handwriting-ui`), with `InkWords` | Information Expert |
| Opening a result with the find bar | `ContentSearch.openAnchor` (`pageboard-search-ui`): after the jump, `controller.find.openWith(query, near = anchor)` | Controller |
| The find bar opened on a query, the place nearest to a rectangle of a page the current one | `DocumentFind.openWith(query, pageId, bounds)` (`pageboard-canvas`) | Information Expert |

```kotlin
/**
 * The words of a line of handwriting ([line], its strokes in the order written) for a reading of
 * [wordCount] words: the strokes split, left to right, at the [wordCount] - 1 largest gaps between
 * the groups of strokes that overlap horizontally; `null` when the line has fewer groups than
 * words, or when the gaps do not stand out from those inside the words.
 */
public object InkWords {
    public fun split(line: InkSample, wordCount: Int): List<Rect>?
}
```

* **Splitting a line.** The strokes of a line are grouped where they overlap horizontally (a letter
  of several strokes, a dot over an i, a t crossed); the gaps between the groups are sorted; the
  `wordCount - 1` largest are the spaces between the words if the smallest of them is clearly larger
  than the largest left (by a factor measured on the lines of phase 0 of `handwriting.md`, about
  1.5), else the words cannot be told and the line is marked. The words of a reading are its
  whitespace-separated parts; a word with an apostrophe or a hyphen is one word.
* **The candidates.** A word found in `searchText` but not in the most likely reading cannot be
  placed: its line is marked.
* **The library.** The query of the library is folded as the bar folds it; if the note has places of
  it, the bar opens on them and the place nearest to the anchor (same page, the center nearest) is
  shown; else the camera goes to the anchor, as today.

## Plan

On `feat/handwriting-highlight`, cut from `feat/find-replace`, one commit a phase.

| Phase | Content | Status |
|---|---|---|
| 1 | `InkWords`; `HandwritingFindSource` marking the words; tests (`InkWordsTest`: words drawn from shapes with gaps, a dotted i and a crossed t one word, too few groups, gaps not standing out; the source marking a word, a candidate on its line); the ABI of `pageboard-handwriting` recorded on purpose | Done |
| 2 | `DocumentFind.openWith`; `ContentSearch.openAnchor` opening the bar; tests (`DocumentFindTest`: the nearest place current; `ContentSearchTest`: a literal query opens the bar, a query by meaning does not); the ABI of `pageboard-canvas` recorded on purpose; tried by hand in PencilNotes desktop (the ink of Windows) and on an emulator with Google Play services (ML Kit) on a scratch data directory | Done, not tried by hand |

### Phase 1 results

* `InkWords.split(line, wordCount)`: the strokes grouped where they overlap horizontally, the
  `wordCount - 1` largest gaps the spaces when the smallest of them is at least 1.5 times
  (`SPACE_FACTOR`) the largest gap left; `InkWords.wordsOf` the words of a line of a reading. The
  factor is not measured on the lines of phase 0 of `handwriting.md` (no bench here): it is the
  value of the plan.
* `HandwritingFindSource` marks the words of the place (a place over two words: both), else its
  line, else its block; a candidate stays on its block (its place in the other readings says no
  word).
* Tests: `InkWordsTest` (two words, a dotted i and a crossed t one word, too few groups, gaps that
  do not stand out, one word, the words of a reading), `HandwritingFindSourceTest` (a word and a
  place over two words marked on their strokes).

### Phase 2 results

* `DocumentFind.openWith(text, pageId, near, closeIfNone)`: the bar opened on the text, the place of
  the page nearest to `near` (by their centers) shown, else the first one; nothing found closes the
  bar again.
* `ContentSearch.openAnchor`: a result on a page opens the note at its place, as before, then the
  bar on the query of the library; a result found by its meaning only leaves no bar.
* Tests: `ContentSearchTest` (the bar open on the nearest place; a query by meaning closes it).
* Not tried by hand: no reader runs for a `gradlew run` on the Mac (PencilKit reads for the packaged
  application only), and no Windows or emulator with Google Play services here.

## Decisions

Taken alone, every one revertible until the maintainer approves the plan:

1. **Words by geometry, not by the reader**: one rule for every reader, no reading again, nothing
   stored; the readers' own places of the words (PencilKit, Windows) are left for later.
2. **A result of the library opens the find bar** rather than marks of its own: one way of marking,
   which the user closes as usual.

## Left for later

* The places of the words given by the readers (Windows, PencilKit) kept with the readings, for the
  joined handwriting the gaps do not split.
* The words of a formula.
