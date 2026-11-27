package io.github.valerioisufi.pageboard.lecture.transcription

import io.github.valerioisufi.pageboard.lecture.TranscriptSegment
import io.github.valerioisufi.pageboard.lecture.audio.LECTURE_SAMPLE_RATE
import io.github.valerioisufi.pageboard.lecture.audio.SpeechChunker
import io.github.valerioisufi.pageboard.lecture.audio.Wav
import io.github.valerioisufi.pageboard.lecture.audio.littleEndianToShorts
import io.github.valerioisufi.pageboard.ml.GenerationPart
import io.github.valerioisufi.pageboard.ml.GenerationRequest
import io.github.valerioisufi.pageboard.ml.GeneratorOptions
import io.github.valerioisufi.pageboard.ml.InstalledModel
import io.github.valerioisufi.pageboard.ml.LoadedModels
import io.github.valerioisufi.pageboard.ml.ModelException
import io.github.valerioisufi.pageboard.ml.ModelInput
import kotlinx.coroutines.CancellationException

/**
 * The speech recognized on the device by a model of the catalog that hears (Gemma 4 on LiteRT-LM,
 * see `docs/plans/local-models.md`, phase 6): the audio never leaves the device.
 *
 * Gemma 4 takes 30 seconds of audio at most and gives no times: a piece is cut into clips of
 * [clipSeconds] (aiming at a pause, [maxClipSeconds] at most), each one transcribed alone and
 * written as one segment timed by its clip. The vocabulary of the course ([SpeechHints]) goes in
 * the instructions. The model stays loaded between the pieces of a lecture, and is freed by
 * [close].
 *
 * @param model the model, `null` when the one of the settings is not downloaded (every piece then
 *   fails with a [TranscriptionException]).
 * @param modelName how the settings name the model, for the message of a model missing.
 */
internal class GemmaTranscriber(
    private val model: InstalledModel?,
    private val loaded: LoadedModels,
    private val modelName: String = model?.spec?.name.orEmpty(),
    private val clipSeconds: Int = CLIP_SECONDS,
    private val maxClipSeconds: Int = MAX_CLIP_SECONDS
) : Transcriber {
    override val pieceSeconds: Int get() = PIECE_SECONDS

    override suspend fun transcribe(wav: ByteArray, hints: SpeechHints): Transcription {
        val model = model ?: throw TranscriptionException("the speech model $modelName is not downloaded (see the settings)")
        if (ModelInput.AUDIO !in model.spec.inputs) throw TranscriptionException("${model.spec.name} does not take audio")
        val samples = wav.copyOfRange(Wav.HEADER_SIZE.coerceAtMost(wav.size), wav.size).littleEndianToShorts()
        val chunker = SpeechChunker(clipSeconds, maxClipSeconds, overlapSeconds = 0)
        val clips = chunker.push(samples) + listOfNotNull(chunker.cutNow(MIN_CLIP_SECONDS))
        val system = instructions(hints)
        val segments = clips.mapNotNull { clip ->
            val request = GenerationRequest(
                system,
                listOf(GenerationPart.Audio(Wav.encode(clip.samples))),
                maxOutputTokens = MAX_OUTPUT_TOKENS,
                temperature = 0f
            )
            val text = try {
                loaded.withGenerator(model, OPTIONS, KEEP_LOADED_MILLIS) { generator -> generator.generate(request) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelException) {
                throw TranscriptionException("${model.spec.name} could not transcribe the audio: ${e.message}", e)
            }
            spoken(text)?.let { TranscriptSegment(millis(clip.startSample), millis(clip.startSample + clip.samples.size), it) }
        }
        return Transcription(segments)
    }

    /** Frees the model (at the end of a lecture, or of a recording transcribed). */
    override suspend fun close() {
        model?.let { loaded.unload(it.spec.id) }
    }

    companion object {
        /** The length aimed at for a clip, cut at a pause: Gemma 4 takes 30 seconds at most. */
        const val CLIP_SECONDS = 25
        const val MAX_CLIP_SECONDS = 30

        /** Less than this at the end of a piece is not transcribed: no word fits. */
        private const val MIN_CLIP_SECONDS = 0.5f

        /** The pieces of a whole recording, each cut into clips. */
        private const val PIECE_SECONDS = 60

        /** About 100 words in 30 seconds of a lecture, a few tokens each. */
        private const val MAX_OUTPUT_TOKENS = 512

        /** A clip, the instructions and the answer: a context of 4k is plenty. */
        private val OPTIONS = GeneratorOptions(maxTokens = 4096, audio = true)

        /** Kept in memory between two pieces (a minute apart during a lecture), freed by [close]. */
        private const val KEEP_LOADED_MILLIS = 5 * 60_000L

        /** What a model writes for a clip without speech: nothing, dots, "[silence]", "(music)". */
        private val NO_SPEECH = Regex("""^[\s.…\-–—]*(\[[^\]]*]|\([^)]*\))?[\s.…\-–—]*$""")

        private fun millis(sample: Long): Long = sample * 1000 / LECTURE_SAMPLE_RATE

        /** The text of an answer, `null` when it holds no speech. */
        internal fun spoken(answer: String): String? {
            val text = answer.trim().removeSurrounding("\"").trim()
            return text.takeUnless { it.isEmpty() || NO_SPEECH.matches(it) }
        }

        /** The instructions of a clip: word for word, in the language spoken, with the words of the course. */
        internal fun instructions(hints: SpeechHints): String = buildString {
            append("Transcribe the speech of this audio clip of a university lecture, word for word")
            val language = languageName(hints.language)
            append(if (language != null) ", in $language" else ", in the language spoken")
            append(". Write only the words spoken, as plain text: no times, no speaker names, no comments, no translation. ")
            append("If nobody speaks, answer with nothing.")
            val vocabulary = hints.prompt.trim()
            if (vocabulary.isNotEmpty()) {
                append("\n\nThe course and the slides on screen, for the words and names that may be said: ")
                append(vocabulary)
            }
        }

        /** The name of the language of an ISO code, `null` for "auto" or one not known (left to the model). */
        internal fun languageName(code: String): String? = when (code.trim().lowercase()) {
            "it" -> "Italian"
            "en" -> "English"
            "fr" -> "French"
            "de" -> "German"
            "es" -> "Spanish"
            "pt" -> "Portuguese"
            "ja" -> "Japanese"
            "ko" -> "Korean"
            "zh" -> "Chinese"
            else -> null
        }
    }
}
