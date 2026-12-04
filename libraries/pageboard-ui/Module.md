# Module pageboard-ui

The editor of Pageboard in an application: `EditorScreen` (the editor of a controller, with its
extensions), `DocumentScreen`, the bars, the tool popovers, the dialogs, the commands of the menus and
of the shortcuts (`CommandRoot`, `CommandHost`, `PageboardMenuBar` on the desktop), the adaptive
layout (`AdaptiveRoot`) and the theme (`PageboardTheme`).

An application adds its own content to the editor with an `EditorExtension` (top bar actions,
panels, commands, overlays), which receives the `EditorContext` of the document shown. No store:
see `pageboard-explorer` for `EditorSessionScreen` and the documents of a store.

The texts of the pages are drawn by `ComposeTextTileAdapter` (Markdown, formulas, blocks of code
laid out by `CodeBlockLayout`); `MarkdownText` shows the Markdown of a note out of the page as the
page draws it.

## On Android

The library adds to the manifest of the application `PageboardFileProvider`, a `FileProvider` of
the authority `<applicationId>.pageboard.files`, through which the editor shares the files it
writes (an export, an image) with the other applications.
