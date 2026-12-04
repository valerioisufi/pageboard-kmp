# Pageboard reference

What the modules are, the features of the editor and of PencilNotes, how the native libraries are
built and how the tests run. The [README](../README.md) is the short version; the plans of the
features, with their decisions, are in [plans/](plans/).

## Modules

* [`/libraries/pageboard-model`](../libraries/pageboard-model) is the document without Compose (pages, elements, changes, clock, geometry), [`/libraries/pageboard-ink`](../libraries/pageboard-ink) models the strokes with Google Ink, [`/libraries/pageboard-canvas`](../libraries/pageboard-canvas) is the editor of a document and its tiled rendering. Every change of a document is a serializable `DocumentChange` submitted to the `DocumentSession` of the document (see [docs/plans/archive/collaboration.md](plans/archive/collaboration.md)).
* [`/libraries/pageboard-store`](../libraries/pageboard-store) is the storage of the documents without a database: its ports (`DocumentCatalog`, `OperationLog`, `SharingStore`, `PreferenceStore`, together `DocumentStore`), `OpenDocuments` (the documents being changed, shared by the editor and the synchronization) and a store on any key-value storage (in memory for the tests); [`/libraries/pageboard-store-room`](../libraries/pageboard-store-room) implements it with Room (SQLite), with the migrations of its schema; [`/libraries/pageboard-store-testing`](../libraries/pageboard-store-testing) holds the tests every store must pass.
* [`/libraries/pageboard-sync-protocol`](../libraries/pageboard-sync-protocol) is the protocol of the synchronization, without the documents (what a relay would need): the frames, the end-to-end encryption, the operations sealed with the key of their document (their identity in clear), the identities of the devices, the invitations and the membership; [`/libraries/pageboard-sync`](../libraries/pageboard-sync) is the sync engine, [`/libraries/pageboard-sync-lan`](../libraries/pageboard-sync-lan) the local network, [`/libraries/pageboard-sync-iroh`](../libraries/pageboard-sync-iroh) the internet (iroh: devices reached by their key, directly or through a relay; see [docs/plans/internet-sync.md](plans/internet-sync.md)), [`/libraries/pageboard-sync-ui`](../libraries/pageboard-sync-ui) sharing and joining in an application (see [docs/plans/archive/collaboration.md](plans/archive/collaboration.md)).
* [`/libraries/pageboard-ui`](../libraries/pageboard-ui) contains the editor user interface (`DocumentScreen`, `EditorScreen`), its components and its extension points (`EditorExtension`, which receives an `EditorContext`), without any store; [`/libraries/pageboard-session`](../libraries/pageboard-session) opens a document of a store in the editor and writes its changes (`DocumentEditorViewModel`, `EditorSessionScreen`).
* [`/libraries/pageboard-explorer`](../libraries/pageboard-explorer) provides the document library: folders and notes (create, rename, move, delete, multiple selection), sorting, recent documents, and `DocumentLibrary`, a complete note-taking application (library + editor) themed by the caller.
* [`/libraries/pageboard-pdf`](../libraries/pageboard-pdf) provides PDF document rendering with PDFium (Desktop JVM, Android and iOS), and the text of the pages with the position of every character.
* [`/libraries/pageboard-latex`](../libraries/pageboard-latex) handles dynamic mathematical formula rendering via MicroTeX.
* [`/libraries/pageboard-lecture`](../libraries/pageboard-lecture) provides the lecture assistant: it records the lecture and, with the Gemini API or local models, suggests what is missing from the notes (the lectures are recorded on the desktop, iOS and Android, followed by the models on the desktop); [`/libraries/pageboard-lecture-ui`](../libraries/pageboard-lecture-ui) shows it in an application (its panel, its settings, an `EditorExtension` of the editor), [`/libraries/pageboard-lecture-testing`](../libraries/pageboard-lecture-testing) has its test doubles.
* [`/libraries/pageboard-ml`](../libraries/pageboard-ml) is the port of the local models (the catalog, their download and verification, `Embedder` and `Generator`, the models kept loaded), without Compose; [`/libraries/pageboard-ml-litert`](../libraries/pageboard-ml-litert) runs them on LiteRT-LM (EmbeddingGemma 2, Gemma 4) on the desktop and Android, without Ollama (see [docs/plans/local-models.md](plans/local-models.md)).
* [`/libraries/pageboard-handwriting`](../libraries/pageboard-handwriting) reads handwriting from the strokes as they were written, without Compose: the samples of a block (`InkSample`), the ports of the readers of text and formulas, the lines of a block with the drawings left out, the reading of a block and InkML; the readers are [`/libraries/pageboard-handwriting-mlkit`](../libraries/pageboard-handwriting-mlkit) (ML Kit Digital Ink on Android), [`/libraries/pageboard-handwriting-pencilkit`](../libraries/pageboard-handwriting-pencilkit) (PencilKit on iOS, iPadOS and macOS 27, for an application in the foreground) and [`/libraries/pageboard-handwriting-windows`](../libraries/pageboard-handwriting-windows) (the ink of Windows on the desktop), and [`/libraries/pageboard-handwriting-ui`](../libraries/pageboard-handwriting-ui) converts a selection of strokes into a text box. See [docs/plans/archive/handwriting.md](plans/archive/handwriting.md).
* [`/libraries/pageboard-search`](../libraries/pageboard-search) is the search in the notes, without Compose: an index of its own (words with FTS5, meaning with EmbeddingGemma 2), its sources (texts, PDF pages, handwriting, lectures), the incremental indexer and "Ask your notes" (`NotesAnswerer`, Gemma 4 on the device, Gemini only on request); [`/libraries/pageboard-search-ui`](../libraries/pageboard-search-ui) shows it in the library (`ContentSearch`, the snippets, the model settings, the answer with its citations). See [docs/plans/archive/search.md](plans/archive/search.md).
* [`/libraries/pageboard-agent`](../libraries/pageboard-agent) is what an external model can read of a document and propose for it, without Compose (tools, proposals, access, its messages as the Model Context Protocol wants them); [`/libraries/pageboard-agent-ui`](../libraries/pageboard-agent-ui) reviews the proposals in the editor. In PencilNotes for the desktop, `pencilnotes docs`, `read`, `search`, `preview`, `propose`, `status` and `mcp` reach them from a terminal. See [docs/plans/archive/agent-tools.md](plans/archive/agent-tools.md) and [docs/plans/archive/agent-placement.md](plans/archive/agent-placement.md).
* [`/libraries/pageboard-html`](../libraries/pageboard-html) turns HTML into the Markdown of the texts, without Compose: what other applications put in the clipboard. See [docs/plans/html-paste.md](plans/html-paste.md).
* [`/libraries/pageboard-export`](../libraries/pageboard-export) exports the documents (see [docs/plans/archive/export.md](plans/archive/export.md)): a PDF of the pages, written with PDFium (the pages of the imported PDFs copied with their vectors and text, the marks of their text as annotations, the strokes as vector outlines, the texts as images with their text searchable), or the image of a page (PNG); [`/libraries/pageboard-export-ui`](../libraries/pageboard-export-ui) is "Export" on a document of the library and in the editor (`DocumentExportUi`).
* [`/native`](../native) contains the native C++ engines and JNI bridges for Google Ink, MicroTeX, and PDFium.

A minimal application is a theme around `DocumentLibrary`, given the documents of its store, which
it opens once per process:

```kotlin
// The documents in Room, in the data directory of the application (pageboard-store-room), their
// strokes modeled by Google Ink (pageboard-ink)
object MyNotes {
    val documents by lazy { OpenDocuments(RoomDocumentStore(createPageboardDatabase(), InkStrokeModeller)) }
    val sessions = EditorSessions()
}

@Composable
fun App() {
    PageboardTheme {
        DocumentLibrary(title = { Text("My Notes") }, documents = MyNotes.documents, sessions = MyNotes.sessions, modifier = Modifier.fillMaxSize())
    }
}

// The desktop: the data directory of the application, named once before anything reads it
fun main() {
    PageboardDesktop.init(PageboardDesktop.applicationDataDirectory("My Notes"))
    application { Window(onCloseRequest = ::exitApplication, title = "My Notes") { App() } }
}
```

The root of the platform is given once, at the start of the application: its data directory on
the desktop (`PageboardDesktop.init`; `applicationDataDirectory(name)` is where the system keeps
the data of an application: `~/Library/Application Support/<name>` on macOS, `%LOCALAPPDATA%\<name>`
on Windows, `$XDG_DATA_HOME/<name>` on Linux), its context on Android
(`PageboardAndroid.init(applicationContext)`, in `Application.onCreate`); iOS needs nothing. No
directory is shared by default between two applications, and `-Dpageboard.dataDir=<directory>`,
when given, wins over the one of the application (the checks and the tests use it).

### Using the libraries

Every module is published as `io.github.valerioisufi:<module>` (0.1.0 is the first release on Maven Central): an application imports `pageboard-bom` (`implementation(platform("io.github.valerioisufi:pageboard-bom:<version>"))`) and declares without a version the ones it uses (e.g. `pageboard-explorer`, `pageboard-store-room`, `pageboard-pdf` and `pageboard-latex` for the library with PDFs and formulas), and gets nothing else; every library depends on the BOM, so that Gradle takes all of them at the versions that go together. The version of the BOM is the one of the release; a library has the version of the release that last published it (`gradle/module-versions.properties`, see [partial-releases](plans/partial-releases.md)). The optional engines are given to the editor in `PageboardEngines`. `./gradlew publishToMavenLocal` publishes them to the local repository.

* **Platforms**: Android 10 (API 29) and later; the desktop JVM 17 and later (`org.gradle.jvm.version` in the metadata) on macOS 13, Linux with glibc 2.28 (x86_64, arm64) and Windows 10 (x86_64); iOS 15 (arm64 devices and simulators). Built with Kotlin 2.5.0: an application needs Kotlin 2.5 or later. Material 3 is `1.12.0-alpha03`, the version of Compose Multiplatform 1.12 (no stable one goes with it).
* **iOS**: an application with `pageboard-pdf` embeds `PDFium.framework` of the release of the version of the BOM (see the page of `pageboard-pdf`).
* **The size of the desktop jars**: the jar of a module with native code carries its JNI libraries for the five desktop platforms, about 20 MB in all for each platform; a packaged application ships them all.

* **Documentation**: `./gradlew :dokkaGenerate` writes the documentation of every library in `build/dokka/html` (the javadoc jar of each one is the same); each module has its page (`Module.md`).
* **Public API**: declared (explicit API mode) and recorded in the `api/` directory of each library (see Running Tests).
* **As another developer uses them**: `./consumer-checks/check.sh` (`--no-ios-link` leaves out the link of an iOS framework, the slow part) publishes them to `mavenLocal()` and builds against them, through the BOM `pageboard-bom` (every library published, at the versions that go together), every library of the desktop together (each class and member one uses is in the one that has it), a JVM program with `pageboard-model` alone (no Compose on its classpath), a desktop editor without the PDF and formula engines, and an Android application with the canvas (only the native library of Google Ink in its APK).
* **Licenses**: every jar and Android library carries the license of Pageboard and `THIRD_PARTY_LICENSES.md` (`META-INF/pageboard/<module>/`).
* **Releases**: a tag `pageboard-vX.Y.Z` (equal to `VERSION_NAME`) runs `.github/workflows/release.yml`, which builds the JNI libraries of the five desktop platforms (Linux in `manylinux_2_28`, checked by `native/scripts/check_linux_libraries.sh`), publishes the modules of the release on Maven Central, signed (see its secrets), released once the Portal validates them, and the API documentation on GitHub Pages, from the sources of the tag alone (no cache). A tag `pageboard-vX.Y.Z-rc.N` is a candidate: uploaded to the Portal without being released, looked at there and dropped. `CHANGELOG.md` takes the section of a version, with the modules it publishes, in the commit that sets `VERSION_NAME`. **What a release publishes**: the BOM and the modules that changed, since a complete release is over what Maven Central takes in a month (1,000 files, 80 MB). `./gradlew releasePlan` says which changed and why; their lines in `gradle/module-versions.properties` are set to `VERSION_NAME`; `./consumer-checks/check.sh --release` checks them (`checkRelease`) and builds against them with the others from Maven Central. The applications have tags `pencilnotes-v*` of their own. `.github/workflows/check.yml` checks every change.

### Trackpad

On the canvas, two fingers on a trackpad move the pages like a finger on a touch screen (beyond the edges with a rubber band, with inertia when they are lifted) and the pinch zooms around the pointer, beyond the zoom limits with a rubber band too. The wheel with Ctrl / Cmd zooms as well (the pinch of the Windows precision touchpads arrives this way). On macOS, the phases of the scroll and the pinch, which AWT does not deliver, come from `libtrackpad_bridge` (an event monitor of the application, bundled in the `pageboard-canvas` jar).

### Keyboard and menus

Every action of the editor and of the library is a command (see [docs/plans/archive/adaptive-ui.md](plans/archive/adaptive-ui.md)), shown by the buttons (with a tooltip where a mouse or a trackpad rests), by the menu bar of the desktop and by the keyboard: ⌘Z / ⇧⌘Z undo and redo, ⌘X ⌘C ⌘V and ⌫ on the selection, ⌘+ / ⌘- zoom, ⌘0 the width of the pages, PgUp / PgDn the previous and next page, ⌘G the page grid, ⇧⌘P / ⇧⌘I import a PDF or an image, ⇧⌘E export, ⌘W close the document; the tools with a single key (P pen, H highlighter, U text markup, E eraser, T text, L lasso). In the library: ⌘N a note, ⇧⌘N a folder, ⌘A select all, ⌫ delete, ⌘↑ the enclosing folder, and a right click on an item opens its menu. Ctrl replaces ⌘ on Windows, Linux and Android. The desktop windows keep their size, position and placement between launches (`rememberPageboardWindowState`). Android lists the shortcuts with Meta + / (`CommandHost.keyboardShortcutGroups`). An application shows the menu bar with `PageboardMenuBar(host)` and runs the shortcuts of its window with `Window(onKeyEvent = { host.dispatch(it) })`, the host given to `CommandRoot` around its screens.

### Library

The library follows the width of the window: a list on a phone, a grid of cards showing the first page of each note on a tablet or a narrow window, and on a wide one the folders and the recent notes beside the grid and the details of the selected item on the other side. With a mouse, ⌘ / Ctrl click adds an item to the selection, Shift click extends it, and items dragged onto a folder move there. On the desktop, a PDF or an image dragged from the files of the computer becomes a note, or is imported into the open one.

### Stylus

The first contact of a stylus switches the editor to stylus-only mode (fingers pan and zoom). A stylus whose button is held erases (Android), and the double tap or the squeeze of an Apple Pencil does what the user set in the system: the eraser and back, the previous tool or the settings of the tool. A hovering stylus or mouse shows where the ink of the pen would land.

### Text of the PDFs

The text of the PDF pages can be selected, highlighted, underlined and struck out (where the PDF has a text layer: not on a scanned page).

* **Text markup tool** (toolbar, shown with PDF pages): the stylus, the mouse or a finger sweeps the text, which is marked with the active preset (kind of mark and color; tap the selected preset to change them, "+" to add one). A tap on a mark selects it.
* **Long press** on the text (in reading mode too): selects a word, whose ends are dragged by their handles; the bar above the canvas copies the text or marks it with a preset of the tool. A long press on a mark selects it: copy its text, change its style or delete it.
* The marks follow the text where the page draws the PDF, even when the format of the page changes; the highlights multiply the colors of the PDF, like a highlighter on paper. The eraser deletes them, and every change can be undone.

---

## Native Libraries

No native binary is versioned: Gradle builds or downloads them on demand.

* **Google Ink & MicroTeX** are built from the sources in [`/native`](../native) with CMake:
  * Android: by the NDK, one Android library per engine (`:pageboard-native-ink`, `-tex`, `-pdfium`, `-audio`, each a dependency of the module using it), for `arm64-v8a`, `armeabi-v7a` and `x86_64`. A machine can build fewer of them in debug, with `android.debug.abis=arm64-v8a` in `local.properties`, or for one build with `-Ppageboard.android.debug.abis=arm64-v8a` (as `check.yml` does): a release always has the three.
  * iOS: `./gradlew buildIosNativeLibs-<iphoneos|iphonesimulator>` (static libraries linked through cinterop, macOS only).
  * Desktop JVM: `./gradlew buildDesktopNativeLibs` (JNI libraries of the host platform, bundled in the jvm jars; `-Ppageboard.desktop.platform=darwin-x86_64` cross-builds the Intel macOS libraries on Apple silicon, which the CI tests under Rosetta 2). Windows hosts need Git Bash and Visual Studio with the C++ Clang tools. The CI and the releases build Linux in `manylinux_2_28`, with the C++ runtime linked inside, so that the libraries run on glibc 2.28 and later (`native/scripts/check_linux_libraries.sh`).
* **The iroh bridge** ([`native/iroh-bridge`](../native/iroh-bridge)) is a Rust crate built by cargo, with the toolchain of its `rust-toolchain.toml` (rustup) and the versions of its `Cargo.lock`. Gradle finds cargo in `local.properties` (`rust.cargo=/path/to/cargo`), in `~/.cargo/bin` or on the `PATH`. It builds in `native/build/rust`, or in the directory of `rust.targetDir` in `local.properties`, which the checkouts of a machine can share to reuse the dependencies: two builds in it wait for each other.
  * Android: `:pageboard-native-iroh` (for the ABIs of the variant, with the NDK of the module).
  * iOS: `./gradlew :pageboard-sync-iroh:buildIrohBridgeIos` (static libraries linked through cinterop, macOS only).
  * Desktop JVM: with the other JNI libraries (`./gradlew buildDesktopNativeLibs`).
  * The notices of its crates (`THIRD_PARTY_NOTICES.md`) are written by [cargo-about](https://github.com/EmbarkStudios/cargo-about) when `Cargo.lock` changes: `cargo about generate about.hbs -o THIRD_PARTY_NOTICES.md`.
* **PDFium** is the prebuilt [pdfium-binaries](https://github.com/bblanchon/pdfium-binaries) release set in [`native/pdfium/pdfium.properties`](../native/pdfium/pdfium.properties), downloaded and verified against its SHA-256 checksums. On iOS it is `build/pdfium/PDFium.xcframework`, linked and embedded by the Xcode project.
* The [`Native libraries`](../.github/workflows/native.yml) workflow (on `main`, every Monday, and on the pull requests that change the engines) builds and tests every platform and assembles jvm jars bundling the desktop libraries of macOS (arm64, x86_64), Linux (x86_64, arm64) and Windows (x86_64).

---

## Sample Application

[`/apps/sample`](../apps/sample) is the Pageboard sample application: [`shared`](../apps/sample/shared) (`:sample-shared`, the `App` composable) and the entry points [`androidApp`](../apps/sample/androidApp) (`:sample-android`), [`desktopApp`](../apps/sample/desktopApp) (`:sample-desktop`) and [`iosApp`](../apps/sample/iosApp) (Xcode).

* **Android app**: `./gradlew :sample-android:assembleDebug`
* **Desktop app**:
  * Hot reload: `./gradlew :sample-desktop:hotRun --auto`
  * Standard run: `./gradlew :sample-desktop:run`
* **iOS app**: Open the [`/apps/sample/iosApp`](../apps/sample/iosApp) directory in Xcode and run it on a simulator or device.

---

## PencilNotes

PencilNotes is the note-taking application designed for stylus input, ported from the original
Android app to Kotlin Multiplatform. It is the Pageboard document library (`DocumentLibrary`) with
the PencilNotes identity: theme (dynamic colors on Android 12+), Cherry Bomb One title, About
information, icons and full-screen editor.

* [`/apps/pencilnotes/shared`](../apps/pencilnotes/shared) (`:pencilnotes-shared`): the `PencilNotesApp` composable, theme and resources.
* [`/apps/pencilnotes/androidApp`](../apps/pencilnotes/androidApp) (`:pencilnotes-android`), [`/apps/pencilnotes/desktopApp`](../apps/pencilnotes/desktopApp) (`:pencilnotes-desktop`) and [`/apps/pencilnotes/iosApp`](../apps/pencilnotes/iosApp) (Xcode): the entry points (Android, desktop and iOS).

### Export

A document is exported from the library (select it, then the export button of the bar) or from the editor (the export button of its top bar):

* **PDF**: every page a page of the same size. The pages of the imported PDFs keep their vectors, fonts and text (searchable and selectable), with their own annotations; the highlights, underlines and strikeouts are annotations of the PDF (other readers list them and print them); the strokes are vector shapes (their outlines from Ink); the images are embedded (a JPEG as it is); the texts and formulas are images at 300 dpi with their text written invisible over them, so that it can be searched and copied (the characters out of Latin-1 are left out of this text). From the editor, the page on screen alone.
* **Image**: the page on screen as PNG, drawn as the editor draws it (200 dpi).
* The lines, grid and dots of the backgrounds can be left out. The file is saved where the user chooses (the dialog of the desktop, the documents of Android, the Files of iOS).

### Lecture assistant

The microphone button of the editor opens the lecture assistant (followed by the models on the desktop; on iOS and Android the lectures are recorded only, see below):

* **Recording**: the lecture is recorded (`lectures/doc-<id>/<date>-<random>/audio.opus` in the data directory: Opus at 24 kbit/s, about 11 MB per hour, written page by page so that a crash loses at most the last second; with `lecture.json`: transcript, outline, suggestions and final review).
* **Live suggestions**: about every minute (cut at a pause of the speech), the model receives what was said (the audio or its transcript), the memory of the lecture (outline, notes already suggested and what the student did with them) and the notebook, described in the same way for every model: the pages around the visible ones in text (the text of the slides read from the PDFs, what the student typed), the image of the visible page as it looks and a close-up of what was written since the previous update. It answers with the transcript, the page the lecturer is talking about and only the content that is neither on the slides nor in the notes: each suggestion can be inserted in the page (blue Markdown text with formulas: a preview follows the pointer and a click or tap places it, while the canvas can still be moved; Escape cancels), listened to in the recording, marked as already noted or dismissed.
* **Cost**: the minutes without speech are not analyzed, the outline is rewritten every few minutes, the slides are sent as text and only the visible page as an image (at medium resolution); the Review tab shows the requests and the tokens of the online ones by kind (text, images, audio).
* **I missed something**: analyzes the last minutes right away.
* **Handwriting**: the strokes of a page are grouped in blocks; after every update, the blocks the student is done with are transcribed once (Markdown and LaTeX) by the model of the live suggestions and then sent as text; the transcriptions are kept in `lectures/doc-<id>/handwriting.json` for all the lectures of the notebook.
* **Course context**: when the first lecture of a notebook starts, the assistant writes the course, its topics and its terms from the slides and the notes (`lectures/doc-<id>/context.json`); it is shown in the Outline tab, where it can be edited or written again, and helps the transcription (with the first lines of the visible slides) and the models.
* **Lectures kept**: every lecture of a notebook is saved and listed in the panel (date and duration) with its transcript, its suggestions and what was done with them, its outline and its review; a lecture can be deleted (audio included). The recording goes on when the notebook is closed (an indicator over the library opens it again or stops the recording); exiting the app saves it, and its review can be generated when the notebook is opened again.
* **Listening again**: a player of the whole recording (play and pause, 10 s back and forward, the position, the speed from 1× to 2× without raising the pitch of the voice); a time of the transcript or Listen on a note plays from there, and the segment being played is highlighted.
* **Tablets and phones** (iOS, Android): the lecture is recorded with the pages looked at (captured every 30 s), also with the screen locked or the app in the background (the background audio of iOS; on Android a foreground service of the microphone, with its notification), and listened to again; the notes and the review are written by a device with the models, or by the tablet itself when "Write the notes on this device" is on in the settings (Gemini, or the models of the tablet: Gemma 4 transcribes 30 seconds at a time, E2B by default, E4B better where it fits). The microphone (and on Android the notifications) is asked for the first time. A call or Siri interrupts the microphone: the panel says so and the recording goes on when the system gives it back (on iOS also after the headphones are plugged or unplugged); the playback pauses when the headphones are unplugged or a call comes.
* **Shared notebooks**: the devices working on a notebook (see [docs/plans/archive/collaboration.md](plans/archive/collaboration.md)) share its lectures, audio included: a lecture is seen on the others while it is recorded, with its audio as it is recorded; a lecture recorded without the models is followed live by the desktop (asked first by default: its notes and transcript reach the tablet during the lecture, the review at the end), or transcribed and reviewed there afterwards ("Generate the review"), and what it writes reaches the device that recorded it. The notes inserted, already noted or dismissed, the course context, the handwriting read and the lectures deleted are shared too; of what two devices change apart, the most recent change of each part of a lecture is kept.
* **Import and export** (every platform): a recording made elsewhere (a phone, a recorder: m4a, mp3, wav, aiff, caf, flac through Audio Toolbox on macOS and iOS, MediaCodec on Android; WAV on the other systems) becomes a lecture of the notebook, transcribed (a few pieces at a time with Gemini) and then reviewed (on a device without the models, the audio only: a computer reviews it once shared); the audio of a lecture is exported as m4a (AAC-LC, about 14 MB per hour, the same encoder on every platform).
* **Transcribe again**: a lecture already recorded can be transcribed again by another model, online or on the computer, from its menu; the new transcript replaces the old one when it is complete.
* **Final review**: when the recording stops (or only when asked, if so chosen in the settings), the whole lecture is reviewed once more, with the pages seen during the lecture (their text, saved with the lecture, and the last images of the visible ones): complete notes (insertable as new pages after the page on screen or at the end of the notebook) and the content still missing. By Gemini or for free on the device (see below); a review can be written again by the other one.

**Online or on this device, request by request** (settings, gear of the panel):

| Request | Online | On this device |
|---|---|---|
| Transcription | Gemini 3.5 Transcribe Live by default: the words appear while the lecturer speaks (a session of the Live API renewed every 9 minutes at a pause, opened again with the audio kept when the connection drops); or Gemini 3.5 Transcribe at every update, or the model of the suggestions within its own requests. The language spoken and the terms of the course and of the slides on screen help it; the audio is sent to Google | [whisper.cpp](https://github.com/ggml-org/whisper.cpp), built into the desktop app (Metal on macOS, the encoder on the Neural Engine of Apple Silicon); on tablets and phones Gemma 4 on LiteRT-LM, 30 seconds at a time. The audio never leaves the device and Gemini receives the transcript |
| Suggestions during the lecture | Gemini | Gemma 4 on [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) (E4B on a computer, E2B on a tablet), on the transcript (of the device or of Gemini) |
| I missed something | Gemini | Gemma 4, on the transcript of the last minutes |
| Final review | Gemini (the complete recording when the audio may be sent) | Gemma 4 (12B on a computer, E4B on a tablet), on the transcript and the notes |

The settings need no path or command: they list the models of the device (Gemma 4 E2B, E4B, 12B, with their size and the memory they need) and download them into `models/` of the data directory, and the speech recognition model of whisper.cpp (`large-v3-turbo-q5_0`, 574 MB, by default) into `whisper/`; every download is resumed when interrupted and checked by its SHA-256. The transcription model of Gemini and the language spoken are chosen from menus. The models are freed from the memory at the end of the lecture or of the review. A model file of whisper.cpp of one's own and the reasoning of Gemini are under "Advanced". The models run on the GPU where they can (Metal on macOS and on iOS devices; the processor in the iOS simulator), on the processor otherwise.

The other settings: the Gemini API key (or the `GEMINI_API_KEY` environment variable), the update interval, the language of the notes. The key is kept by the system: the Keychain on iOS, encrypted with a key of the Android Keystore on Android, a file of the data directory readable by the user only on the desktop. On macOS the microphone must be allowed to PencilNotes, or to the terminal running `./gradlew :pencilnotes-desktop:run`. The panel says what is sent to Google with the chosen providers (nothing when everything is local): ask the lecturer before recording.

Running:

* **Android**: `./gradlew :pencilnotes-android:assembleDebug`
* **Desktop**: `./gradlew :pencilnotes-desktop:run` (data in `~/.pencilnotes`, or `-Dpageboard.dataDir=<dir>`)
* **iOS**: open [`/apps/pencilnotes/iosApp`](../apps/pencilnotes/iosApp) in Xcode and run it on a simulator or device.

---

## Running Tests

* **Modules**: `./gradlew :pageboard-<module>:jvmTest` (also `iosSimulatorArm64Test`), e.g. `:pageboard-store-room:jvmTest`, `:pageboard-explorer:jvmTest`, `:pageboard-lecture:jvmTest`, `:pageboard-export:jvmTest`
* **Data**: every test task runs on a data directory of its own, `build/test-data/<task>` of its module (`pageboard.dataDir`), never on `~/.pageboard` or `~/.pencilnotes` (see [docs/plans/archive/test-data.md](plans/archive/test-data.md))
* **Public API**: every library declares it (explicit API mode) and records it in its `api/` directory; `./gradlew check` fails when it changes, `./gradlew updateKotlinAbi` records a change wanted
* **Screenshots** of the library and of the editor in the reference windows of the adaptive interface (phones, tablets, desktop; see [docs/plans/archive/adaptive-ui.md](plans/archive/adaptive-ui.md)): `./gradlew :pageboard-explorer:verifyRoborazziJvm` compares the interface with the images of `libraries/pageboard-explorer/screenshots` (the same in the other modules with screenshots). The references are recorded in the Docker image of `tools/screenshots/` only: the workflow Screenshots verifies them on every pull request and records them on the label `record-screenshots`, and `tools/screenshots/run.sh verify|record` runs the same image on any computer; elsewhere `recordRoborazziJvm` refuses to record (see [CONTRIBUTING.md](../CONTRIBUTING.md#screenshots) and [docs/plans/ci-screenshots.md](plans/ci-screenshots.md))
* **Sample**:
  * Android: `./gradlew :sample-shared:testAndroidHostTest`
  * Desktop: `./gradlew :sample-shared:jvmTest`
  * iOS: `./gradlew :sample-shared:iosSimulatorArm64Test`
