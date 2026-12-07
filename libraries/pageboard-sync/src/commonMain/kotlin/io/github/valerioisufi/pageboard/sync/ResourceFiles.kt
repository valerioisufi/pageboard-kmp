package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.platform.PlatformFiles
import io.github.valerioisufi.pageboard.platform.SyncLock
import io.github.valerioisufi.pageboard.platform.newResourcePath
import io.github.valerioisufi.pageboard.platform.syncLock
import kotlinx.io.IOException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/** Where the files of the resources of the documents are read and written. */
public interface ResourceFiles {
    /** The content of the file [path], or `null` when it is not there. */
    public fun read(path: String): ByteArray?

    /** Writes [bytes] in a new file (named with [extension]); returns its path, or `null`. */
    public fun write(bytes: ByteArray, extension: String): String?

    /** Whether the file [path] is there. */
    public fun exists(path: String): Boolean = read(path) != null

    /**
     * A new file named with [extension] written as its bytes come (see [ResourceDownload]), or
     * `null` when it cannot be made. By default its bytes are kept in memory, then [write]n.
     */
    public fun receive(extension: String): ResourceDownload? = MemoryDownload(this, extension)

    /** Opens [path] for sequential streaming reads, or returns `null` when unavailable. */
    public fun open(path: String): ResourceSource? = read(path)?.let(::MemoryResourceSource)
}

/** Sequential readable stream of a resource file stored on this device. */
public interface ResourceSource {
    /** Total size of the resource in bytes. */
    public val size: Long

    /** Skips [bytes] forward from the current reading offset. */
    public fun skip(bytes: Long)

    /** Reads up to [maxBytes] bytes from the current offset, or returns `null` at end of file. */
    public fun readChunk(maxBytes: Int): ByteArray?

    /** Releases any system resources held by this stream. */
    public fun close()
}

private class MemoryResourceSource(private val bytes: ByteArray) : ResourceSource {
    private var offset = 0

    override val size: Long get() = bytes.size.toLong()

    override fun skip(bytes: Long) {
        if (bytes <= 0) return
        offset = minOf(this.bytes.size.toLong(), offset.toLong() + bytes).toInt()
    }

    override fun readChunk(maxBytes: Int): ByteArray? {
        if (offset >= bytes.size || maxBytes <= 0) return null
        val end = minOf(bytes.size, offset + maxBytes)
        return bytes.copyOfRange(offset, end).also { offset = end }
    }

    override fun close() {}
}

private class FileResourceSource(
    override val size: Long,
    private val source: kotlinx.io.Source
) : ResourceSource {
    override fun skip(bytes: Long) {
        if (bytes <= 0) return
        var remaining = bytes
        while (remaining > 0) {
            val discard = minOf(remaining, 64L * 1024L).toInt()
            val skipped = try {
                source.readAtMostTo(ByteArray(discard), 0, discard)
            } catch (_: IOException) {
                -1
            }
            if (skipped <= 0) break
            remaining -= skipped
        }
    }

    override fun readChunk(maxBytes: Int): ByteArray? {
        if (maxBytes <= 0) return null
        val buffer = ByteArray(maxBytes)
        var filled = 0
        try {
            while (filled < maxBytes) {
                val n = source.readAtMostTo(buffer, filled, maxBytes)
                if (n == -1) break
                filled += n
            }
        } catch (_: IOException) {
            return null
        }
        if (filled == 0) return null
        return if (filled == maxBytes) buffer else buffer.copyOf(filled)
    }

    override fun close() {
        try {
            source.close()
        } catch (_: IOException) {
        }
    }
}

/** The file of a resource being received, written as its bytes come (see [ResourceFiles.receive]). */
public interface ResourceDownload {
    /** Writes [bytes] after the ones received; returns whether it could. */
    public fun append(bytes: ByteArray): Boolean

    /** Keeps the file received whole; returns its path, or `null` when it could not. */
    public fun finish(): String?

    /** Deletes what was received. */
    public fun discard()
}

/** A download kept in memory until it is whole, then written by [files]. */
private class MemoryDownload(private val files: ResourceFiles, private val extension: String) : ResourceDownload {
    private var bytes = ByteArray(0)
    private var size = 0

    override fun append(bytes: ByteArray): Boolean {
        if (size + bytes.size > this.bytes.size) this.bytes = this.bytes.copyOf(maxOf(size + bytes.size, this.bytes.size * 2))
        bytes.copyInto(this.bytes, size)
        size += bytes.size
        return true
    }

    override fun finish(): String? = files.write(bytes.copyOf(size), extension)

    override fun discard() {
        bytes = ByteArray(0)
        size = 0
    }
}

/** The files of the resources of the device (see [PlatformFiles.resourcesDirectory]). */
internal object PlatformResourceFiles : ResourceFiles {
    override fun read(path: String): ByteArray? = if (path.isEmpty()) null else PlatformFiles.readBytes(path)

    override fun exists(path: String): Boolean = path.isNotEmpty() && PlatformFiles.exists(path)

    override fun open(path: String): ResourceSource? {
        if (path.isEmpty()) return null
        try {
            val ioPath = Path(path)
            val total = SystemFileSystem.metadataOrNull(ioPath)?.size
            if (total != null) {
                return FileResourceSource(total, SystemFileSystem.source(ioPath).buffered())
            }
        } catch (_: IOException) {
        }
        return read(path)?.let(::MemoryResourceSource)
    }

    override fun write(bytes: ByteArray, extension: String): String? {
        val path = newResourcePath("shared", extension.ifEmpty { "bin" })
        return path.takeIf { PlatformFiles.writeBytes(it, bytes) }
    }

    /** The downloads of this process, and the ones left by a process stopped during one. */
    private val parts = PartFiles(PlatformFiles::resourcesDirectory)

    override fun receive(extension: String): ResourceDownload = parts.receive(newResourcePath(RECEIVED_PREFIX, extension.ifEmpty { "bin" }))
}

/** The beginning of the names of the files of the resources received from another device. */
private const val RECEIVED_PREFIX = "shared"

/**
 * The `.part` files of the downloads in [directory] (see [PartFileDownload]): before the first
 * download, the ones no download of this process has open are deleted, left by an application
 * stopped during a download (the next download of the same resource takes another name). One
 * process writes the resources of a data directory.
 */
internal class PartFiles(private val directory: () -> String) {
    private val lock = SyncLock()
    private val open = mutableSetOf<String>()
    private var swept = false

    /** A download to [path], its `.part` file kept from the sweep while it is written. */
    fun receive(path: String): ResourceDownload {
        val part = "$path.part"
        syncLock(lock) {
            if (!swept) {
                swept = true
                sweep()
            }
            open += Path(part).name
        }
        return PartFileDownload(path) { syncLock(lock) { open -= Path(part).name } }
    }

    /** Deletes the `.part` files of the downloads of [directory] not open. Called holding [lock]. */
    private fun sweep() {
        val root = Path(directory())
        val left = try {
            SystemFileSystem.list(root).filter { it.name.startsWith("${RECEIVED_PREFIX}_") && it.name.endsWith(".part") && it.name !in open }
        } catch (_: IOException) {
            return
        }
        for (file in left) {
            try {
                SystemFileSystem.delete(file, mustExist = false)
            } catch (_: IOException) {
            }
        }
    }
}

/**
 * A download written to the file [path] with `.part` after its name, renamed [path] once whole: the
 * memory does not hold the file, however large. [onDone] once finished or discarded.
 */
private class PartFileDownload(private val path: String, private val onDone: () -> Unit = {}) : ResourceDownload {
    private val part = Path("$path.part")

    override fun append(bytes: ByteArray): Boolean = try {
        SystemFileSystem.sink(part, append = true).buffered().use { it.write(bytes) }
        true
    } catch (_: IOException) {
        false
    }

    override fun finish(): String? = try {
        SystemFileSystem.atomicMove(part, Path(path))
        onDone()
        path
    } catch (_: IOException) {
        discard()
        null
    }

    override fun discard() {
        try {
            SystemFileSystem.delete(part, mustExist = false)
        } catch (_: IOException) {
        }
        onDone()
    }
}
