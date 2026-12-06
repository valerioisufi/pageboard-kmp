package io.github.valerioisufi.pageboard.platform

import io.github.valerioisufi.pageboard.platform.SecureStore
import io.github.valerioisufi.pageboard.platform.PageboardDesktop
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecureStoreTest {
    @Test
    fun aSecretIsKeptReadableByItsUserOnly() {
        val name = "test-secret-${System.nanoTime()}"
        try {
            assertEquals(SecureStoreResult.NotFound, SecureStore.readResult(name))
            assertNull(SecureStore.read(name))
            assertTrue(SecureStore.write(name, "s3cret"))
            assertEquals(SecureStoreResult.Found("s3cret"), SecureStore.readResult(name))
            assertEquals("s3cret", SecureStore.read(name))
            // The permissions where the file system has them (not on Windows)
            if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
                val file = File(PageboardDesktop.dataDirectory, "secure/$name")
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
            }
            assertTrue(SecureStore.write(name, null))
            assertEquals(SecureStoreResult.NotFound, SecureStore.readResult(name))
            assertNull(SecureStore.read(name))
        } finally {
            SecureStore.write(name, null)
        }
    }

    @Test
    fun readResultDistinguishesUnreadableEntryFromNotFound() {
        val name = "test-unreadable-${System.nanoTime()}"
        val dir = File(PageboardDesktop.dataDirectory, "secure/$name")
        try {
            assertTrue(dir.mkdirs())
            assertIs<SecureStoreResult.Error>(SecureStore.readResult(name))
            assertNull(SecureStore.read(name))
        } finally {
            dir.deleteRecursively()
        }
    }
}
