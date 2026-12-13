package app.tenshu.drive.data

import app.tenshu.drive.domain.LogUnexpectedErrorUseCase
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TaskHandle
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.storage.client.status
import org.tenshu.storage.client.storageService
import org.tenshu.storage.proxy.StorageFigures
import org.tenshu.storage.test.FakeStorageProvider
import org.tenshu.storage.test.createStorageProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The folder-upload Tier-3 pre-flight against the real `CheckCapacity` op (ADR 0019).
 *
 * ⚠⚠ A device with no storage plan uploads local-first, so a folder must go through exactly as
 * its files do one at a time. The pre-flight once answered "does not fit" for a planless realm,
 * and every *Folder upload* ended in "Not enough storage to upload this folder".
 *
 * The picked folder holds only online-only files and the cloud prompt answers *Cancel*: that prompt
 * comes straight after the pre-flight, so reaching it proves the pre-flight let the job through,
 * and cancelling there ends the walk before any file-service op is needed.
 */
class FolderUploadStoragePreflightTest {

    @Test
    fun noStoragePlan_folderUploadPassesThePreflight() = runTest {
        val client = clientOf(
            createStorageProxy(
                FakeStorageProvider(StorageFigures(hasStorage = false, usedBytes = 0L, limitBytes = 0L)),
                backgroundScope,
            ),
        )
        client.storageService.status().filterNotNull().first()

        var prompted = false
        val result = repository(client).uploadFolder(
            uriString = "/picked/Holiday",
            folderPath = "/",
            onProgress = {},
            onConflict = { error("no conflict expected") },
            onCloudPreflight = { prompted = true; CloudPreflightDecision.Cancel },
        )

        assertIs<RepositoryResult.Success<FolderUploadSummary>>(result)
        assertTrue(prompted, "a planless folder upload must get past the storage pre-flight")
    }

    @Test
    fun overQuota_folderUploadIsStillRefusedUpFront() = runTest {
        // 2 × 600 bytes into 1 000 - 400 = 600 bytes of room.
        val client = clientOf(
            createStorageProxy(
                FakeStorageProvider(StorageFigures(hasStorage = true, usedBytes = 400L, limitBytes = 1_000L)),
                backgroundScope,
            ),
        )
        client.storageService.status().filterNotNull().first()

        var prompted = false
        val result = repository(client).uploadFolder(
            uriString = "/picked/Holiday",
            folderPath = "/",
            onProgress = {},
            onConflict = { error("no conflict expected") },
            onCloudPreflight = { prompted = true; CloudPreflightDecision.Cancel },
        )

        val error = assertIs<RepositoryResult.Error>(result).error
        val insufficient = assertIs<RepositoryError.InsufficientStorage>(error)
        assertEquals(1_200L, insufficient.requiredBytes)
        assertEquals(600L, insufficient.availableBytes)
        assertTrue(!prompted, "an over-quota folder is refused before any prompt or work")
    }

    private fun repository(client: TenshuClient) = TenshuFilesRepository(
        client = client,
        fileMapper = FileMapper(),
        logUnexpectedError = LogUnexpectedErrorUseCase(),
        delegate = TwoOnlineOnlyFiles,
    )

    private fun clientOf(proxy: TestProxy): TenshuClient = DefaultTenshuClient(
        TenshuEnvironment(
            taskExecutor = proxy.localTaskExecutor,
            schemaRegistry = proxy.schemaRegistry,
            tContext = proxy.tContext,
            requestChainFactory = { ctx -> LocalRequestChain(proxy.localTaskExecutor, ctx) },
        ),
    )
}

/** A picked folder of two 600-byte cloud placeholders; no file is ever read. */
private object TwoOnlineOnlyFiles : FilesRepositoryPlatformDelegate {

    override fun getPlatformFileName(uriString: String): String = uriString.substringAfterLast('/')

    override suspend fun listFolderEntries(uriString: String): FolderListing = FolderListing(
        rootFolderName = "Holiday",
        entries = listOf("a.jpg", "b.jpg").map { name ->
            FolderEntry(
                relativePath = name,
                isDirectory = false,
                fileName = name,
                leafUriString = "$uriString/$name",
                sizeBytes = 600L,
                isOnlineOnly = true,
            )
        },
    )

    override suspend fun uploadPlatformFile(
        client: TenshuClient,
        parentPath: String,
        fileName: String,
        uriString: String,
    ): TResult<Data?> = error("no file is uploaded once the cloud prompt cancels")

    override suspend fun replacePlatformFile(
        client: TenshuClient,
        parentPath: String,
        fileName: String,
        uriString: String,
    ): TResult<Data?> = error("no file is uploaded once the cloud prompt cancels")

    override suspend fun uploadPlatformFileCancellable(
        client: TenshuClient,
        parentPath: String,
        fileName: String,
        uriString: String,
    ): TaskHandle<Data?> = error("no file is uploaded once the cloud prompt cancels")

    override suspend fun replacePlatformFileCancellable(
        client: TenshuClient,
        parentPath: String,
        fileName: String,
        uriString: String,
    ): TaskHandle<Data?> = error("no file is uploaded once the cloud prompt cancels")

    override suspend fun contentHashOf(uriString: String): String? = null
}
