# Local models: one runtime on every device

The models that run on the devices of the student (the handwriting read, the notes suggested
during a lecture, the review, the speech recognized, the embeddings of the search) run on one
runtime, [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM), on Android, on the desktop
(Windows, macOS, Linux) and on iOS, with the models of the Gemma family: Gemma 4 for the
generation (text, images, audio) and EmbeddingGemma 2 for the embeddings (see
[docs/plans/archive/search.md](archive/search.md)). Today the local models are reached through Ollama, on the computer
only, and the speech through whisper.cpp, on the desktop only; a tablet has no local model.

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

* **Everything in `drawview-lecture`.** The models are reached by the assistant only:
  `GeminiClient` and `GeminiBackend` (the Gemini API), `OllamaClient` and `OllamaBackend` (HTTP to
  the Ollama of the settings, `localUrl`, also found on the local network by `findOnNetwork`),
  both behind `ModelBackend` and `ModelPrompt` (system, parts of text, images, audio and files, the
  JSON schema of the answer), which are internal. `ModelBackends` picks one by `ModelProvider`
  (`GEMINI`, `LOCAL`).
* **The defaults of the local models are Gemma 4 already**, through Ollama: `gemma4:e4b` for the
  live notes and the catch-up, `gemma4:12b` for the review. Ollama answers in the JSON of the
  schema (`format`); it takes no audio.
* **whisper.cpp** is built from its source by Gradle (`native/whisper/whisper.properties`, CMake)
  into the desktop jar; `whisperEngine()` is `null` on Android and iOS, so a phone or a tablet
  cannot transcribe (`AssistantSettings.consistent` gives the transcription to Gemini there).
* **`LocalModels`** (Compose state) lists the models of Ollama, pulls them, and downloads the
  models of whisper into `whisper/` of the data directory (a `.part` file renamed when complete,
  no resume, no checksum).
* **The handwriting** is read by `HandwritingReader` with the model of the live notes, a block of
  strokes rendered as an image (`NotebookSource.renderInk`), and only in the notebooks with a
  lecture.
* **Stored formats that the change meets**:
  * `assistant-settings.json`, per device, without a version: `TaskModel(provider, gemini, local)`
    for every `LectureTask`;
  * `LectureRecord.finalReviewProvider: ModelProvider?` in `lecture.json`, which travels to the
    other devices of the notebook (`LectureAttachments`, `lecture/<id>`): a new value of
    `ModelProvider` written there cannot be read by a device of the previous version.

## LiteRT-LM and the models (October 2026)

* **Releases**: v0.18.0 (6 October) adds EmbeddingGemma 2 (text, vision and audio embeddings,
  Matryoshka truncation) to Kotlin, Swift, C++, Python and the web; v0.17.0 (9 September) the
  vision and audio of Gemma 4 12B, multi-token prediction, the Metal residency on Apple silicon;
  v0.16.1 (18 August) fixes a crash of the JVM on Windows; v0.16.0 (11 August) publishes a
  versioned C API as prebuilt shared libraries for every platform; v0.14.0 the audio on GPU and
  NPU.
* **Kotlin**: `com.google.ai.edge.litertlm:litertlm-android` and `litertlm-jvm` (Linux, macOS,
  Windows). `Engine(EngineConfig(modelPath, backend, visionBackend, audioBackend, cacheDir))`,
  `initialize()` (up to about 10 s), `createConversation(ConversationConfig(systemInstruction,
  samplerConfig, tools, thinkingConfig, maxOutputToken))`, `sendMessageAsync(contents):
  Flow<Message>`; the contents are `Content.Text`, `ImageBytes`, `ImageFile`, `AudioBytes`,
  `AudioFile`; `Backend.CPU()`, `GPU()`, `NPU(nativeLibraryDir)`; tool calling (`ToolSet`,
  `OpenApiTool`); the native errors are `LiteRtLmJniException`. The GPU on Android needs
  `uses-native-library` for `libOpenCL.so` and `libvndksupport.so` (not required). The embeddings:
  `EmbeddingEngine(EmbeddingEngineConfig(modelPath, backend, visionBackend, audioBackend))`,
  `computeEmbedding(listOf(InputData.Text(...)))`.
* **Constrained decoding**: not in the documentation, but in the API of 0.18.0 (phase 1):
  `ResponseFormat.json(schema)` given to `sendMessageAsync`, with
  `ConversationConfig(enableResponseFormat = true)` and the experimental
  `ExperimentalFlags.enableConversationConstrainedDecoding`.
* **Swift** is an official SDK, of no use from Kotlin; the **C API** (`c/engine.h`,
  `conversation.h`, `embedding_engine.h`) is the way of Kotlin/Native. No example of it from
  Kotlin/Native exists.
* **Models** (`litert-community` on Hugging Face, Apache 2.0):

  | Model | File | Input | Use |
  |---|---|---|---|
  | Gemma 4 E2B | 2,583 MB | text, image, audio | phones and tablets |
  | Gemma 4 E4B | 3,654 MB | text, image, audio | tablets and computers |
  | Gemma 4 12B | 6,883 MB | text, image, audio | the review on a computer |
  | EmbeddingGemma 2, text 270M | 165 MB (int4) | text | the search |

  The audio of Gemma 4 is at most 30 seconds a clip, with no times said; the images take a budget
  of 70 to 1,120 tokens (more for small text); on documents E4B is far better than E2B
  (OmniDocBench 1.5, edit distance: 0.181 against 0.290).
* **Speed** (GPU, 1,024 tokens read, 256 written; prefill / decode in tokens a second): E2B on a
  Galaxy S26 Ultra 3,808 / 52, on an iPhone 17 Pro 2,878 / 56; E4B on the S26 Ultra 1,293 / 22, on
  an Intel Lunar Lake laptop (Windows) 1,202 / 25, on a MacBook Pro M4 Max 2,560 / 101.

## Requirements

* One runtime for the generation (text, images, audio) and the embeddings on Android, on the
  desktop JVM (Windows, macOS, Linux) and on iOS (`iosArm64`, `iosSimulatorArm64`).
* Gemma 4 reads the handwriting, formulas included (LaTeX), writes the live notes, the catch-up
  and the review, and may recognize the speech; EmbeddingGemma 2 gives the embeddings of the
  search.
* Nothing leaves the device once the model is downloaded.
* The runtime is an optional engine (rule 1): an application without it builds, and the assistant
  offers Gemini and Ollama as today.
* The libraries stay headless and without global state; explicit API; the ABI recorded.
* The models are downloaded on request, from the settings, resumed when interrupted, verified,
  kept in `models/` of the data directory; never inside the application. The settings say their
  size and the memory they need.
* The settings of today keep doing what they do (a tested migration); the lecture records and what
  travels do not change: `PROTOCOL_VERSION` stays 1.
* A model is loaded when it is needed and freed when it is no longer: on a phone or a tablet one
  large model at a time.

## Design

### Modules

```
drawview-ml          platform      the ports, the catalog, the downloads, the models in memory
drawview-ml-litert   ml            LiteRT-LM: litertlm-android, litertlm-jvm, the C API on iOS
drawview-lecture     model, ml     the assistant, on the ports of drawview-ml
drawview-search      store, ml     see docs/plans/archive/search.md
```

`drawview-ml` and `drawview-ml-litert` are headless (no Compose): their state is `StateFlow`,
which `LocalModels` of `drawview-lecture` turns into the Compose state of the settings.
`drawview-lecture` depends on the ports only; PencilNotes and the sample give the runtime.

### Responsibilities

| Responsibility | Class (module) | GRASP |
|---|---|---|
| The models that can be used: file, size, SHA-256, inputs, memory needed, the devices they suit | `ModelCatalog`, `ModelSpec` (ml) | Information Expert |
| The models on this device, in `models/` | `InstalledModels` (ml) | Information Expert |
| Download a model: resumed (HTTP range), verified, its progress; a file that does not match is not kept | `ModelDownloads` (ml) | Pure Fabrication |
| Run a model: load it, answer a request of text, images and audio, compute an embedding | `ModelRuntime`, `Generator`, `Embedder` (ml) | Protected Variations, Polymorphism |
| LiteRT-LM on every platform (GPU tried first, then CPU) | `LiteRtRuntime` (ml-litert, one `actual` per platform) | Polymorphism, Indirection |
| Keep in memory what is used, free what is not, one large model at a time on a phone | `LoadedModels` (ml) | Pure Fabrication, Low Coupling |
| The requests of the assistant answered on the device | `DeviceBackend : ModelBackend` (lecture) | Polymorphism |
| Which engine answers the local requests, and its models | `AssistantSettings.localEngine`, `TaskModel.device` (lecture) | Information Expert |
| The settings of the previous version read as they were | `AssistantSettingsStore` (lecture), version 2 | Information Expert |
| The speech recognized by Gemma 4, 30 seconds at a time, cut at a pause | `GemmaTranscriber : Transcriber` (lecture) | Polymorphism |
| The models of the settings: on the device, Ollama, whisper | `LocalModels` (lecture) | Controller |
| The runtime of the application | `LectureAssistant(runtime: ModelRuntime? = null)`, `createLectureAssistant` | Creator |

### The ports

The shape is fixed in phase 1; in short:

```kotlin
public interface ModelRuntime {
    public suspend fun generator(model: InstalledModel, options: GeneratorOptions): Generator
    public suspend fun embedder(model: InstalledModel, options: EmbedderOptions): Embedder
}

public interface Generator : AutoCloseable {
    /** The answer to [request] (text, JPEG images, 16 kHz mono PCM), the tokens written so far in [onProgress]. */
    public suspend fun generate(request: GenerationRequest, onProgress: (Int) -> Unit = {}): String
}

public interface Embedder : AutoCloseable {
    public val dimensions: Int
    public suspend fun embed(text: String): FloatArray
}
```

`ModelRuntime` is an instance given by the application (rule 4); `LoadedModels` wraps it and is
the only one that loads and closes.

### The engine is a setting, not a provider

`ModelProvider` stays `GEMINI` and `LOCAL`: `LOCAL` is a model of the devices of the student
(free, private), whoever runs it. The engine (`LocalEngine.DEVICE`, LiteRT-LM; `LocalEngine.OLLAMA`)
is in the settings of the device only, and `TaskModel` keeps a model for each (`local` for Ollama,
`device` for an id of the catalog). So `LectureRecord.finalReviewProvider` and the lectures that
travel are written as today (`finalReviewBy` names the model, a string).

### The settings, version 2

* `assistant-settings.json` takes `version = 2`, `localEngine` and `TaskModel.device`.
* A file without a version is version 1: its local requests stay with Ollama (`localEngine =
  OLLAMA`); a new installation starts with `DEVICE`.
* Tested with the file written by the current version (a fixture): the same tasks, the same
  models, Ollama.
* The defaults of the device models follow the profile of the device (`drawview-platform`):
  * a computer: E4B for the live notes, the catch-up and the handwriting, 12B for the review;
  * a tablet or a phone: E2B for the live notes, E4B for the review.

### Memory and loading

* A model is loaded at its first request (`initialize()` takes seconds: the panel says "loading
  the model").
* The model of the live notes stays loaded during the lecture (as `LIVE_KEEP_LOADED_SECONDS` of
  Ollama) and is freed at its end, as today.
* On a phone or a tablet `LoadedModels` keeps one generator at a time; the embedder of the search
  (165 MB) waits while a lecture is recorded.
* GPU first, CPU when the GPU cannot be used; the backend chosen is said in the settings.

### Native libraries

* **Android**: `litertlm-android` brings its libraries (an AAR), with `drawview-ml-litert` only
  (rule 3); the manifest of the module declares the GPU libraries as optional.
* **Desktop**: `litertlm-jvm`; phase 1 checks which libraries it brings for every system, and that
  they reach the jar of PencilNotes on Windows, macOS and Linux.
* **iOS**: the prebuilt C API of the release, downloaded and verified by Gradle
  (`native/litertlm/litertlm.properties`, as whisper.cpp), bound with cinterop and embedded in the
  applications as `PDFium.framework` is.

### Speech

Gemma 4 may replace whisper.cpp: it runs on the tablets too (none transcribes today), and the
course vocabulary goes in its prompt. Against it: 30 seconds a clip, no times (a segment per
piece, as the speech models of Gemini without times), a quality not measured on Italian lectures.
whisper.cpp stays until phase 2 measures both on the same ten minutes of
[docs/plans/archive/lecture-assistant.md](archive/lecture-assistant.md); removing it is a decision of its own.

### Ollama

Ollama stays as the engine "advanced": the large models (Gemma 4 26B and 31B) and the computer of
the student reached from a tablet on the local network. It is no longer the default.

## Phases

1. **The runtime on the desktop**: `drawview-ml` (ports, `ModelCatalog`, `InstalledModels`,
   `ModelDownloads` with resume and SHA-256, `LoadedModels`) and
   `drawview-ml-litert` on the JVM; the bench (a JVM test of `drawview-ml-litert` run only with
   `-Pdrawview.bench=<scratch dir>`, never by `jvmTest`); the natives of `litertlm-jvm` checked on
   Windows. Both modules as every new library: `drawview.kmp.library`, `settings.gradle.kts`, the
   Dokka aggregate, `Module.md`, the `api/` dump.
2. **Measure on the desktop**, on a copy of some notebooks and of a lecture in a scratch directory
   (the student chooses them): Gemma 4 E2B and E4B on the handwriting and the formulas (image
   budgets 280, 560, 1,120), how often the answers follow their JSON schema, Gemma 4 against
   whisper.cpp on ten minutes of lecture, EmbeddingGemma 2 for the search (with phase 0 of
   [docs/plans/archive/search.md](archive/search.md)). The results go here; the defaults follow.
3. **Android**: `litertlm-android` in `drawview-ml-litert`, GPU and CPU, measured on the tablet of
   the student.
4. **The assistant on the device**: the settings version 2 and their migration, `DeviceBackend`,
   the handwriting, the live notes, the catch-up and the review on Gemma 4, `LocalModels` on
   `InstalledModels` and `ModelDownloads`; the lecture records unchanged (tested).
5. **The settings** (`drawview-lecture-ui`): the engine, the models of the catalog with their size
   and memory, the downloads; the screenshots.
6. **The speech on the device**, if phase 2 says so: `GemmaTranscriber`, the tablets transcribe
   (`consistent`).
7. **iOS**: the C API of LiteRT-LM, cinterop, the framework in the applications.
8. **Documentation**: README, `docs/plans/modularization.md` (modules, graph, headless list),
   CLAUDE.md, the `Module.md` of the new modules, the licenses (LiteRT-LM; Gemma 4 and
   EmbeddingGemma 2 in About, downloaded and not shipped).

## Progress

| Phase | State |
|---|---|
| 1. The runtime on the desktop | done |
| 2. Measure on the desktop | done |
| 3. Android | done in code (the bench on the tablet left to run) |
| 4. The assistant on the device | done in [docs/plans/archive/lecture-backends.md](archive/lecture-backends.md): `DeviceBackend`, the settings version 2 and their migration; the live notes stay on Gemini by default ([docs/plans/archive/local-notes.md](archive/local-notes.md)) |
| 5. The settings | the engine and the models of the catalog with their size, memory and download, in [docs/plans/archive/lecture-backends.md](archive/lecture-backends.md) |
| 6. The speech on the device | done ([Phases 6 to 9](#phases-6-to-9-2026-11-27)): Gemma 4 on tablets and phones, whisper.cpp kept on the desktop |
| 7. iOS | done (below) |
| 8. Documentation | done (below) |
| 9. Ollama removed | done (below); whisper.cpp kept |

### Phase 1 results

* **`drawview-ml`** (headless, no native code): `ModelCatalog` with `ModelSpec` (id, file, revision,
  SHA-256, size, inputs, memory, dimensions), `InstalledModels` (`models/<id>/<file>` of the data
  directory, a file there only complete), `ModelDownloads` (a `.part` file hashed while it
  arrives, resumed by an HTTP range and hashed again, deleted when it does not match),
  `LoadedModels` (a model loaded by its first request, one request at a time, kept for the time
  asked, the least recently used closed for a new one, `unload`), and the port: `ModelRuntime`,
  `Generator`, `Embedder`, `GenerationRequest` (text, images, WAV audio, a JSON schema).
* **`drawview-ml-litert`**: `LiteRtRuntime` on `litertlm-jvm` 0.18.0 (Google Maven), the GPU tried
  first and the processor after; `isAvailable` false on Android and iOS (phases 3 and 7).
* **The models of the catalog** (`litert-community`, Apache 2.0, not gated), each at a fixed
  revision of its repository: Gemma 4 E2B (`gemma-4-E2B-it.litertlm`, 2,588,147,712 bytes), E4B
  (3,659,530,240), 12B (6,883,278,368), EmbeddingGemma 2 text (164,626,432).
* **`litertlm-jvm`** is a jar of 131 MB holding the JNI library of `windows-x86_64`,
  `darwin-aarch64`, `linux-x86_64` and `linux-aarch64`: none for macOS on Intel nor for Windows on
  Arm, where `isAvailable` is false. Its `NativeLibraryLoader` is internal: the first call into
  `Engine` loads the library. It loads on Windows x86-64 (`LiteRtRuntimeTest`); a file that is not
  a model is a `ModelException`, after the GPU and the processor tried.
* **The bench**: `./gradlew :drawview-ml-litert:jvmTest --tests '*LiteRtBench*'
  -Pdrawview.bench=<scratch dir> [-Pdrawview.bench.download=<ids>]` (a Gradle property: the JVM of
  the tests does not see the `-D` of Gradle) loads every model found in `<scratch dir>/models`, asks
  a question and an answer in JSON (generation) or three embeddings, and writes
  `<scratch dir>/bench.md`. Run with the models in phase 2.
* `Sha256.digestHex` of `drawview-platform` is public: a hash of gigabytes, a piece at a time.
* LiteRT-LM in `THIRD_PARTY_LICENSES.md` (its jar carries its own license and notices).
* Tests: the catalog, the models installed and deleted (nothing else touched), the downloads
  (complete, resumed, a server ignoring the range, a file not matching, an interrupted one, an
  HTTP error), the models in memory with a runtime of the tests (kept, closed, replaced, one
  request at a time, unloaded, a load failing).

### Phase 2: the first bench (2026-10-18)

On the computer of the student (Windows 11, x86-64, 24 processors), with the three models
downloaded by `ModelDownloads` (EmbeddingGemma 2 text, Gemma 4 E2B and E4B: 6.4 GB, each verified
by its SHA-256):

* **Fixed by the bench**:
  * LiteRT-LM refuses a cache directory that does not exist: `LiteRtRuntime` creates it.
  * `ExperimentalFlags.enableConversationConstrainedDecoding` is a flag of the process, and left on
    it cuts the answers without a schema after a few tokens (E2B stopped at ```` ```json ````). It
    is set for each request, under one lock held by the conversations of every model.
* **The GPU cannot be used on the desktop JVM**: `litertlm-jvm` holds the JNI library only, and on
  Windows the GPU needs the WebGPU accelerator of LiteRT (`libLiteRtWebGpuAccelerator.dll`, Dawn's
  `webgpu_dawn.dll`, `libLiteRtTopKWebGpuSampler.dll`, in `prebuilt/windows_x86_64` of the
  repository, on Git LFS). Every model fell back to the processor, as designed.
* **Times on the processor**: a load in 0.3 s (E2B) and 0.5 s (E4B) with the cache of LiteRT-LM,
  2.3 to 2.7 s without; a short answer in Italian in 1.9 s (E2B, 36 pieces) and 4.3 s (E4B, 46);
  an answer in JSON of four points in 7 to 13 s; three embeddings in 0.17 s.
* **Answers in JSON** (an object of two keys, `additionalProperties: false`):

  | Model | Schema enforced (constrained decoding) | Schema asked in the prompt only |
  |---|---|---|
  | E2B | wrong: its first string is `": "`, every run | right, in a ```` ```json ```` block |
  | E4B | right | right, in a ```` ```json ```` block |

  E2B also wrote things that are false ("c ∉ [a, b]", a "Teorema del Limite Esato"); E4B did not.
* **Embeddings**: a query on the incremental ratio is closer to the sentence on the derivative
  (cosine 0.752) than to a recipe (0.525), with the prompts of the model card.
* Left for the rest of phase 2: the handwriting and the formulas of real notebooks, the answers
  of the assistant on its own prompts, the speech against whisper.cpp, the search (with phase 0
  of [docs/plans/archive/search.md](archive/search.md)).

### Phase 2: the measures on the Mac (2026-10-18)

On the Mac of the student (M5, 10 processors, 16 GB), with Gemma 4 E2B, E4B and 12B and
EmbeddingGemma 2 (13.3 GB, each verified by its SHA-256) in a scratch directory. The material:
a read-only copy of the documents and lectures of PencilNotes (the student asked for it), the
workspace of lecture-eval (read only), ten minutes of a lecture, and the handwritten formulas of
MathWriting (Google, CC BY-NC-SA 4.0): the notes of the student hold six strokes, typed notes on
slides otherwise, so they could not measure the handwriting.

The bench of the assistant (`AssistantBench`, a JVM test of `drawview-lecture` run only with
`-Pdrawview.bench`) builds the requests as the assistant builds them (`LecturePrompts`,
`HandwritingReader`) and sends them as `DeviceBackend` will, the schema enforced or asked:

```
./gradlew :drawview-lecture:jvmTest --tests '*AssistantBench*' -Pdrawview.bench=<scratch dir>
  -Pdrawview.bench.workspace=<lecture-eval workspace> [-Pdrawview.bench.parts=formulas,prompts,speech,search]
  [-Pdrawview.bench.models=<ids>] [-Pdrawview.bench.modes=enforced,asked]
```

* **The GPU works on the Mac**: `litertlm-jvm` runs every model on Metal (the caches of ML Drift
  in the cache directory), with nothing more to ship. A load in 0.2 s (E2B), 0.3 s (E4B), 0.6 s
  (12B) once cached, 3 to 11 s the first time; a short answer in Italian in 0.7 s (E2B, 35 pieces),
  1.9 s (E4B, 52), 4.7 s (12B, 56); three embeddings in 78 ms (140 ms on the processor).
* **A session of LiteRT-LM ends after ten minutes** (`DEADLINE_EXCEEDED`): the 12B on the
  processor did not finish an answer of 256 tokens. A review on a slow device may hit it.
* **The budget of an image** (`ExperimentalFlags.visualTokenBudget`, a flag of the process like
  the constrained decoding, now `GeneratorOptions.imageTokens`): the files of E2B and E4B are built
  for 280 tokens an image at most (`ModelInfo.maxVisionTokenBudget`; 560 fails the load), the 12B
  for 1,120. The budget given at the load is the most an engine takes, the one given before a
  conversation is used by it (an image of a conversation: 80, 146 and 280 tokens at 70, 140 and
  280 with E2B; 84 to 1,104 with the 12B). `ModelSpec.maxImageTokens` says it, and
  `LiteRtRuntime` keeps the budget within it.
* **Handwritten formulas** (60 of the test split of MathWriting, drawn as the editor draws a block,
  three a request with the request of `HandwritingReader`; read exactly after the LaTeX is
  normalized, and the characters wrong, the median and the mean with an error of 100 % at most):

  | Model | Image tokens | Schema enforced | Schema asked | Time a request (asked) |
  |---|---|---|---|---|
  | E2B | 70 / 140 / 280 | no text (its first string spoiled) | 5–10 % exact, 35–42 % wrong (median) | 2–5 s |
  | E4B | 70 / 140 / 280 | no text (`{"blocks":[]}` every time) | 15–16 % exact, 27–30 % wrong | 4–6 s |
  | 12B | 280 / 560 / 1,120 | 28 / 26 / 18 % exact, 16 / 19 / 29 % wrong | 26 / 33 / 8 % exact, 16 / 13 / 28 % wrong | 16 / 25 / 40 s |

  The 12B asked writes the schema back before its answer, and half the times its answer inside it
  (`{"type": "object", ..., "required": ["blocks"]}, "blocks": [...]}`): the answer is taken from
  the last object holding the keys of the schema, or from the first required key, closed as an
  object (`DeviceBackend`). With it, the schema asked is as good as the enforced one, in half the
  time; without it, the 12B asked read nothing in half the requests. More tokens than 560 do not
  help: the 12B reads worse at 1,120. The formulas of MathWriting are hard (any field of
  mathematics, by many writers): E4B reads a formula exactly one time in six, and about seven
  characters in ten right.

## Phases 6 to 9 (2026-11-27)

Written on `feat/local-models-finish`, from `feat/pre-release` (`39c538f7`: protocol 6, Room 29).

### Starting point

* **The speech** is whisper.cpp only (`Transcribers`, `WhisperTranscriber`), on the desktop only:
  `whisperEngine()` is `null` on Android and iOS, so a tablet or a phone records and never
  transcribes (`AssistantSettings.consistent(canTranscribe = false)`), and writes no notes from the
  speech either ([local-notes.md](archive/local-notes.md)). The audio never goes to Google
  (`LectureTask.TRANSCRIPTION` is `LOCAL` always); that stays.
* **`SpeechBench`** measures whisper.cpp against the transcript Gemini wrote when the lecture was
  recorded (the words wrong, the time) on ten minutes of a lecture of the bench material. It has no
  row for Gemma 4, and phase 2 never ran it: Gemma 4 and whisper.cpp were not compared.
* **Since the plan**, whisper.cpp gained a queue of transcriptions and the Core ML encoder on macOS
  ([transcription-queue.md](archive/transcription-queue.md), 2026-11-13): it is the best-tuned part of the
  assistant on the Mac.
* **LiteRT-LM** is 0.18.0 on Android and the JVM. Since then: 0.19.0 (2 November) made the C API
  1.0.0, breaking; 0.20.0 (23 November) is the latest, C API 1.1.0. Each release publishes
  `CLiteRTLM.xcframework.zip` (the C API for iOS; 90.2 MB in 0.20.0, its SHA-256 in the release and
  in `Package.swift`) and `CLiteRTLM_mac.xcframework.zip`; no other iOS file. The slices inside the
  xcframework (device, simulator) and whether it runs Gemma 4 on Metal on iOS are not checked yet.
  `LiteRtEngine.ios.kt` returns `null`, so on iOS the local requests go to Ollama.
* **Ollama** answers the local requests of the settings of version 1 (`localEngine = OLLAMA`), of
  any device where the runtime is missing (the sample, iOS), and it is the only way to the large
  models (Gemma 4 26B, 31B) and to the computer of the student from a tablet. `OllamaClient`,
  `OllamaBackend`, `LocalModels` (pull, list, `findOnNetwork`), the settings dialog, 22 files.
* **The whisper models** are downloaded by `LocalModels` into `whisper/` of the data directory: a
  `.part` renamed when complete, no resume, no checksum. The Core ML encoders have a SHA-256
  (`EncoderArchive`).
* **Stored formats that the change meets**:
  * `assistant-settings.json` version 2: `whisperModel`, `localEngine`, `TaskModel.local` (Ollama)
    and `TaskModel.device` for every task, `localUrl`;
  * the lecture records (`lecture.json`) name no engine of the speech: a transcript is a list of
    `TranscriptSegment` whoever wrote it. `finalReviewBy` is a string (the model), and
    `finalReviewProvider` stays `LOCAL` for a review on the device or on Ollama;
  * the whisper models and the encoders on the disk: files the student downloaded, not notes.

### Requirements

1. A tablet and a phone transcribe a lecture on the device (Gemma 4 on LiteRT-LM), during the
   recording and afterwards, and the audio still never leaves the device.
2. The course vocabulary helps the speech, as the prompt of whisper does (`SpeechHints`).
3. iOS runs the models of the catalog on LiteRT-LM: the handwriting, the requests of the assistant,
   the speech, the embeddings of the search.
4. Whisper.cpp and Ollama are removed only once the device does what they did, measured, and the
   maintainer decided it; until then their downloads are resumed and checked like the others.
5. Nothing of the student is lost: the lectures recorded read as before (a fixture of a lecture
   transcribed by whisper.cpp, read after the change), the settings of version 1 and 2 read with a
   tested migration, and the model files on the disk are deleted only when the student asks.
6. What travels does not change: `PROTOCOL_VERSION` stays 6, `ProtocolFormatTest` untouched.
7. The rules of the libraries: headless `pageboard-ml*`, the iOS library given by the application
   (rule 1: without it, `isAvailable` is false and the build works), ABI recorded, `Module.md`.

### Design

| Responsibility | Class (module) | GRASP |
|---|---|---|
| The speech of a piece of audio by Gemma 4: a clip of 30 seconds at most, cut at a pause, with the course vocabulary in its prompt; one segment per clip, timed by the clip | `GemmaTranscriber : Transcriber` (lecture), on `LoadedModels` of `DeviceModels` | Polymorphism, Information Expert |
| Which engine transcribes: whisper.cpp where it runs and its model is there, else Gemma 4 where the device runs it and its model is installed, else none | `Transcribers` (lecture), from `AssistantSettings` and `DeviceModels` | Pure Fabrication, Protected Variations |
| The model of the speech on the device | `TaskModel.device` of `LectureTask.TRANSCRIPTION` (exists: no new field); default E2B on a tablet or a phone, E4B on a computer | Information Expert |
| Whether the device can transcribe | `AssistantSettingsStore(canTranscribe)` given by the application from `Transcribers.canTranscribe` (whisper or the device) | Information Expert |
| Gemma 4 measured against whisper.cpp | `SpeechBench`: a row for each model of the device, clips of 30 s | Pure Fabrication |
| LiteRT-LM on iOS: the C API 1.x bound by cinterop, the engine, the conversation, the embedding engine | `IosLiteRtEngine` (`LiteRtEngine.ios.kt`), the cinterop definition `litertlm.def` (ml-litert) | Polymorphism, Indirection |
| The xcframework of the release, downloaded and verified once, its slices given to cinterop and to the applications | `native/litertlm/litertlm.properties` (version, URL, SHA-256), a task of the build like `native/pdfium` | Pure Fabrication |
| The whisper models downloaded resumed and verified | `LocalModels` through `ModelDownloads` (pageboard-ml), `WhisperModel.sha256` | Information Expert, Low Coupling |
| The settings of version 3 (phase 9): no Ollama, no whisper | `AssistantSettingsStore.read`: `localEngine` dropped (every local request on the device), `whisperModel` and `TaskModel.local` dropped, `localUrl` dropped; version 1 and 2 read and migrated | Protected Variations |
| The model files that stay on the disk after phase 9 | the settings list `whisper/` with its size and a button to delete it; never deleted alone | Controller |

* **The speech of Gemma 4.** `GenerationRequest` with the WAV of the clip and a short instruction:
  "Transcribe this audio verbatim in <language>", the vocabulary of `SpeechHints` after it. The
  answer is plain text, no schema (the constrained decoding spoils E2B, phase 2). The clip is cut by
  `SpeechChunker` at 25 s aiming, 30 s at most, so no clip is cut by the model. `parallelism` 1,
  `usesLeadingContext` false (as the models without times).
* **Memory.** The model of the speech is a generator of `LoadedModels`: on a tablet or a phone, one
  large model at a time, so a live note on the device waits for the speech of its minute (the live
  notes are on Gemini by default anyway). The speech is kept loaded during the recording, freed at
  its end.
* **iOS.**
  * LiteRT-LM is bumped to **0.20.0 on every platform** (Android, JVM, iOS), so the three run the
    same engine: the Kotlin API of `litertlm-android`/`-jvm` is checked for changes, and the bench
    on the Mac is run again (E2B, E4B, EmbeddingGemma 2) before phase 7 is committed.
  * The C API is static or dynamic as the xcframework says. A dynamic framework is embedded and
    signed by the iOS applications, as `PDFium.framework`; a static one is linked into the Kotlin
    framework of the application. The library of `pageboard-ml-litert` does not ship it: the klib
    holds the cinterop bindings, and an application without the framework gets `isAvailable` false
    (a weak lookup of `litert_lm_get_api_version`), never a link error.
  * GPU (Metal) first, the processor after, as on the other platforms; the backend chosen is said.
* **What does not change.** `ModelProvider`, the lecture records and what travels. The audio still
  never goes to Google.

### Phases

| Phase | Content | Status |
|---|---|---|
| 6a. The speech on the device | `GemmaTranscriber`, `Transcribers` choosing, `canTranscribe` from whisper or the device, the default model of `TRANSCRIPTION` by profile, `SpeechBench` with a row per model; the whisper models downloaded by `ModelDownloads` (a SHA-256 for each model of the list). Tests: a runtime of the tests answering the clips (the clips of 30 s at most, cut at a pause, the hints in the prompt, one segment each with its times, an empty answer, a failing model is a `TranscriptionException`), the choice of the engine (whisper, the device, none), a tablet transcribing (`consistent`), a whisper download resumed and one not matching deleted | done |
| 6b. The measure | `SpeechBench` on the Mac on ten minutes of a lecture copied (read only) into a scratch directory, with the consent of the student: whisper.cpp large-v3-turbo, Gemma 4 E2B, E4B; the words wrong and the time against the audio, here | done: whisper.cpp stays on the desktop (see the results) |
| 7. iOS | LiteRT-LM 0.19.1 everywhere (see the results), `native/litertlm`, the C API opened at run time (`dlopen`, no cinterop), `IosLiteRtEngine` (generation with text, image, audio; embeddings; GPU then processor; the cache directory), the framework in PencilNotes iOS and the sample iOS. Tests on the iOS simulator: the version of the C API, a file that is not a model is a `ModelException`, an application without the framework says `isAvailable` false; with `-Ppageboard.bench`, EmbeddingGemma 2 (165 MB) loaded and three embeddings in the simulator. The bench of the Mac again on 0.20.0 | done |
| 8. Documentation | README, `docs/reference.md`, `docs/plans/modularization.md`, CLAUDE.md (the planned work), the `Module.md` of `pageboard-ml` and `pageboard-ml-litert`, `THIRD_PARTY_LICENSES.md` (the C API of LiteRT-LM in the iOS applications), About (Gemma 4 and EmbeddingGemma 2, downloaded and not shipped) | done |
| 9. Ollama removed | As decided after 6b, Ollama alone (whisper.cpp stays on the desktop). The settings of version 3 and their migration (fixtures of version 1 and 2: the tasks on Ollama moved to the same Gemma 4 of the catalog, the others to the default of the device, the Gemini models and every other setting kept, the keys of Ollama dropped once saved; a file of version 3 read by the decoder of version 2), `OllamaClient`, `OllamaBackend`, `LocalEngine`, the Ollama of `LocalModels` removed, `NoDeviceModels` where the application gives no models of the device; the settings dialog without Ollama and without the choice of the engine; a lecture of before (its review written by a model of Ollama) read and written the same; the strings in English and Italian (the only languages of the assistant); the screenshots recorded in the Docker image; the desktop on a scratch data directory | done |

Each phase ends with the checks of CLAUDE.md, `updateKotlinAbi` said in the commit where the ABI of
`pageboard-lecture` or `pageboard-ml-litert` changes, the consumer checks (6a, 7, 9: published APIs
and dependencies), `verifyRoborazziJvm` where the settings dialog changes (9). The iOS simulator
gets no microphone permission without asking the student.

### Decisions

#### Taken by the maintainer (2026-11-27)

The plan approved as proposed: the lecture of the bench copied read-only for 6b; whisper.cpp
removed only if the measure holds (decision 2 below); Ollama removed in phase 9; LiteRT-LM 0.20.0
on every platform; the xcframework downloaded and checked at build time.

#### Proposed to the maintainer (taken as proposed, see above)

1. **The material of the measure (6b).** `SpeechBench` needs ten minutes of a real lecture with its
   transcript. Proposed: the student names a lecture, and it is copied read-only from the data
   directory of PencilNotes into a scratch directory (as for phase 2); nothing is written there.
2. **When whisper.cpp goes.** Proposed: removed (phase 9) only if Gemma 4 E4B on the Mac has at most
   3 points more of words wrong than whisper.cpp and transcribes faster than the audio (time / audio
   below 0.5); else whisper.cpp stays on the desktop and the device transcribes on tablets and
   phones only (phase 9 removes Ollama alone). The alternative: remove it whatever the measure.
3. **When Ollama goes.** Proposed: in phase 9 whatever the measure, since every request of Ollama
   is answered by the device on Android, the desktop and (after phase 7) iOS. What is lost: Gemma 4
   26B and 31B, and a tablet using the computer of the student. The settings on Ollama move to the
   device with the default models of the profile.
4. **LiteRT-LM 0.20.0 on every platform** (proposed) rather than 0.18.0 on Android and the JVM and
   0.20.0 on iOS.
5. **The xcframework downloaded at build time** from the release of Google, checked by SHA-256
   (proposed, as PDFium), rather than kept in the repository (90 MB).

#### Taken by me (revertible)

* No new field for the speech engine: `TaskModel.device` of `TRANSCRIPTION` names the model, and
  whisper.cpp is preferred where it runs and its model is set, until phase 9 decides.
* Clips of 30 s for Gemma 4, cut at a pause from 25 s; plain text, no schema; one segment a clip.
* The files of whisper left on the disk after phase 9 are listed and deleted only on request.
* **Phase 6a, as built:**
  * whisper.cpp is chosen where it runs and has a model (the one of the settings, or one
    downloaded); a computer without one transcribes with the device;
  * `GemmaTranscriber` cuts any piece into clips (25 s aimed, 30 s at most), so the length of the
    updates of the settings (30 to 120 s) does not matter; the model stays loaded 5 minutes between
    two pieces and is freed by `close`;
  * `canTranscribeHere(deviceModels)` is what the application gives to `AssistantSettingsStore`:
    whether whisper.cpp or the runtime runs, not whether a model is downloaded (as for whisper.cpp
    before: a model missing is said by the transcription);
  * the settings show the model of the device for the transcription where whisper.cpp does not
    run (the tablets), with its own hint, and the card of whisper only where it runs;
  * the whisper models are downloaded at a fixed revision of their repository
    (`5359861c`), each checked by its SHA-256 (from the API of Hugging Face, 2026-11-27), through
    `downloadVerified` of `pageboard-ml`, taken out of `ModelDownloads` (which uses it); a `.part`
    left by the version before is resumed and checked whole.
* The settings version 3 drops the keys of Ollama and whisper rather than keeping them unused: a
  previous version reading a file of version 3 takes its defaults for them (it ignores nothing it
  needs: checked by reading the file of version 3 with the decoder of version 2 in a test).

### Phase 6b results (2026-11-27)

On the Mac of the student (M5, 16 GB), in a scratch directory (`~/pageboard-bench-speech`): the
lecture of the bench (`2026-10-09_09-39-11-5849ef`, its `lecture.json`, its audio and the
`context.json` of its notebook) copied read-only from the data directory of PencilNotes, with the
consent of the student; whisper.cpp large-v3-turbo q5, Gemma 4 E2B and E4B downloaded into the
scratch directory (each checked by its SHA-256). From the tenth minute, 572 s of speech against the
transcript Gemini wrote when the lecture was recorded (957 words, the reference: not a human
transcript, so the words wrong are an upper bound for every engine):

| Engine | Pieces | Words wrong (WER) | Time | Time / audio |
|---|---|---|---|---|
| whisper.cpp large-v3-turbo q5 (Metal, Core ML encoder not used) | 7 | 20.6 % | 18.5 s | 0.03 |
| Gemma 4 E2B, clips of 30 s (GPU) | 7 | 49.2 % | 87.9 s | 0.15 |
| Gemma 4 E4B, clips of 30 s (GPU) | 7 | 30.3 % | 171.4 s | 0.30 |

* **Decision 2 applied: whisper.cpp stays on the desktop.** E4B has 9.7 points more of words wrong
  than whisper.cpp (the threshold was 3); it is fast enough (0.30 of the time of the audio, below
  0.5), and ten times slower than whisper.cpp. The device transcribes on the tablets and the phones
  only, where nothing transcribed before; phase 9 removes Ollama alone.
* E2B, the default of a tablet, gets half the words wrong: the transcript of a tablet is rough. A
  tablet that can hold E4B (3.7 GB) should be given it: left to the student in the settings.
* The texts are in `answers/speech/` of the scratch directory, to read where they differ.
* **The bench of LiteRT-LM on 0.19.1** (`LiteRtBench`, the same scratch directory): Metal as on
  0.18.0, E2B loaded in 1.6 s and E4B in 5.5 s (the first time), a short answer in 1.5 s and
  1.7 s; the schema enforced still spoils the first string of E2B (and E4B now writes it valid),
  the schema asked is valid for both; EmbeddingGemma 2 gives the same cosines as before (0.767
  against 0.539 on the GPU).

### Phase 9 results

* **The settings, version 3** (`AssistantSettingsStore.read`): no `localEngine`, no `localUrl`, no
  `local` model in the tasks. A file of version 1, or of version 2 with `"localEngine": "OLLAMA"`,
  has its tasks moved to the device: `gemma4:e2b`, `gemma4:e4b`, `gemma4:12b` (and their variants,
  `gemma4:12b-it-qat`) to the same model of the catalog, any other (`gemma4:26b`, `qwen3.5:9b`) to
  the default of the device; a model of the device chosen before is kept. Read only until the
  settings are saved, then written as version 3. The previous version reads a file of version 3 on
  the device (the default of its `localEngine`), with the models chosen here (a test decodes it
  with the shape of version 2).
* **Where the application gives no models of the device** (the sample) or their runtime does not
  run, the local requests are answered by no one: `NoDeviceModels` says so
  (`LocalModelUnavailable`), as a model not downloaded did. Before, they went to Ollama.
* **The lectures recorded before** name the model of a review as a string (`finalReviewBy`,
  `gemma4:e4b` in a lecture of the student) and the provider `LOCAL`: nothing to migrate.
  `LectureOfBeforeTest` reads such a lecture (a fixture made for it, not a copy) and writes it again
  the same.
* **Removed**: `OllamaClient`, `OllamaBackend`, `LocalEngine`, `InstalledModel` and the Ollama of
  `LocalModels` (`ollamaState`, `pull`, `findOnNetwork`, `nearbyHosts`), the parameter
  `localClient` of `LectureAssistant`; their tests. `LocalModels` keeps the whisper models and
  their encoders. ABI of `pageboard-lecture` updated.
* **The settings dialog**: no card of Ollama, no address of Ollama in "Advanced", no choice of the
  engine; "On this computer" holds the suggestions while writing (where the models of the device
  are given) and whisper.cpp; a request on the device without the models says so. The screenshot
  `lecture-settings-device-engine` became `lecture-settings-device-local`.
* **The tests of the recorder** that drove Ollama through its HTTP API drive a runtime of the tests
  (`FakeDeviceModels`): the same assertions on the requests (the transcript, the image, the schema
  asked), the models freed at the end.

### Phase 8 results

* README, `docs/reference.md` (the requests on the device, the speech on tablets and phones, the
  downloads resumed and checked), `docs/plans/modularization.md`, CLAUDE.md (the planned work), the
  `Module.md` of `pageboard-ml`, `pageboard-ml-litert` and `pageboard-lecture`.
* `THIRD_PARTY_LICENSES.md`: LiteRT-LM on every platform, and Gemma 4 and EmbeddingGemma 2 (Apache
  2.0, downloaded and not shipped). Taken by me (revertible): no About screen lists them, since the
  applications ship no file of a model; the licenses file is where the libraries are listed.

### Phase 7 results

* **LiteRT-LM 0.19.1 everywhere, not 0.20.0** (revertible, against decision 4): `litertlm-jvm`
  0.20.0 is built for Java 25 (class files of version 69) and the desktop runs on Java 21, where it
  fails to load (`UnsupportedClassVersionError`, found by `LiteRtRuntimeTest`); 0.19.1 is the last
  built for Java 21. So that the three platforms run the same engine, Android and iOS take 0.19.1
  too. Its C API is 1.0, and every function used here is in it (checked in the exports of the
  framework). Moving to 0.20 waits for the desktop on Java 25, a decision of its own.
  `litertlm-android` and `litertlm-jvm` 0.19.1 build with the code as it was.
* **The release for iOS** is `CLiteRTLM.xcframework.zip` (90.2 MB in 0.20.0): a *dynamic* framework
  (45 MB for the simulator slice), device and simulator, with its headers, its `LICENSE` and the
  licenses of its dependencies; it links Metal and MetalKit. `native/litertlm/litertlm.properties`
  holds its version and SHA-256; `prepareLiteRtLmXcframework` downloads, checks and extracts it into
  `build/litertlm/`.
* **Opened at run time, never linked** (`LiteRtEngine.ios.kt`): `dlopen` of
  `@rpath/CLiteRTLM.framework/CLiteRTLM` (or of `PAGEBOARD_LITERTLM_FRAMEWORK`), its version checked
  first (`litert_lm_get_api_version`: major 1, any minor, as the headers say to do for a
  library loaded at run time), then each function by `dlsym`, called through its pointer with the
  types of the headers. No cinterop and no headers at build time: the klib of
  `pageboard-ml-litert` does not depend on the framework, and an application without it builds and
  finds `isAvailable` false (rule 1).
* **The messages** are the JSON of the Kotlin API of LiteRT-LM (read from `litertlm-jvm`): the
  system and the user message with `content` parts `text`, `image` and `audio` (`blob` in base64);
  the answer's text parts joined. One blocking `send_message` per request, the thinking off, top-p
  sampling (k 40, p 0.95, seed 0) and the activations in 32 bits on the GPU, as on the JVM. A
  schema is asked in the instructions (the C API is given no constraint): the assistant asks it
  there anyway (`SchemaMode.ASKED`).
* **PencilNotes iOS embeds it**: the build phase runs `:embedLiteRtLmForXcode`
  (`native/scripts/embed_framework_xcode.sh`, the script of PDFium made general), which copies the
  slice of the SDK into `Frameworks` and signs it. The sample does not use the local models and
  does not embed it.
* **Tests on the iOS simulator** (`IosLiteRtRuntimeTest`, the framework found by the rpath of the
  test binary): the framework opened and its version accepted, a file that is not a model a
  `ModelException` (generation and embeddings), the JSON of the messages and of the answers.
* **The bench in the simulator** (`./gradlew :pageboard-ml-litert:iosSimulatorArm64Test
  -Ppageboard.bench=<bench>`, the models of `<bench>/models`): EmbeddingGemma 2 gives the question
  on the incremental ratio nearer to the sentence on the derivative than to a recipe (cosine 0.81
  against 0.60), and Gemma 4 E2B answers a question in Italian in 7 s, both on the processor.
  **On the GPU of the simulator LiteRT-LM ends the process** (a segmentation fault in the first
  embedding), which no exception catches: the engine never uses the GPU in the simulator.
* Not checked here: a Gemma model answering on an iPhone or an iPad, and the GPU of a device (the device and its memory;
  iOS may need the entitlement `com.apple.developer.kernel.increased-memory-limit` for E4B, which
  needs the Apple account of the maintainer).

### Left for later

* Times inside a clip (Gemma 4 gives none): a clip is one segment.
* The constrained decoding on iOS (`litert_lm_conversation_optional_args_set_constraint` and a
  constraint provider), if a request ever needs the schema enforced.
* The entitlement of more memory on iOS, measured on the iPad with E4B.
* The NPU of Android, the Apple Foundation adapter of LiteRT-LM.
* Ollama for the large models, if the student misses them: an engine of its own behind
  `ModelBackend`, as before, in a plan of its own.

## Checks

* `./gradlew jvmTest checkKotlinAbi` and the builds of CLAUDE.md at every phase;
  `./gradlew updateKotlinAbi` for the new modules (phase 1) and for `drawview-lecture` (phase 4),
  said in the commits; `./consumer-checks/check.sh` from phase 1 (new published modules and
  dependencies).
* `verifyRoborazziJvm` of `drawview-lecture-ui` in phase 5.
* The desktop application on a scratch directory only:
  `JAVA_TOOL_OPTIONS="-Ddrawview.dataDir=<scratch dir>" ./gradlew :pencilnotes-desktop:run`. The
  models are downloaded into the scratch directory, never into `~/.pencilnotes`.

## Decisions

* LiteRT-LM is the one runtime on the devices; Gemma 4 reads the handwriting, formulas included
  (the student, 2026-10-17).
* `ModelProvider` does not change; the engine is a setting of the device. A new provider would
  change the lecture records that travel.
* The settings of today stay with Ollama; the new installations start on the device (revertible).
* The defaults by profile of the device: E4B and 12B on a computer, E2B and E4B on a tablet
  (revertible, after phase 2).
* The module names `drawview-ml` and `drawview-ml-litert` (revertible).
* The models are downloaded from `litert-community` on Hugging Face, verified by SHA-256, and kept
  in `models/` of the data directory; a model file is deleted only when the student asks it in the
  settings.
* whisper.cpp and Ollama stay until they are replaced by a measurement and a decision (revertible).
* The JSON answers come from the constrained decoding of LiteRT-LM (`ResponseFormat`), not from a
  check of our own (`JsonAnswers` of the first design is dropped, phase 1); phase 2 measures how
  often they follow their schema (revertible). The first bench found it wrong with E2B: the
  schema may have to be asked in the prompt, the answer taken out of its ```` ```json ```` block.

* The live notes stay off the local models: on 4 lectures, Gemma 4 E4B with checks after it reached
  34% of notes that add and 10% wrong, against thresholds of 50% and 5%
  ([docs/plans/archive/local-notes.md](archive/local-notes.md), the student, 2026-11-05). Gemma 4 12B and E2B were not
  measured, and a model that passes those thresholds reopens it. The other requests of phase 4 were
  not measured there.

## Left for later

* Removing whisper.cpp (and its native build) and Ollama: planned in phase 9.
* The NPU of Android (vendor libraries, a larger application) and the adapter of LiteRT-LM for the
  Apple Foundation framework.
* The writing suggestions on the same runtime (a hook of `EditorExtension` in `TextBoxEditor`, see
  CLAUDE.md).
* The new versions of a model in the catalog, and the old files offered for deletion.
* A model adapted to the handwriting of the student (LoRA), if LiteRT-LM loads adapters.

## Risks

* LiteRT-LM is at 0.x: its API may change; the versions are pinned.
* The natives of `litertlm-jvm` on Windows (a crash was fixed in August) and the C API on iOS
  without examples from Kotlin/Native.
* Memory and space on a tablet: E4B is a file of 3.6 GB; the downloads go on Wi-Fi.
* The quality of Gemma 4 on Italian handwriting and on formulas is not measured yet: the models
  write plausible text that is not on the page (most of their errors in WildHandBench, August
  2026).
* The constrained decoding of LiteRT-LM is experimental (`ExperimentalFlags`), a flag of the
  process, and wrong with E2B.
* The GPU on the desktop needs the WebGPU accelerator of LiteRT, which `litertlm-jvm` does not
  ship: without it, the models run on the processor.
