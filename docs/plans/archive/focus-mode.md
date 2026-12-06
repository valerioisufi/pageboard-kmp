# Focus mode

The bars of the editor hidden while the user writes, so that the page is all there is: left for
later by `docs/plans/archive/adaptive-ui.md` ("focus mode (the bars hidden while writing)"). This document
starts from the code as it is (main at a77c1d8f, 2026-11-28).

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

1. **The bars** (`DocumentScreen`): the top bar (`EditorTopBar`, the title, the tools in one bar or
   in a second row, `ToolbarArrangement.TWO_BARS`) sits in a column above the canvas, so the canvas
   is as high as what the bars leave; on a phone the tools float at the bottom
   (`FloatingTools`, `ToolbarArrangement.FLOATING_TOOLS`); the page indicator floats too
   (`PageIndicator`).
2. **The canvas knows when the pen is down** (`CanvasGestureHandler`, `Mode.INK`), and the
   controller says whether a tool of drawing is chosen (`isDrawingMode`).
3. **The preferences of the editor** are `EditorPreferences` (`pageboard-canvas`), JSON read with
   unknown keys ignored and every field with a default, kept by `PreferenceStore`.
4. **The commands** of the View menu (`EditorCommands`, `CommandGroup.VIEW`) have shortcuts and
   reach the menu bar of the desktop, the command palette and the menus of the editor.

## Requirements

1. **A command, Focus Mode** (View ▸ Focus Mode, ⌘\ on Apple, Ctrl+\ elsewhere), on and off; its
   state kept across restarts.
2. **In focus mode** the canvas takes the whole window, the bars over it; when the pen (or the
   finger drawing, without the stylus-only mode) touches the page the bars slide away, and they come
   back 1.5 s after the last stroke, or at once when the user taps the top of the screen, moves the
   pointer to it (desktop), or opens a menu, the page grid or a dialog.
3. **Nothing moves while writing**: the canvas does not change its size when the bars go or come
   (they are over it), so the ink stays under the pen.
4. While a text box is being written, a selection is shown, a placement or the find bar is open,
   the bars stay (they hold the controls of what is going on).
5. A small handle stays at the top while the bars are away, so that a user who does not know sees
   where they went; with "Reduce motion" the bars fade instead of sliding.
6. **Stored preferences**: `EditorPreferences` grows a field with a default; a file of today reads
   with focus mode off (a test with a fixture of the preferences of today). Nothing sent changes.
   The seven languages; the screenshots of the editor in focus mode.

## Design

| Responsibility | Class (module) | GRASP |
|---|---|---|
| Whether focus mode is on, kept with the preferences | `EditorPreferences.isFocusModeEnabled`, `FocusMode.isEnabled` (`pageboard-canvas`) | Information Expert |
| Whether the user is writing now, whether the bars are away: focus mode, writing, the delay, what keeps them | `FocusMode` (`pageboard-canvas`, `controller.focusMode`): `isWriting` told by `CanvasGestureHandler` at the start and the end of a stroke, `areBarsAway`, `showBars` | Information Expert (the controller knows what keeps the bars), Pure Fabrication |
| The bars over the canvas, sliding, the handle | `DocumentScreen`, `EditorScaffold` (`pageboard-ui`) | Controller |
| The command | `EditorCommands.focusMode` (`CommandGroup.VIEW`, a toggle) | Controller, Low Coupling |

* **Layout.** Out of focus mode the layout is as today. In focus mode the column of the top bar
  becomes an overlay at the top of the canvas (its insets kept for the title bar of the window), the
  floating tools stay where they are, and the canvas is laid out once at the whole height: entering
  and leaving focus mode moves the page once (the camera kept on the same point), writing never does.
* **The delay** (1.5 s) is a constant of `FocusMode` (`BARS_DELAY_MS`), not a preference.

## Plan

On `feat/focus-mode`, one commit a phase.

| Phase | Content | Status |
|---|---|---|
| 1 | `EditorPreferences.isFocusModeEnabled` (the fixture of today's preferences read with it off), `FocusMode` told by the gestures, what keeps the bars; tests (`FocusModeTest`: a stroke sends the bars away, the end of the last one brings them back after the delay, `showBars`, off, the search and a text being written keeping them; `EditorPreferencesTest`); the ABI of `pageboard-canvas` recorded on purpose | Done |
| 2 | The bars over the canvas in focus mode, the handle, the command and its shortcut, the strings in the seven languages; tests (the canvas keeps its size, the command); the screenshots (the editor in focus mode with the bars and without, a phone and a tablet) recorded in the Docker image; the desktop application run on a scratch data directory | Done |

### Phase 1 results

* `FocusMode` (`controller.focusMode`): `isEnabled` (`updateEnabled`, kept as
  `EditorPreferences.isFocusModeEnabled`), `isWriting`, `areBarsAway` (on, a stroke started and
  not yet 1.5 s after the last one ended, and nothing keeping the bars: a text being written, a
  selection, the search, a placement, the grid of the pages), `showBars`.
* `CanvasGestureHandler` tells the start of a stroke of ink and its end (drawn, given up for a
  gesture, or for a long press); the finger in stylus-only mode pans, so it never starts one.
* Tests: `FocusModeTest`, `EditorPreferencesTest` (every preference of before away from its default
  read the same, focus mode off; on, kept).

### Phase 2 results

* `DocumentScreen`: out of focus mode the layout is as before; in focus mode the column of the top
  bars is drawn over the canvas (which takes the whole height), sliding up and fading while the bars
  are away; the floating tools of a phone and the page indicator go with them. `FocusHandle`: a strip
  20 dp high at the top with a handle, a tap or the pointer coming over it brings the bars back
  (`showBars`); its description "Show the bars" for the readers of the screen.
* The command `focusMode` (View, ⌘\ / Ctrl+\, the icon `Focus` of Lucide), checked when on, in the
  menu bar, the palette and the menu "more" of the editor; `keyName` names `\`.
* Not done: "Reduce motion" (the bars slide as the other bars of the editor do), a menu opened
  bringing the bars back (a menu opens from the bars, which are back by then).
* Tests: `AdaptiveScreenshotTest.editorFocusMode` (the screenshots `editor-focus` and
  `editor-focus-writing`, phone and tablet; the pen down sends the bars away and the canvas keeps
  its height), `CommandTest` (the command turns focus mode on and off, kept with the preferences).

## Decisions

Taken alone, every one revertible until the maintainer approves the plan:

1. **The shortcut is ⌘\ (Ctrl+\)**: ⇧⌘F and ⌥⇧⌘F are taken by the arrangement, ⌃⌘F is the full
   screen of macOS, F11 the full screen elsewhere.
2. **The bars come back by themselves** after 1.5 s; no setting for it.
3. **One focus mode for every document**, a preference of the editor, not of a document.
4. **The page indicator goes with the bars.**

## Left for later

* The toolbar at the side for the left-handed, the toolbar in the title bar of macOS
  (`adaptive-ui.md`).
* Focus mode hiding the system bars of Android and iOS (immersive mode).
