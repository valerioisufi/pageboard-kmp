package io.github.valerioisufi.pageboard.lecture

import io.github.valerioisufi.pageboard.lecture.testing.MemorySecrets
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable

/**
 * The files of the settings written by the versions before (1: no models of the device; 2: the
 * engine of the local requests, Ollama or the device), read by this one (3: no Ollama, see
 * `docs/plans/local-models.md`, phase 9).
 */
class AssistantSettingsMigrationTest {
    private val directory: File = Files.createTempDirectory("settings").toFile()

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    /** The fixture [name] of `settings/` copied into [directory] as `assistant-settings.json`. */
    private fun fixture(name: String): File {
        val text = javaClass.getResource("/settings/$name")!!.readText()
        return File(directory, "assistant-settings.json").apply { writeText(text) }
    }

    private fun read(file: File) = AssistantSettingsStore(file.absolutePath, MemorySecrets(), canTranscribe = true).settings

    @Test
    fun aFileOfVersionOneMovesItsRequestsOfOllamaToTheSameModelsOfTheDevice() {
        val file = fixture("assistant-settings-v1.json")
        val before = file.readText()
        val settings = read(file)

        assertEquals(AssistantSettings.CURRENT_VERSION, settings.version)
        assertEquals(90, settings.chunkSeconds)
        assertEquals("it", settings.notesLanguage)
        assertEquals("it", settings.spokenLanguage)
        assertEquals("/models/ggml-large-v3-turbo-q5_0.bin", settings.whisperModel)
        val live = settings.task(LectureTask.LIVE_NOTES)
        assertEquals(ModelProvider.LOCAL, live.provider)
        // gemma4:e4b of Ollama is Gemma 4 E4B of the catalog
        assertEquals("gemma-4-e4b", settings.modelOf(live))
        assertEquals("gemini-3.8-flash", live.gemini)
        val catchUp = settings.task(LectureTask.CATCH_UP)
        assertEquals(ModelProvider.GEMINI, catchUp.provider)
        assertEquals("gemini-3.8-flash", settings.modelOf(catchUp))
        assertEquals("gemma-4-e4b", catchUp.device)
        val review = settings.task(LectureTask.FINAL_REVIEW)
        assertEquals(ModelProvider.LOCAL, review.provider)
        // gemma4:26b is not in the catalog: the default of the device (a computer runs these tests)
        assertEquals("gemma-4-12b", settings.modelOf(review))
        assertEquals("gemini-3.8-pro", review.gemini)
        assertEquals(ModelProvider.LOCAL, settings.reviewProvider)
        // Read only: the file is as it was until the settings change
        assertEquals(before, file.readText())
    }

    @Test
    fun aFileOfVersionTwoOnOllamaKeepsTheModelsOfTheDeviceItChoseAndMovesTheOthers() {
        val settings = read(fixture("assistant-settings-v2-ollama.json"))
        assertEquals(AssistantSettings.CURRENT_VERSION, settings.version)
        assertEquals("gemma-4-e2b", settings.modelOf(settings.task(LectureTask.LIVE_NOTES)))
        assertEquals("gemma-4-e4b", settings.task(LectureTask.CATCH_UP).device)
        assertEquals(ModelProvider.GEMINI, settings.task(LectureTask.CATCH_UP).provider)
        // Chosen on the device before: kept, whatever Ollama had
        assertEquals("gemma-4-e4b", settings.modelOf(settings.task(LectureTask.FINAL_REVIEW)))
        assertEquals(240, settings.notesSeconds)
        assertEquals("medium", settings.thinkingLevel)
        assertEquals("/models/ggml-large-v3-turbo.bin", settings.whisperModel)
        assertFalse(settings.reviewAtTheEnd)
        assertTrue(settings.writingFromModel)
    }

    @Test
    fun aFileOfVersionTwoOnTheDeviceReadsAsItWasWritten() {
        val settings = read(fixture("assistant-settings-v2.json"))
        assertEquals(AssistantSettings.CURRENT_VERSION, settings.version)
        assertEquals(45, settings.chunkSeconds)
        assertEquals(AssistantSettings().task(LectureTask.LIVE_NOTES), settings.task(LectureTask.LIVE_NOTES))
        assertEquals(AssistantSettings().task(LectureTask.FINAL_REVIEW), settings.task(LectureTask.FINAL_REVIEW))
    }

    @Test
    fun onceSavedItIsVersionThreeWithoutOllama() {
        val file = fixture("assistant-settings-v2-ollama.json")
        val store = AssistantSettingsStore(file.absolutePath, MemorySecrets(), canTranscribe = true)
        val before = store.settings
        store.update(store.settings.copy(chunkSeconds = 90))
        val text = file.readText()
        assertTrue(text.contains("\"version\": 3"), text)
        for (key in listOf("localEngine", "localUrl", "\"local\"")) assertFalse(text.contains(key), "$key in $text")

        val again = read(file)
        // The same choices: every task, the settings of the lecture and of the speech
        for (task in LectureTask.entries) assertEquals(before.task(task), again.task(task), task.name)
        assertEquals(90, again.chunkSeconds)
        assertEquals(listOf(before.notesSeconds, before.thinkingLevel, before.whisperModel), listOf(again.notesSeconds, again.thinkingLevel, again.whisperModel))
        assertEquals(listOf(before.reviewAtTheEnd, before.writingFromModel), listOf(again.reviewAtTheEnd, again.writingFromModel))
        assertEquals("gemma-4-e2b", again.modelOf(again.task(LectureTask.LIVE_NOTES)))
    }

    /** The settings as the previous version (2) declared them: what it reads of a file of version 3. */
    @Serializable
    private data class VersionTwo(
        val chunkSeconds: Int = 60,
        val tasks: Map<LectureTask, TaskTwo> = emptyMap(),
        val localUrl: String = "http://localhost:11434",
        val whisperModel: String = "",
        val localEngine: String = "DEVICE",
        val version: Int = 2
    )

    @Serializable
    private data class TaskTwo(val provider: ModelProvider = ModelProvider.GEMINI, val gemini: String = "", val local: String = "", val device: String = "")

    @Test
    fun theVersionBeforeReadsAFileOfVersionThreeOnTheDevice() {
        val file = fixture("assistant-settings-v2-ollama.json")
        val store = AssistantSettingsStore(file.absolutePath, MemorySecrets(), canTranscribe = true)
        store.update(store.settings)
        val old = AssistantSettingsStore.json.decodeFromString(VersionTwo.serializer(), file.readText())
        // Its local requests on the device, with the models chosen here
        assertEquals("DEVICE", old.localEngine)
        assertEquals("gemma-4-e2b", old.tasks.getValue(LectureTask.LIVE_NOTES).device)
        assertEquals("/models/ggml-large-v3-turbo.bin", old.whisperModel)
    }

    @Test
    fun aNewInstallationStartsOnTheDeviceAndKeepsItsChoices() {
        val path = File(directory, "assistant-settings.json").absolutePath
        val store = AssistantSettingsStore(path, MemorySecrets(), canTranscribe = true)
        val live = store.settings.task(LectureTask.LIVE_NOTES)
        // A computer runs these tests
        assertEquals("gemma-4-e4b", live.device)
        assertEquals("gemma-4-12b", store.settings.task(LectureTask.FINAL_REVIEW).device)

        store.update(store.settings.withTask(LectureTask.LIVE_NOTES, live.copy(provider = ModelProvider.LOCAL, device = "gemma-4-e2b")))
        val again = read(File(path))
        assertEquals("gemma-4-e2b", again.modelOf(again.task(LectureTask.LIVE_NOTES)))
    }

    @Test
    fun theGemmaModelsOfOllamaAreTheOnesOfTheCatalog() {
        assertEquals("gemma-4-e2b", AssistantSettingsStore.deviceModelOfOllama("gemma4:e2b"))
        assertEquals("gemma-4-e4b", AssistantSettingsStore.deviceModelOfOllama(" Gemma4:E4B "))
        assertEquals("gemma-4-12b", AssistantSettingsStore.deviceModelOfOllama("gemma4:12b-it-qat"))
        assertEquals(null, AssistantSettingsStore.deviceModelOfOllama("gemma4:26b"))
        assertEquals(null, AssistantSettingsStore.deviceModelOfOllama("qwen3.5:9b"))
        assertEquals(null, AssistantSettingsStore.deviceModelOfOllama(""))
    }
}
