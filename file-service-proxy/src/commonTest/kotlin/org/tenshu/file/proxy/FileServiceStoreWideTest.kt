package org.tenshu.file.proxy

import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.file.test.createFileTestRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * `core-session-proxy-context.md` SC1b, group C: the file service's store-wide policy observers are
 * one copy on the proxy, installed by `initFileService` once whichever session runs it first, so a
 * delete through either app session or the proxy caller (as ingest deletes) reaches each once.
 */
class FileServiceStoreWideTest {

    private class Recorded : OrphanedBytesRecorder {
        val paths = mutableListOf<String>()
        override fun record(path: String) {
            paths += path
        }
    }

    private val recorded = Recorded()
    private val proxy = TestProxy(schemaRegistry = createFileTestRegistry())
    private val drive = proxy.clientRegistry.getExecutionContext("app.drive")
        .apply { initFileService(orphanedBytesRecorder = recorded) }
    private val photos = proxy.clientRegistry.getExecutionContext("app.photos")
        .apply { initFileService(orphanedBytesRecorder = recorded) }
    private val store = proxy.clientRegistry.proxy

    @Test
    fun theIngestedDeleteRecorderIsOneCopyOnTheProxy() {
        assertEquals(
            listOf("proxy"),
            storeWideCopiesOf(store, listOf(drive, photos, store.caller)) { it is IngestedDeleteRecorder },
        )
    }

    @Test
    fun theFileHistoryPolicyObserverIsOneCopyOnTheProxy() {
        assertEquals(
            listOf("proxy"),
            storeWideCopiesOf(store, listOf(drive, photos, store.caller)) { it is FileHistoryPolicyObserver },
        )
        assertSame(store.caller, store.observerRegistry.ofType<FileHistoryPolicyObserver>().single().executionContext, "not built on the proxy caller")
    }

    @Test
    fun theDeletedFolderSubtreeReaperIsOneCopyOnTheProxy() {
        assertEquals(
            listOf("proxy"),
            storeWideCopiesOf(store, listOf(drive, photos, store.caller)) { it is DeletedFolderSubtreeReaper },
        )
        assertSame(store.caller, store.observerRegistry.ofType<DeletedFolderSubtreeReaper>().single().executionContext, "not built on the proxy caller")
    }

    /** An ingested delete through the proxy caller, and a dot-segment row's delete through either session, each once. */
    @Test
    fun eachDeleteIsRecordedOnce_whoeverMadeIt() {
        store.caller.deleteData(fileId("/from-a-peer.jpg"), WriteOrigin.SYNC_INGEST)
        drive.deleteData(fileId("/a/./drive.jpg"), WriteOrigin.USER)
        photos.deleteData(fileId("/b/./photos.jpg"), WriteOrigin.USER)

        assertEquals(listOf("/from-a-peer.jpg", "/a/drive.jpg", "/b/photos.jpg"), recorded.paths)
    }

    private fun fileId(path: String) =
        DataId.StringDataId.create(context = proxy.tContext, type = File.ID, keyValue = path)
}
