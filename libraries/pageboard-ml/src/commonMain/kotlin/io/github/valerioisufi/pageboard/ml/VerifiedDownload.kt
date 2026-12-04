package io.github.valerioisufi.pageboard.ml

import io.github.valerioisufi.pageboard.platform.Sha256
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/**
 * Downloads the file at [url] into [target], hundreds of megabytes or gigabytes long, as
 * [ModelDownloads] downloads the models (Pure Fabrication):
 *
 * * the file arrives under another name ([partial]), its SHA-256 computed while it arrives;
 * * an interrupted download is resumed where it stopped (an HTTP range), the part already there
 *   hashed again first; a server sending the whole file again is written from its start;
 * * complete and matching [sha256], the file takes its name; a file that does not match is
 *   deleted, never kept.
 *
 * Nothing but [partial] and [target] is written or deleted. Cancelled, what arrived stays in
 * [partial], to be resumed.
 *
 * @param name how the file is named in the messages.
 * @param onProgress the bytes there, every 4 MB.
 * @throws ModelException when the download fails, is incomplete or does not match [sha256].
 */
public suspend fun downloadVerified(
    httpClient: HttpClient,
    url: String,
    target: String,
    sizeBytes: Long,
    sha256: String,
    name: String,
    partial: String = target + PARTIAL_SUFFIX,
    onProgress: (Long) -> Unit = {}
): Unit = withContext(Dispatchers.IO) {
    val targetPath = Path(target)
    val partialPath = Path(partial)
    targetPath.parent?.let { SystemFileSystem.createDirectories(it) }

    var offset = SystemFileSystem.metadataOrNull(partialPath)?.size ?: 0L
    if (offset > sizeBytes) offset = 0L
    var hash = if (offset > 0) hashOf(partialPath) else Sha256()
    // A part as long as the file (the rename did not happen): it is verified only
    if (offset < sizeBytes) {
        httpClient.prepareGet(url) {
            if (offset > 0) header(HttpHeaders.Range, "bytes=$offset-")
            // As long as it takes, as long as bytes arrive
            timeout {
                requestTimeoutMillis = Long.MAX_VALUE
                socketTimeoutMillis = SOCKET_TIMEOUT_MS
            }
        }.execute { response ->
            when (response.status) {
                HttpStatusCode.PartialContent -> {}
                // The server sends the whole file: written again from its start
                HttpStatusCode.OK -> if (offset > 0) {
                    offset = 0L
                    hash = Sha256()
                }
                else -> {
                    // A range refused: the part does not belong to this file
                    if (response.status == HttpStatusCode.RequestedRangeNotSatisfiable) SystemFileSystem.delete(partialPath, mustExist = false)
                    throw ModelException("HTTP ${response.status.value}")
                }
            }
            val channel = response.bodyAsChannel()
            var written = offset
            var reported = offset
            SystemFileSystem.sink(partialPath, append = offset > 0).buffered().use { sink ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = channel.readAvailable(buffer, 0, buffer.size)
                    if (read == -1) break
                    sink.write(buffer, 0, read)
                    hash.update(buffer, 0, read)
                    written += read
                    if (written - reported >= REPORT_BYTES) {
                        reported = written
                        onProgress(written)
                    }
                }
            }
            if (written != sizeBytes) throw ModelException("Incomplete download ($written of $sizeBytes bytes)")
        }
    }
    if (hash.digestHex() != sha256) {
        SystemFileSystem.delete(partialPath, mustExist = false)
        throw ModelException("The file downloaded is not the one of $name")
    }
    SystemFileSystem.atomicMove(partialPath, targetPath)
}

private fun hashOf(path: Path): Sha256 {
    val hash = Sha256()
    SystemFileSystem.source(path).buffered().use { source ->
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = source.readAtMostTo(buffer, 0, buffer.size)
            if (read == -1) break
            hash.update(buffer, 0, read)
        }
    }
    return hash
}

/** The name a file has while it is being downloaded, after the name of the file. */
private const val PARTIAL_SUFFIX = ".part"

private const val BUFFER_SIZE = 256 * 1024

/** The progress is said every 4 MB. */
private const val REPORT_BYTES = 4L * 1024 * 1024

private const val SOCKET_TIMEOUT_MS = 60_000L
