package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.platform.PlatformFiles
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** On the device, a resource being received is a `.part` file, renamed when whole (in the data directory of the tests). */
class PartFileDownloadTest {
    @Test
    fun theBytesGoToAPartFileRenamedWhenWhole() {
        val download = assertNotNull(PlatformResourceFiles.receive("bin"))
        assertTrue(download.append(byteArrayOf(1, 2, 3)))
        assertTrue(download.append(byteArrayOf(4, 5)))
        val path = assertNotNull(download.finish())
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), PlatformFiles.readBytes(path))
        assertFalse(PlatformFiles.exists("$path.part"))
    }

    @Test
    fun aDownloadDiscardedLeavesNoFile() {
        val download = assertNotNull(PlatformResourceFiles.receive("bin"))
        assertTrue(download.append(byteArrayOf(1, 2, 3)))
        download.discard()
        val parts = java.io.File(PlatformFiles.resourcesDirectory()).listFiles().orEmpty().filter { it.name.endsWith(".part") }
        assertTrue(parts.isEmpty(), "left: $parts")
    }

    @Test
    fun thePartFilesLeftByAStoppedApplicationAreDeletedBeforeTheFirstDownload() {
        val directory = java.nio.file.Files.createTempDirectory("parts").toFile()
        try {
            val left = java.io.File(directory, "shared_left.pdf.part").apply { writeBytes(byteArrayOf(1)) }
            val kept = java.io.File(directory, "shared_whole.pdf").apply { writeBytes(byteArrayOf(2)) }
            val other = java.io.File(directory, "notes.part").apply { writeBytes(byteArrayOf(3)) }
            val parts = PartFiles { directory.absolutePath }
            val first = parts.receive(java.io.File(directory, "shared_new.pdf").absolutePath)
            assertTrue(first.append(byteArrayOf(4)))
            assertFalse(left.exists())
            assertTrue(kept.exists())
            assertTrue(other.exists(), "not a download")
            // A second download does not delete the part of the first one, being written
            val second = parts.receive(java.io.File(directory, "shared_next.pdf").absolutePath)
            assertTrue(second.append(byteArrayOf(5)))
            assertTrue(java.io.File(directory, "shared_new.pdf.part").exists())
            assertNotNull(first.finish())
            assertNotNull(second.finish())
        } finally {
            directory.deleteRecursively()
        }
    }
}
