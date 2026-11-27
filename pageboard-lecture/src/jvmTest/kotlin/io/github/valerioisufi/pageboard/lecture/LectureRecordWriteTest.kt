package io.github.valerioisufi.pageboard.lecture

import io.github.valerioisufi.pageboard.lecture.gemini.GeminiClient
import io.github.valerioisufi.pageboard.lecture.local.OllamaClient
import io.github.valerioisufi.pageboard.lecture.model.GeminiBackend
import io.github.valerioisufi.pageboard.lecture.model.ModelBackends
import io.github.valerioisufi.pageboard.lecture.model.OllamaBackend
import io.github.valerioisufi.pageboard.lecture.testing.MemorySecrets
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * A write of `lecture.json` that fails (on Windows, the file held by another process) is tried
 * again, and the lecture is told as changed only once written (`docs/plans/reliability-fixes.md`).
 */
@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
class LectureRecordWriteTest {
    private val directory: File = Files.createTempDirectory("lecture-write-test").toFile()
    private val stateContext = newSingleThreadContext("lecture-state")

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
        stateContext.close()
    }

    private fun lecture(writeRecord: (String, LectureRecord) -> Boolean, onChanged: (String?) -> Unit): Lecture {
        val settings = AssistantSettingsStore(File(directory, "settings.json").absolutePath, MemorySecrets())
        val engine = MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }
        return Lecture(
            documentId = "7",
            directory = File(directory, "lecture").absolutePath,
            record = null,
            settingsStore = settings,
            backends = ModelBackends(
                GeminiBackend(GeminiClient(HttpClient(engine))) { settings.apiKey },
                OllamaBackend(OllamaClient(HttpClient(engine))) { settings.settings.localUrl }
            ),
            audioOutput = null,
            stateContext = stateContext,
            onChanged = onChanged,
            writeRecord = writeRecord
        )
    }

    @Test
    fun aWriteThatFailsIsTriedAgainUntilWritten() = runBlocking {
        val attempts = Collections.synchronizedList(mutableListOf<String>())
        val changed = Collections.synchronizedList(mutableListOf<String?>())
        // Held by another process at the first try, free after
        val lecture = lecture({ _, record -> attempts += record.documentTitle; attempts.size > 1 }) { changed += it }
        lecture.documentTitle = "Analisi 1"
        lecture.persist()
        assertEquals(1, attempts.size)
        assertTrue(changed.isEmpty(), "told as changed before it was written")

        withTimeout(10_000) { while (changed.isEmpty()) delay(20) }
        assertEquals(listOf("Analisi 1", "Analisi 1"), attempts.toList())
        assertEquals(listOf<String?>(lecture.id), changed.toList())
    }

    @Test
    fun aWriteThatSucceedsIsNotTriedAgain() = runBlocking {
        val attempts = Collections.synchronizedList(mutableListOf<String>())
        val lecture = lecture({ _, record -> attempts += record.documentTitle; true }) {}
        lecture.persist()
        delay(1_500)
        assertEquals(1, attempts.size)
    }

    @Test
    fun theWriteAtTheExitIsTriedAgainAFewTimes() {
        val attempts = Collections.synchronizedList(mutableListOf<String>())
        val lecture = lecture({ _, record -> attempts += record.documentTitle; attempts.size >= 3 }) {}
        lecture.persistNow()
        assertEquals(3, attempts.size)
    }
}
