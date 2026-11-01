package no.iktdev.networking.download

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.iktdev.networking.models.DownloadListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DownloadClientContractTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun startServer() {
        server = MockWebServer().also { it.start() }
    }

    @After
    fun stopServer() {
        server.shutdown()
    }

    @Test
    fun downloadsToTargetAndReportsCompletion() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Length", "6")
                .setHeader("Accept-Ranges", "bytes")
                .setHeader("Content-Disposition", "attachment; filename=hello.txt")
        ) // HEAD metadata
        server.enqueue(MockResponse().setBody("hello!")) // GET content

        val listener = RecordingListener()
        val client = DownloadClient(listener)
        val target = File(temporaryFolder.root, "nested/hello.txt")
        try {
            client.usingUrl(server.url("/").toString())
                .withPaths("hello.txt")
                .withQueryParams("version" to 2)
                .usingOutputFile(target)
                .start().also { handle ->
                    assertEquals(target, handle.await())
                    assertEquals(DownloadStatus.Completed(target), handle.status.value)
                }
                .join()

            assertEquals("hello!", target.readText())
            assertEquals(DownloadStatus.Completed(target), listener.status)
            assertTrue(listener.statusUpdates.contains(DownloadStatus.Transferring(0L, 6L)))
            assertEquals(target, listener.completedFile)
            assertEquals("hello.txt", listener.remoteInfo?.fileName)
            assertEquals(6L, listener.remoteInfo?.fileSize)
            assertTrue(listener.progress.any { it.first == 6L && it.third == 100 })
            assertEquals("/hello.txt?version=2", server.takeRequest().path)
            assertEquals("/hello.txt?version=2", server.takeRequest().path)
        } finally {
            client.close()
        }
    }

    @Test
    fun listenerIsOptionalAndHandlePublishesTransferProgress() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "1024"))
        server.enqueue(
            MockResponse().setBody("x".repeat(1024))
                .throttleBody(128, 10, TimeUnit.MILLISECONDS)
        )
        val target = File(temporaryFolder.root, "without-listener.bin")
        val client = DownloadClient()
        try {
            val handle = client.usingUrl(server.url("/file").toString())
                .usingOutputFile(target)
                .start()

            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            withTimeout(5_000) {
                while (handle.status.value !is DownloadStatus.Transferring) {
                    kotlinx.coroutines.yield()
                }
            }
            assertTrue(handle.status.value is DownloadStatus.Transferring)
            assertEquals(target, handle.await())
            assertEquals(DownloadStatus.Completed(target), handle.status.value)
        } finally {
            client.close()
        }
    }

    @Test
    fun completedDownloadDoesNotRequireClosingClient() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "5"))
        server.enqueue(MockResponse().setBody("hello"))
        val target = File(temporaryFolder.root, "no-close.txt")
        val client = DownloadClient()
            .usingUrl(server.url("/file").toString())
            .usingOutputFile(target)

        val handle = client.start()

        assertEquals(target, handle.await())
        assertEquals("hello", target.readText())
        assertEquals(DownloadStatus.Completed(target), handle.status.value)
    }

    @Test
    fun resumesPartFileUsingRangeAndReplacesTargetOnlyAfterSuccess() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Length", "6")
                .setHeader("Accept-Ranges", "bytes")
        ) // HEAD metadata
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 3-5/6")
                .setBody("lo!")
        ) // remaining bytes

        val listener = RecordingListener()
        val client = DownloadClient(listener)
        val target = File(temporaryFolder.root, "hello.txt").apply { writeText("previous") }
        File(temporaryFolder.root, "hello.txt.part").writeText("hel")
        try {
            client.usingUrl(server.url("/hello.txt").toString())
                .usingOutputFile(target)
                .start()
                .join()

            assertEquals("hello!", target.readText())
            assertTrue(!File(temporaryFolder.root, "hello.txt.part").exists())
            val headRequest = server.takeRequest()
            assertEquals("HEAD", headRequest.method)
            assertNull(headRequest.getHeader("Range"))
            val getRequest = server.takeRequest()
            assertEquals("GET", getRequest.method)
            assertEquals("bytes=3-", getRequest.getHeader("Range"))
            assertEquals(DownloadStatus.Completed(target), listener.status)
        } finally {
            client.close()
        }
    }

    @Test
    fun failedHttpDownloadKeepsExistingTargetAndReportsFailure() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "3"))
        server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))

        val listener = RecordingListener()
        val client = DownloadClient(listener)
        val target = File(temporaryFolder.root, "existing.bin").apply { writeText("old") }
        try {
            client.usingUrl(server.url("/file").toString())
                .usingOutputFile(target)
                .start()
                .join()

            assertEquals("old", target.readText())
            assertTrue(listener.status is DownloadStatus.Failed)
            assertNotNull(listener.failure)
            assertTrue(listener.failure?.message.orEmpty().contains("500"))
        } finally {
            client.close()
        }
    }

    @Test
    fun startRequiresAnOutputFile() {
        val client = DownloadClient(RecordingListener())
            .usingUrl(server.url("/file").toString())

        try {
            val error = assertThrows(IllegalStateException::class.java) {
                client.start()
            }

            assertEquals("Output file cannot be null", error.message)
            assertEquals(0, server.requestCount)
        } finally {
            client.close()
        }
    }

    @Test
    fun configuredCallerScopeCancellationCancelsTheDownload() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "1024"))
        server.enqueue(
            MockResponse()
                .setBody("x".repeat(1024))
                .throttleBody(1, 100, TimeUnit.MILLISECONDS)
        )

        val listener = RecordingListener()
        val client = DownloadClient(listener)
        val parentJob = Job()
        val callerScope = CoroutineScope(parentJob + Dispatchers.Default)
        val target = File(temporaryFolder.root, "canceled.bin")
        try {
            val downloadJob = client.usingCoroutine(callerScope)
                .usingUrl(server.url("/file").toString())
                .usingOutputFile(target)
                .start()

            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) // HEAD
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS)) // GET
            assertTrue(listener.firstProgress.await(5, TimeUnit.SECONDS))
            parentJob.cancel()
            withTimeout(5_000) { downloadJob.join() }

            assertTrue(downloadJob.isCancelled)
            assertEquals(DownloadStatus.Canceled(File(temporaryFolder.root, "canceled.bin.part")), listener.status)
            assertEquals(File(temporaryFolder.root, "canceled.bin.part"), listener.canceledPartFile)
        } finally {
            parentJob.cancel()
            client.close()
        }
    }

    @Test
    fun usingCallerScopeDoesNotMakeCloseCancelCallerScope() {
        val callerJob = Job()
        val callerScope = CoroutineScope(callerJob + Dispatchers.Default)
        val client = DownloadClient(RecordingListener()).usingCoroutine(callerScope)

        client.close()

        assertTrue(callerJob.isActive)
        callerJob.cancel()
    }

    @Test
    fun scopeCanceledBeforeStartLeavesClientCanceledRatherThanRunning() {
        val listener = RecordingListener()
        val client = DownloadClient(listener)
        val callerJob = Job().apply { cancel() }
        val target = File(temporaryFolder.root, "never-started.bin")

        try {
            val job = client.usingCoroutine(CoroutineScope(callerJob + Dispatchers.Default))
                .usingUrl(server.url("/file").toString())
                .usingOutputFile(target)
                .start()

            assertTrue(job.isCancelled)
            assertEquals(DownloadStatus.Canceled(File(temporaryFolder.root, "never-started.bin.part")), listener.status)
            assertNull(listener.startedFile)
            assertEquals(File(temporaryFolder.root, "never-started.bin.part"), listener.canceledPartFile)
            assertEquals(0, server.requestCount)
        } finally {
            client.close()
        }
    }

    @Test
    fun fluentConfigurationKeepsDownloadClientType() {
        val client = DownloadClient(RecordingListener())
        val configured: DownloadClient = client
            .usingUrl(server.url("/").toString())
            .withPaths("file")
            .withQueryParams("download" to true)
            .withAnyTrust()
            .withDefaultTrust()
            .usingOutputFile(File(temporaryFolder.root, "file"))

        assertEquals("/file?download=true", configured.getUrl()?.file)
        client.close()
    }

    private class RecordingListener : DownloadListener {
        var startedFile: File? = null
        var completedFile: File? = null
        var canceledPartFile: File? = null
        var remoteInfo: no.iktdev.networking.download.core.RemoteFileInformationData? = null
        var failure: Throwable? = null
        var status: DownloadStatus? = null
        val statusUpdates = mutableListOf<DownloadStatus>()
        val firstProgress = CountDownLatch(1)
        val progress = mutableListOf<Triple<Long, Long, Int?>>()

        override fun onStarted(targetFile: File) {
            startedFile = targetFile
        }

        override fun onRemoteFileInfo(remoteFileInformation: no.iktdev.networking.download.core.RemoteFileInformationData?) {
            remoteInfo = remoteFileInformation
        }

        override fun onProgress(downloadedBytes: Long, totalBytes: Long, percent: Int?) {
            progress += Triple(downloadedBytes, totalBytes, percent)
            firstProgress.countDown()
        }

        override fun onCompleted(targetFile: File) {
            completedFile = targetFile
        }

        override fun onCanceled(partFile: File) {
            canceledPartFile = partFile
        }

        override fun onFailed(targetFile: File, error: Throwable) {
            failure = error
        }

        override fun onStatusChanged(status: DownloadStatus) {
            this.status = status
            statusUpdates += status
        }
    }
}
