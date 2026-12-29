package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TByteArray
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.util.LargestArrayBytes
import org.tenshu.core.file.File
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.file.impl.GetDataImplementation
import org.tenshu.file.test.createFileProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `File.Data` is the whole file as one array. A file larger than an array is refused with an
 * error a caller can read, before the read: the read itself ends in an OutOfMemoryError, which
 * no `catch (e: Exception)` sees.
 */
class GetDataRefusesAFileLargerThanAnArrayTest {

    private class Sized(private val real: FileDatabase, private val size: Long) : FileDatabase by real {
        var wholeReads = 0
        override fun fileSize(filePath: String): Long? = size
        override fun readBytes(filePath: String): TByteArray? = real.readBytes(filePath).also { wholeReads++ }
    }

    private fun read(files: FileDatabase, proxy: org.tenshu.core.common.TestProxy): TByteArray? =
        GetDataImplementation(files).execute<TByteArray?>(
            proxy.sessionContext,
            null,
            OperationImplementationFactory { error("unused") },
            File.create(proxy.tContext, "/a.bin"),
            emptyMap(),
        )

    @Test
    fun overAnArray_itIsRefusedUnread_andAtAnArrayItIsRead() = runTest {
        val proxy = createFileProxy()
        proxy.fileDatabase.writeRawByteArray("/a.bin", byteArrayOf(1, 2, 3))

        val over = Sized(proxy.fileDatabase, LargestArrayBytes + 1)
        val refusal = assertFailsWith<IllegalStateException> { read(over, proxy) }
        assertTrue("too large to read whole" in refusal.message.orEmpty())
        assertEquals(0, over.wholeReads)

        val at = Sized(proxy.fileDatabase, LargestArrayBytes)
        assertNotNull(read(at, proxy))
        assertEquals(1, at.wholeReads)
    }
}
