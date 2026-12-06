# Cut on pages

Cut (copy, then delete) on the pages of a document, left for later by `docs/plans/archive/page-selection.md`
and `docs/plans/archive/page-actions.md`. This document starts from the code as it is (main at a77c1d8f,
2026-11-28).

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

1. **Copy** puts the pages chosen in the clipboard of the application (`PageManager.copyPages`, a
   `CopiedPages` of `EditorClipboard`), and `EditorCommands.copyPages` shares it with the other
   documents open (`shareCopied`).
2. **Delete** removes them in one change (`PageManager.deletePages`): never every page (a document
   keeps one, `canDeletePages`); the pages go to the trash of the document, and `deletedPages`
   tells the editor, which shows "Page deleted" with Undo.
3. **The menus**: the context menu of a page on the canvas (`CanvasOverlays.kt`), the menu of a card
   and the bar of the selection in the page grid (`PageGridOverlay.kt`, `PageSelectionBar`). Copy is
   offered in a document that may only be read; Delete and Duplicate are not.

## Requirements

1. **Cut**: the pages chosen (one, or the pages selected, in the order of the document) copied into
   the clipboard of the application, then deleted, in one change to undo; offered only where Delete
   is (not every page of the document, not in a document that may only be read).
2. The pages cut go to the trash as deleted ones do, with the same message and Undo; the copy stays
   in the clipboard after an undo, so Cut, Undo, Paste is a copy.
3. In the context menu of a page, in the menu of a card (on the selection when the card is in it)
   and in the bar of the selection (in its menu ⋯ in a compact window); the strings in the seven
   languages.
4. **Nothing stored or sent changes**: the change is the `RemovePage` of a delete.

## Design

| Responsibility | Class (module) | GRASP |
|---|---|---|
| Cutting pages: the copy and the deletion, refused as a deletion is | `PageManager.cutPages(ids)` (`pageboard-canvas`), from `copyPages` and `deletePages` | Information Expert (it knows the pages and whether they may go), Controller |
| The command: the copy shared with the documents open, the editor writable | `EditorCommands.cutPages(ids)` (`pageboard-ui`) | Controller, Low Coupling |
| The menus, the bar | `CanvasOverlays`, `PageGridOverlay`, `PageSelectionBar` (`pageboard-ui`), the icon `Scissors` of `PageboardIcons` | Controller |

```kotlin
/**
 * Cuts the pages [ids]: copies them with their content into the clipboard of the application,
 * then deletes them in one change, unless they may not be deleted (see [canDeletePages]).
 */
public fun cutPages(ids: Collection<String>)
```

## Plan

On `feat/page-cut`, one commit.

| Phase | Content | Status |
|---|---|---|
| 1 | `PageManager.cutPages`, `EditorCommands.cutPages`; Cut in the three menus; the strings in the seven languages; tests (`PageActionsTest`: the pages in the clipboard and gone, one undo, every page refused, a read-only document unchanged; the command shares the copy, `CommandTest`); the ABI of `pageboard-canvas` and `pageboard-ui` recorded on purpose; the screenshots of the bar of the selection recorded in the Docker image | Done |

### Phase 1 results

* `PageManager.cutPages` copies (`copyPages`) then deletes (`deletePages`): the pages go to the trash
  with the message and Undo of a deletion; nothing is copied when the pages may not be deleted or the
  document may only be read. `EditorCommands.cutPages` shares the copy with the documents open.
* Cut in the context menu of a page (when it may be deleted), in the menu of a card and in the bar of
  the selection (an icon in a wide window, in the menu ⋯ in a compact one), with the icon `Scissors`.
* Tests: `PageActionsTest` (the pages cut in the clipboard and gone, pasted back in their order, two
  undos; every page refused and nothing copied; a read-only document), `CommandTest` (cut pages
  pasted in another document over an older text of the system; the last page not cut).

## Decisions

Taken alone, every one revertible until the maintainer approves the plan:

1. **Cut is refused whole** when Delete would be (every page chosen): nothing is copied either, so
   the clipboard is not changed by an action that did nothing.
2. **No shortcut** in the grid (⌘X cuts the elements selected on the canvas).
3. **Cut sits after Copy** in every menu, Delete stays last.

## Left for later

* Choosing the format while adding a page (`page-actions.md`).
