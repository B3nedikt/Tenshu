package org.tenshu.core.common.proxy

import android.content.ContextWrapper
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The incoming area a streamed upload writes into: beside the content root, and moved in by one rename. */
class AndroidFileDatabaseIncomingTest {

    private val dataDir: File = File.createTempFile("android-file-db", "").let {
        it.delete()
        it.mkdirs()
        it
    }

    private val filesDir: File = File(dataDir, "files").apply { mkdirs() }

    private val db = AndroidFileDatabaseImpl(
        object : ContextWrapper(null) {
            override fun getFilesDir(): File = this@AndroidFileDatabaseIncomingTest.filesDir
            override fun getDataDir(): File = this@AndroidFileDatabaseIncomingTest.dataDir
        }
    )

    private val incoming = db.incomingFiles()

    @AfterTest
    fun cleanUp() {
        dataDir.deleteRecursively()
    }

    @Test
    fun aFileWrittenByRange_isReadByRange_andIsNoFileOfTheStore() {
        incoming.writeRange("up-1", 0, byteArrayOf(1, 2, 3))
        incoming.writeRange("up-1", 3, byteArrayOf(4, 5))

        assertEquals(5L, incoming.size("up-1"))
        assertContentEquals(byteArrayOf(2, 3, 4), incoming.readRange("up-1", 1, 3))
        assertContentEquals(byteArrayOf(5), incoming.readRange("up-1", 4, 10), "fewer only where the file ends")
        assertTrue(File(dataDir, "content.incoming/up-1").isFile, "beside the content root")
        assertNull(db.fileSize("/up-1"))
        assertNull(db.fileSize("/../content.incoming/up-1"), "and no logical path reaches it")
    }

    @Test
    fun movedInto_itReplacesTheFileThere_andLeavesTheIncomingArea() {
        db.writeRawByteArray("/folder/a.bin", byteArrayOf(9, 9))
        incoming.writeRange("up-2", 0, byteArrayOf(1, 2, 3))

        assertTrue(incoming.moveInto("up-2", "/folder/a.bin"))

        assertContentEquals(byteArrayOf(1, 2, 3), db.readBytesRange("/folder/a.bin", 0, 10))
        assertNull(incoming.size("up-2"))
        assertFalse(incoming.moveInto("up-2", "/folder/a.bin"), "nothing to move the second time")
        assertContentEquals(byteArrayOf(1, 2, 3), db.readBytesRange("/folder/a.bin", 0, 10))
    }

    @Test
    fun aDestinationOutsideTheRoot_isRefused_andTheFileStays() {
        incoming.writeRange("up-3", 0, byteArrayOf(1))

        val refused = runCatching { incoming.moveInto("up-3", "/../escaped.bin") }

        assertTrue(refused.exceptionOrNull() is RefusedFilePathException)
        assertEquals(1L, incoming.size("up-3"))
    }

    @Test
    fun whatACrashedWriteLeft_isRemovedByAge_andANewerFileIsKept() {
        incoming.writeRange("old", 0, byteArrayOf(1))
        File(dataDir, "content.incoming/old").setLastModified(1_000)
        incoming.writeRange("new", 0, byteArrayOf(1))

        incoming.deleteWrittenBefore(2_000)

        assertNull(incoming.size("old"))
        assertEquals(1L, incoming.size("new"))
        incoming.delete("new")
        assertNull(incoming.size("new"))
    }
}
