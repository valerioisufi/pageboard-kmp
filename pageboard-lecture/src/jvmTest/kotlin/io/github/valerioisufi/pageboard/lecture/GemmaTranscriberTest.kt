package io.github.valerioisufi.pageboard.lecture

import io.github.valerioisufi.pageboard.lecture.audio.LECTURE_SAMPLE_RATE
import io.github.valerioisufi.pageboard.lecture.audio.Wav
import io.github.valerioisufi.pageboard.lecture.transcription.GemmaTranscriber
import io.github.valerioisufi.pageboard.lecture.transcription.SpeechHints
import io.github.valerioisufi.pageboard.lecture.transcription.Transcriber
import io.github.valerioisufi.pageboard.lecture.transcription.TranscriptionException
import io.github.valerioisufi.pageboard.lecture.transcription.Transcribers
import io.github.valerioisufi.pageboard.lecture.transcription.Transcription
import io.github.valerioisufi.pageboard.lecture.transcription.WhisperTranscriber
import io.github.valerioisufi.pageboard.ml.Accelerator
import io.github.valerioisufi.pageboard.ml.Embedder
import io.github.valerioisufi.pageboard.ml.EmbedderOptions
import io.github.valerioisufi.pageboard.ml.GenerationPart
import io.github.valerioisufi.pageboard.ml.GenerationRequest
import io.github.valerioisufi.pageboard.ml.Generator
import io.github.valerioisufi.pageboard.ml.GeneratorOptions
import io.github.valerioisufi.pageboard.ml.InstalledModel
import io.github.valerioisufi.pageboard.ml.InstalledModels
import io.github.valerioisufi.pageboard.ml.LoadedModels
import io.github.valerioisufi.pageboard.ml.ModelCatalog
import io.github.valerioisufi.pageboard.ml.ModelDownloads
import io.github.valerioisufi.pageboard.ml.ModelException
import io.github.valerioisufi.pageboard.ml.ModelInput
import io.github.valerioisufi.pageboard.ml.ModelKind
import io.github.valerioisufi.pageboard.ml.ModelRuntime
import io.github.valerioisufi.pageboard.ml.ModelSpec
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** The speech recognized by a model of the device (docs/plans/local-models.md, phase 6). */
class GemmaTranscriberTest {
    private val directory = Files.createTempDirectory("gemma-transcriber").toFile()
    private val spec = spec("gemma-test", setOf(ModelInput.TEXT, ModelInput.AUDIO))
    private val deaf = spec("gemma-deaf", setOf(ModelInput.TEXT))
    private val installed = InstalledModels(ModelCatalog(listOf(spec, deaf)), directory.path)

    private fun spec(id: String, inputs: Set<ModelInput>) = ModelSpec(
        id = id, name = "Gemma $id", kind = ModelKind.GENERATION, inputs = inputs, fileName = "model.litertlm",
        url = "https://example.invalid/$id", sizeBytes = 4, sha256 = "00", memoryBytes = 1
    )

    /** A runtime answering each clip with [answers] in turn, keeping what it was asked. */
    private class FakeRuntime(private val answers: List<String>, private val failure: String? = null) : ModelRuntime {
        val requests = mutableListOf<GenerationRequest>()
        val options = mutableListOf<GeneratorOptions>()
        var closed = 0

        override fun supports(spec: ModelSpec): Boolean = true

        override suspend fun generator(model: InstalledModel, options: GeneratorOptions): Generator {
            this.options += options
            return object : Generator {
                override val model = model
                override val accelerator = Accelerator.CPU

                override suspend fun generate(request: GenerationRequest, onProgress: (Int) -> Unit): String {
                    failure?.let { throw ModelException(it) }
                    requests += request
                    return answers[(requests.size - 1) % answers.size]
                }

                override fun close() {
                    closed++
                }
            }
        }

        override suspend fun embedder(model: InstalledModel, options: EmbedderOptions): Embedder = throw ModelException("no embedder")
    }

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    private fun install(vararg specs: ModelSpec): List<InstalledModel> {
        for (model in specs) {
            File(directory, model.id).mkdirs()
            File(directory, "${model.id}/model.litertlm").writeBytes(ByteArray(4))
        }
        installed.refresh()
        return specs.map { installed[it]!! }
    }

    /** [seconds] of speech (a tone), with a second of silence every [pauseEvery] seconds. */
    private fun speech(seconds: Int, pauseEvery: Int = 12): ByteArray {
        val samples = ShortArray(seconds * LECTURE_SAMPLE_RATE) { i ->
            val second = i / LECTURE_SAMPLE_RATE
            if (second % pauseEvery == pauseEvery - 1) 0 else (sin(2 * PI * 220 * i / LECTURE_SAMPLE_RATE) * 8_000).toInt().toShort()
        }
        return Wav.encode(samples)
    }

    @Test
    fun aPieceIsCutIntoClipsOfThirtySecondsAtMostEachOneSegmentTimedByItsClip() = runBlocking<Unit> {
        val (model) = install(spec)
        val runtime = FakeRuntime(listOf("prima parte", "  seconda parte  ", "terza"))
        val transcriber = GemmaTranscriber(model, LoadedModels(runtime))
        val transcription = transcriber.transcribe(speech(70), SpeechHints("it", "Analisi 1. Derivate, limiti"))

        assertEquals(3, runtime.requests.size)
        // Each clip is audio alone, 30 seconds at most
        for (request in runtime.requests) {
            val audio = assertIs<GenerationPart.Audio>(request.parts.single())
            val seconds = (audio.wav.size - Wav.HEADER_SIZE) / 2.0 / LECTURE_SAMPLE_RATE
            assertTrue(seconds <= 30.0, "a clip of $seconds s")
            assertNull(request.jsonSchema)
        }
        // In the language spoken, with the words of the course
        val system = runtime.requests.first().system
        assertTrue("in Italian" in system, system)
        assertTrue("Analisi 1. Derivate, limiti" in system, system)
        assertTrue(runtime.options.single().audio)

        val segments = transcription.segments
        assertEquals(listOf("prima parte", "seconda parte", "terza"), segments.map { it.text })
        assertEquals(0, segments.first().startMs)
        assertEquals(70_000, segments.last().endMs)
        // One after the other, no gap, no overlap
        segments.zipWithNext().forEach { (a, b) -> assertEquals(a.endMs, b.startMs) }
        assertNull(transcription.usage)
    }

    @Test
    fun aClipWithoutSpeechWritesNoSegment() = runBlocking<Unit> {
        val (model) = install(spec)
        val runtime = FakeRuntime(listOf("", "[silence]", " (music) ", "...", "\"\"", "parla"))
        val transcription = GemmaTranscriber(model, LoadedModels(runtime), clipSeconds = 5, maxClipSeconds = 6).transcribe(speech(36, pauseEvery = 6), SpeechHints())
        assertEquals(6, runtime.requests.size)
        assertEquals(listOf("parla"), transcription.segments.map { it.text })
        assertTrue("in the language spoken" in runtime.requests.first().system)
    }

    @Test
    fun aModelMissingFailingOrDeafIsATranscriptionError() = runBlocking<Unit> {
        val (model, deafModel) = install(spec, deaf)
        val missing = assertFailsWith<TranscriptionException> { GemmaTranscriber(null, LoadedModels(FakeRuntime(listOf("x"))), modelName = "Gemma 4 E2B").transcribe(speech(5), SpeechHints()) }
        assertTrue("Gemma 4 E2B is not downloaded" in missing.message.orEmpty(), missing.message)
        assertFailsWith<TranscriptionException> { GemmaTranscriber(deafModel, LoadedModels(FakeRuntime(listOf("x")))).transcribe(speech(5), SpeechHints()) }
        val failing = assertFailsWith<TranscriptionException> { GemmaTranscriber(model, LoadedModels(FakeRuntime(emptyList(), failure = "out of memory"))).transcribe(speech(5), SpeechHints()) }
        assertTrue("out of memory" in failing.message.orEmpty(), failing.message)
    }

    @Test
    fun closingFreesTheModel() = runBlocking<Unit> {
        val (model) = install(spec)
        val runtime = FakeRuntime(listOf("ciao"))
        val loaded = LoadedModels(runtime)
        val transcriber = GemmaTranscriber(model, loaded)
        transcriber.transcribe(speech(5), SpeechHints())
        // Kept between two pieces of a lecture
        assertEquals(setOf("gemma-test"), loaded.loaded.value)
        transcriber.close()
        assertEquals(emptySet(), loaded.loaded.value)
        assertEquals(1, runtime.closed)
    }

    /** A whisper.cpp of the tests: it says it was chosen. */
    private object FakeWhisper : Transcriber {
        override suspend fun transcribe(wav: ByteArray, hints: SpeechHints): Transcription = Transcription(emptyList())
    }

    @Test
    fun whisperWhereItRunsWithAModelElseTheModelOfTheDeviceElseWhisperSayingWhy() {
        val device = DeviceModels(installed, LoadedModels(FakeRuntime(listOf("x"))), ModelDownloads(installed))
        val settings = AssistantSettings().withTask(LectureTask.TRANSCRIPTION, TaskModel(device = "gemma-test"))
        fun choose(whisperAvailable: Boolean, whisperModel: String, device: DeviceModels?) =
            Transcribers({ FakeWhisper }, whisperAvailable, { whisperModel }, device).forUpdates(settings)

        assertEquals(FakeWhisper, choose(whisperAvailable = true, whisperModel = "/whisper/ggml-base.bin", device = device))
        // A computer without a whisper model, a tablet: the device
        assertIs<GemmaTranscriber>(choose(whisperAvailable = true, whisperModel = "", device = device))
        assertIs<GemmaTranscriber>(choose(whisperAvailable = false, whisperModel = "", device = device))
        // Without the runtime: whisper.cpp, which says why it cannot
        assertEquals(FakeWhisper, choose(whisperAvailable = false, whisperModel = "", device = null))
        val notRunning = DeviceModels(installed, LoadedModels(FakeRuntime(listOf("x"))), ModelDownloads(installed), isAvailable = false)
        assertEquals(FakeWhisper, choose(whisperAvailable = false, whisperModel = "", device = notRunning))

        assertTrue(Transcribers({ FakeWhisper }, whisperAvailable = false, device = device).canTranscribe)
        assertTrue(!Transcribers({ FakeWhisper }, whisperAvailable = false, device = notRunning).canTranscribe)
        assertTrue(Transcribers({ FakeWhisper }, whisperAvailable = true, device = null).canTranscribe)
    }

    @Test
    fun theModelOfTheSpeechIsKeptAndHasADefaultByDevice() {
        val default = AssistantSettings().task(LectureTask.TRANSCRIPTION)
        assertEquals(ModelProvider.LOCAL, default.provider)
        assertEquals(if (io.github.valerioisufi.pageboard.lecture.platform.isComputer) "gemma-4-e4b" else "gemma-4-e2b", default.device)
        // Chosen in the settings: kept; Gemini saved for it: still on the device
        val chosen = AssistantSettings().withTask(LectureTask.TRANSCRIPTION, TaskModel(provider = ModelProvider.GEMINI, device = "gemma-4-e2b"))
        assertEquals(TaskModel(provider = ModelProvider.LOCAL, device = "gemma-4-e2b"), chosen.task(LectureTask.TRANSCRIPTION))
    }

    @Test
    fun aTabletWithTheModelsOfTheDeviceTranscribesAndWritesItsNotes() {
        val tablet = AssistantSettings(generateHere = true)
        assertTrue(tablet.consistent(canTranscribe = true).generateHere)
        assertTrue(!tablet.consistent(canTranscribe = false).generateHere)
        val device = DeviceModels(installed, LoadedModels(FakeRuntime(listOf("x"))), ModelDownloads(installed))
        assertTrue(canTranscribeHere(device))
        assertEquals(WhisperTranscriber.isAvailable, canTranscribeHere(null))
    }
}
