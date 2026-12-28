package app.tenshu.photos

import app.tenshu.ingest.foldContentHash
import app.tenshu.photos.data.AddPhotoOutcome
import app.tenshu.photos.data.NotConnectedPhotosRepository
import app.tenshu.photos.data.PhotoPageResult
import app.tenshu.photos.data.PickedPhoto
import app.tenshu.photos.data.PickedPhotoSource
import app.tenshu.photos.data.TenshuPhotosRepository
import app.tenshu.photos.data.addedPhotosFolder
import app.tenshu.photos.data.numberedFileName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import org.tenshu.file.client.fileServiceClientModule
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.file.proxy.fileServiceProxyImplementationFactory
import org.tenshu.file.proxy.initFileService
import org.tenshu.photo.client.photoServiceClientModule
import org.tenshu.photo.common.photoServiceCommonModule
import org.tenshu.photo.proxy.initPhotoService
import org.tenshu.photo.proxy.photoServiceProxyImplementationFactory
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * *Add Photos* (`photos-ios-standalone-library.md` §5), through the real repository over a real file
 * service: where a picked photo lands, what the feed shows for it, and what is never written twice.
 */
class AddPhotosTest {

    /**
     * Picked files by uri. ⚠ Hashes with the production fold and uploads through the service's own
     * op, so "the realm already holds it" is decided against the hash the service really stamped.
     */
    private class PickedFiles(private val files: Map<String, ByteArray>) : PickedPhotoSource {
        val uploads = mutableListOf<String>()

        /** Held after the file is written: the op's wait on a relay that never answers. */
        var relayPush: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        /** Give way before each read, so two runs started together really interleave. */
        var yields = false

        override suspend fun contentHash(uri: String): String? {
            if (yields) kotlinx.coroutines.yield()
            val bytes = files[uri] ?: return null
            var offset = 0
            return foldContentHash { into ->
                if (offset >= bytes.size) {
                    -1
                } else {
                    val n = minOf(into.size, bytes.size - offset)
                    bytes.copyInto(into, 0, offset, offset + n)
                    offset += n
                    n
                }
            }
        }

        override suspend fun upload(
            client: TenshuClient,
            folder: String,
            fileName: String,
            uri: String,
            capturedAtMs: Long?,
        ): TResult<Data?> {
            uploads += "$folder/$fileName"
            return client.fileService.defaultFileSystem.uploadFile(
                folder, fileName, files.getValue(uri), sourceModifiedAt = capturedAtMs,
            ).also { relayPush?.await() }
        }
    }

    private class Stack(
        scope: CoroutineScope,
        files: Map<String, ByteArray>,
        label: String? = "Ada's iPhone",
        uploadScope: CoroutineScope? = null,
    ) {
        val proxy: TestProxy = TestProxy(
            schemaRegistry = createCoreTestRegistry().apply {
                registerConfig(photoServiceCommonModule)
                registerConfig(photoServiceClientModule)
                registerConfig(fileServiceCommonModule)
                registerConfig(fileServiceClientModule)
                registerConfig(syncServiceCommonModule)
            },
            coroutineScope = scope,
            implementationFactoryOverride = { id, proxy ->
                photoServiceProxyImplementationFactory(id, nowEpochMs = { 1_000L })
                    ?: fileServiceProxyImplementationFactory(id, proxy.fileDatabase)
            },
        ).also {
            it.sessionContext.initPhotoService()
            it.sessionContext.initFileService()
        }

        val client: TenshuClient = DefaultTenshuClient(
            TenshuEnvironment(
                taskExecutor = proxy.localTaskExecutor,
                schemaRegistry = proxy.schemaRegistry,
                tContext = proxy.tContext,
                requestChainFactory = { ctx -> LocalRequestChain(proxy.localTaskExecutor, ctx) },
            ),
        )

        val source = PickedFiles(files)

        val repository = TenshuPhotosRepository(
            client, clockMs = { 1_000L }, reachability = null /* test: no reachability engine */,
            pickedPhotos = source,
            deviceLabel = { label },
            copyUploadScope = uploadScope,
        )

        suspend fun feed() =
            (repository.feedPage(beforeMs = Long.MAX_VALUE, pageSize = 50) as PhotoPageResult.Page).photos
    }

    private val folder = "/Backup/Ada's iPhone/Added in Photos"

    @Test
    fun aPickedPhotoLandsInThisDevicesBackupTree_datedWhenItWasTaken() = runTest {
        val stack = Stack(this, mapOf("a" to byteArrayOf(1, 2, 3)))

        val result = stack.repository.addPhotos(listOf(PickedPhoto("a", "IMG_0042.jpg", capturedAtMs = 5_000L)))

        assertEquals(listOf(AddPhotoOutcome.ADDED), result.outcomes)
        val photo = stack.feed().single()
        assertEquals("$folder/IMG_0042.jpg", photo.path)
        assertEquals(5_000L, photo.capturedAtMs, "the feed dates it by when it was taken, not by the pick")
    }

    @Test
    fun theFolderIsTheBackupsOwn_soTheTwoNeverSplit() {
        assertEquals(folder, addedPhotosFolder("Ada's iPhone"))
        assertEquals(
            app.tenshu.ingest.backup.backupDestinationFolder("Ada's iPhone", "All Photos").substringBeforeLast('/'),
            addedPhotosFolder("Ada's iPhone").substringBeforeLast('/'),
        )
    }

    @Test
    fun aPhotoTheRealmAlreadyHolds_anywhere_isNotWrittenAgain() = runTest {
        val bytes = byteArrayOf(4, 5, 6, 7)
        val stack = Stack(this, mapOf("a" to bytes))
        assertTrue(stack.client.fileService.defaultFileSystem.createFolder("/Camera") is TResult.Success)
        assertTrue(
            stack.client.fileService.defaultFileSystem.uploadFile("/Camera", "holiday.jpg", bytes, sourceModifiedAt = 1_000L)
                is TResult.Success,
        )

        val result = stack.repository.addPhotos(listOf(PickedPhoto("a", "IMG_0001.jpg", 2_000L)))

        assertEquals(listOf(AddPhotoOutcome.ALREADY_IN_LIBRARY), result.outcomes)
        assertEquals(emptyList(), stack.source.uploads, "nothing was uploaded")
        assertEquals(listOf("/Camera/holiday.jpg"), stack.feed().map { it.path })
    }

    @Test
    fun theSamePhotoPickedTwice_inOnePickAndInTheNext_isOnePhoto() = runTest {
        val stack = Stack(this, mapOf("a" to byteArrayOf(1, 1, 1), "b" to byteArrayOf(1, 1, 1)))

        val first = stack.repository.addPhotos(
            listOf(PickedPhoto("a", "IMG_0001.jpg", 2_000L), PickedPhoto("b", "IMG_0001 copy.jpg", 2_000L)),
        )
        val second = stack.repository.addPhotos(listOf(PickedPhoto("a", "IMG_0001.jpg", 2_000L)))

        assertEquals(listOf(AddPhotoOutcome.ADDED, AddPhotoOutcome.ALREADY_IN_LIBRARY), first.outcomes)
        assertEquals(listOf(AddPhotoOutcome.ALREADY_IN_LIBRARY), second.outcomes)
        assertEquals(1, stack.feed().size)
    }

    @Test
    fun withNoSync_aPhotoIsAddedOnceItIsOnTheDevice_notWhenTheRelayAnswers() = runTest {
        val uploads = CoroutineScope(coroutineContext + kotlinx.coroutines.Job())
        val stack = Stack(this, mapOf("a" to byteArrayOf(1), "b" to byteArrayOf(2)), uploadScope = uploads)
        // The relay never answers: without the early return this test does not end.
        stack.source.relayPush = kotlinx.coroutines.CompletableDeferred()

        val result = stack.repository.addPhotos(
            listOf(PickedPhoto("a", "IMG_0001.jpg", 2_000L), PickedPhoto("b", "IMG_0001.jpg", 3_000L)),
        )

        assertEquals(listOf(AddPhotoOutcome.ADDED, AddPhotoOutcome.ADDED), result.outcomes)
        assertEquals(setOf("$folder/IMG_0001.jpg", "$folder/IMG_0001 (2).jpg"), stack.feed().map { it.path }.toSet())
        uploads.cancel()
    }

    @Test
    fun twoAddsStartedTogether_ofTheSamePhoto_writeItOnce() = runTest {
        val stack = Stack(this, mapOf("a" to byteArrayOf(7, 7), "b" to byteArrayOf(7, 7)))
        stack.source.yields = true

        val first = async { stack.repository.addPhotos(listOf(PickedPhoto("a", "IMG_0001.jpg", 2_000L))) }
        val second = async { stack.repository.addPhotos(listOf(PickedPhoto("b", "IMG_0001.jpg", 2_000L))) }

        assertEquals(
            listOf(AddPhotoOutcome.ADDED, AddPhotoOutcome.ALREADY_IN_LIBRARY),
            (first.await().outcomes + second.await().outcomes).sortedBy { it.ordinal },
        )
        assertEquals(1, stack.feed().size)
    }

    @Test
    fun aRunLongerThanTheUploadsAllowedInFlight_stillAddsEveryPhoto() = runTest {
        val uploads = CoroutineScope(coroutineContext + kotlinx.coroutines.Job())
        val files = (1..5).associate { "p$it" to byteArrayOf(it.toByte()) }
        val stack = Stack(this, files, uploadScope = uploads)
        // No upload ever ends: the run goes on after its wait, and no photo is lost to the bound.
        stack.source.relayPush = kotlinx.coroutines.CompletableDeferred()

        val result = stack.repository.addPhotos(files.keys.map { PickedPhoto(it, "$it.jpg", 2_000L) })

        assertEquals(5, result.added)
        assertEquals(5, stack.feed().size)
        uploads.cancel()
    }

    @Test
    fun aDifferentPhotoUnderATakenName_isKeptUnderANumberedName() = runTest {
        val stack = Stack(this, mapOf("a" to byteArrayOf(1), "b" to byteArrayOf(2)))

        val result = stack.repository.addPhotos(
            listOf(PickedPhoto("a", "IMG_0001.jpg", 2_000L), PickedPhoto("b", "IMG_0001.jpg", 3_000L)),
        )

        assertEquals(listOf(AddPhotoOutcome.ADDED, AddPhotoOutcome.ADDED), result.outcomes)
        assertEquals(
            setOf("$folder/IMG_0001.jpg", "$folder/IMG_0001 (2).jpg"),
            stack.feed().map { it.path }.toSet(),
        )
    }

    @Test
    fun aFileThatCannotBeRead_failsAlone_andTheRestAreAdded() = runTest {
        val stack = Stack(this, mapOf("b" to byteArrayOf(2)))
        val progress = mutableListOf<Int>()

        val result = stack.repository.addPhotos(
            listOf(PickedPhoto("gone", "IMG_0001.jpg", null), PickedPhoto("b", "IMG_0002.jpg", 3_000L)),
            onProgress = { progress += it },
        )

        assertEquals(listOf(AddPhotoOutcome.FAILED, AddPhotoOutcome.ADDED), result.outcomes)
        assertEquals(listOf(1, 2), progress)
        assertEquals(1, result.failed)
        assertEquals(1, result.added)
    }

    @Test
    fun withNoDeviceLabel_nothingIsWritten_andEveryPhotoFails() = runTest {
        val stack = Stack(this, mapOf("a" to byteArrayOf(1)), label = null)

        val result = stack.repository.addPhotos(listOf(PickedPhoto("a", "IMG_0001.jpg", 2_000L)))

        assertEquals(listOf(AddPhotoOutcome.FAILED), result.outcomes)
        assertEquals(emptyList(), stack.source.uploads)
    }

    @Test
    fun aRepositoryThatIsNotConnected_failsEveryPhoto_neverAnEmptySuccess() = runTest {
        val result = NotConnectedPhotosRepository().addPhotos(listOf(PickedPhoto("a", "IMG_0001.jpg", null)))

        assertEquals(listOf(AddPhotoOutcome.FAILED), result.outcomes)
    }

    @Test
    fun aNumberedNameKeepsItsExtension() {
        assertEquals("IMG_0042 (2).HEIC", numberedFileName("IMG_0042.HEIC", 2))
        assertEquals("notes (3)", numberedFileName("notes", 3))
        assertEquals(".hidden (2)", numberedFileName(".hidden", 2))
    }
}
