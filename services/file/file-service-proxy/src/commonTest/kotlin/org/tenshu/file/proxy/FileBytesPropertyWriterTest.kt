package org.tenshu.file.proxy

import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.DelegatingExternalPropertyWriter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.common.FileContentSyncEmitter
import kotlinx.coroutines.test.runTest
import kotlin.test.assertFalse
import org.tenshu.core.entity.DataId
import org.tenshu.core.toTByteArray
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.ContentHash
import org.tenshu.core.file.Data
import org.tenshu.core.file.GetStoredText
import org.tenshu.core.file.TextLayer
import org.tenshu.core.file.File
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.file.test.createFileProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Phase 3b.2b of `docs/proposals/drive-shared-realm-file-model.md` (additive model):
 * the joiner-side `FileBytesPropertyWriter` now also handles a **shared-realm** file's
 * content slot ([SharedFile.DATA_PROPERTY_ID]). A realm member has no personal path
 * for the file, so the writer reassembles bytes under a deterministic realm
 * byte-path keyed by `(realmId, fileId)` (`/.shared/$realmId/$fileId`) — the path the
 * `FileContentManifestApplier` promotes the verified file onto.
 *
 * (Personal `File` resolution is unchanged — it still returns the file's own path.)
 */
class FileBytesPropertyWriterTest {

    @Test
    fun supportsBothPersonalAndSharedFileDataSlots() {
        val proxy = createFileProxy()
        val writer = FileBytesPropertyWriter(proxy.fileDatabase)

        assertTrue(writer.supports(File.Data.id), "personal File.Data slot")
        assertTrue(writer.supports(SharedFile.DATA_PROPERTY_ID), "shared-realm SharedFile data slot")
        assertTrue(!writer.supports("tenshu/some/other/property"), "unrelated property not supported")
    }

    @Test
    fun resolvesSharedFileToARealmBytePath() {
        val proxy = createFileProxy()
        val writer = FileBytesPropertyWriter(proxy.fileDatabase)

        proxy.sessionContext.saveData(
            Entity.create<SharedFile>(
                context = proxy.tContext,
                composite = SharedFile.create(
                    context = proxy.tContext,
                    realmId = "realm-owner-1",
                    fileId = "file-abc",
                    name = "cat.jpg",
                    isFolder = false,
                ),
            )
        )
        val sharedFileDataId = DataId.StringDataId.create(
            context = proxy.tContext,
            type = SharedFile.ID,
            keyValue = SharedFile.compositeKey("realm-owner-1", "file-abc"),
        )

        val path = writer.resolveExternalPath(
            sessionContext = proxy.sessionContext,
            targetEntityId = sharedFileDataId,
            propertyId = SharedFile.DATA_PROPERTY_ID,
        )

        // Deterministic, realm-scoped, decoupled from the human name (which is on the
        // SharedFile's `name`); the reserved prefix never collides with a personal path.
        assertEquals("/.shared/realm-owner-1/file-abc", path)
    }

    @Test
    fun resolvesPersonalFileToItsOwnPath() {
        val proxy = createFileProxy()
        val writer = FileBytesPropertyWriter(proxy.fileDatabase)

        proxy.sessionContext.saveData(
            Entity.create<File>(
                context = proxy.tContext,
                composite = File.create(proxy.tContext, "/photos/a.jpg"),
            )
        )
        val fileDataId = DataId.StringDataId.create(
            context = proxy.tContext,
            type = File.ID,
            keyValue = "/photos/a.jpg",
        )

        val path = writer.resolveExternalPath(
            sessionContext = proxy.sessionContext,
            targetEntityId = fileDataId,
            propertyId = File.Data.id,
        )
        assertEquals("/photos/a.jpg", path)
    }

    @Test
    fun resolveContentId_forSharedFile_returnsItsContentIdWhenSet_elseNull() {
        val proxy = createFileProxy()
        val writer = FileBytesPropertyWriter(proxy.fileDatabase)

        // A content-addressed SharedFile (3-2a): resolveContentId returns its contentId,
        // routing the manifest through the content plane.
        proxy.sessionContext.saveData(
            Entity.create<SharedFile>(
                context = proxy.tContext,
                composite = SharedFile.create(
                    context = proxy.tContext,
                    realmId = "realm-owner-1",
                    fileId = "file-addressed",
                    name = "cat.jpg",
                    isFolder = false,
                    contentId = "content-xyz",
                ),
            )
        )
        assertEquals(
            "content-xyz",
            writer.resolveContentId(
                proxy.sessionContext,
                DataId.StringDataId.create(
                    proxy.tContext, SharedFile.ID,
                    SharedFile.compositeKey("realm-owner-1", "file-addressed"),
                ),
                SharedFile.DATA_PROPERTY_ID,
            ),
            "a SharedFile with a contentId routes through the content plane",
        )

        // A legacy / folder SharedFile (empty contentId): falls back to the mailbox path.
        proxy.sessionContext.saveData(
            Entity.create<SharedFile>(
                context = proxy.tContext,
                composite = SharedFile.create(
                    context = proxy.tContext,
                    realmId = "realm-owner-1",
                    fileId = "file-legacy",
                    name = "old.jpg",
                    isFolder = false,
                ),
            )
        )
        assertNull(
            writer.resolveContentId(
                proxy.sessionContext,
                DataId.StringDataId.create(
                    proxy.tContext, SharedFile.ID,
                    SharedFile.compositeKey("realm-owner-1", "file-legacy"),
                ),
                SharedFile.DATA_PROPERTY_ID,
            ),
            "an empty contentId falls back to the legacy mailbox path",
        )
    }

    @Test
    fun resolvesNullForUnknownEntity() {
        val proxy = createFileProxy()
        val writer = FileBytesPropertyWriter(proxy.fileDatabase)
        val missing = DataId.StringDataId.create(
            context = proxy.tContext,
            type = SharedFile.ID,
            keyValue = SharedFile.compositeKey("realm-owner-1", "never-saved"),
        )
        assertNull(
            writer.resolveExternalPath(proxy.sessionContext, missing, SharedFile.DATA_PROPERTY_ID),
            "an unsynced entity resolves to null (entity-before-bytes tolerance)",
        )
    }

    /** `drive-streaming-preview.md` §3.6: only a shared file's content keeps a verified-copy record. */
    @Test
    fun onlyASharedFile_hasAVerifiedCopyRecord() {
        val proxy = createFileProxy()
        val writer = FileBytesPropertyWriter(proxy.fileDatabase)
        val shared = saveSharedFile(proxy, "realm-1", "file-1")
        proxy.sessionContext.saveData(
            Entity.create<File>(context = proxy.tContext, composite = File.create(proxy.tContext, "/photos/a.jpg")),
        )
        val personal = DataId.StringDataId.create(proxy.tContext, File.ID, "/photos/a.jpg")

        assertEquals(
            "/.shared/realm-1/file-1.tenshu-verified",
            writer.verifiedCopyRecordPath(proxy.sessionContext, shared, SharedFile.DATA_PROPERTY_ID),
        )
        assertNull(writer.verifiedCopyRecordPath(proxy.sessionContext, personal, File.Data.id), "a personal file")
    }

    /** ⚠⚠ Bytes written without the in-order gate must not stand under a record that vouched for others. */
    @Test
    fun writingAnEntityBlocksBytes_dropsTheRecord() {
        val proxy = createFileProxy()
        val writer = FileBytesPropertyWriter(proxy.fileDatabase)
        val shared = saveSharedFile(proxy, "realm-1", "file-1")
        proxy.fileDatabase.writeRawByteArray("/.shared/realm-1/file-1.tenshu-verified", byteArrayOf(1))

        writer.write(
            proxy.sessionContext,
            shared,
            SharedFile.DATA_PROPERTY_ID,
            byteArrayOf(9, 9).toTByteArray(proxy.tContext),
        )

        assertNull(proxy.fileDatabase.readBytes("/.shared/realm-1/file-1.tenshu-verified"))
        assertEquals(2, proxy.fileDatabase.readBytes("/.shared/realm-1/file-1")?.get()?.size)
    }

    /**
     * `drive-content-search.md` §24: the extracted-text slot is routed like a thumbnail rung, keyed by
     * the file's content, and ⚠⚠ never under the file's own content id or hash.
     */
    @Test
    fun aTextSlot_isKeyedByContent_underItsOwnDerivedId_neverTheFilesOwn() {
        val proxy = createFileProxy()
        val writer = FileBytesPropertyWriter(proxy.fileDatabase)
        proxy.sessionContext.saveData(
            Entity.create<File>(context = proxy.tContext, composite = File.create(proxy.tContext, "/docs/a.pdf")) {
                set(File.ContentId, "cid-1")
                set(File.ContentHash, "hash-of-the-pdf")
            }
        )
        val dataId = DataId.StringDataId.create(context = proxy.tContext, type = File.ID, keyValue = "/docs/a.pdf")

        assertTrue(writer.supports(File.TextLayer.id))
        assertEquals("/.text/cid-1/layer", writer.resolveExternalPath(proxy.sessionContext, dataId, File.TextLayer.id))
        val textId = writer.resolveContentId(proxy.sessionContext, dataId, File.TextLayer.id)
        assertEquals(FileBytesPropertyWriter.derivedTextContentId("cid-1", GetStoredText.KIND_LAYER), textId)
        assertTrue(textId != "cid-1", "the file's own manifest address")
        assertNull(writer.resolveContentHash(proxy.sessionContext, dataId, File.TextLayer.id), "the PDF's hash would fail every text blob's integrity check")
    }

    @Test
    fun aTextSlotOnASharedFile_hasNoAddress() {
        val proxy = createFileProxy()
        val writer = FileBytesPropertyWriter(proxy.fileDatabase)
        val sharedId = saveSharedFile(proxy, realmId = "realm-1", fileId = "file-1")
        assertNull(writer.resolveContentId(proxy.sessionContext, sharedId, File.TextLayer.id))
    }

    private fun saveSharedFile(proxy: org.tenshu.core.common.TestProxy, realmId: String, fileId: String): DataId {
        proxy.sessionContext.saveData(
            Entity.create<SharedFile>(
                context = proxy.tContext,
                composite = SharedFile.create(
                    context = proxy.tContext,
                    realmId = realmId,
                    fileId = fileId,
                    name = "cat.jpg",
                    isFolder = false,
                    contentId = "content-1",
                ),
            )
        )
        return DataId.StringDataId.create(proxy.tContext, SharedFile.ID, SharedFile.compositeKey(realmId, fileId))
    }

    /**
     * ⚠⚠ What a finished download may replace. Asked through the fan-out every host wires, which answers for the property's
     * own writer or not at all.
     */
    @Test
    fun aDownloadReplacesAnOlderCopy_andNothingTheUserStillNeeds() = runTest {
        val queued = mutableSetOf<String>()
        val holder = SyncBlockEmitterHolder().also {
            it.fileContentEmitter = object : FileContentSyncEmitter {
                override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String) = true
                override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String) = true
                override suspend fun hasQueuedContentAt(filePath: String) = filePath in queued
            }
        }
        val proxy = createFileProxy(backgroundScope)
        val files = proxy.fileDatabase
        var storedAs = "/doc"
        val disk = object : FileDatabase by files {
            override fun storedPath(filePath: String) = storedAs
        }
        val writer = DelegatingExternalPropertyWriter(FileBytesPropertyWriter(disk, holder))
        val id = DataId.StringDataId.create(proxy.tContext, File.ID, "/doc")
        proxy.sessionContext.saveData(
            Entity.create<File>(proxy.tContext, File.create(proxy.tContext, "/doc")) { set(File.ContentId, "new") },
        )
        suspend fun replace(contentId: String = "new", path: String = "/doc"): Boolean {
            var ran = false
            val answer = writer.replacing(proxy.sessionContext, id, File.Data.id, contentId, path) { true.also { ran = true } }
            assertEquals(ran, answer)
            return answer
        }

        files.writeRawByteArray("/doc", byteArrayOf(1))
        assertTrue(replace(), "an older copy nobody needs")
        assertFalse(replace(contentId = "old"), "the row names another content by now")
        assertFalse(replace(path = "/before-the-move"), "the file is elsewhere by now")

        queued += "/doc"
        assertFalse(replace(), "still to be uploaded")
        queued.clear()

        storedAs = "/DOC"
        assertTrue(replace(), "no file has that name")
        proxy.sessionContext.saveData(Entity.create<File>(proxy.tContext, File.create(proxy.tContext, "/DOC")) { })
        assertFalse(replace(), "another file's bytes")
        storedAs = "/doc"

        runCatching {
            LocalFileWrites.writing(files, "/doc") {
                it.begins()
                assertFalse(replace(), "being written")
                files.writeRawByteArray("/doc", byteArrayOf(1, 2))
                error("cut off")
            }
        }
        assertFalse(replace(), "what a write that was cut off left")

        files.deleteFile("/doc")
        assertTrue(replace(), "nothing here to lose")
        assertFalse(LocalFileWrites.isUnfinished(files, "/doc"), "and the mark of the lost write goes with it")
    }
}
