package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.util.wholeFileHashOf
import org.tenshu.core.TString
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.toTByteArray
import org.tenshu.file.impl.InMemoryUploadSource
import org.tenshu.file.impl.UploadFileImplementation
import org.tenshu.file.impl.UploadSource
import org.tenshu.file.impl.wholeFileHash
import org.tenshu.file.test.createFileProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The seam `uploadFile` reads an upload through (`file-streaming-upload.md` D1, P0). What an
 * upload needs *before* it writes (the size, the hash, the compare with the stored copy) goes
 * through ranges, for bytes in hand and for a streamed source alike (`StreamedUploadTest`).
 */
class UploadSourceTest {

    /** A source that is not an array in hand, and that says which ranges were asked of it. */
    private class RangesOnly(private val bytes: ByteArray) : UploadSource {
        val asked = mutableListOf<Pair<Long, Int>>()
        var compared = 0L
        override val size: Long get() = bytes.size.toLong()
        override fun rangeEquals(offset: Long, other: ByteArray): Boolean {
            compared += other.size
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + other.size).contentEquals(other)
        }
        override fun readRange(offset: Long, length: Int): ByteArray {
            asked += offset to length
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
    }

    private fun contentIdOf(proxy: TestProxy, path: String): String? {
        val id = DataId.StringDataId.create(context = proxy.tContext, type = File.ID, keyValue = path)
        val row = proxy.sessionContext.database.getData(id) ?: return null
        return (proxy.sessionContext.resolveProperty(row, propertyRef(File.ContentId.id)) as? TString)?.get()
    }

    @Test
    fun anInMemorySource_readsExactRanges_andHashesAsItsArray() {
        val bytes = ByteArray(5_000) { it.toByte() }
        val source = InMemoryUploadSource(bytes)

        assertEquals(5_000L, source.size)
        assertTrue(bytes.copyOfRange(10, 30).contentEquals(source.readRange(10, 20)))
        assertEquals(0, source.readRange(5_000, 0).size)
        assertEquals(wholeFileHashOf(bytes), source.wholeFileHash())
        assertFailsWith<IllegalArgumentException> { source.readRange(4_990, 20) }
    }

    @Test
    fun uploadingThroughASource_storesWhatUploadingTheArrayStores() = runTest {
        val proxy = createFileProxy()
        val bytes = "the same file either way".encodeToByteArray()
        val upload = UploadFileImplementation(proxy.fileDatabase)

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "array.txt", bytes) is TResult.Success)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "source.txt", InMemoryUploadSource(bytes)) is TResult.Success)

        assertTrue(bytes.contentEquals(proxy.fileDatabase.readBytes("/source.txt")?.get()))
        assertTrue(bytes.contentEquals(proxy.fileDatabase.readBytes("/array.txt")?.get()))
    }

    /**
     * The unchanged overwrite is decided before anything is written, so it already works for a
     * source that can only be read by range: nothing asks it for the whole file.
     */
    @Test
    fun anUnchangedOverwrite_fromASourceReadOnlyByRange_isTheNoOp() = runTest {
        val proxy = createFileProxy()
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        val upload = UploadFileImplementation(proxy.fileDatabase)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "same.bin", bytes) is TResult.Success)
        val before = contentIdOf(proxy, "/same.bin")

        val source = RangesOnly(bytes)
        val result = upload.uploadFile(proxy.sessionContext, "/", "same.bin", source, replaceExisting = true)

        assertTrue(result is TResult.Success)
        assertEquals(before, contentIdOf(proxy, "/same.bin"), "kept: nothing was rewritten")
        assertTrue(source.asked.isNotEmpty() && source.asked.all { (offset, length) -> offset + length <= bytes.size })
        assertEquals(bytes.size.toLong(), source.compared, "every stored byte was compared with the source's")
    }

    /** ⚠ Same size, same hash on the row, other bytes in the store: the compare is what tells. */
    @Test
    fun theCompareWithTheStoredCopy_readsTheSource_notOnlyItsHash() = runTest {
        val proxy = createFileProxy()
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        val upload = UploadFileImplementation(proxy.fileDatabase)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "drifted.bin", bytes) is TResult.Success)
        // The stored copy is no longer what its row describes.
        val drifted = bytes.copyOf().also { it[299_999] = (it[299_999] + 1).toByte() }
        proxy.fileDatabase.writeByteArray("/drifted.bin", drifted.toTByteArray(proxy.tContext))

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "drifted.bin", RangesOnly(bytes), replaceExisting = true) is TResult.Success)

        assertTrue(bytes.contentEquals(proxy.fileDatabase.readBytes("/drifted.bin")?.get()), "not the no-op: the file was written again")
    }

    @Test
    fun anInMemorySource_comparesARangeInPlace() {
        val source = InMemoryUploadSource(byteArrayOf(1, 2, 3, 4, 5))
        assertTrue(source.rangeEquals(1, byteArrayOf(2, 3, 4)))
        assertEquals(false, source.rangeEquals(1, byteArrayOf(2, 3, 9)))
        assertEquals(false, source.rangeEquals(3, byteArrayOf(4, 5, 6)), "past the end is not equal")
    }
}
