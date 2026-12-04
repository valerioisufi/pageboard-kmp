package io.github.valerioisufi.pageboard.lecture

import io.github.valerioisufi.pageboard.lecture.gemini.GeminiClient
import io.github.valerioisufi.pageboard.lecture.testing.FakeMicrophone
import io.github.valerioisufi.pageboard.lecture.testing.FakeNotebook
import io.github.valerioisufi.pageboard.lecture.testing.MemorySecrets
import io.github.valerioisufi.pageboard.model.DocumentAttachments
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A lecture recorded on a tablet (without the models) and shared with a computer, which
 * transcribes and reviews it: what each one does reaches the other ([LectureAttachments]), as the
 * synchronization would carry it ([meet]).
 */
@OptIn(DelicateCoroutinesApi::class)
class LectureSharingTest {
    private val directory: File = Files.createTempDirectory("lecture-sharing").toFile()
    private val stateContext = newSingleThreadContext("lecture-state")

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
        stateContext.close()
    }

    private val reviews = Collections.synchronizedList(mutableListOf<String>())
    private val engine = MockEngine { request ->
        if (!request.url.encodedPath.endsWith(":generateContent")) return@MockEngine respond("", HttpStatusCode.NotFound)
        reviews.add(request.body.toByteArray().decodeToString())
        val review = """{"notesMarkdown":"# Teorema ponte","missing":[
            {"kind":"THEOREM","title":"Teorema ponte","content":"Vale per ogni successione convergente","importance":3,"atSeconds":2},
            {"kind":"EXAM_HINT","title":"All'esame","content":"Dimostrare il teorema ponte","importance":3,"atSeconds":5}]}"""
        respond(geminiAnswer(review), HttpStatusCode.OK, jsonHeaders)
    }

    private val microphone = FakeMicrophone()

    private fun assistant(name: String, canGenerate: Boolean) = LectureAssistant(
        settingsStore = AssistantSettingsStore(File(directory, "$name-settings.json").absolutePath, MemorySecrets()).apply {
            update(
                settings.copy(apiKey = "test-key")
                    // Transcribed on this computer, reviewed online
                    .withTask(LectureTask.TRANSCRIPTION, TaskModel(provider = ModelProvider.LOCAL))
                    .withTask(LectureTask.FINAL_REVIEW, TaskModel(gemini = "test-model"))
            )
        },
        client = GeminiClient(HttpClient(engine)),
        captureFactory = { microphone },
        audioOutput = null,
        library = LectureLibrary(File(directory, name).absolutePath),
        stateContext = stateContext,
        whisper = { FakeTranscriber() },
        canGenerate = canGenerate
    ).also { devices += name to it }

    @Test
    fun aLectureRecordedOnATabletIsReviewedOnAComputerAndSharedBack() = runBlocking<Unit> {
        val tablet = assistant("tablet", canGenerate = false)
        val computer = assistant("computer", canGenerate = true)

        // Recorded on the tablet: seen on the computer while it is recorded, with its audio so far
        assertTrue(withContext(stateContext) { tablet.start("doc", "Analisi 1", FakeNotebook()) })
        val recorded = tablet.recorder!!.lecture
        microphone.speak(12.0, loud = true, random = Random(1))
        await("the page seen saved with its image on the tablet") { tablet.library.readRecord(recorded.directory)?.pages?.any { it.image != null } }
        val live = awaitMeeting("the lecture being recorded seen on the computer", tablet, computer) { computer.library.list("doc").singleOrNull() }
        assertTrue(live.activeElsewhere)
        assertEquals(tablet.library.deviceName, live.recordedElsewhere)
        val streamed = File(live.directory, "audio.opus").readBytes()
        assertTrue(streamed.isNotEmpty())
        assertContentEquals(streamed, File(recorded.directory, "audio.opus").readBytes().copyOf(streamed.size))
        // Offered to be followed live (asked first: the default)
        val liveOffer = await("the live lecture offered on the computer") { computer.generationOffers.firstOrNull() }
        assertTrue(liveOffer.live)
        // The notes of an hour, its transcript reviewed: never the audio
        assertEquals(130_000L + 20_000 + 3_600 * 4, liveOffer.estimatedTokens)
        withContext(stateContext) { computer.declineGeneration(liveOffer) }

        withContext(stateContext) { tablet.recorder!!.stop() }
        await("the recording over on the tablet") { recorded.status == LectureStatus.FINISHED }
        val audioLength = File(recorded.directory, "audio.opus").length()
        val summary = awaitMeeting("the whole audio on the computer", tablet, computer) {
            computer.library.list("doc").singleOrNull()?.takeIf { !it.activeElsewhere && File(it.directory, "audio.opus").length() == audioLength }
        }
        assertEquals(recorded.id, File(summary.directory).name)
        assertContentEquals(File(recorded.directory, "audio.opus").readBytes(), File(summary.directory, "audio.opus").readBytes())
        assertContentEquals(byteArrayOf(1, 2, 3), File(summary.directory, "pages/p11.jpg").readBytes())
        // Told: the lecture, its audio; offered to be transcribed and reviewed here, with its cost
        assertEquals(listOf(LectureArrival.Kind.LECTURE, LectureArrival.Kind.AUDIO), await("the lecture and its audio told on the computer") { computer.arrivals.toList().takeIf { it.size == 2 } }.map { it.kind })
        val offer = await("the generation offered on the computer") { computer.generationOffers.firstOrNull() }
        assertEquals(20_000L + 12 * 4, offer.estimatedTokens)
        withContext(stateContext) { computer.declineGeneration(offer) }

        // Transcribed and reviewed on the computer, with the pages seen on the tablet
        computer.refresh("doc")
        val lecture = await("the lecture shown on the computer") { computer.shownLecture("doc") }
        assertTrue(lecture.hasAudio)
        assertTrue(lecture.recordedElsewhere)
        assertTrue(withContext(stateContext) { computer.generate(lecture, ModelProvider.GEMINI) })
        await("the lecture transcribed and reviewed on the computer") { lecture.status == LectureStatus.FINISHED && lecture.reviewStatus == ReviewStatus.DONE && computer.importing == null }
        assertEquals("Il teorema ponte vale per ogni successione", lecture.transcript.single().text)
        assertTrue(reviews.single().contains("Slide 1 of PDF 1:\\nLimiti"), reviews.single())

        // The tablet shows what the computer wrote
        assertEquals("# Teorema ponte", awaitMeeting("the review on the tablet", tablet, computer) { recorded.finalReview })
        assertEquals(lecture.transcript.toList(), recorded.transcript.toList())
        assertEquals(listOf("Teorema ponte", "All'esame"), recorded.suggestions.map { it.title })
        assertEquals(LectureArrival.Kind.REVIEW, await("the review told on the tablet") { tablet.arrivals.lastOrNull() }.kind)
        // Each device counts its tokens; none writes the lecture now
        assertEquals(1, lecture.usage.requests)
        assertEquals(1, recorded.otherUsage.values.single().usage.requests)
        assertEquals(1, recorded.totalUsage.requests)
        assertNull(recorded.generation)

        // A note inserted on the tablet, the other one dismissed on the computer
        withContext(stateContext) {
            recorded.updateSuggestion(recorded.suggestions[0].id, SuggestionStatus.INSERTED)
            lecture.updateSuggestion(lecture.suggestions[1].id, SuggestionStatus.DISMISSED)
        }
        await("the note inserted saved on the tablet") { tablet.library.readRecord(recorded.directory)?.suggestions?.get(0)?.status == SuggestionStatus.INSERTED }
        await("the note dismissed saved on the computer") { computer.library.readRecord(lecture.directory)?.suggestions?.get(1)?.status == SuggestionStatus.DISMISSED }
        val both = listOf(SuggestionStatus.INSERTED, SuggestionStatus.DISMISSED)
        awaitMeeting("the statuses of the notes on both devices", tablet, computer) { listOf(recorded, lecture).all { shown -> shown.suggestions.map { it.status } == both } }
        for (shown in listOf(recorded, lecture)) {
            assertEquals(both, shown.suggestions.map { it.status })
        }

        // The course context written on the computer
        withContext(stateContext) { computer.editContext("doc", "Analisi 1: limiti e successioni") }
        awaitFile("the course context saved on the computer", File(computer.library.documentDirectory("doc"), "context.json"))
        assertEquals("Analisi 1: limiti e successioni", awaitMeeting("the course context on the tablet", tablet, computer) { tablet.contextOf("doc")?.text })

        // Deleted on the computer: on the tablet too
        withContext(stateContext) { computer.delete("doc", summary) }
        await("the lecture deleted on the computer") { !File(summary.directory).exists() }
        assertTrue(awaitMeeting("the lecture deleted on the tablet", tablet, computer) { !File(recorded.directory).exists() })
        assertNull(withContext(stateContext) { tablet.shownLecture("doc") })
        assertTrue(tablet.library.list("doc").isEmpty())
    }

    @Test
    fun aLectureRecordedOnATabletIsFollowedLiveOnAComputer() = runBlocking<Unit> {
        val tablet = assistant("tablet", canGenerate = false)
        val computer = assistant("computer", canGenerate = true)
        withContext(stateContext) { computer.settingsStore.update(computer.settingsStore.settings.copy(receivedLectures = ReceivedLectures.ALWAYS)) }

        // Recorded on the tablet, its audio reaching the computer as it is recorded
        assertTrue(withContext(stateContext) { tablet.start("doc", "Analisi 1", FakeNotebook()) })
        val recorded = tablet.recorder!!.lecture
        // A minute of speech, a pause (where the chunk is cut), then more
        microphone.speak(62.0, loud = true, random = Random(3))
        microphone.speak(2.0, loud = false, random = Random(3))
        microphone.speak(10.0, loud = true, random = Random(4))
        await("73 s recorded on the tablet") { recorded.elapsedMs >= 73_000 }
        await("the audio recorded so far told to the synchronization") { tablet.attachments.versions("doc").any { (key, version) -> key.endsWith("/audio") && version.removePrefix("a").toLong() >= File(recorded.directory, "audio.opus").length() - 4_000 } }

        // Followed on the computer: transcribed there while the tablet records, and shown on the tablet
        val followed = awaitMeeting("the lecture followed on the computer", tablet, computer) { computer.shownLecture("doc")?.takeIf { it.followedHere } }
        await("the transcript of the computer saved") { computer.library.readRecord(followed.directory)?.transcript?.isNotEmpty() }
        assertEquals(LectureStatus.RECORDING, followed.status)
        // The file written is told to the synchronization a moment later: they meet until it arrives
        awaitMeeting("the transcript of the computer on the tablet", tablet, computer) { recorded.transcript.isNotEmpty() }
        assertEquals(LectureStatus.RECORDING, recorded.status)
        assertEquals(computer.library.deviceName, recorded.generatingElsewhere(System.currentTimeMillis())?.name)

        // Over on the tablet: the rest of its audio followed, then the review written on the computer
        withContext(stateContext) { tablet.recorder!!.stop() }
        await("the recording over on the tablet") { recorded.status == LectureStatus.FINISHED }
        awaitMeeting("the review written on the computer, no longer followed", tablet, computer) { followed.finalReview != null && !followed.followedHere }
        assertEquals("# Teorema ponte", followed.finalReview)
        assertEquals(LectureStatus.FINISHED, followed.status)
        assertEquals("# Teorema ponte", awaitMeeting("the review on the tablet", tablet, computer) { recorded.finalReview })
        assertNull(recorded.generation)
        assertContentEquals(File(recorded.directory, "audio.opus").readBytes(), File(followed.directory, "audio.opus").readBytes())
    }

    @Test
    fun theAudioIsSharedAsTheDevicesChoose() = runBlocking<Unit> {
        val tablet = assistant("tablet", canGenerate = false)
        val computer = assistant("computer", canGenerate = true)
        // Not shared: it stays on the tablet
        withContext(stateContext) { tablet.changeSharing("doc") { it.copy(shareAudio = false) } }
        val kept = record(tablet, seconds = 3.0)
        val summary = awaitMeeting("the lecture without its audio on the computer", tablet, computer) { computer.library.list("doc").singleOrNull()?.takeIf { !it.activeElsewhere } }
        assertFalse(File(summary.directory, "audio.opus").exists())

        // Shared, received on request only
        withContext(stateContext) {
            tablet.changeSharing("doc") { it.copy(shareAudio = true) }
            computer.changeSharing("doc") { it.copy(downloadAudio = AudioDownload.ON_REQUEST) }
        }
        val asked = record(tablet, seconds = 3.0)
        val directory = computer.library.lectureDirectory("doc", asked.id)
        val askedSummary = awaitMeeting("the second lecture on the computer", tablet, computer) { computer.library.list("doc").singleOrNull { it.directory == directory && !it.activeElsewhere } }
        assertFalse(File(directory, "audio.opus").exists())
        withContext(stateContext) { computer.show("doc", askedSummary) }
        val lecture = await("the second lecture shown on the computer") { computer.shownLecture("doc")?.takeIf { it.id == asked.id } }
        withContext(stateContext) { computer.requestAudio(lecture) }
        // Written with the request: the file is already there, from the change of the sharing above.
        // Read as the library reads it: Windows refuses to open the file while it is being replaced
        await("the request of the audio saved in sharing.json") { asked.id in computer.library.sharingOf("doc").requestedAudio }
        awaitMeeting("the audio asked for on the computer", tablet, computer) { File(directory, "audio.opus").length() == File(asked.directory, "audio.opus").length() }
        assertContentEquals(File(asked.directory, "audio.opus").readBytes(), File(directory, "audio.opus").readBytes())
        // The first one, shared afterwards from the tablet
        assertFalse(File(computer.library.lectureDirectory("doc", kept.id), "audio.opus").exists())
    }

    @Test
    fun aLectureDeletedElsewhereWhileRecordedIsDeletedOnceOver() = runBlocking<Unit> {
        val tablet = assistant("tablet", canGenerate = false)
        val computer = assistant("computer", canGenerate = true)
        assertTrue(withContext(stateContext) { tablet.start("doc", "Analisi 1", FakeNotebook()) })
        val recorded = tablet.recorder!!.lecture
        microphone.speak(3.0, loud = true, random = Random(2))
        await("lecture.json saved on the tablet") { File(recorded.directory, "lecture.json").exists() }
        awaitMeeting("the lecture being recorded seen on the computer", tablet, computer) { computer.library.list("doc").singleOrNull() }
        // Deleted on the computer (not knowing it is being recorded)
        assertTrue(computer.library.delete(computer.library.lectureDirectory("doc", recorded.id)))
        assertTrue(awaitMeeting("the deletion told on the tablet", tablet, computer) { recorded.deletedElsewhere })
        assertTrue(File(recorded.directory).exists(), "kept while recorded")
        withContext(stateContext) { tablet.recorder!!.stop() }
        assertTrue(await("the lecture deleted on the tablet once over") { !File(recorded.directory).exists() })
    }

    @Test
    fun theLecturesOfADocumentDeletedGoWithIt() = runBlocking<Unit> {
        val tablet = assistant("tablet", canGenerate = false)
        record(tablet, seconds = 2.0)
        val folder = File(tablet.library.documentDirectory("doc"))
        assertTrue(folder.exists())
        tablet.forgetDocuments(setOf("doc"))
        assertTrue(await("the lectures gone with the document") { !folder.exists() })
    }

    /** Records a lecture of [seconds] on [device] (without the models): the lecture, finished. */
    private suspend fun record(device: LectureAssistant, seconds: Double): Lecture {
        assertTrue(withContext(stateContext) { device.start("doc", "Analisi 1", FakeNotebook()) })
        val lecture = device.recorder!!.lecture
        microphone.speak(seconds, loud = true, random = Random(seconds.toInt()))
        withContext(stateContext) { device.recorder!!.stop() }
        await("the lecture recorded and its audio saved") { lecture.status == LectureStatus.FINISHED && File(lecture.directory, "audio.opus").exists() }
        return lecture
    }

    /**
     * Two devices meet: each item one of them has differently is sent to the other one when it
     * wants it, until they have the same ones (as the synchronization does).
     */
    private suspend fun meet(first: DocumentAttachments, second: DocumentAttachments) {
        repeat(10) {
            if (send(first, second) + send(second, first) == 0) return
        }
        fail("The devices keep sending items to each other")
    }

    private suspend fun send(from: DocumentAttachments, to: DocumentAttachments): Int {
        var sent = 0
        val known = to.versions("doc")
        for ((key, version) in from.versions("doc")) {
            if (known[key] == version || !to.wants("doc", key, version)) continue
            val source = assertNotNull(from.open("doc", key), key)
            // As the synchronization does: from what the other device has already
            val start = to.received("doc", key, source.version)
            val receiver = to.receive("doc", key, source.version, source.size, start) ?: continue
            var offset = start
            while (offset < source.size) {
                val bytes = assertNotNull(source.read(offset, PART_SIZE))
                receiver.write(bytes)
                offset += bytes.size
            }
            source.close()
            receiver.complete()
            sent++
        }
        return sent
    }

    /**
     * Waits for [value] as [await] does, [first] and [second] meeting before each look: what a
     * device writes is told to the synchronization a moment after it is in the file.
     */
    private suspend fun <T : Any> awaitMeeting(what: String, first: LectureAssistant, second: LectureAssistant, value: suspend () -> T?): T = await(what) {
        withContext(Dispatchers.IO) { meet(first.attachments, second.attachments) }
        value()
    }

    private suspend fun awaitFile(what: String, file: File) = await(what) { file.exists() }

    /**
     * Waits for [value] (read on the thread of the state) to be there (or true), [what] it is: on
     * a timeout, the failure says it and what the devices had then. The bound is the one of a busy
     * runner, where the audio of a minute is encoded and transcribed while the test waits.
     */
    private suspend fun <T : Any> await(what: String, value: suspend () -> T?): T {
        val found = withTimeoutOrNull(WAIT_MS) {
            var found: T? = null
            while (found == null) {
                found = withContext(stateContext) { value() }?.takeIf { it != false }
                if (found == null) delay(20)
            }
            found
        }
        return found ?: fail("Timed out after $WAIT_MS ms waiting for $what; ${withContext(stateContext) { state() }}")
    }

    /** The devices of the test, for the message of a wait that timed out. */
    private val devices = Collections.synchronizedList(mutableListOf<Pair<String, LectureAssistant>>())

    /** What each device has of the lectures of "doc": recorded, shown, listed, their attachments. */
    private suspend fun state(): String = devices.toList().map { (name, device) ->
        val recorded = device.recorder?.lecture?.let { "recording ${it.status} ${it.elapsedMs} ms" } ?: "not recording"
        val shown = device.shownLecture("doc")?.let {
            "shown ${it.status}, ${it.transcript.size} segments, review ${it.reviewStatus}, followed here ${it.followedHere}"
        } ?: "nothing shown"
        val listed = device.library.list("doc").map { "${File(it.directory).name.takeLast(6)}${if (it.activeElsewhere) " (active elsewhere)" else ""}" }
        "$name: $recorded, $shown, listed $listed, attachments ${device.attachments.versions("doc")}"
    }.joinToString("; ")

    private companion object {
        const val PART_SIZE = 64 * 1024

        /** How long a wait of the tests lasts at most. */
        const val WAIT_MS = 60_000L
    }
}
