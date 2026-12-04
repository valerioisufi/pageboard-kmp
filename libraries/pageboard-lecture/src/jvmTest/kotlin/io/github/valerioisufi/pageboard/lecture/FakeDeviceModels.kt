package io.github.valerioisufi.pageboard.lecture

import io.github.valerioisufi.pageboard.lecture.model.DeviceBackend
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
import io.github.valerioisufi.pageboard.ml.ModelException
import io.github.valerioisufi.pageboard.ml.ModelRuntime
import io.github.valerioisufi.pageboard.ml.ModelSpec
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.io.encoding.Base64

/**
 * The models of the device in the tests: the models of the catalog "downloaded" (files of a few
 * bytes, in a directory of their own), answered by [answer] (the id of the model and the request as
 * text: its system, then its parts, an image as `[image <base64>]`). Every request is kept in
 * [requests] as that text, after `"model":"<id>"`; every model freed in [closed].
 */
internal class FakeDeviceModels(private val answer: (model: String, request: String) -> String) {
    private val directory: File = Files.createTempDirectory("device-models").toFile()
    private val catalog = ModelCatalog(
        ModelCatalog.Default.models.map { spec ->
            ModelSpec(spec.id, spec.name, spec.kind, spec.inputs, spec.fileName, spec.url, SIZE, spec.sha256, spec.memoryBytes, spec.dimensions, spec.maxImageTokens)
        }
    )
    val installed = InstalledModels(catalog, directory.path).apply {
        for (spec in catalog.models) {
            File(directory, "${spec.id}/${spec.fileName}").apply { parentFile.mkdirs() }.writeBytes(ByteArray(SIZE.toInt()))
        }
        refresh()
    }

    val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val closed: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val runtime = object : ModelRuntime {
        override fun supports(spec: ModelSpec): Boolean = true

        override suspend fun generator(model: InstalledModel, options: GeneratorOptions): Generator = object : Generator {
            override val model = model
            override val accelerator = Accelerator.CPU

            override suspend fun generate(request: GenerationRequest, onProgress: (Int) -> Unit): String {
                val text = buildString {
                    appendLine("\"model\":\"${model.spec.id}\"")
                    appendLine(request.system)
                    for (part in request.parts) {
                        when (part) {
                            is GenerationPart.Text -> appendLine(part.text)
                            is GenerationPart.Image -> appendLine("[image ${Base64.encode(part.bytes)}]")
                            is GenerationPart.Audio -> appendLine("[audio]")
                        }
                    }
                }
                requests.add(text)
                return answer(model.spec.id, text)
            }

            override fun close() {
                closed.add(model.spec.id)
            }
        }

        override suspend fun embedder(model: InstalledModel, options: EmbedderOptions): Embedder = throw ModelException("no embedder")
    }

    val loaded = LoadedModels(runtime)

    /** The backend of the device of a lecture. */
    val backend: DeviceBackend get() = DeviceBackend(installed, loaded)

    fun delete() {
        directory.deleteRecursively()
    }

    private companion object {
        const val SIZE = 4L
    }
}
