package app.tenshu.ingest.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onStart
import org.tenshu.core.Data
import org.tenshu.core.TError
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.file.system.AlreadyExistsError
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.fold
import org.tenshu.core.get
import org.tenshu.core.messageOrNull
import org.tenshu.file.client.fileService
import org.tenshu.storage.client.status
import org.tenshu.storage.client.storageService
import org.tenshu.sync.SyncHealthStatus
import org.tenshu.sync.client.syncHealth
import org.tenshu.sync.client.syncService
import org.tenshu.sync.client.withBulkWriteTask
import org.tenshu.sync.syncNow

/**
 * How a platform turns a backup candidate's source reference into bytes. The two questions the
 * drain asks of a platform; everything else about an upload is [RealmBackupDataPlane]'s.
 */
interface BackupUploadSource {

    /** [BackupDataPlane.contentHashOf]: `null` is "could not read", never "no match". */
    suspend fun contentHashOf(uriString: String): String?

    /**
     * Upload [uriString] to `parentPath/fileName`, with a plain upload operation: inside the
     * drain's task a cancelled caller stops the file in flight (`file-remove-bg-upload-variants.md`).
     * ⚠ May throw for a source that cannot be read; the caller turns that into a failed upload.
     */
    suspend fun upload(
        client: TenshuClient,
        parentPath: String,
        fileName: String,
        uriString: String,
    ): TResult<Data?>
}

/**
 * The backup's upload path over a realm: the one [BackupDataPlane] every app that drains uses
 * (`photos-ios-standalone-library.md` §6.3). Drive's repository forwards its backup members here,
 * and an app with no Drive repository (Photos on iPhone) uses it as it is.
 */
class RealmBackupDataPlane(
    private val client: TenshuClient,
    private val source: BackupUploadSource,
) : BackupDataPlane {

    override suspend fun <T> withBulkUploadTask(kind: String, block: suspend () -> T): T =
        client.withBulkWriteTask(kind) { block() }

    /** Folders are created top-down; one that exists already is left as it is. */
    override suspend fun ensureBackupDestination(parentPath: String) {
        var current = ""
        for (segment in parentPath.split("/").filter { it.isNotBlank() }) {
            current = "$current/$segment"
            client.fileService.defaultFileSystem.createFolder(current)
        }
    }

    override suspend fun contentHashOf(uriString: String): String? = source.contentHashOf(uriString)

    /**
     * ⚠⚠ A file already at its destination is [BackupUploadOutcome.Skipped], whatever any setting
     * says. This is what keeps one photo from being stored twice when two apps on a phone, or two
     * drains of one app, offer the same asset: both write `/Backup/<device>/<bucket>/<name>`.
     *
     * ⚠ A source that cannot be read throws while the op's arguments are built, before any
     * [TResult] exists; it is a failed upload here, never an exception in the drain.
     * A cancellation is rethrown; inside [withBulkUploadTask] it has already stopped the file in flight.
     */
    override suspend fun uploadForBackup(
        parentPath: String,
        fileName: String,
        uriString: String,
    ): BackupUploadOutcome = try {
        source.upload(client, parentPath, fileName, uriString).fold(
            onSuccess = { BackupUploadOutcome.Uploaded },
            onFailure = { error ->
                if (error is AlreadyExistsError) BackupUploadOutcome.Skipped
                else BackupUploadOutcome.Failed(error.describe())
            },
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        BackupUploadOutcome.Failed(e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "source could not be read")
    }

    /**
     * ⚠⚠ Joined with sync health: the relay's `507` is the only authority for a realm whose
     * figures still show room ([StorageStatusModel.isFull]).
     *
     * ⚠ The `null` seed on the health flow is load-bearing: `combine` withholds its first value
     * until every source has emitted, so a device with no health row yet would publish no storage
     * status at all, which blanks the backup gate on a cold start.
     */
    override fun storageStatus(): Flow<StorageStatusModel?> =
        combine(
            client.storageService.status(),
            client.syncService.syncHealth().onStart { emit(null) },
        ) { status, health ->
            status?.let {
                StorageStatusModel(
                    hasStorage = it.hasStorage.get(),
                    usedBytes = it.usedBytes.get(),
                    limitBytes = it.limitBytes.get(),
                    relayRejected = health?.connectivity?.get() ==
                        SyncHealthStatus.CONNECTIVITY_STORAGE_FULL,
                )
            }
        }.flowOn(Dispatchers.Default)

    /** The proxy's one-shot "sync now over cellular". Best-effort: a failure is logged. */
    override suspend fun uploadOverMeteredOnce() {
        val result = client.syncService.syncNow()
        if (result is TResult.Failure) println("backup -> syncNow (over cellular, once) failed: ${result.error}")
    }

    /** Message first: for a typed throw the message is the error id, and elsewhere it is a sentence. */
    private fun TError.describe(): String =
        messageOrNull()?.takeIf { it.isNotBlank() } ?: schema.id.get()
}
