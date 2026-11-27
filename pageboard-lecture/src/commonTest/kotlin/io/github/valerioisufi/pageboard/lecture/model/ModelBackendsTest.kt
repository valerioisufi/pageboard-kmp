package io.github.valerioisufi.pageboard.lecture.model

import io.github.valerioisufi.pageboard.lecture.AssistantSettings
import io.github.valerioisufi.pageboard.lecture.LectureProblem
import io.github.valerioisufi.pageboard.lecture.LectureTask
import io.github.valerioisufi.pageboard.lecture.ModelProvider
import io.github.valerioisufi.pageboard.lecture.TaskModel
import io.github.valerioisufi.pageboard.lecture.gemini.GeminiClient
import io.github.valerioisufi.pageboard.lecture.gemini.GeminiException
import io.github.valerioisufi.pageboard.ml.Embedder
import io.github.valerioisufi.pageboard.ml.EmbedderOptions
import io.github.valerioisufi.pageboard.ml.Generator
import io.github.valerioisufi.pageboard.ml.GeneratorOptions
import io.github.valerioisufi.pageboard.ml.InstalledModel
import io.github.valerioisufi.pageboard.ml.InstalledModels
import io.github.valerioisufi.pageboard.ml.LoadedModels
import io.github.valerioisufi.pageboard.ml.ModelCatalog
import io.github.valerioisufi.pageboard.ml.ModelException
import io.github.valerioisufi.pageboard.ml.ModelRuntime
import io.github.valerioisufi.pageboard.ml.ModelSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class ModelBackendsTest {
    private val bodies = mutableListOf<String>()
    private var key = "key"
    private val engine = MockEngine { request ->
        bodies.add(request.body.toByteArray().decodeToString())
        respond(
            """{"candidates":[{"content":{"parts":[{"text":"An answer"}]}}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":3}}""",
            HttpStatusCode.OK,
            headersOf(HttpHeaders.ContentType, "application/json")
        )
    }
    private val device = DeviceBackend(InstalledModels(ModelCatalog.Default, "/nowhere"), LoadedModels(NoRuntime))
    private val backends = ModelBackends(GeminiBackend(GeminiClient(HttpClient(engine))) { key }, device)

    @Test
    fun theSettingsChooseTheBackendAndTheModelOfATask() {
        val settings = AssistantSettings()
            .withTask(LectureTask.LIVE_NOTES, TaskModel(ModelProvider.LOCAL, gemini = "gemini-x", device = "gemma-4-e4b"))
            .withTask(LectureTask.FINAL_REVIEW, TaskModel(ModelProvider.GEMINI, gemini = "gemini-y", device = "gemma-4-12b"))
        val live = backends.forTask(settings, LectureTask.LIVE_NOTES)
        assertSame(device, live.backend)
        assertEquals("gemma-4-e4b", live.model)
        val review = backends.forTask(settings, LectureTask.FINAL_REVIEW)
        assertSame(backends.gemini, review.backend)
        assertEquals("gemini-y", review.model)
        // The review claimed by another provider takes the model of that provider
        assertEquals("gemma-4-12b", backends.forReview(settings, ModelProvider.LOCAL).model)
        val bothLocal = settings.withTask(LectureTask.CATCH_UP, TaskModel(ModelProvider.LOCAL, device = "gemma-4-e4b"))
        assertEquals(mapOf(ModelProvider.LOCAL to setOf("gemma-4-e4b")), bothLocal.liveModels)
    }

    @Test
    fun whatDiffersByProviderIsAMemberOfItsBackend() {
        assertEquals(2, backends.gemini.limits.imagePages)
        assertEquals(1, device.limits.imagePages)
        assertEquals(6, backends.gemini.limits.handwritingBatch)
        assertEquals(3, device.limits.handwritingBatch)
        assertNotNull(backends.gemini.newPromptCache())
        assertNull(device.newPromptCache())
        assertNull(backends.gemini.unavailable())
        key = ""
        assertEquals(LectureProblem.MissingApiKey, backends.gemini.unavailable())
        assertNull(device.unavailable())
        assertEquals(true, backends.gemini.isRetryable(GeminiException(503, "busy")))
        assertEquals(false, backends.gemini.isRetryable(GeminiException(400, "bad")))
        assertNull(backends.gemini.isRetryable(ModelException("none")))
        assertEquals(false, device.isRetryable(ModelException("missing")))
        assertNull(device.isRetryable(IllegalArgumentException()))
    }

    @Test
    fun withoutTheModelsOfTheDeviceTheLocalRequestsSayTheyCannotBeAnswered() = runTest {
        val withoutDevice = ModelBackends(backends.gemini)
        val settings = AssistantSettings().withTask(LectureTask.LIVE_NOTES, TaskModel(ModelProvider.LOCAL, device = "gemma-4-e2b"))
        val live = withoutDevice.forTask(settings, LectureTask.LIVE_NOTES)
        assertSame(NoDeviceModels, live.backend)
        assertEquals("gemma-4-e2b", live.model)
        assertTrue(live.unavailable() is LectureProblem.LocalModelUnavailable)
        val prompt = ModelPrompt("Answer", listOf(PromptPart.Text("?")), schema = null, maxOutputTokens = 16, thinkingLevel = "low")
        val error = kotlin.runCatching { live.generate(prompt) }.exceptionOrNull()
        assertTrue(error is ModelException, "$error")
        assertEquals(false, NoDeviceModels.isRetryable(error))
        // The local requests of the device when it gives its models
        assertSame(device, backends.forTask(settings, LectureTask.LIVE_NOTES).backend)
    }

    private object NoRuntime : ModelRuntime {
        override fun supports(spec: ModelSpec): Boolean = false

        override suspend fun generator(model: InstalledModel, options: GeneratorOptions): Generator = throw ModelException("none")

        override suspend fun embedder(model: InstalledModel, options: EmbedderOptions): Embedder = throw ModelException("none")
    }

    @Test
    fun anAnswerWithoutASchemaIsText() = runTest {
        val prompt = ModelPrompt("Answer briefly", listOf(PromptPart.Text("What is a limit?")), schema = null, maxOutputTokens = 4096, thinkingLevel = "low")
        val answer = TaskBackend(backends.gemini, "gemini-x").generate(prompt)
        assertEquals("An answer", answer.text)
        assertEquals(10, answer.usage?.promptTokens)
        val body = bodies.single()
        assertFalse(body.contains("responseMimeType"), body)
        assertFalse(body.contains("responseJsonSchema"), body)
        assertTrue(body.contains("\"maxOutputTokens\":4096"), body)
        assertTrue(body.contains("Answer briefly"), body)
    }
}
