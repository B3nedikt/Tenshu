package org.tenshu.core.common.proxy

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit coverage for the durable, disk-backed [JvmFileDatabase] — the shared JVM
 * implementation behind both the hub's keep-everything replica (H3) and desktop
 * Control's plaintext content cache. The two contract points the offline keeper
 * leans on are pinned explicitly:
 *
 *  - a **0-byte file is present, not absent** (`fileSize` returns `0L`, never null;
 *    `readBytes` returns an empty non-null payload) — the keeper's
 *    `fileSize(path) != null` probe must not re-select an already-fetched empty
 *    file into an endless fetch loop;
 *  - durability: a **fresh instance over the same directory** reads back what an
 *    earlier instance wrote (the restart shape), compared by content bytes — never
 *    by `TByteArray` object equality (reference-based).
 */
class JvmFileDatabaseTest {

    private val root = createTempDirectory("jvm-file-db-test").toFile()

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun db() = JvmFileDatabase(root)

    @Test
    fun writeReadRoundTrip_andDurabilityAcrossInstances() {
        val payload = ByteArray(70_000) { (it % 251).toByte() }
        db().writeRawByteArray("/Photos/img.bin", payload)

        // A FRESH instance over the same directory — the hub-restart shape.
        val reopened = db()
        assertEquals(70_000L, reopened.fileSize("/Photos/img.bin"))
        assertContentEquals(payload, assertNotNull(reopened.readBytes("/Photos/img.bin")).get())
    }

    /** ⚠⚠ A name without its bytes counts as a file that is here, so after a power cut it would never be fetched again. */
    @Test
    fun aStoredFile_hasALocalPath_andNothingElseDoes() {
        val db = db()
        db.writeRawByteArray("/Videos/clip.mp4", byteArrayOf(1, 2, 3))
        val path = db.localPath("/Videos/clip.mp4")
        assertEquals(listOf<Byte>(1, 2, 3), File(path!!).readBytes().toList())
        assertEquals(null, db.localPath("/Videos/absent.mp4"))
        assertEquals(null, db.localPath("/Videos"), "a directory is no file")
        val outside = File(root.parentFile, "outside-${root.name}.mp4").apply { writeBytes(byteArrayOf(9)) }
        try {
            assertEquals(null, db.localPath("/../${outside.name}"), "a file outside the store has no path here")
        } finally {
            outside.delete()
        }
    }

    @Test
    fun aFetchedFile_isOnTheDiskBeforeItHasItsName() {
        var synced = 0
        val files = JvmFileDatabase(root, syncBeforeMove = { channel ->
            synced++
            assertEquals(5L, channel.size())
            assertNull(db().fileSize("/a.bin"), "synced under its partial name")
        })
        files.writeBytesRange("/a.bin.partial", 0L, ByteArray(5))
        files.moveFile("/a.bin.partial", "/a.bin")
        assertEquals(1, synced)
        assertEquals(5L, files.fileSize("/a.bin"))
    }

    /** ⚠⚠ Read as unknown, a full disk would switch the free-disk floor off exactly where it is needed. */
    @Test
    fun aFullDisk_hasNoSpace_andOnlyAVolumeWithoutASize_isUnknown() {
        fun volume(free: Long, total: Long) = object : File(root.path) {
            override fun getUsableSpace() = free
            override fun getTotalSpace() = total
        }
        assertEquals(0L, JvmFileDatabase(volume(free = 0L, total = 100L)).availableSpaceBytes())
        assertNull(JvmFileDatabase(volume(free = 0L, total = 0L)).availableSpaceBytes())
    }

    @Test
    fun zeroByteFile_isPresentAndEmpty_neverAbsent() {
        db().writeRawByteArray("/empty.txt", ByteArray(0))

        val reopened = db()
        // fileSize is the keeper's "has local bytes" probe: 0L (non-null), so the
        // keeper never re-selects the file for another fetch.
        assertEquals(0L, reopened.fileSize("/empty.txt"))
        val bytes = assertNotNull(reopened.readBytes("/empty.txt"), "present-and-empty, not absent")
        assertEquals(0, bytes.get().size)
    }

    @Test
    fun zeroLengthRangeWrite_stillCreatesTheFile() {
        // The manifest applier reassembles a 0-byte file as a single empty chunk:
        // one writeBytesRange(temp, 0, EMPTY) then moveFile(temp, path). The empty
        // range write must materialise the file or the promote silently no-ops.
        val database = db()
        database.writeBytesRange("/partial.tmp", 0, ByteArray(0))
        assertEquals(0L, database.fileSize("/partial.tmp"))

        database.moveFile("/partial.tmp", "/final.txt")
        assertEquals(0L, database.fileSize("/final.txt"))
        assertNull(database.fileSize("/partial.tmp"))
    }

    @Test
    fun rangeReadAndWrite_areBoundedAndPositional() {
        val database = db()
        database.writeBytesRange("/chunked.bin", 0, byteArrayOf(1, 2, 3, 4))
        database.writeBytesRange("/chunked.bin", 4, byteArrayOf(5, 6, 7, 8))

        assertContentEquals(byteArrayOf(3, 4, 5), database.readBytesRange("/chunked.bin", 2, 3))
        // Final short chunk: only the actually-read bytes come back.
        assertContentEquals(byteArrayOf(7, 8), database.readBytesRange("/chunked.bin", 6, 100))
        // Past EOF: empty, not null (the file exists).
        assertContentEquals(ByteArray(0), database.readBytesRange("/chunked.bin", 99, 4))
        // Absent file: null.
        assertNull(database.readBytesRange("/missing.bin", 0, 4))
    }

    @Test
    fun moveFile_replacesTargetAtomically_andMissingSourceIsANoOp() {
        val database = db()
        database.writeRawByteArray("/a.bin", byteArrayOf(1))
        database.writeRawByteArray("/b.bin", byteArrayOf(2))

        database.moveFile("/a.bin", "/b.bin")
        assertContentEquals(byteArrayOf(1), assertNotNull(database.readBytes("/b.bin")).get())
        assertNull(database.fileSize("/a.bin"))

        // Missing source: no-op, target untouched.
        database.moveFile("/ghost.bin", "/b.bin")
        assertContentEquals(byteArrayOf(1), assertNotNull(database.readBytes("/b.bin")).get())
    }

    @Test
    fun deleteFile_removes_andIsANoOpWhenAbsent() {
        val database = db()
        database.writeRawByteArray("/gone.bin", byteArrayOf(9))
        database.deleteFile("/gone.bin")
        assertNull(database.fileSize("/gone.bin"))
        database.deleteFile("/gone.bin") // no-op
    }

    @Test
    fun contentLivesUnderTheContentRoot_onRealDisk() {
        db().writeRawByteArray("/Photos/2026/img.bin", byteArrayOf(1, 2))
        val onDisk = File(root, "Photos/2026/img.bin")
        assertTrue(onDisk.isFile, "bytes must land as a real file under the content root")
        assertEquals(2L, onDisk.length())
    }

    @Test
    fun pathTraversal_isRejected() {
        assertFailsWith<RefusedFilePathException> {
            db().writeRawByteArray("/../escape.bin", byteArrayOf(1))
        }
        assertFailsWith<IllegalArgumentException> { db().readBytes("/a/../../escape.bin") }
        assertFailsWith<IllegalArgumentException> { db().writeRawByteArray("  ", byteArrayOf(1)) }
    }

    /** ⚠⚠ On a Mac and on Windows two names can be one file, and whoever deletes the one deletes the other. */
    @Test
    fun aFileIsStoredUnderItsOwnName_andNotUnderAnotherOneTheDiskTakesForIt() {
        val files = db()
        for (name in listOf("/Docs/Report.pdf", "/Docs/Ma\u00dfe \u00fcber.txt", "/Docs/u\u0308ber.txt")) {
            files.writeRawByteArray(name, byteArrayOf(1))
            assertEquals(name, files.storedPath(name))
        }
        val oneForBoth = files.fileSize("/Docs/report.pdf") != null
        assertEquals(if (oneForBoth) "/Docs/Report.pdf" else null, files.storedPath("/Docs/report.pdf"))
        assertNull(files.storedPath("/Docs/none.txt"))
    }

    /** ⚠⚠ On a Mac and on Windows the target "exists" already: it is the file that is moved. */
    @Test
    fun aRenameThatOnlyChangesTheCase_keepsTheBytes() {
        val files = db()
        files.writeRawByteArray("/report.pdf", byteArrayOf(1, 2, 3))
        files.moveFile("/report.pdf", "/Report.pdf")
        assertContentEquals(byteArrayOf(1, 2, 3), files.readBytes("/Report.pdf")?.get())
        assertEquals("/Report.pdf", files.storedPath("/Report.pdf"))
    }

    /** ⚠⚠ Windows refuses to rename a file that somebody has open, and a copy onto itself empties it. */
    @Test
    fun aRenameThatOnlyChangesTheCase_andIsRefused_keepsTheBytes() {
        val files = db()
        files.writeRawByteArray("/Docs/report.pdf", byteArrayOf(1, 2, 3))
        if (files.fileSize("/Docs/Report.pdf") == null) return
        val folder = File(root, "Docs")
        // ⚠ Windows has no read-only folder to refuse the rename with: there this stages nothing.
        if (!folder.setWritable(false)) return
        try {
            files.moveFile("/Docs/report.pdf", "/Docs/Report.pdf")
        } finally {
            folder.setWritable(true)
        }
        assertContentEquals(byteArrayOf(1, 2, 3), files.readBytes("/Docs/Report.pdf")?.get())
    }

    @Test
    fun twoNamesAreOneFile_whenTheDiskSaysSo() {
        val files = db()
        files.writeRawByteArray("/\u00fcber.txt", byteArrayOf(1))
        files.writeRawByteArray("/other.txt", byteArrayOf(1))
        for (name in listOf("/\u00dcber.txt", "/u\u0308ber.txt")) {
            assertEquals(files.fileSize(name) != null, files.isSameFile("/\u00fcber.txt", name), name)
        }
        assertFalse(files.isSameFile("/\u00fcber.txt", "/other.txt"))
        assertTrue(files.isSameFile("/none.txt", "/none.txt"))
    }

    // --- Incoming files (file-streaming-upload.md D2) ---

    private val incomingDirectory get() = File(root.parentFile, root.name + ".incoming")

    @Test
    fun anIncomingFile_isBesideTheRoot_andNoPathInTheStoreReachesIt() {
        val db = db()
        val incoming = db.incomingFiles()
        try {
            incoming.writeRange("upload-1", 0L, byteArrayOf(1, 2, 3))
            incoming.writeRange("upload-1", 3L, byteArrayOf(4, 5))

            assertEquals(5L, incoming.size("upload-1"))
            assertTrue(File(incomingDirectory, "upload-1").isFile)
            assertTrue(root.walkTopDown().none { it.isFile }, "nothing of it is under the content root")
            assertNull(db.readBytes("/upload-1"))
            assertFailsWith<RefusedFilePathException> { db.readBytes("/../${incomingDirectory.name}/upload-1") }
        } finally {
            incomingDirectory.deleteRecursively()
        }
    }

    @Test
    fun anIncomingFile_isReadByRange_shortOnlyAtItsEnd() {
        val incoming = db().incomingFiles()
        try {
            incoming.writeRange("upload-r", 0L, byteArrayOf(1, 2, 3, 4, 5))

            assertTrue(byteArrayOf(2, 3).contentEquals(incoming.readRange("upload-r", 1L, 2)))
            assertTrue(byteArrayOf(4, 5).contentEquals(incoming.readRange("upload-r", 3L, 10)))
            assertEquals(0, incoming.readRange("upload-r", 9L, 4)?.size)
            assertNull(incoming.readRange("never-written", 0L, 4))
        } finally {
            incomingDirectory.deleteRecursively()
        }
    }

    @Test
    fun movingAnIncomingFileIn_replacesTheStoredFile_andLeavesNothingBehind() {
        val db = db()
        val incoming = db.incomingFiles()
        try {
            db.writeRawByteArray("/docs/report.pdf", byteArrayOf(9, 9, 9, 9))
            incoming.writeRange("upload-2", 0L, byteArrayOf(1, 2))

            assertTrue(incoming.moveInto("upload-2", "/docs/report.pdf"))

            assertContentEquals(byteArrayOf(1, 2), db.readBytes("/docs/report.pdf")?.get())
            assertNull(incoming.size("upload-2"))
            assertFalse(incoming.moveInto("upload-2", "/docs/other.pdf"), "nothing to move twice")
            assertNull(db.readBytes("/docs/other.pdf"))
        } finally {
            incomingDirectory.deleteRecursively()
        }
    }

    @Test
    fun anEmptyIncomingFile_isAFile() {
        val db = db()
        try {
            db.incomingFiles().writeRange("empty", 0L, ByteArray(0))
            assertEquals(0L, db.incomingFiles().size("empty"))
            assertTrue(db.incomingFiles().moveInto("empty", "/empty.txt"))
            assertEquals(0L, db.fileSize("/empty.txt"))
        } finally {
            incomingDirectory.deleteRecursively()
        }
    }

    @Test
    fun onlyIncomingFilesNotWrittenSince_areCleared() {
        val incoming = db().incomingFiles()
        try {
            incoming.writeRange("old", 0L, byteArrayOf(1))
            incoming.writeRange("fresh", 0L, byteArrayOf(1))
            File(incomingDirectory, "old").setLastModified(1_000_000L)
            File(incomingDirectory, "fresh").setLastModified(3_000_000L)

            incoming.deleteWrittenBefore(2_000_000L)

            assertNull(incoming.size("old"))
            assertEquals(1L, incoming.size("fresh"))
            incoming.delete("fresh")
            assertNull(incoming.size("fresh"))
        } finally {
            incomingDirectory.deleteRecursively()
        }
    }

    @Test
    fun anIncomingName_cannotAddressAnythingElse() {
        val incoming = db().incomingFiles()
        for (name in listOf("", "../x", "a/b", "a.b", "..", "a b")) {
            assertFailsWith<IllegalArgumentException>(name) { incoming.writeRange(name, 0L, byteArrayOf(1)) }
            assertFailsWith<IllegalArgumentException>(name) { incoming.moveInto(name, "/x") }
            assertFailsWith<IllegalArgumentException>(name) { incoming.delete(name) }
        }
    }
}
