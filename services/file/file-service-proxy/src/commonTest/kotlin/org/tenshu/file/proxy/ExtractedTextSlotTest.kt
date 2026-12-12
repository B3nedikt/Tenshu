package org.tenshu.file.proxy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.OnDemandResolution
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.ExtractedText
import org.tenshu.core.file.ExtractedTextCodec
import org.tenshu.core.file.File
import org.tenshu.core.file.GetStoredText
import org.tenshu.core.file.TextLayer
import org.tenshu.core.file.TextOcr
import org.tenshu.file.test.createFileProxy
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.zip.platformDeflate

/** The text-layer slot as the document pass reaches it (`drive-content-search.md` §24, CS3-D5). */
class ExtractedTextSlotTest {

    private val path = "/Documents/letter.pdf"
    private val layer = GetStoredText.KIND_LAYER
    private val contentId = "content-1"
    private val blobPath = FileBytesPropertyWriter.textPath(contentId, GetStoredText.KIND_LAYER)
    private val published = ExtractedText(extractor = "pdfText/3", text = "dear landlord", truncated = true)

    private class FakeResolver : OnDemandResolution {
        val calls = mutableListOf<String>()
        var onResolve: (String) -> Unit = {}

        override suspend fun resolve(sessionContext: SessionContext, entityId: DataId, propertyId: String, params: TList<Data>?): TResult<Data?> {
            calls += propertyId
            onResolve(propertyId)
            return TResult.Success.create(sessionContext.context, null)
        }
    }

    private class Recording : FileContentSyncEmitter {
        val emits = mutableListOf<Pair<String, String>>()
        var resolvability = ContentResolvability.ABSENT
        val askedAbout = mutableListOf<String>()

        override suspend fun contentResolvability(targetEntityId: DataId, contentId: String): ContentResolvability {
            askedAbout += contentId
            return resolvability
        }
        /** `(propertyId, path, contentId)` of each forced, bound replace. */
        val replaces = mutableListOf<Triple<String, String, String>>()
        var uploads = true

        override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String): Boolean {
            emits += propertyId to filePath
            return true
        }
        override suspend fun replaceFileContent(targetEntityId: DataId, propertyId: String, filePath: String, contentId: String): Boolean {
            replaces += Triple(propertyId, filePath, contentId)
            return uploads
        }
        override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String) = true
    }

    private class Harness(val proxy: TestProxy, val resolver: FakeResolver, val emitter: Recording?, val slot: ExtractedTextSlot)

    private fun TestScope.harness(emitter: Recording? = Recording(), rowContentId: String = contentId): Harness {
        val resolver = FakeResolver()
        val holder = SyncBlockEmitterHolder().apply { fileContentEmitter = emitter }
        val proxy = createFileProxy(backgroundScope, deviceId = "device-1", onDemandResolution = resolver, syncBlockEmitterHolder = holder)
        proxy.sessionContext.saveData(
            Entity.create<File>(context = proxy.tContext, composite = File.create(proxy.tContext, path)) { set(File.ContentId, rowContentId) },
        )
        return Harness(proxy, resolver, emitter, ExtractedTextSlot(proxy.fileDatabase, holder))
    }

    @Test
    fun aPublishedBlob_isFetchedThroughTheSlot_andRead() = runTest {
        val h = harness()
        h.resolver.onResolve = { propertyId ->
            if (propertyId == File.TextLayer.id) h.proxy.fileDatabase.writeRawByteArray(blobPath, ExtractedTextCodec.encode(published))
        }

        assertEquals(ExtractedTextSlot.Read.Present(published), h.slot.read(h.proxy.sessionContext, path, contentId, layer))
        assertEquals(listOf(File.TextLayer.id), h.resolver.calls)
    }

    @Test
    fun aBlobAlreadyHere_isReadWithoutTheNetwork() = runTest {
        val h = harness()
        h.proxy.fileDatabase.writeRawByteArray(blobPath, ExtractedTextCodec.encode(published))

        assertEquals(ExtractedTextSlot.Read.Present(published), h.slot.read(h.proxy.sessionContext, path, contentId, layer))
        assertTrue(h.resolver.calls.isEmpty())
    }

    /** ⚠⚠ Only the relay's own ABSENT is missing: an unreachable relay, or no emitter, is "not now". */
    @Test
    fun onlyAnAnsweredAbsenceIsMissing() = runTest {
        val h = harness()
        assertEquals(ExtractedTextSlot.Read.Missing, h.slot.read(h.proxy.sessionContext, path, contentId, layer))
        assertEquals(listOf(FileBytesPropertyWriter.derivedTextContentId(contentId, GetStoredText.KIND_LAYER)), h.emitter!!.askedAbout)

        for (answer in listOf(ContentResolvability.UNKNOWN, ContentResolvability.RESOLVABLE)) {
            h.emitter.resolvability = answer
            assertEquals(ExtractedTextSlot.Read.NotNow, h.slot.read(h.proxy.sessionContext, path, contentId, layer), "$answer")
        }
        val bare = harness(emitter = null)
        assertEquals(ExtractedTextSlot.Read.NotNow, bare.slot.read(bare.proxy.sessionContext, path, contentId, layer))
    }

    /** A withdrawn blob, or one this reader cannot decode, is missing: a device with the bytes reads again. */
    @Test
    fun aWithdrawnOrUnreadableBlob_isMissing() = runTest {
        val h = harness()
        h.proxy.fileDatabase.writeRawByteArray(blobPath, ExtractedTextCodec.encode(ExtractedText.WITHDRAWN))
        assertEquals(ExtractedTextSlot.Read.Missing, h.slot.read(h.proxy.sessionContext, path, contentId, layer))

        h.proxy.fileDatabase.writeRawByteArray(blobPath, byteArrayOf(9, 9, 9, 9, 9))
        assertEquals(ExtractedTextSlot.Read.Missing, h.slot.read(h.proxy.sessionContext, path, contentId, layer))
    }

    /** ⚠⚠ A file overwritten since the walk is neither read nor published under the old content. */
    @Test
    fun aFileThatMovedOnToOtherContent_isNeitherReadNorPublished() = runTest {
        val h = harness(rowContentId = "content-2")

        assertEquals(ExtractedTextSlot.Read.NotNow, h.slot.read(h.proxy.sessionContext, path, contentId, layer))
        assertEquals(false, h.slot.publish(h.proxy.sessionContext, path, contentId, layer, published))
        assertTrue(h.resolver.calls.isEmpty())
        assertTrue(h.emitter!!.emits.isEmpty() && h.emitter.replaces.isEmpty())
        assertEquals(null, h.proxy.fileDatabase.fileSize(blobPath))
    }

    /**
     * A publish writes the encoded blob and REPLACES what the relay holds under the slot's derived id:
     * forced, because the id stays when the bytes change, and bound to that id.
     */
    @Test
    fun aPublishWritesTheBlob_andReplacesItThroughTheSlot() = runTest {
        val h = harness()

        assertTrue(h.slot.publish(h.proxy.sessionContext, path, contentId, layer, published))

        assertEquals(published, ExtractedTextCodec.decode(h.proxy.fileDatabase.readBytes(blobPath)?.get()))
        assertEquals(
            listOf(Triple(File.TextLayer.id, blobPath, FileBytesPropertyWriter.derivedTextContentId(contentId, GetStoredText.KIND_LAYER))),
            h.emitter!!.replaces,
        )
        assertTrue(h.emitter.emits.isEmpty(), "never the unforced emit")
    }

    /**
     * CS3-D7: a publish is compressed with this platform's deflate wherever it has one (none on the
     * web), and a withdrawal never is.
     */
    @Test
    fun aPublishIsCompressedWithThePlatformsDeflate() = runTest {
        val h = harness()
        val long = published.copy(text = "dear landlord, ".repeat(40))

        assertTrue(h.slot.publish(h.proxy.sessionContext, path, contentId, layer, long))

        val bytes = h.proxy.fileDatabase.readBytes(blobPath)!!.get()
        val expected = if (platformDeflate == null) ExtractedTextCodec.FORMAT else ExtractedTextCodec.FORMAT_DEFLATED
        assertEquals(expected, bytes[0].toInt())
        assertEquals(long, ExtractedTextCodec.decode(bytes))
        assertTrue(h.slot.withdraw(h.proxy.sessionContext, path, contentId, layer))
        assertEquals(ExtractedTextCodec.FORMAT, h.proxy.fileDatabase.readBytes(ExtractedTextSlot.withdrawnPath(contentId, layer))!!.get()[0].toInt())
    }

    /** ⚠ An emit only journalled (a closed Wi-Fi gate, a full quota) is handed over: the drain uploads it. */
    @Test
    fun aJournalledEmit_isHandedOver() = runTest {
        val h = harness()
        h.emitter!!.uploads = false

        assertTrue(h.slot.publish(h.proxy.sessionContext, path, contentId, layer, published))
        assertTrue(h.slot.canPublish())
        assertEquals(false, harness(emitter = null).slot.canPublish())
    }

    /** A store that declines the write (the browser's sealed store before its key): no mark is emitted. */
    @Test
    fun aWriteTheStoreDeclined_isNotPublished() = runTest {
        val h = harness()
        val declining = object : FileDatabase by h.proxy.fileDatabase {
            override fun writeRawByteArray(filePath: String, bytes: ByteArray) = Unit
        }
        val holder = SyncBlockEmitterHolder().apply { fileContentEmitter = h.emitter }
        val slot = ExtractedTextSlot(declining, holder)

        assertEquals(false, slot.publish(h.proxy.sessionContext, path, contentId, layer, published))
        assertEquals(emptyList(), h.emitter!!.replaces, "no mark names a blob that was never written")
    }

    @Test
    fun withNothingToSyncThrough_aPublishWritesNothing() = runTest {
        val h = harness(emitter = null)

        assertEquals(false, h.slot.publish(h.proxy.sessionContext, path, contentId, layer, published))
        assertEquals(null, h.proxy.fileDatabase.fileSize(blobPath))
    }

    /**
     * A withdrawal replaces the slot with the withdrawn blob, forced and bound to the slot's id as a
     * publish is, from a path outside the text tree; the local text goes at once.
     */
    @Test
    fun aWithdrawalReplacesTheSlotWithAWithdrawnBlob() = runTest {
        val h = harness()
        h.slot.publish(h.proxy.sessionContext, path, contentId, layer, published)
        val withdrawnPath = ExtractedTextSlot.withdrawnPath(contentId, layer)

        assertTrue(h.slot.withdraw(h.proxy.sessionContext, path, contentId, layer))

        assertEquals(ExtractedText.WITHDRAWN, ExtractedTextCodec.decode(h.proxy.fileDatabase.readBytes(withdrawnPath)?.get()))
        assertEquals(null, h.proxy.fileDatabase.fileSize(blobPath))
        assertEquals(
            Triple(File.TextLayer.id, withdrawnPath, FileBytesPropertyWriter.derivedTextContentId(contentId, GetStoredText.KIND_LAYER)),
            h.emitter!!.replaces.last(),
        )
    }

    /**
     * ⚠⚠ The withdrawn blob survives the local drop that every check runs under an off: an upload only
     * journalled reads it when the drain runs.
     */
    @Test
    fun aWithdrawnBlob_survivesDroppingTheLocalCopies() = runTest {
        val h = harness()
        h.emitter!!.uploads = false
        h.slot.withdraw(h.proxy.sessionContext, path, contentId, layer)

        h.slot.dropLocalCopies()

        assertTrue(ExtractedTextSlot.withdrawnPath(contentId, layer).startsWith(ExtractedTextSlot.TEXT_ROOT + "/").not())
        assertEquals(ExtractedText.WITHDRAWN, ExtractedTextCodec.decode(h.proxy.fileDatabase.readBytes(ExtractedTextSlot.withdrawnPath(contentId, layer))?.get()))
    }

    /** ⚠ Dropping the local copies deletes every text slot here, and nothing else. */
    @Test
    fun droppingLocalCopies_deletesTheTextSlotsOnly() = runTest {
        val h = harness()
        h.proxy.fileDatabase.writeRawByteArray(blobPath, ExtractedTextCodec.encode(published))
        h.proxy.fileDatabase.writeRawByteArray(path, byteArrayOf(1, 2, 3))

        h.slot.dropLocalCopies()

        assertEquals(null, h.proxy.fileDatabase.fileSize(blobPath))
        assertEquals(3L, h.proxy.fileDatabase.fileSize(path))
    }

    /** The OCR kind goes through its own slot: [File.TextOcr], under its own derived id (§24.10). */
    @Test
    fun theOcrKind_isPublishedAndFetchedThroughItsOwnSlot() = runTest {
        val h = harness()
        val ocr = GetStoredText.KIND_OCR
        val ocrPath = FileBytesPropertyWriter.textPath(contentId, ocr)

        assertTrue(h.slot.publish(h.proxy.sessionContext, path, contentId, ocr, published))

        assertEquals(
            Triple(File.TextOcr.id, ocrPath, FileBytesPropertyWriter.derivedTextContentId(contentId, ocr)),
            h.emitter!!.replaces.single(),
        )
        assertEquals(null, h.proxy.fileDatabase.fileSize(blobPath), "the text layer is untouched")
        h.proxy.fileDatabase.deleteFile(ocrPath)
        h.resolver.onResolve = { propertyId ->
            if (propertyId == File.TextOcr.id) h.proxy.fileDatabase.writeRawByteArray(ocrPath, ExtractedTextCodec.encode(published))
        }
        assertEquals(ExtractedTextSlot.Read.Present(published), h.slot.read(h.proxy.sessionContext, path, contentId, ocr))
        assertEquals(listOf(File.TextOcr.id), h.resolver.calls)
    }

    /** ⚠ A kind with no slot is an error, never a silent no-op. */
    @Test
    fun aKindWithNoSlot_isRefused() = runTest {
        val h = harness()
        assertFailsWith<IllegalArgumentException> { h.slot.publish(h.proxy.sessionContext, path, contentId, "pixels", published) }
    }

    /** ⚠ Dropping one kind's local copies keeps the other kind's. */
    @Test
    fun droppingOneKindsCopies_keepsTheOther() = runTest {
        val h = harness()
        val ocrPath = FileBytesPropertyWriter.textPath(contentId, GetStoredText.KIND_OCR)
        h.proxy.fileDatabase.writeRawByteArray(blobPath, ExtractedTextCodec.encode(published))
        h.proxy.fileDatabase.writeRawByteArray(ocrPath, ExtractedTextCodec.encode(published))

        h.slot.dropLocalCopies(GetStoredText.KIND_OCR, listOf(contentId))

        assertEquals(null, h.proxy.fileDatabase.fileSize(ocrPath))
        assertTrue(h.proxy.fileDatabase.fileSize(blobPath) != null)
    }
}
