@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package io.github.valerioisufi.pageboard.ml.litert

import io.github.valerioisufi.pageboard.ml.Accelerator
import io.github.valerioisufi.pageboard.ml.EmbedderOptions
import io.github.valerioisufi.pageboard.ml.GenerationPart
import io.github.valerioisufi.pageboard.ml.GenerationRequest
import io.github.valerioisufi.pageboard.ml.GeneratorOptions
import io.github.valerioisufi.pageboard.ml.InstalledModel
import io.github.valerioisufi.pageboard.ml.InstalledModels
import io.github.valerioisufi.pageboard.ml.ModelCatalog
import io.github.valerioisufi.pageboard.ml.ModelException
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.writeToFile
import platform.posix.getenv

/** LiteRT-LM through its C API on iOS (docs/plans/local-models.md, phase 7). */
class IosLiteRtRuntimeTest {
    private val runtime = LiteRtRuntime(cacheDirectory = NSTemporaryDirectory() + "litert-cache")

    @Test
    fun theFrameworkOfTheReleaseIsOpenedAndItsVersionAccepted() {
        // The tests find build/litertlm/CLiteRTLM.xcframework by their rpath
        assertTrue(runtime.isAvailable)
        assertTrue(runtime.supports(ModelCatalog.GEMMA_4_E2B))
        assertTrue(runtime.supports(ModelCatalog.EMBEDDING_GEMMA_2_TEXT))
    }

    @Test
    fun aFileThatIsNotAModelIsAModelException() = runTest {
        val path = NSTemporaryDirectory() + "pageboard-not-a-model.litertlm"
        NSString.create(string = "not a model").writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)
        val error = assertFailsWith<ModelException> { runtime.generator(InstalledModel(ModelCatalog.GEMMA_4_E2B, path), GeneratorOptions()) }
        assertTrue(error.message.orEmpty().isNotEmpty())
        assertFailsWith<ModelException> { runtime.embedder(InstalledModel(ModelCatalog.EMBEDDING_GEMMA_2_TEXT, path), EmbedderOptions()) }
    }

    @Test
    fun theMessagesAreWrittenAsTheKotlinApiOfLiteRtLmWritesThem() {
        val request = GenerationRequest(
            system = "Read",
            parts = listOf(GenerationPart.Text("Block 1:"), GenerationPart.Image(byteArrayOf(1, 2, 3)), GenerationPart.Audio(byteArrayOf(4))),
            jsonSchema = """{"type":"object"}"""
        )
        val message = Json.parseToJsonElement(messageJson(request)).jsonObject
        assertEquals("user", message["role"]!!.jsonPrimitive.content)
        val content = message["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("text", "image", "audio"), content.map { it["type"]!!.jsonPrimitive.content })
        assertEquals("Block 1:", content[0]["text"]!!.jsonPrimitive.content)
        assertEquals("AQID", content[1]["blob"]!!.jsonPrimitive.content)
        assertEquals("BA==", content[2]["blob"]!!.jsonPrimitive.content)
        // The schema asked in the instructions
        val system = Json.parseToJsonElement(systemJson(request)).jsonObject
        assertEquals("system", system["role"]!!.jsonPrimitive.content)
        val text = system["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(text.startsWith("Read") && """{"type":"object"}""" in text, text)
    }

    @Test
    fun theTextOfAnAnswerIsTakenOutOfItsJson() {
        assertEquals("Hello world", textOf("""{"role":"assistant","content":[{"type":"text","text":"Hello "},{"type":"text","text":"world"}]}"""))
        assertEquals("plain", textOf("""{"role":"assistant","content":"plain"}"""))
        assertEquals("not json", textOf("not json"))
    }

    /**
     * EmbeddingGemma 2 of `<bench>/models` (`-Ppageboard.bench=<bench>`) loaded in the simulator and
     * three embeddings computed: the question nearer to the sentence on its subject than to a recipe.
     */
    @Test
    fun embeddingGemmaRunsInTheSimulatorWithTheBench() = runTest {
        val bench = getenv("PAGEBOARD_BENCH")?.toKString() ?: return@runTest
        val model = InstalledModels(ModelCatalog.Default, "$bench/models")[ModelCatalog.EMBEDDING_GEMMA_2_TEXT] ?: return@runTest
        val embedder = runtime.embedder(model, EmbedderOptions())
        val (question, answer, recipe) = embedder.embed(
            listOf(
                "task: search result | query: che cos'è il rapporto incrementale",
                "title: none | text: La derivata è il limite del rapporto incrementale",
                "title: none | text: Per la carbonara servono uova, guanciale e pecorino"
            )
        )
        embedder.close()
        // Never the GPU of the simulator, whose Metal ends the process
        assertEquals(Accelerator.CPU, embedder.accelerator)
        assertEquals(model.spec.dimensions, question.size)
        assertTrue(cosine(question, answer) > cosine(question, recipe), "${cosine(question, answer)} against ${cosine(question, recipe)}")
        println("EmbeddingGemma 2 on the simulator (${embedder.accelerator}): ${cosine(question, answer)} against ${cosine(question, recipe)}")
    }

    /** Gemma 4 E2B of `<bench>/models` answering a short question in the simulator (on its processor). */
    @Test
    fun gemmaAnswersInTheSimulatorWithTheBench() = runTest(timeout = kotlin.time.Duration.parse("10m")) {
        val bench = getenv("PAGEBOARD_BENCH")?.toKString() ?: return@runTest
        val model = InstalledModels(ModelCatalog.Default, "$bench/models")[ModelCatalog.GEMMA_4_E2B] ?: return@runTest
        val generator = runtime.generator(model, GeneratorOptions(maxTokens = 4096))
        val answer = generator.generate(GenerationRequest("Answer in Italian, in one sentence.", listOf(GenerationPart.Text("Che cos'è la derivata di una funzione?")), maxOutputTokens = 128))
        generator.close()
        assertEquals(Accelerator.CPU, generator.accelerator)
        assertTrue(answer.isNotBlank() && !answer.trimStart().startsWith("{"), answer)
        println("Gemma 4 E2B on the simulator: $answer")
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        return dot / (sqrt(na) * sqrt(nb))
    }
}
