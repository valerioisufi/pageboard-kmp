package io.github.valerioisufi.pageboard.ml

import io.github.valerioisufi.pageboard.platform.SyncLock
import io.github.valerioisufi.pageboard.platform.syncLock
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** How far the download of a model is. */
public class DownloadProgress(public val downloadedBytes: Long, public val totalBytes: Long) {
    /** From 0 to 1. */
    public val fraction: Float get() = if (totalBytes > 0) (downloadedBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f) else 0f
}

/**
 * Downloads the models of [models] (Pure Fabrication), a file each, gigabytes long:
 *
 * * the file arrives under another name (`<file>.part`), its SHA-256 computed while it arrives;
 * * an interrupted download is resumed where it stopped (an HTTP range), the part already
 *   downloaded hashed again first;
 * * complete and matching its [ModelSpec.sha256], the file takes its name and the model is
 *   installed; a file that does not match is deleted, never kept.
 *
 * Nothing but the files of the model downloaded is written or deleted. A download goes on until
 * it ends or is [cancel]led (what arrived stays, to be resumed).
 */
public class ModelDownloads internal constructor(
    private val models: InstalledModels,
    private val httpClient: HttpClient,
    private val scope: CoroutineScope
) {
    public constructor(
        models: InstalledModels,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    ) : this(models, defaultHttpClient(), scope)

    private val lock = SyncLock()
    private val running = mutableMapOf<String, Job>()
    private val progressState = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    private val failureState = MutableStateFlow<Map<String, String>>(emptyMap())

    /** The downloads in progress, by id of model. */
    public val progress: StateFlow<Map<String, DownloadProgress>> = progressState.asStateFlow()

    /** Why the last download of a model failed, by id of model (cleared when it starts again). */
    public val failures: StateFlow<Map<String, String>> = failureState.asStateFlow()

    /**
     * Downloads [spec], or resumes its download.
     *
     * @return the download, `null` when the model is installed already or being downloaded.
     */
    public fun download(spec: ModelSpec): Job? {
        if (models[spec] != null) return null
        val job = syncLock(lock) {
            if (running[spec.id]?.isActive == true) return null
            scope.launch(start = CoroutineStart.LAZY) { run(spec) }.also { running[spec.id] = it }
        }
        failureState.update { it - spec.id }
        progressState.update { it + (spec.id to DownloadProgress(0, spec.sizeBytes)) }
        job.start()
        return job
    }

    /** Stops the download of [spec]: what arrived stays, and the next [download] resumes it. */
    public fun cancel(spec: ModelSpec) {
        syncLock(lock) { running[spec.id] }?.cancel()
    }

    private suspend fun run(spec: ModelSpec) {
        try {
            fetch(spec)
            models.added(spec)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failureState.update { it + (spec.id to (e.message ?: e::class.simpleName.orEmpty())) }
        } finally {
            progressState.update { it - spec.id }
            syncLock(lock) { running.remove(spec.id) }
        }
    }

    private suspend fun fetch(spec: ModelSpec) {
        downloadVerified(httpClient, spec.url, models.pathOf(spec), spec.sizeBytes, spec.sha256, spec.name, models.partialPathOf(spec)) { written ->
            progressState.update { it + (spec.id to DownloadProgress(written, spec.sizeBytes)) }
        }
    }

    private companion object {
        fun defaultHttpClient(): HttpClient = HttpClient {
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 20_000
            }
        }
    }
}
