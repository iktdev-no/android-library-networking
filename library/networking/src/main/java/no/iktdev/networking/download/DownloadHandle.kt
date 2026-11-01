package no.iktdev.networking.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** A single download's observable state and eventual output file. */
class DownloadHandle internal constructor(
    internal val job: Job
) {
    private val mutableStatus = MutableStateFlow<DownloadStatus>(DownloadStatus.Preparing)
    private val result = CompletableDeferred<File>()

    val status: StateFlow<DownloadStatus> = mutableStatus.asStateFlow()

    /** Completes with the downloaded file, or throws if the download fails/is canceled. */
    suspend fun await(): File = result.await()

    suspend fun join() = job.join()
    val isCancelled: Boolean get() = job.isCancelled
    fun cancel() = job.cancel()

    internal fun publish(status: DownloadStatus) { mutableStatus.value = status }
    internal fun complete(file: File) { result.complete(file) }
    internal fun fail(error: Throwable) { result.completeExceptionally(error) }
    internal fun completeCanceled(error: CancellationException) { result.cancel(error) }
}

sealed interface DownloadStatus {
    data object Preparing : DownloadStatus
    data object Connecting : DownloadStatus
    data class Transferring(val downloadedBytes: Long, val totalBytes: Long?) : DownloadStatus
    data object Paused : DownloadStatus
    data class Completed(val file: File) : DownloadStatus
    data class Failed(val error: Throwable) : DownloadStatus
    data class Canceled(val partialFile: File) : DownloadStatus
}
