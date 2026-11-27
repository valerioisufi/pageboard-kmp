@file:OptIn(ExperimentalForeignApi::class)

package io.github.valerioisufi.pageboard.ml.litert

import io.github.valerioisufi.pageboard.ml.Accelerator
import io.github.valerioisufi.pageboard.ml.Embedder
import io.github.valerioisufi.pageboard.ml.EmbedderOptions
import io.github.valerioisufi.pageboard.ml.GenerationPart
import io.github.valerioisufi.pageboard.ml.GenerationRequest
import io.github.valerioisufi.pageboard.ml.Generator
import io.github.valerioisufi.pageboard.ml.GeneratorOptions
import io.github.valerioisufi.pageboard.ml.InstalledModel
import io.github.valerioisufi.pageboard.ml.ModelException
import kotlin.io.encoding.Base64
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import platform.Foundation.NSFileManager
import platform.posix.RTLD_LOCAL
import platform.posix.RTLD_NOW
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.getenv

/**
 * LiteRT-LM on iOS: its C API (`CLiteRTLM.framework` of the release, `native/litertlm`), which the
 * application embeds and this library does not link. It is opened at run time (`dlopen`), so an
 * application without it builds and runs, and finds [isAvailable][LiteRtRuntime.isAvailable] false.
 */
internal actual fun liteRtEngine(): LiteRtEngine? = iosEngine

private val iosEngine: LiteRtEngine? by lazy { CApi.load()?.let(::IosLiteRtEngine) }

/**
 * The functions of the C API of LiteRT-LM used here, found in the library at [handle]. Its major
 * version must be [MAJOR] and its minor at least [MINOR]: every function used here is in C API 1.0
 * (LiteRT-LM 0.19), and a minor version only adds functions.
 */
private class CApi private constructor(private val handle: COpaquePointer) {
    private fun <F : Function<*>> function(name: String): CPointer<CFunction<F>> =
        dlsym(handle, name)?.reinterpret() ?: throw ModelException("LiteRT-LM has no $name")

    // The values of the enums of the headers
    val statusOk = 0
    val logError = 4
    val activationFloat32 = 0
    val samplerTopP = 2
    val inputText = 0

    val lastError = function<() -> CPointer<ByteVar>?>("litert_lm_get_last_error_message")
    val setMinLogLevel = function<(Int) -> Int>("litert_lm_set_min_log_level")

    val engineSettingsCreate = function<(CPointer<ByteVar>?, CPointer<ByteVar>?, CPointer<ByteVar>?, CPointer<ByteVar>?, CPointer<COpaquePointerVar>?) -> Int>("litert_lm_engine_settings_create")
    val engineSettingsDelete = function<(COpaquePointer?) -> Unit>("litert_lm_engine_settings_delete")
    val engineSettingsSetMaxNumTokens = function<(COpaquePointer?, Int) -> Int>("litert_lm_engine_settings_set_max_num_tokens")
    val engineSettingsSetCacheDir = function<(COpaquePointer?, CPointer<ByteVar>?) -> Int>("litert_lm_engine_settings_set_cache_dir")
    val engineSettingsSetMaxVisionTokens = function<(COpaquePointer?, Int) -> Int>("litert_lm_engine_settings_set_max_vision_tokens_per_image")
    val engineSettingsSetActivationDataType = function<(COpaquePointer?, Int) -> Int>("litert_lm_engine_settings_set_activation_data_type")
    val engineCreate = function<(COpaquePointer?, CPointer<COpaquePointerVar>?) -> Int>("litert_lm_engine_create")
    val engineDelete = function<(COpaquePointer?) -> Unit>("litert_lm_engine_delete")

    val samplerCreate = function<(Int, CPointer<COpaquePointerVar>?) -> Int>("litert_lm_sampler_params_create")
    val samplerSetTopK = function<(COpaquePointer?, Int) -> Int>("litert_lm_sampler_params_set_top_k")
    val samplerSetTopP = function<(COpaquePointer?, Float) -> Int>("litert_lm_sampler_params_set_top_p")
    val samplerSetTemperature = function<(COpaquePointer?, Float) -> Int>("litert_lm_sampler_params_set_temperature")
    val samplerSetSeed = function<(COpaquePointer?, Int) -> Int>("litert_lm_sampler_params_set_seed")
    val samplerDelete = function<(COpaquePointer?) -> Unit>("litert_lm_sampler_params_delete")

    val sessionConfigCreate = function<(CPointer<COpaquePointerVar>?) -> Int>("litert_lm_session_config_create")
    val sessionConfigSetMaxOutputTokens = function<(COpaquePointer?, Int) -> Int>("litert_lm_session_config_set_max_output_tokens")
    val sessionConfigSetSampler = function<(COpaquePointer?, COpaquePointer?) -> Int>("litert_lm_session_config_set_sampler_params")
    val sessionConfigDelete = function<(COpaquePointer?) -> Unit>("litert_lm_session_config_delete")

    val thinkingCreate = function<(CPointer<COpaquePointerVar>?) -> Int>("litert_lm_thinking_config_create")
    val thinkingSetEnabled = function<(COpaquePointer?, Boolean) -> Int>("litert_lm_thinking_config_set_enable_thinking")
    val thinkingDelete = function<(COpaquePointer?) -> Unit>("litert_lm_thinking_config_delete")

    val conversationConfigCreate = function<(CPointer<COpaquePointerVar>?) -> Int>("litert_lm_conversation_config_create")
    val conversationConfigSetSession = function<(COpaquePointer?, COpaquePointer?) -> Int>("litert_lm_conversation_config_set_session_config")
    val conversationConfigSetSystem = function<(COpaquePointer?, CPointer<ByteVar>?) -> Int>("litert_lm_conversation_config_set_system_message")
    val conversationConfigSetThinking = function<(COpaquePointer?, COpaquePointer?) -> Int>("litert_lm_conversation_config_set_thinking_config")
    val conversationConfigDelete = function<(COpaquePointer?) -> Unit>("litert_lm_conversation_config_delete")
    val conversationCreate = function<(COpaquePointer?, COpaquePointer?, CPointer<COpaquePointerVar>?) -> Int>("litert_lm_conversation_create")
    val conversationDelete = function<(COpaquePointer?) -> Unit>("litert_lm_conversation_delete")
    val conversationCancel = function<(COpaquePointer?) -> Int>("litert_lm_conversation_cancel_process")
    val optionalArgsCreate = function<(CPointer<COpaquePointerVar>?) -> Int>("litert_lm_conversation_optional_args_create")
    val optionalArgsSetVisualTokens = function<(COpaquePointer?, Int) -> Int>("litert_lm_conversation_optional_args_set_visual_token_budget")
    val optionalArgsSetMaxOutputTokens = function<(COpaquePointer?, Int) -> Int>("litert_lm_conversation_optional_args_set_max_output_tokens")
    val optionalArgsDelete = function<(COpaquePointer?) -> Unit>("litert_lm_conversation_optional_args_delete")
    val sendMessage = function<(COpaquePointer?, CPointer<ByteVar>?, CPointer<ByteVar>?, COpaquePointer?, CPointer<COpaquePointerVar>?) -> Int>("litert_lm_conversation_send_message")
    val responseGetString = function<(COpaquePointer?, CPointer<CPointerVar<ByteVar>>?) -> Int>("litert_lm_json_response_get_string")
    val responseDelete = function<(COpaquePointer?) -> Unit>("litert_lm_json_response_delete")

    val embeddingSettingsCreate = function<(CPointer<ByteVar>?, CPointer<ByteVar>?, CPointer<ByteVar>?, CPointer<ByteVar>?, CPointer<COpaquePointerVar>?) -> Int>("litert_lm_embedding_engine_settings_create")
    val embeddingSettingsDelete = function<(COpaquePointer?) -> Unit>("litert_lm_embedding_engine_settings_delete")
    val embeddingEngineCreate = function<(COpaquePointer?, CPointer<COpaquePointerVar>?) -> Int>("litert_lm_embedding_engine_create")
    val embeddingEngineDelete = function<(COpaquePointer?) -> Unit>("litert_lm_embedding_engine_delete")
    val embeddingOptionsCreate = function<(CPointer<COpaquePointerVar>?) -> Int>("litert_lm_embedding_options_create")
    val embeddingOptionsSetNormalize = function<(COpaquePointer?, Boolean) -> Int>("litert_lm_embedding_options_set_normalize")
    val embeddingOptionsSetOutputSize = function<(COpaquePointer?, Int) -> Int>("litert_lm_embedding_options_set_output_size")
    val embeddingOptionsDelete = function<(COpaquePointer?) -> Unit>("litert_lm_embedding_options_delete")
    val inputDataCreate = function<(Int, COpaquePointer?, ULong, CPointer<COpaquePointerVar>?) -> Int>("litert_lm_input_data_create")
    val inputDataDelete = function<(COpaquePointer?) -> Unit>("litert_lm_input_data_delete")
    val computeEmbedding = function<(COpaquePointer?, CPointer<COpaquePointerVar>?, ULong, COpaquePointer?, CPointer<COpaquePointerVar>?) -> Int>("litert_lm_embedding_engine_compute_embedding")
    val embeddingResponseSize = function<(COpaquePointer?, CPointer<ULongVar>?) -> Int>("litert_lm_embedding_response_get_size")
    val embeddingResponseValues = function<(COpaquePointer?, CPointer<CPointerVar<FloatVar>>?) -> Int>("litert_lm_embedding_response_get_values")
    val embeddingResponseDelete = function<(COpaquePointer?) -> Unit>("litert_lm_embedding_response_delete")

    /** The last error of this thread, after [status], as a [ModelException] about [what]. */
    fun failure(what: String, status: Int): ModelException {
        val message = lastError()?.toKString()?.takeIf { it.isNotBlank() } ?: "status $status"
        return ModelException("$what: $message")
    }

    /** Calls [call]; a status other than OK is a [ModelException] about [what]. */
    inline fun check(what: String, call: () -> Int) {
        val status = call()
        if (status != statusOk) throw failure(what, status)
    }

    companion object {
        const val MAJOR = 1
        const val MINOR = 0
        private const val FRAMEWORK = "CLiteRTLM.framework/CLiteRTLM"

        /**
         * The C API of the framework the application embeds (its `Frameworks`), or of the one at
         * `PAGEBOARD_LITERTLM_FRAMEWORK` (the tests); `null` when there is none, or it is of
         * another version.
         */
        fun load(): CApi? {
            val candidates = listOfNotNull(getenv("PAGEBOARD_LITERTLM_FRAMEWORK")?.toKString(), "@rpath/$FRAMEWORK")
            val handle = candidates.firstNotNullOfOrNull { path ->
                if (!path.startsWith("@") && !NSFileManager.defaultManager.fileExistsAtPath(path)) null else dlopen(path, RTLD_NOW or RTLD_LOCAL)
            } ?: return null
            val version = dlsym(handle, "litert_lm_get_api_version")?.reinterpret<CFunction<(CPointer<IntVar>?, CPointer<IntVar>?, CPointer<IntVar>?) -> Int>>()
                ?: return null
            val compatible = memScoped {
                val major = alloc<IntVar>()
                val minor = alloc<IntVar>()
                val patch = alloc<IntVar>()
                version(major.ptr, minor.ptr, patch.ptr) == 0 && major.value == MAJOR && minor.value >= MINOR
            }
            if (!compatible) return null
            return try {
                CApi(handle).also { it.setMinLogLevel(it.logError) }
            } catch (_: ModelException) {
                null
            }
        }
    }
}

/** LiteRT-LM of the C API: the generation and the embeddings, on the GPU (Metal) first. */
private class IosLiteRtEngine(private val api: CApi) : LiteRtEngine {
    override suspend fun generator(model: InstalledModel, options: GeneratorOptions, cacheDirectory: String?): Generator =
        withContext(Dispatchers.IO) {
            // At most what the file allows: a larger budget fails the load
            val most = model.spec.maxImageTokens
            val imageTokens = if (most > 0 && options.imageTokens > most) most else options.imageTokens
            val (engine, accelerator) = load(options.accelerator) { backend -> createEngine(model, options, backend, imageTokens, cacheDirectory) }
            IosGenerator(api, model, engine, accelerator, imageTokens)
        }

    override suspend fun embedder(model: InstalledModel, options: EmbedderOptions, cacheDirectory: String?): Embedder =
        withContext(Dispatchers.IO) {
            val (engine, accelerator) = load(options.accelerator) { backend -> createEmbedding(model, backend) }
            val dimensions = options.dimensions.takeIf { it > 0 } ?: model.spec.dimensions
            IosEmbedder(api, model, engine, accelerator, dimensions, outputSize = options.dimensions.takeIf { it > 0 })
        }

    private fun createEngine(model: InstalledModel, options: GeneratorOptions, backend: String, imageTokens: Int, cacheDirectory: String?): COpaquePointer = memScoped {
        val settings = alloc<COpaquePointerVar>()
        api.check("${model.spec.name} cannot be loaded") {
            api.engineSettingsCreate(
                model.path.cstr.ptr,
                backend.cstr.ptr,
                if (options.images) backend.cstr.ptr else null,
                if (options.audio) backend.cstr.ptr else null,
                settings.ptr
            )
        }
        try {
            api.check("${model.spec.name} cannot be loaded") { api.engineSettingsSetMaxNumTokens(settings.value, options.maxTokens) }
            if (imageTokens > 0) api.check("${model.spec.name} cannot be loaded") { api.engineSettingsSetMaxVisionTokens(settings.value, imageTokens) }
            // In 32 bits on the GPU, whose 16 bits spoil the long answers of E2B and E4B (phase 2)
            if (backend == GPU) api.check("${model.spec.name} cannot be loaded") { api.engineSettingsSetActivationDataType(settings.value, api.activationFloat32) }
            cache(cacheDirectory, model)?.let { directory -> api.check("${model.spec.name} cannot be loaded") { api.engineSettingsSetCacheDir(settings.value, directory.cstr.ptr) } }
            val engine = alloc<COpaquePointerVar>()
            api.check("${model.spec.name} cannot be loaded") { api.engineCreate(settings.value, engine.ptr) }
            engine.value ?: throw ModelException("${model.spec.name} cannot be loaded")
        } finally {
            api.engineSettingsDelete(settings.value)
        }
    }

    private fun createEmbedding(model: InstalledModel, backend: String): COpaquePointer = memScoped {
        val settings = alloc<COpaquePointerVar>()
        api.check("${model.spec.name} cannot be loaded") { api.embeddingSettingsCreate(model.path.cstr.ptr, backend.cstr.ptr, null, null, settings.ptr) }
        try {
            val engine = alloc<COpaquePointerVar>()
            api.check("${model.spec.name} cannot be loaded") { api.embeddingEngineCreate(settings.value, engine.ptr) }
            engine.value ?: throw ModelException("${model.spec.name} cannot be loaded")
        } finally {
            api.embeddingSettingsDelete(settings.value)
        }
    }

    /**
     * Where LiteRT-LM caches the weights of [model]: [directory] (created), or [NO_CACHE] when its
     * disk lacks the room (LiteRT-LM aborts the process when a write of it fails).
     */
    private fun cache(directory: String?, model: InstalledModel): String? {
        if (directory == null) return null
        val files = NSFileManager.defaultManager
        files.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
        val free = (files.attributesOfFileSystemForPath(directory, error = null)?.get("NSFileSystemFreeSize") as? Number)?.toLong() ?: return directory
        val size = (files.attributesOfItemAtPath(model.path, error = null)?.get("NSFileSize") as? Number)?.toLong() ?: 0L
        return if (free < size + CACHE_MARGIN) NO_CACHE else directory
    }

    /**
     * Loads on the GPU when asked and when it can be used, on the processor otherwise. Never on the
     * GPU of the simulator: LiteRT-LM on its Metal ends the process (a segmentation fault, found by
     * the bench of `IosLiteRtRuntimeTest`), which no exception can catch.
     */
    private fun <T> load(accelerator: Accelerator, open: (String) -> T): Pair<T, Accelerator> {
        if (accelerator == Accelerator.GPU && !isSimulator) {
            try {
                return open(GPU) to Accelerator.GPU
            } catch (_: ModelException) {
                // No GPU LiteRT-LM can use: the processor
            }
        }
        return open(CPU) to Accelerator.CPU
    }

    private companion object {
        const val GPU = "gpu"
        const val CPU = "cpu"

        /** Whether this runs in the iOS simulator (which sets the name of its device in the environment). */
        val isSimulator: Boolean = getenv("SIMULATOR_DEVICE_NAME") != null || getenv("SIMULATOR_UDID") != null
    }
}

/** A Gemma model of the C API: one conversation per request, deleted with it. */
private class IosGenerator(
    private val api: CApi,
    override val model: InstalledModel,
    private val engine: COpaquePointer,
    override val accelerator: Accelerator,
    private val imageTokens: Int
) : Generator {
    /** The engine answers one conversation at a time. */
    private val mutex = Mutex()

    override suspend fun generate(request: GenerationRequest, onProgress: (Int) -> Unit): String = mutex.withLock {
        withContext(Dispatchers.IO) {
            val answer = memScoped {
                val conversation = alloc<COpaquePointerVar>()
                val config = alloc<COpaquePointerVar>()
                val session = alloc<COpaquePointerVar>()
                val sampler = alloc<COpaquePointerVar>()
                val thinking = alloc<COpaquePointerVar>()
                val args = alloc<COpaquePointerVar>()
                val response = alloc<COpaquePointerVar>()
                val what = "${model.spec.name} cannot answer"
                try {
                    api.check(what) { api.samplerCreate(api.samplerTopP, sampler.ptr) }
                    api.check(what) { api.samplerSetTopK(sampler.value, TOP_K) }
                    api.check(what) { api.samplerSetTopP(sampler.value, TOP_P) }
                    api.check(what) { api.samplerSetTemperature(sampler.value, request.temperature) }
                    api.check(what) { api.samplerSetSeed(sampler.value, 0) }
                    api.check(what) { api.sessionConfigCreate(session.ptr) }
                    api.check(what) { api.sessionConfigSetMaxOutputTokens(session.value, request.maxOutputTokens) }
                    api.check(what) { api.sessionConfigSetSampler(session.value, sampler.value) }
                    api.check(what) { api.thinkingCreate(thinking.ptr) }
                    api.check(what) { api.thinkingSetEnabled(thinking.value, false) }
                    api.check(what) { api.conversationConfigCreate(config.ptr) }
                    api.check(what) { api.conversationConfigSetSession(config.value, session.value) }
                    api.check(what) { api.conversationConfigSetThinking(config.value, thinking.value) }
                    api.check(what) { api.conversationConfigSetSystem(config.value, systemJson(request).cstr.ptr) }
                    api.check(what) { api.conversationCreate(engine, config.value, conversation.ptr) }
                    api.check(what) { api.optionalArgsCreate(args.ptr) }
                    api.check(what) { api.optionalArgsSetMaxOutputTokens(args.value, request.maxOutputTokens) }
                    if (imageTokens > 0) api.check(what) { api.optionalArgsSetVisualTokens(args.value, imageTokens) }
                    // Blocking: the whole answer at once
                    api.check(what) { api.sendMessage(conversation.value, messageJson(request).cstr.ptr, null, args.value, response.ptr) }
                    val json = alloc<CPointerVar<ByteVar>>()
                    api.check(what) { api.responseGetString(response.value, json.ptr) }
                    json.value?.toKString().orEmpty()
                } finally {
                    response.value?.let { api.responseDelete(it) }
                    args.value?.let { api.optionalArgsDelete(it) }
                    conversation.value?.let { api.conversationDelete(it) }
                    config.value?.let { api.conversationConfigDelete(it) }
                    thinking.value?.let { api.thinkingDelete(it) }
                    session.value?.let { api.sessionConfigDelete(it) }
                    sampler.value?.let { api.samplerDelete(it) }
                }
            }
            onProgress(1)
            textOf(answer)
        }
    }

    override fun close() {
        api.engineDelete(engine)
    }

    companion object {
        const val TOP_K = 40
        const val TOP_P = 0.95f
    }
}

/** EmbeddingGemma of the C API. */
private class IosEmbedder(
    private val api: CApi,
    override val model: InstalledModel,
    private val engine: COpaquePointer,
    override val accelerator: Accelerator,
    override val dimensions: Int,
    private val outputSize: Int?
) : Embedder {
    private val mutex = Mutex()

    override suspend fun embed(texts: List<String>): List<FloatArray> = mutex.withLock {
        withContext(Dispatchers.IO) { texts.map(::embedOne) }
    }

    private fun embedOne(text: String): FloatArray = memScoped {
        val what = "${model.spec.name} cannot compute the embeddings"
        val options = alloc<COpaquePointerVar>()
        val input = alloc<COpaquePointerVar>()
        val response = alloc<COpaquePointerVar>()
        try {
            api.check(what) { api.embeddingOptionsCreate(options.ptr) }
            api.check(what) { api.embeddingOptionsSetNormalize(options.value, true) }
            outputSize?.let { size -> api.check(what) { api.embeddingOptionsSetOutputSize(options.value, size) } }
            val bytes = text.encodeToByteArray()
            bytes.usePinned { pinned ->
                val data = if (bytes.isEmpty()) null else pinned.addressOf(0)
                api.check(what) { api.inputDataCreate(api.inputText, data, bytes.size.toULong(), input.ptr) }
            }
            val inputs = allocArrayOf(input.value)
            api.check(what) { api.computeEmbedding(engine, inputs, 1u, options.value, response.ptr) }
            val size = alloc<ULongVar>()
            val values = alloc<CPointerVar<FloatVar>>()
            api.check(what) { api.embeddingResponseSize(response.value, size.ptr) }
            api.check(what) { api.embeddingResponseValues(response.value, values.ptr) }
            val pointer = values.value ?: throw ModelException("$what: no values")
            FloatArray(size.value.toInt()) { pointer[it] }
        } finally {
            response.value?.let { api.embeddingResponseDelete(it) }
            input.value?.let { api.inputDataDelete(it) }
            options.value?.let { api.embeddingOptionsDelete(it) }
        }
    }

    override fun close() {
        api.embeddingEngineDelete(engine)
    }
}

/**
 * The system message of [request], as the Kotlin API of LiteRT-LM writes it. A schema is asked
 * in the instructions: the C API is not given a constraint (the schema enforced spoils E2B and
 * E4B, phase 2, and the assistant asks it in the instructions anyway).
 */
internal fun systemJson(request: GenerationRequest): String {
    val schema = request.jsonSchema
    val system = if (schema == null) request.system else
        "${request.system}\n\nAnswer only with a JSON object that follows this JSON Schema (write the object, not the schema), without other text:\n$schema"
    return buildJsonObject {
        put("role", "system")
        putJsonArray("content") { addJsonObject { put("type", "text"); put("text", system) } }
    }.toString()
}

/** The message of [request]: its text, its images and its audio, as the Kotlin API of LiteRT-LM writes them. */
internal fun messageJson(request: GenerationRequest): String = buildJsonObject {
    put("role", "user")
    put("content", buildJsonArray {
        for (part in request.parts) {
            when (part) {
                is GenerationPart.Text -> addJsonObject { put("type", "text"); put("text", part.text) }
                is GenerationPart.Image -> addJsonObject { put("type", "image"); put("blob", Base64.encode(part.bytes)) }
                is GenerationPart.Audio -> addJsonObject { put("type", "audio"); put("blob", Base64.encode(part.wav)) }
            }
        }
    })
}.toString()

/** The text of an answer of the C API (`{"role": "assistant", "content": [{"type": "text", "text": ...}]}`). */
internal fun textOf(answer: String): String {
    val element = try {
        Json.parseToJsonElement(answer)
    } catch (_: Exception) {
        return answer
    }
    val content = (element as? JsonObject)?.get("content") ?: return answer
    return when (content) {
        is JsonPrimitive -> content.contentOrNull.orEmpty()
        is JsonArray -> content.joinToString("") { item ->
            val part = item as? JsonObject ?: return@joinToString ""
            if (part["type"]?.jsonPrimitive?.contentOrNull == "text") part["text"]?.jsonPrimitive?.contentOrNull.orEmpty() else ""
        }
        else -> answer
    }
}
