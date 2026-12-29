package org.tenshu.file.proxy

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.InMemoryIncomingFiles
import org.tenshu.core.file.system.AlreadyExistsError
import org.tenshu.file.impl.UploadFileImplementation
import org.tenshu.file.impl.UploadSource
import org.tenshu.file.test.createFileProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Two writes of one destination, one of them streamed (`file-streaming-upload.md` §7). On the
 * JVM only because the other write has to finish inside a read of the first one's source.
 */
class StreamedUploadOverlapTest {

    /** Runs [meanwhile] at every read: what happens elsewhere while the file is written. */
    private class Streamed(private val bytes: ByteArray, private val meanwhile: suspend () -> Unit) : UploadSource {
        override val size: Long get() = bytes.size.toLong()
        override fun readRange(offset: Long, length: Int): ByteArray {
            runBlocking { meanwhile() }
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
    }

    /** ⚠⚠ Writing a large file takes minutes, and what was decided before it can stop being true. */
    @Test
    fun aFileThatAppearsAtTheDestinationWhileAStreamedUploadIsWritten_isNotReplaced() = runTest {
        val proxy = createFileProxy()
        val upload = UploadFileImplementation(proxy.fileDatabase)
        val theirs = "another upload got there first".encodeToByteArray()
        var done = false
        val source = Streamed(ByteArray(10_000) { it.toByte() }, meanwhile = {
            if (!done) {
                done = true
                assertTrue(upload.uploadFile(proxy.sessionContext, "/", "a.bin", theirs) is TResult.Success)
            }
        })

        val refusal = assertFailsWith<TenshuException> { upload.uploadFile(proxy.sessionContext, "/", "a.bin", source) }

        assertTrue(refusal.error is AlreadyExistsError, "as if it had been there from the start: ${refusal.error}")
        assertTrue(theirs.contentEquals(proxy.fileDatabase.readBytes("/a.bin")?.get()))
        assertEquals(emptySet(), (proxy.fileDatabase.incomingFiles() as InMemoryIncomingFiles).names)
    }

    @Test
    fun aFileReplacedWhileAStreamedReplacementIsWritten_isNotReplacedAgainUnrecorded() = runTest {
        val proxy = createFileProxy()
        val upload = UploadFileImplementation(proxy.fileDatabase)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "a.bin", ByteArray(100)) is TResult.Success)
        val theirs = "another replacement got there first".encodeToByteArray()
        var done = false
        val source = Streamed(ByteArray(10_000) { it.toByte() }, meanwhile = {
            if (!done) {
                done = true
                assertTrue(upload.uploadFile(proxy.sessionContext, "/", "a.bin", theirs, replaceExisting = true) is TResult.Success)
            }
        })

        assertFailsWith<IllegalStateException> { upload.uploadFile(proxy.sessionContext, "/", "a.bin", source, replaceExisting = true) }

        assertTrue(theirs.contentEquals(proxy.fileDatabase.readBytes("/a.bin")?.get()))
        assertEquals(emptySet(), (proxy.fileDatabase.incomingFiles() as InMemoryIncomingFiles).names)
    }
}
