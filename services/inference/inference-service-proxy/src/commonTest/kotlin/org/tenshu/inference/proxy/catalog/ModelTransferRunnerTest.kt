package org.tenshu.inference.proxy.catalog

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.utils.io.close
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.ByteChannel
import org.tenshu.core.common.proxy.FileDatabase
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.inference.proxy.catalog.DownloadFixtures.BASE
import org.tenshu.inference.proxy.catalog.DownloadFixtures.DIR
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `photos-feature-onboarding.md` OB-1: the Android and desktop transports' one fetch. */
class ModelTransferRunnerTest {

    private val body = ByteArray(5000) { (it % 253).toByte() }
    private val ref = "siglip.vision.0123456789abcdef.wifi"
    private val url = "$BASE/siglip/1/vision.tar"

    /** Serves [body], honouring a `Range` with 206 unless [ignoreRange]. */
    private fun serving(ranges: MutableList<String?>, ignoreRange: Boolean = false) = MockEngine { request ->
        val range = request.headers[HttpHeaders.Range]
        ranges += range
        val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
        if (from == null || ignoreRange) respond(body, HttpStatusCode.OK) else respond(body.copyOfRange(from, body.size), HttpStatusCode.PartialContent)
    }

    @Test
    fun aFreshTransferDeliversTheWholeBodyAndLeavesNoPartial() = runTest {
        val files = InMemoryFileDatabase()
        val ranges = mutableListOf<String?>()
        val end = ModelTransferRunner(HttpClient(serving(ranges)), files, chunkBytes = 512).run(ref, url)

        assertTrue(end.delivered)
        assertEquals(200, end.statusCode)
        assertContentEquals(body, files.readBytes(BackgroundModelDownloader.deliveredPath(DIR, ref))!!.get())
        assertNull(files.fileSize(ModelTransferRunner.partialPath(DIR, ref)))
        assertEquals(listOf<String?>(null), ranges)
    }

    /** ⚠⚠ What a stopped transfer fetched is not fetched again: the next asks for the tail. */
    @Test
    fun aStoppedTransferResumesFromItsPartial() = runTest {
        val files = InMemoryFileDatabase()
        files.writeRawByteArray(ModelTransferRunner.partialPath(DIR, ref), body.copyOfRange(0, 1200))
        val ranges = mutableListOf<String?>()

        val end = ModelTransferRunner(HttpClient(serving(ranges)), files).run(ref, url)

        assertTrue(end.delivered)
        assertEquals(listOf<String?>("bytes=1200-"), ranges)
        assertContentEquals(body, files.readBytes(BackgroundModelDownloader.deliveredPath(DIR, ref))!!.get())
    }

    /** ⚠⚠ OB-1's promise: switching a waiting download to mobile data keeps what it fetched. */
    @Test
    fun theOtherNetworkChoiceResumesTheSamePartial() = runTest {
        val files = InMemoryFileDatabase()
        files.writeRawByteArray(ModelTransferRunner.partialPath(DIR, ref), body.copyOfRange(0, 3000))
        val overCellular = ref.removeSuffix(".wifi") + ".any"
        val ranges = mutableListOf<String?>()

        val end = ModelTransferRunner(HttpClient(serving(ranges)), files).run(overCellular, url)

        assertTrue(end.delivered)
        assertEquals(listOf<String?>("bytes=3000-"), ranges)
        assertContentEquals(body, files.readBytes(BackgroundModelDownloader.deliveredPath(DIR, overCellular))!!.get())
    }

    /** ⚠⚠ A `Range` answered 200 is the whole body: appended to the head it would be a corrupt file. */
    @Test
    fun aRangeAnsweredWithTheWholeBodyStartsAgain() = runTest {
        val files = InMemoryFileDatabase()
        files.writeRawByteArray(ModelTransferRunner.partialPath(DIR, ref), body.copyOfRange(0, 1200))

        val end = ModelTransferRunner(HttpClient(serving(mutableListOf(), ignoreRange = true)), files).run(ref, url)

        assertTrue(end.delivered)
        assertContentEquals(body, files.readBytes(BackgroundModelDownloader.deliveredPath(DIR, ref))!!.get())
    }

    @Test
    fun aServerErrorDeliversNothingAndKeepsThePartial() = runTest {
        val files = InMemoryFileDatabase()
        files.writeRawByteArray(ModelTransferRunner.partialPath(DIR, ref), body.copyOfRange(0, 1200))

        val end = ModelTransferRunner(HttpClient(MockEngine { respondError(HttpStatusCode.ServiceUnavailable) }), files).run(ref, url)

        assertFalse(end.delivered)
        assertEquals(503, end.statusCode)
        assertNull(files.fileSize(BackgroundModelDownloader.deliveredPath(DIR, ref)))
        assertEquals(1200L, files.fileSize(ModelTransferRunner.partialPath(DIR, ref)))
        assertTrue(ModelTransferAttempts.isWorthAnotherTry(end.statusCode))
    }

    /**
     * A partial the server says is past the end (a process that died between its last write and
     * the move) can never become the file: it goes, and the next try fetches from zero.
     */
    @Test
    fun aRangeNotSatisfiableDropsThePartial() = runTest {
        val files = InMemoryFileDatabase()
        files.writeRawByteArray(ModelTransferRunner.partialPath(DIR, ref), ByteArray(9000))

        val end = ModelTransferRunner(HttpClient(MockEngine { respondError(HttpStatusCode.RequestedRangeNotSatisfiable) }), files).run(ref, url)

        assertFalse(end.delivered)
        assertNull(files.fileSize(ModelTransferRunner.partialPath(DIR, ref)))
        assertTrue(ModelTransferAttempts.isWorthAnotherTry(end.statusCode))
    }

    /**
     * ⚠⚠ The commonest failure of all: the connection goes **after** the `200`. It is worth another
     * try (the response's status must not stand for it), and what arrived is kept for it.
     */
    @Test
    fun aBodyThatFailsMidwayIsWorthAnotherTryAndKeepsWhatArrived() = runTest {
        val files = InMemoryFileDatabase()
        // ⚠ The failure comes once the runner has written the bytes: a channel closed with a cause
        // discards what it still buffers.
        val written = kotlinx.coroutines.CompletableDeferred<Unit>()
        val dropping = MockEngine {
            val channel = ByteChannel(autoFlush = true)
            CoroutineScope(Dispatchers.Default).launch {
                channel.writeFully(body, 0, 1024)
                written.await()
                channel.close(IllegalStateException("connection reset"))
            }
            respond(channel, HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, body.size.toString()))
        }

        val end = ModelTransferRunner(HttpClient(dropping), files, chunkBytes = 512).run(ref, url) { held ->
            if (held >= 1024L) written.complete(Unit)
        }

        assertFalse(end.delivered)
        assertTrue(ModelTransferAttempts.isWorthAnotherTry(end.statusCode), "status ${end.statusCode}: ${end.errorMessage}")
        assertEquals(1024L, files.fileSize(ModelTransferRunner.partialPath(DIR, ref)))
    }

    /** ⚠ A body that cannot be written (a full disk) is this device's failure: another try would meet it again. */
    @Test
    fun aWriteThatFailsIsNotWorthAnotherTry() = runTest {
        val held = InMemoryFileDatabase()
        val full = object : FileDatabase by held {
            override fun writeBytesRange(filePath: String, offset: Long, bytes: ByteArray) = throw IllegalStateException("No space left on device")
        }

        val end = ModelTransferRunner(HttpClient(serving(mutableListOf())), full, chunkBytes = 512).run(ref, url)

        assertFalse(end.delivered)
        assertEquals(200, end.statusCode)
        assertFalse(ModelTransferAttempts.isWorthAnotherTry(end.statusCode))
    }

    /** ⚠⚠ A body that ends early is no file: never delivered, worth another try, and kept. */
    @Test
    fun aBodyShorterThanItsLengthIsNotDelivered() = runTest {
        val files = InMemoryFileDatabase()
        val short = MockEngine {
            respond(ByteReadChannel(body.copyOfRange(0, 1500)), HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, body.size.toString()))
        }

        val end = ModelTransferRunner(HttpClient(short), files).run(ref, url)

        assertFalse(end.delivered)
        assertNull(files.fileSize(BackgroundModelDownloader.deliveredPath(DIR, ref)))
        assertTrue(ModelTransferAttempts.isWorthAnotherTry(end.statusCode))
        assertEquals(1500L, files.fileSize(ModelTransferRunner.partialPath(DIR, ref)))
    }

    @Test
    fun aNameThatIsNoRefIsNeverAPath() = runTest {
        val files = InMemoryFileDatabase()
        val end = ModelTransferRunner(HttpClient(serving(mutableListOf())), files).run("../escape", url)
        assertFalse(end.delivered)
        assertEquals(0, end.statusCode)
    }
}

/** The desktop port over the real downloader: a download installs, a cancel keeps bytes only briefly. */
class InProcessModelTransferPortTest {

    private fun downloader(
        disk: DownloadDisk,
        engine: MockEngine,
        scope: CoroutineScope,
        port: (ModelTransferRunner, () -> BackgroundModelDownloader?) -> ModelTransferPort,
    ): BackgroundModelDownloader {
        val store = DownloadFixtures.storeOver(disk)
        val runner = ModelTransferRunner(HttpClient(engine), disk, chunkBytes = 1024)
        var built: BackgroundModelDownloader? = null
        val transport = port(runner) { built }
        built = BackgroundModelDownloader(
            catalogSource = DownloadFixtures.catalogOf { DownloadFixtures.entry() },
            store = store,
            files = disk,
            progress = ModelDownloadProgressHolder(),
            baseUrl = BASE,
            transport = { transport },
            changes = ModelStoreChanges.Direct,
            additionalDiskNeed = { _, remaining -> remaining },
            retired = { false },
            deliveredRefs = { disk.delivered(DIR) },
            scope = scope,
            steps = kotlinx.coroutines.sync.Mutex(),
            chunkBytes = 1024,
        )
        return built
    }

    private fun bytesAt(path: String): ByteArray = when (path.substringAfterLast('/')) {
        "vision.tar" -> DownloadFixtures.visionBytes
        "text.tar" -> DownloadFixtures.textBytes
        else -> DownloadFixtures.vocabularyBytes
    }

    private val servesTheCatalogsBytes = MockEngine { request -> respond(bytesAt(request.url.encodedPath), HttpStatusCode.OK) }

    @Test
    fun aDownloadOverTheInProcessPortInstallsTheModel() = runTest { withContext(Dispatchers.Default) {
        val disk = DownloadDisk()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val downloader = downloader(disk, servesTheCatalogsBytes, scope) { runner, owner ->
            InProcessModelTransferPort(ModelTransferAttempts(runner, owner), runner, scope, liveness = null)
        }

        val installed = withTimeout(10_000) { downloader.download(DownloadFixtures.MODEL, allowsCellular = false) }

        assertEquals(DownloadFixtures.MODEL, installed.modelId)
        assertTrue(disk.delivered(DIR).isEmpty(), "every delivered file was staged")
    } }

    /** ⚠⚠ A dropped connection is tried again from the partial, and is not a failed download. */
    @Test
    fun aDroppedConnectionIsTriedAgainNotFailed() = runTest { withContext(Dispatchers.Default) {
        val disk = DownloadDisk()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        var refusals = 3
        val flaky = MockEngine { request ->
            if (refusals-- > 0) respondError(HttpStatusCode.BadGateway) else respond(bytesAt(request.url.encodedPath), HttpStatusCode.OK)
        }
        val downloader = downloader(disk, flaky, scope) { runner, owner ->
            InProcessModelTransferPort(ModelTransferAttempts(runner, owner), runner, scope, liveness = null, pauseMs = { 1L })
        }

        val installed = withTimeout(10_000) { downloader.download(DownloadFixtures.MODEL, allowsCellular = false) }

        assertEquals(DownloadFixtures.MODEL, installed.modelId)
        assertTrue(refusals < 0, "the refused attempts were made")
    } }

    /** A partial nobody took up after a cancel goes; one a start of the other choice took up stays. */
    @Test
    fun aCancelKeepsThePartialOnlyForTheOtherChoice() = runTest { withContext(Dispatchers.Default) {
        val files = InMemoryFileDatabase()
        val ref = "siglip.vision.0123456789abcdef.wifi"
        val partial = ModelTransferRunner.partialPath(DIR, ref)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val never = MockEngine { delay(60_000); respondError(HttpStatusCode.ServiceUnavailable) }
        val runner = ModelTransferRunner(HttpClient(never), files)
        val port = InProcessModelTransferPort(ModelTransferAttempts(runner, { null }), runner, scope, liveness = null, partialGraceMs = 50)

        files.writeRawByteArray(partial, ByteArray(10))
        port.start(ModelTransferRequest(ref, "$BASE/x", allowsCellular = false))
        port.cancel(ref)
        port.start(ModelTransferRequest(ref.removeSuffix(".wifi") + ".any", "$BASE/x", allowsCellular = true))
        delay(300)
        assertEquals(10L, files.fileSize(partial), "taken up by the other choice")

        port.cancel(ref.removeSuffix(".wifi") + ".any")
        withTimeout(5_000) { while (files.fileSize(partial) != null) delay(20) }
        assertEquals(emptySet(), port.liveRefs())
    } }
}
