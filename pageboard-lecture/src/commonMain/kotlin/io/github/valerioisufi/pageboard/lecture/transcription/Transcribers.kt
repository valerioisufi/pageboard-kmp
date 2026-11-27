package io.github.valerioisufi.pageboard.lecture.transcription

import io.github.valerioisufi.pageboard.lecture.AssistantSettings
import io.github.valerioisufi.pageboard.lecture.DeviceModels
import io.github.valerioisufi.pageboard.lecture.LectureTask

/**
 * Creates the transcribers of the lectures (GRASP Pure Fabrication), for the updates of a
 * recording and for a whole recording (an import, a lecture transcribed again): whisper.cpp where
 * it runs and has a model, else the model of the device that hears ([GemmaTranscriber], the model
 * of [LectureTask.TRANSCRIPTION] in the settings) where the runtime runs, else whisper.cpp, which
 * says why it cannot. The audio never leaves the device.
 *
 * @param whisper the speech recognition of whisper.cpp.
 * @param whisperAvailable whether whisper.cpp runs on this platform.
 * @param whisperModel the model whisper.cpp would use with the settings (empty: none downloaded).
 * @param device the models of the device, given by the application.
 */
internal class Transcribers(
    private val whisper: (AssistantSettings) -> Transcriber = { WhisperTranscriber.of(it) },
    private val whisperAvailable: Boolean = WhisperTranscriber.isAvailable,
    private val whisperModel: (AssistantSettings) -> String = { WhisperTranscriber.modelPath(it) },
    private val device: DeviceModels? = null
) {
    /** Whether this device can transcribe: whisper.cpp, or the runtime of the models of the device. */
    val canTranscribe: Boolean get() = whisperAvailable || device?.isAvailable == true

    /** The transcriber of the updates of a recording. */
    fun forUpdates(settings: AssistantSettings): Transcriber = of(settings)

    /** The transcriber of a whole recording, a chunk at a time. */
    fun forRecording(settings: AssistantSettings): Transcriber = of(settings)

    private fun of(settings: AssistantSettings): Transcriber {
        val device = device?.takeIf { it.isAvailable }
        if (device == null || (whisperAvailable && whisperModel(settings).isNotBlank())) return whisper(settings)
        val id = settings.task(LectureTask.TRANSCRIPTION).device
        return GemmaTranscriber(device.installed[id], device.loaded, modelName = device.spec(id)?.name ?: id)
    }
}
