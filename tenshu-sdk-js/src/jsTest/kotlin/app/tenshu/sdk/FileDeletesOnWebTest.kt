@file:OptIn(DelicateCoroutinesApi::class)

package app.tenshu.sdk

import app.tenshu.sdk.internal.FilesPlugin
import app.tenshu.sdk.internal.JsRuntime
import app.tenshu.sdk.internal.RuntimeContext
import app.tenshu.sdk.internal.deleteWithKeys
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.file.system.MoveFile
import org.tenshu.core.file.system.MoveNeedsLocalBytesError
import org.tenshu.core.toTString
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.proxy.SyncHealthHolder
import kotlin.js.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A delete, rename or move in the browser queues a tombstone, so the user's other devices drop the
 * old row. ⚠⚠ The file operations take the emitter as an optional argument: without it they still
 * succeed here, and every other device keeps showing the file at its old place.
 */
class FileDeletesOnWebTest : SdkRuntimeTest() {

    @Test
    fun aDeletedFile_isDeletedElsewhereToo() = withRealm {
        val path = upload()
        val queued = tombstonesAddedBy { assertTrue(FileSystem.delete(path).await(), "delete $path") }
        assertEquals(listOf(File.ID), queued)
    }

    @Test
    fun aRenamedFile_leavesItsOldNameElsewhereToo() = withRealm {
        val path = upload()
        val queued = tombstonesAddedBy { assertTrue(FileSystem.rename(path, "renamed-${stamp()}.bin").await(), "rename $path") }
        assertEquals(listOf(File.ID), queued)
    }

    /** The keys load in the background after the page opens, so a delete waits for them. */
    @Test
    fun aDeleteBeforeTheKeysAreIn_waitsAndReachesTheOtherDevices() = withRealm {
        val path = upload()
        val phrase = assertNotNull(JsRuntime.syncManager.getRecoveryPhrase(), "precondition: a phrase to load again")
        JsRuntime.syncManager.lock()
        val queued = tombstonesAddedBy {
            val deleted = FileSystem.delete(path)
            delay(300)
            assertTrue(exists(path), "nothing is removed before the keys are in")
            JsRuntime.syncManager.initialize(phrase)
            assertTrue(deleted.await(), "delete $path")
        }
        assertEquals(listOf(File.ID), queued)
    }

    @Test
    fun aDeleteWhoseKeysNeverArrive_removesNothing() = withRealm {
        val path = upload()
        val phrase = assertNotNull(JsRuntime.syncManager.getRecoveryPhrase(), "precondition: a phrase to load again")
        JsRuntime.syncManager.lock()
        try {
            assertIs<TResult.Failure<*>>(deleteWithKeys(path, waitMillis = 200))
            assertTrue(exists(path), "the file is still here")
        } finally {
            JsRuntime.syncManager.initialize(phrase)
        }
    }

    /** One for the folder: each device removes what was inside it. */
    @Test
    fun aDeletedFolder_queuesOneTombstoneForTheFolder() = withRealm {
        val folder = folder()
        upload(folder)
        upload(folder)
        val queued = tombstonesAddedBy { assertTrue(FileSystem.delete(folder).await(), "delete $folder") }
        assertEquals(listOf(File.ID), queued)
    }

    /** Every member changes its path, so every old path is retired. */
    @Test
    fun aMovedFolder_retiresEveryOldPath() = withRealm {
        val folder = folder()
        upload(folder)
        upload(folder)
        val target = folder()
        val queued = tombstonesAddedBy { assertTrue(FileSystem.move(folder, target).await(), "move $folder") }
        assertEquals(listOf(File.ID, File.ID, File.ID), queued)
    }

    /**
     * The move refusal a device needs once its moves do retire the old path
     * (`content-plane-cr2-b6-spec.md` D3): offline, a file whose bytes are not here stays put.
     */
    @Test
    fun anOfflineMoveOfAFileNotHeldHere_isRefused() = withRealm {
        val path = upload()
        JsRuntime.fileDatabase.deleteFile(path)
        // ⚠ A holder of its own: the runtime's is rewritten by every sync tick.
        val offline = SyncHealthHolder().apply {
            onTickComplete(online = false, relayConfirmedReachable = false, relaySyncConfigured = true, pendingBlockCount = 0, lastSyncedAtMillis = null)
        }
        val runtime = object : RuntimeContext by JsRuntime {
            override val syncHealthHolder = offline
        }
        val move = assertNotNull(assertNotNull(FilesPlugin.operationFactory(runtime))(MoveFile.ID))
        try {
            assertIs<AsyncOperationImplementation>(move).execute<Data?>(
                sessionContext = JsRuntime.sessionContext,
                operationContext = null,
                implementationFactory = JsRuntime.sessionContext.implementationFactory,
                caller = null,
                params = mapOf(
                    MoveFile.Params.SOURCE_PATH to path.toTString(JsRuntime.sessionContext.context),
                    MoveFile.Params.TARGET_PATH to "/moved-${stamp()}.bin".toTString(JsRuntime.sessionContext.context),
                ),
            )
            fail("the move went through")
        } catch (e: TenshuException) {
            assertIs<MoveNeedsLocalBytesError>(e.error)
        }
    }

    /** The holder the move asks is the one the scheduler writes, or it answers "offline" for ever. */
    @Test
    fun theMoveReadsTheSchedulersOwnHealth() = withRealm {
        JsRuntime.syncSchedulerHolder.scheduler!!.drainNow()
        assertNotNull(JsRuntime.syncHealthHolder.current().relaySyncConfigured, "no tick has reported here")
    }

    private fun exists(path: String) = JsRuntime.fileDatabase.readBytes(path) != null

    private fun stamp() = "${Date.now().toLong()}-${(0..999_999).random()}"

    private suspend fun folder(): String {
        val path = "/deletes-${stamp()}"
        assertTrue(FileSystem.createFolder(path).await(), "create $path")
        return path
    }

    private suspend fun upload(parent: String = "/"): String {
        val name = "deletes-${stamp()}.bin"
        assertTrue(FileSystem.uploadFile(parent, name, stamp().encodeToByteArray()).await(), "upload $name")
        return if (parent == "/") "/$name" else "$parent/$name"
    }

    /** The target types of the tombstones [change] adds to the outbound queue. The relay is unreachable, so they stay. */
    private suspend fun tombstonesAddedBy(change: suspend () -> Unit): List<String> {
        val before = tombstones().map { it.blockId.get() }.toSet()
        change()
        return tombstones().filter { it.blockId.get() !in before }.map { it.targetEntityType.get() }
    }

    private fun tombstones(): List<DeleteBlock> {
        val session = JsRuntime.sessionContext
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = session.context,
                type = DeleteBlock.ID,
                relationId = SyncService.Collections.PENDING_TOMBSTONES,
            ),
            isEntity = false,
            elementSchemaId = DeleteBlock.ID,
        )
        return session.database.getArrayData(ref)?.toList().orEmpty().filterIsInstance<DeleteBlock>()
    }

    private fun withRealm(body: suspend () -> Unit) = GlobalScope.promise { inARealm(body) }
}
