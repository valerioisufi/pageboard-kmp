package io.github.valerioisufi.pageboard.lecture

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import io.github.valerioisufi.pageboard.lecture.gemini.GeminiClient
import io.github.valerioisufi.pageboard.lecture.transcription.EncoderArchive
import io.github.valerioisufi.pageboard.lecture.transcription.WhisperEngine
import io.github.valerioisufi.pageboard.lecture.transcription.WhisperTranscriber
import io.github.valerioisufi.pageboard.lecture.transcription.encoderArchive
import io.github.valerioisufi.pageboard.lecture.transcription.whisperEngine
import io.github.valerioisufi.pageboard.ml.downloadVerified
import io.ktor.client.HttpClient
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * A speech recognition model of whisper.cpp offered by the settings (from huggingface.co/ggerganov/whisper.cpp),
 * and its encoder compiled for Core ML, which whisper.cpp runs on the Neural Engine of a Mac when it lies next to
 * the model (docs/plans/transcription-queue.md, "The encoder on the Neural Engine").
 *
 * @property encoderSizeBytes the size of the zip of the encoder.
 */
public enum class WhisperModel(
    public val fileName: String,
    public val sizeBytes: Long,
    internal val sha256: String,
    public val encoderSizeBytes: Long,
    internal val encoderSha256: String
) {
    /** Accurate and light: the default. */
    LARGE_V3_TURBO_Q5("ggml-large-v3-turbo-q5_0.bin", 574_041_195, "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2", 1_173_393_014, LARGE_V3_TURBO_ENCODER_SHA256),
    LARGE_V3_TURBO("ggml-large-v3-turbo.bin", 1_624_555_275, "1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69", 1_173_393_014, LARGE_V3_TURBO_ENCODER_SHA256),
    SMALL("ggml-small.bin", 487_601_967, "1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b", 163_083_239, "de43fb9fed471e95c19e60ae67575c2bf09e8fb607016da171b06ddad313988b"),
    BASE("ggml-base.bin", 147_951_465, "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe", 37_922_638, "7e6ab77041942572f239b5b602f8aaa1c3ed29d73e3d8f20abea03a773541089");

    public val label: String get() = fileName.removePrefix("ggml-").removeSuffix(".bin")
    public val url: String get() = "$MODELS_URL/$fileName"

    /**
     * The directory of the encoder next to the model, named as whisper.cpp looks for it: the name of the
     * model without its quantization (`-q5_0`), so the two turbo models share one.
     */
    public val encoderFileName: String get() = fileName.removeSuffix(".bin").replace(QUANTIZATION, "") + "-encoder.mlmodelc"
    internal val encoderUrl: String get() = "$MODELS_URL/$encoderFileName.zip"
}

/** The models of whisper.cpp at a fixed revision of their repository, so that their SHA-256 hold (2026-11-27). */
private const val MODELS_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1"
private const val LARGE_V3_TURBO_ENCODER_SHA256 = "84bedfe895bd7b5de6e8e89a0803dfc5addf8c0c5bc4c937451716bf7cf7988a"
private val QUANTIZATION = Regex("-q\\d_\\d$")

/**
 * The speech recognition models of whisper.cpp on this computer, for the settings of the
 * assistant (downloaded into [modelsDirectory], with their encoders for the Neural Engine). The
 * downloads go on when the settings are closed.
 *
 * Every observable property is Compose state, updated on [stateContext].
 */
public class LocalModels internal constructor(
    private val httpClient: HttpClient = GeminiClient.defaultHttpClient(),
    internal val modelsDirectory: String = WhisperTranscriber.modelsDirectory(),
    private val stateContext: CoroutineContext = Dispatchers.Main,
    private val encoderArchive: EncoderArchive? = encoderArchive(),
    private val whisperEngine: WhisperEngine? = whisperEngine(),
    private val whisperFile: (WhisperModel) -> ExpectedFile = { ExpectedFile(it.sizeBytes, it.sha256) },
    private val encoderFile: (WhisperModel) -> ExpectedFile = { ExpectedFile(it.encoderSizeBytes, it.encoderSha256) }
) {
    /** The size and the SHA-256 a file downloaded must have. */
    internal class ExpectedFile(val sizeBytes: Long, val sha256: String)

    /** Downloads in progress (the whisper models and their encoders), by name: progress 0..1, or -1 when unknown. */
    public val downloads: SnapshotStateMap<String, Float> = mutableStateMapOf()

    /** The last download that failed, and why. */
    public var downloadError: Pair<String, String>? by mutableStateOf<Pair<String, String>?>(null)
        private set

    /** The whisper models downloaded. */
    public var whisperModels: Set<WhisperModel> by mutableStateOf<Set<WhisperModel>>(emptySet())
        private set

    /**
     * Whether whisper.cpp runs the encoder of its models on the Neural Engine here, when the encoder is
     * downloaded ([downloadEncoder]): on a Mac with Apple Silicon. There the window stays smooth while a
     * lecture is transcribed, and the transcription is a little faster.
     */
    public val usesNeuralEngine: Boolean get() = encoderArchive != null

    /** The models whose encoder for the Neural Engine is downloaded. */
    public var encoders: Set<WhisperModel> by mutableStateOf<Set<WhisperModel>>(emptySet())
        private set

    /**
     * The encoders being prepared, by [WhisperModel.encoderFileName]: once downloaded, Core ML compiles one
     * for the Neural Engine (half a minute) at the first load of its model, done right after the download.
     */
    public val preparing: SnapshotStateList<String> = mutableStateListOf<String>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Whether whisper.cpp runs on this device (the desktop). */
    public val canTranscribe: Boolean get() = WhisperTranscriber.isAvailable

    /** Checks the whisper models and the encoders downloaded. */
    public fun refresh() {
        scope.launch {
            val whisper = WhisperModel.entries.filter { SystemFileSystem.exists(Path(whisperPath(it))) }.toSet()
            val encoded = WhisperModel.entries.filter { SystemFileSystem.metadataOrNull(Path(encoderPath(it)))?.isDirectory == true }.toSet()
            withContext(stateContext) {
                whisperModels = whisper
                encoders = encoded
            }
        }
    }

    /** The file of [model] in [modelsDirectory]. */
    public fun whisperPath(model: WhisperModel): String = "$modelsDirectory/${model.fileName}"

    /**
     * Downloads [model] into [modelsDirectory] (a `.part` file, resumed when interrupted, renamed when
     * complete and matching its SHA-256), and then its encoder
     * where it runs on the Neural Engine ([usesNeuralEngine]) and is not downloaded yet.
     */
    public fun downloadWhisper(model: WhisperModel) {
        val name = model.fileName
        if (name in downloads) return
        downloads[name] = 0f
        downloadError = null
        scope.launch {
            val downloaded = try {
                download(model.url, whisperPath(model), whisperFile(model)) { progress ->
                    scope.launch(stateContext) { if (name in downloads) downloads[name] = progress }
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(stateContext) { downloadError = name to (e.message ?: e::class.simpleName.orEmpty()) }
                false
            }
            withContext(stateContext) {
                downloads.remove(name)
                if (downloaded && usesNeuralEngine && !isEncoderDownloaded(model)) downloadEncoder(model)
            }
            refresh()
        }
    }

    /** The directory of the encoder of [model] in [modelsDirectory], where whisper.cpp looks for it. */
    public fun encoderPath(model: WhisperModel): String = "$modelsDirectory/${model.encoderFileName}"

    private fun isEncoderDownloaded(model: WhisperModel) = SystemFileSystem.metadataOrNull(Path(encoderPath(model)))?.isDirectory == true

    /**
     * Downloads the encoder of [model] for the Neural Engine, where there is one ([usesNeuralEngine]): its zip,
     * checked against the SHA-256 known for it, extracted next to the model and deleted; then, if the model is
     * downloaded, the model loaded once, so that Core ML compiles the encoder now and not at the first lecture
     * ([preparing]). In [downloads] and [downloadError] by [WhisperModel.encoderFileName].
     */
    public fun downloadEncoder(model: WhisperModel) {
        val archive = encoderArchive ?: return
        val name = model.encoderFileName
        if (name in downloads || name in preparing) return
        downloads[name] = 0f
        downloadError = null
        scope.launch {
            val zip = "$modelsDirectory/$name.zip"
            val downloaded = try {
                download(model.encoderUrl, zip, encoderFile(model)) { progress ->
                    scope.launch(stateContext) { if (name in downloads) downloads[name] = progress }
                }
                withContext(Dispatchers.IO) {
                    try {
                        // A native library loads what is extracted: only the zip published for this model is opened
                        if (archive.sha256(zip) != encoderFile(model).sha256) throw IllegalStateException("the encoder downloaded is not the one expected")
                        archive.extract(zip, modelsDirectory, name, maxBytes = model.encoderSizeBytes * MAX_ENCODER_EXPANSION)
                    } finally {
                        SystemFileSystem.delete(Path(zip), mustExist = false)
                    }
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(stateContext) { downloadError = name to (e.message ?: e::class.simpleName.orEmpty()) }
                false
            }
            withContext(stateContext) {
                downloads.remove(name)
                if (downloaded) preparing += name
            }
            refresh()
            if (downloaded) {
                try {
                    prepare(model)
                } finally {
                    withContext(NonCancellable + stateContext) { preparing -= name }
                }
            }
        }
    }

    /** Loads [model] once and frees it: Core ML compiles its encoder for the Neural Engine, and keeps it. */
    private suspend fun prepare(model: WhisperModel) = withContext(Dispatchers.IO) {
        val engine = whisperEngine ?: return@withContext
        val path = whisperPath(model)
        if (!SystemFileSystem.exists(Path(path))) return@withContext
        val handle = engine.load(path, useGpu = true)
        if (handle != 0L) engine.free(handle)
    }

    /** [url] into [target], resumed and verified against [expected] (see [downloadVerified]). */
    private suspend fun download(url: String, target: String, expected: ExpectedFile, onProgress: (Float) -> Unit) =
        downloadVerified(httpClient, url, target, expected.sizeBytes, expected.sha256, name = Path(target).name) { written ->
            onProgress(written.toFloat() / expected.sizeBytes)
        }

    private companion object {
        /** How many times its zip an encoder may take once extracted (1.09 for large-v3-turbo). */
        const val MAX_ENCODER_EXPANSION = 2
    }
}
