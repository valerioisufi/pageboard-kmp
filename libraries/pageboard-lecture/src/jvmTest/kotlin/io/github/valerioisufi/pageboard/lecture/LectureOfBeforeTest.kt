package io.github.valerioisufi.pageboard.lecture

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A lecture recorded before Ollama and the settings of version 2 went away (docs/plans/local-models.md,
 * phase 9): transcribed by whisper.cpp, its review written by a model of Ollama. Its record names no
 * engine of the speech and the model of the review as a string: it reads the same, and is written
 * again the same.
 */
class LectureOfBeforeTest {
    private val root: File = Files.createTempDirectory("lectures-of-before").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun aLectureReviewedByOllamaReadsAndIsWrittenTheSame() {
        val id = "2026-10-09_09-39-11-0llama"
        val directory = File(root, id).apply { mkdirs() }
        val fixture = javaClass.getResource("/lectures/$id/lecture.json")!!.readText()
        File(directory, "lecture.json").writeText(fixture)

        val record = assertNotNull(LectureLibrary(root.absolutePath).readRecord(directory.absolutePath))
        assertEquals(id, record.id)
        assertEquals(LectureStatus.FINISHED, record.status)
        assertEquals(2, record.transcript.size)
        assertEquals("Il teorema ponte collega i limiti e le successioni.", record.transcript[1].text)
        assertEquals("gemma4:e4b", record.finalReviewBy)
        assertEquals(ModelProvider.LOCAL, record.finalReviewProvider)
        assertEquals("# Limiti\n\nIl teorema ponte collega i limiti e le successioni.", record.finalReview)

        // Written again: the same record
        val again = Lecture.recordJson.decodeFromString(LectureRecord.serializer(), LectureRecords.encode(record).decodeToString())
        assertEquals(record, again)
    }
}
