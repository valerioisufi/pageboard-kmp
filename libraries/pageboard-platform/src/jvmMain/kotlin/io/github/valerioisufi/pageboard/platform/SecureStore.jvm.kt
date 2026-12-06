package io.github.valerioisufi.pageboard.platform

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

public actual object SecureStore {
    private val directory: File get() = File(PageboardDesktop.dataDirectory, "secure").apply { mkdirs() }

    public actual fun readResult(name: String): SecureStoreResult = try {
        val file = File(directory, fileName(name))
        if (!file.exists()) SecureStoreResult.NotFound else SecureStoreResult.Found(file.readText())
    } catch (e: Exception) {
        SecureStoreResult.Error(e, e.message)
    }

    public actual fun read(name: String): String? = (readResult(name) as? SecureStoreResult.Found)?.value

    public actual fun write(name: String, value: String?): Boolean = try {
        val file = File(directory, fileName(name))
        if (value == null) {
            file.delete()
        } else {
            file.writeText(value)
            // Readable by its user only (where the file system has the permissions)
            runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------")) }
        }
        true
    } catch (_: Exception) {
        false
    }

    private fun fileName(name: String) = name.map { if (it.isLetterOrDigit() || it in "-_.") it else '_' }.joinToString("")
}
