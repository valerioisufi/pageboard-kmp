package io.github.valerioisufi.pageboard.lecture

import io.github.valerioisufi.pageboard.lecture.transcription.WhisperTranscriber
import io.github.valerioisufi.pageboard.ml.InstalledModels
import io.github.valerioisufi.pageboard.ml.LoadedModels
import io.github.valerioisufi.pageboard.ml.ModelDownloads
import io.github.valerioisufi.pageboard.ml.ModelKind
import io.github.valerioisufi.pageboard.ml.ModelSpec

/**
 * The models of this device given by the application to its [LectureAssistant] (the same the
 * search uses): what is downloaded ([installed]), what is in memory ([loaded]), the downloads
 * ([downloads]). Without them, or when the runtime does not work here ([isAvailable] false), the
 * local requests go to Ollama.
 */
public class DeviceModels(
    public val installed: InstalledModels,
    public val loaded: LoadedModels,
    public val downloads: ModelDownloads,
    public val isAvailable: Boolean = true
) {
    /** The models of the catalog that answer the requests of the assistant (not the embeddings). */
    public val generators: List<ModelSpec> get() = installed.catalog.of(ModelKind.GENERATION)

    /** The model [id] of the catalog, if it is one. */
    public fun spec(id: String): ModelSpec? = installed.catalog[id]

}

/**
 * Whether this device recognizes the speech of the lectures: whisper.cpp built in, or the runtime
 * of the models of the device ([deviceModels], given by the application) running here. Given to
 * the [AssistantSettingsStore] of the application.
 */
public fun canTranscribeHere(deviceModels: DeviceModels?): Boolean = WhisperTranscriber.isAvailable || deviceModels?.isAvailable == true
