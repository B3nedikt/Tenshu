package org.tenshu.file.proxy.jvm

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.InMemoryIncomingFiles
import org.tenshu.core.common.proxy.IncomingFiles
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.storage.AppUploadStaging
import org.tenshu.core.file.system.ReplaceSourceFile
import org.tenshu.core.file.system.UploadSourceFile
import org.tenshu.core.toTString
import org.tenshu.file.proxy.OfferedSourceFiles
import org.tenshu.file.proxy.jvmFileServiceProxyImplementationFactory
import org.tenshu.file.test.createFileProxy
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import org.tenshu.core.file.Size
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The desktop's upload by name (`file-streaming-upload.md` D5): an offered file, read by range. */
class JvmSourceFileUploadTest {

    private val offered = OfferedSourceFiles()
    private val directory: Path = Files.createTempDirectory("jvm-source-upload")

    private fun patterned(size: Int) = ByteArray(size) { (it * 31 % 251).toByte() }

    private fun fileOf(bytes: ByteArray): Path = Files.createTempFile(directory, "src", ".bin").also { Files.write(it, bytes) }

    /** Counts the writes of a whole file as one array, which an upload that is not streamed makes. */
    private class Watched(private val real: FileDatabase) : FileDatabase by real {
        var wroteWhole = 0
        override fun writeRawByteArray(filePath: String, bytes: ByteArray) {
            if (filePath == "/a.bin") wroteWhole++
            real.writeRawByteArray(filePath, bytes)
        }
        override fun writeByteArray(filePath: String, bytes: TByteArray) {
            if (filePath == "/a.bin") wroteWhole++
            real.writeByteArray(filePath, bytes)
        }
        override fun incomingFiles(): IncomingFiles? = real.incomingFiles()
    }

    private suspend fun TestProxy.byName(
        name: String,
        fileName: String = "a.bin",
        replace: Boolean = false,
        database: FileDatabase = fileDatabase,
        files: OfferedSourceFiles? = offered,
    ) {
        val id = if (replace) ReplaceSourceFile.ID else UploadSourceFile.ID
        val implementation = jvmFileServiceProxyImplementationFactory(id, database, offeredSourceFiles = files)
        (implementation as AsyncOperationImplementation).execute<Data?>(
            sessionContext, null, OperationImplementationFactory { error("unused") }, null,
            if (replace) {
                mapOf(
                    ReplaceSourceFile.Params.PARENT_PATH to "/".toTString(tContext),
                    ReplaceSourceFile.Params.FILE_NAME to fileName.toTString(tContext),
                    ReplaceSourceFile.Params.URI to name.toTString(tContext),
                )
            } else {
                mapOf(
                    UploadSourceFile.Params.PARENT_PATH to "/".toTString(tContext),
                    UploadSourceFile.Params.FILE_NAME to fileName.toTString(tContext),
                    UploadSourceFile.Params.URI to name.toTString(tContext),
                )
            },
        )
    }

    /**
     * A desktop with no video decoder (Linux): the op tells the upload so, and a movie is not read whole for
     * stills nothing renders. ⚠ Asked for a video only: the first answer on Windows starts Media Foundation.
     */
    @Test
    fun aMovie_whereNoFrameCanBeTaken_isNotReadWhole_andOnlyAVideoAsks() = runTest {
        val proxy = createFileProxy()
        var wholeReads = 0
        val counting = object : FileDatabase by proxy.fileDatabase {
            override fun readBytes(filePath: String) = proxy.fileDatabase.readBytes(filePath).also { if (filePath == "/film.mp4") wholeReads++ }
            override fun incomingFiles(): IncomingFiles? = proxy.fileDatabase.incomingFiles()
        }
        var asked = 0
        val op = JvmSourceFileUploadImplementation(
            counting, offered, replaceExisting = false, videoStills = { asked++; false }, videoStillsFromStoredFile = { false },
        )
        suspend fun upload(fileName: String, bytes: ByteArray) {
            val source = fileOf(bytes)
            offered.offering("upload-$fileName", { Files.newByteChannel(source) }) {
                op.execute<Data?>(
                    proxy.sessionContext, null, OperationImplementationFactory { error("unused") }, null,
                    mapOf(
                        UploadSourceFile.Params.PARENT_PATH to "/".toTString(proxy.tContext),
                        UploadSourceFile.Params.FILE_NAME to fileName.toTString(proxy.tContext),
                        UploadSourceFile.Params.URI to "upload-$fileName".toTString(proxy.tContext),
                    ),
                )
            }
        }

        upload("a.bin", patterned(1_000))
        assertEquals(0, asked, "not asked for a file that is no video")

        upload("film.mp4", movie())
        assertEquals(1, asked)
        assertEquals(0, wholeReads)
    }

    /** Where the frame is read from the stored file by its path (a Mac), the upload does not read the movie whole for its stills; a Windows PC's does. */
    @Test
    fun aMovie_whoseFrameIsReadByPath_isNotReadWhole() = runTest {
        suspend fun wholeReads(byPath: Boolean): Int {
            val proxy = createFileProxy()
            var reads = 0
            val counting = object : FileDatabase by proxy.fileDatabase {
                override fun readBytes(filePath: String) = proxy.fileDatabase.readBytes(filePath).also { if (filePath == "/film.mp4") reads++ }
                override fun incomingFiles(): IncomingFiles? = proxy.fileDatabase.incomingFiles()
            }
            val op = JvmSourceFileUploadImplementation(
                counting, offered, replaceExisting = false, videoStills = { true }, videoStillsFromStoredFile = { byPath },
            )
            val source = fileOf(movie())
            offered.offering("upload-film", { Files.newByteChannel(source) }) {
                op.execute<Data?>(
                    proxy.sessionContext, null, OperationImplementationFactory { error("unused") }, null,
                    mapOf(
                        UploadSourceFile.Params.PARENT_PATH to "/".toTString(proxy.tContext),
                        UploadSourceFile.Params.FILE_NAME to "film.mp4".toTString(proxy.tContext),
                        UploadSourceFile.Params.URI to "upload-film".toTString(proxy.tContext),
                    ),
                )
            }
            return reads
        }
        assertEquals(0, wholeReads(byPath = true))
        assertEquals(1, wholeReads(byPath = false))
    }

    /** 15 seconds of movie, its `moov` after the samples. */
    private fun movie(): ByteArray {
        fun be32(value: Int) = ByteArray(4) { (value ushr (8 * (3 - it))).toByte() }
        val ftyp = be32(16) + "ftypisom".encodeToByteArray() + be32(0)
        val mdat = be32(10_000 + 8) + "mdat".encodeToByteArray() + patterned(10_000)
        val mvhd = be32(0) + be32(0) + be32(0) + be32(600) + be32(9000) + ByteArray(80)
        val moov = be32(8 + 8 + mvhd.size) + "moov".encodeToByteArray() + be32(8 + mvhd.size) + "mvhd".encodeToByteArray() + mvhd
        return ftyp + mdat + moov
    }

    /** A file that says a size and has no bytes: what a size check sees before anything is read. */
    private class SizedChannel(private val size: Long) : SeekableByteChannel {
        var reads = 0
        override fun size(): Long = size
        override fun position(): Long = 0
        override fun position(newPosition: Long): SeekableByteChannel = this
        override fun read(dst: java.nio.ByteBuffer): Int = (-1).also { reads++ }
        override fun write(src: java.nio.ByteBuffer): Int = error("read only")
        override fun truncate(size: Long): SeekableByteChannel = error("read only")
        override fun isOpen(): Boolean = true
        override fun close() = Unit
    }

    /** ⚠ The limit is what the relay can be told about, and it is refused before a byte is read. */
    @Test
    fun aFileOverTheLargestUpload_isRefusedUnread() = runTest {
        val proxy = createFileProxy()
        val channel = SizedChannel(org.tenshu.core.common.util.LargestUploadBytes + 1)

        val refusal = assertFailsWith<Throwable> {
            offered.offering("upload-1", { channel }) { proxy.byName("upload-1") }
        }

        assertTrue("uploads are limited to" in refusal.message.orEmpty(), refusal.message)
        assertEquals(0, channel.reads)
        assertNull(proxy.fileDatabase.fileSize("/a.bin"))
    }

    /**
     * ⚠⚠ A store that takes one array (no incoming area) refuses a file larger than an array.
     * Narrowed unchecked, 3 GiB is a negative length; 5 GiB is 1 GiB, uploaded as the whole file.
     */
    @Test
    fun aStoreThatTakesOneArray_refusesAFileLargerThanAnArray() = runTest {
        val proxy = createFileProxy()
        val oneArray = object : FileDatabase by proxy.fileDatabase {
            override fun incomingFiles(): IncomingFiles? = null
        }
        for (size in listOf(3L shl 30, 5L shl 30)) {
            val channel = SizedChannel(size)
            val refusal = assertFailsWith<Throwable> {
                offered.offering("upload-$size", { channel }) { proxy.byName("upload-$size", database = oneArray) }
            }
            assertTrue("this store takes" in refusal.message.orEmpty(), refusal.message)
            assertEquals(0, channel.reads)
        }
        assertNull(proxy.fileDatabase.fileSize("/a.bin"))
    }

    /**
     * One file larger than an array through the real op into the real desktop store. ⚠ Opt-in
     * (`TENSHU_LARGE_CONTENT_GIB=2.2`): it writes the file's size to disk. The source is sparse,
     * with marks either side of 2 GiB and of 4 GiB, so a wrapped offset lands somewhere it can be seen.
     */
    @Test
    fun aFileLargerThanAnArray_isUploadedWhole() = runTest(timeout = kotlin.time.Duration.parse("30m")) {
        val gib = System.getenv("TENSHU_LARGE_CONTENT_GIB")?.toDoubleOrNull() ?: return@runTest
        val size = (gib * 1024 * 1024 * 1024).toLong() + 4_321
        val root = Files.createTempDirectory(
            java.io.File(System.getenv("TENSHU_LARGE_CONTENT_DIR") ?: System.getProperty("java.io.tmpdir")).toPath(),
            "tenshu-large-upload",
        )
        try {
            val marks = listOf(0L, (1L shl 31) - 3, (1L shl 31) + 5, (1L shl 32) - 3, (1L shl 32) + 5, size - 7).filter { it + 4 <= size }
            val source = root.resolve("source.bin")
            java.io.RandomAccessFile(source.toFile(), "rw").use { file ->
                file.setLength(size)
                marks.forEach { file.seek(it); file.write(byteArrayOf(1, 2, 3, (it % 251).toByte())) }
            }
            val proxy = createFileProxy()
            val store = org.tenshu.core.common.proxy.JvmFileDatabase(root.resolve("store").toFile())

            offered.offering("upload-1", { Files.newByteChannel(source) }) { proxy.byName("upload-1", database = store) }

            assertEquals(size, store.fileSize("/a.bin"))
            val row = proxy.sessionContext.database.getData(
                org.tenshu.core.entity.DataId.StringDataId.create(context = proxy.tContext, type = org.tenshu.core.file.File.ID, keyValue = "/a.bin"),
            )!!
            val recorded = proxy.sessionContext.resolveProperty(row, org.tenshu.core.schema.propertyRef(org.tenshu.core.file.File.Size.id))
            assertEquals(size, (recorded as org.tenshu.core.number.TInteger).get(), "the row says the size, past 32 bits")
            for (mark in marks) {
                assertTrue(
                    byteArrayOf(1, 2, 3, (mark % 251).toByte()).contentEquals(store.readBytesRange("/a.bin", mark, 4)),
                    "the mark at $mark",
                )
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    /** ⚠ The preview's size check reads the size from the store it is given; without one it checks nothing. */
    @Test
    fun theDesktopPreview_isGivenTheStore() {
        val preview = jvmFileServiceProxyImplementationFactory(org.tenshu.core.file.GetPreview.ID, createFileProxy().fileDatabase)!!
        val store = preview.javaClass.getDeclaredField("fileDatabase").apply { isAccessible = true }.get(preview)
        assertTrue(store != null)
    }

    @Test
    fun anOfferedFile_isStoredAsItIs_withoutEverBeingOneArray() = runTest {
        val proxy = createFileProxy()
        val bytes = patterned(2 * FileContentChunkSizeBytes + 7)
        val source = fileOf(bytes)
        val watched = Watched(proxy.fileDatabase)
        var channel: SeekableByteChannel? = null

        offered.offering("upload-1", { Files.newByteChannel(source).also { channel = it } }) {
            proxy.byName("upload-1", database = watched)
        }

        assertTrue(bytes.contentEquals(proxy.fileDatabase.readBytes("/a.bin")?.get()))
        assertEquals(0, watched.wroteWhole, "written by range and renamed into place")
        assertEquals(emptySet(), (proxy.fileDatabase.incomingFiles() as InMemoryIncomingFiles).names)
        assertFalse(channel!!.isOpen, "the op closes what it opened")
    }

    @Test
    fun anOfferedFile_replacesAnExistingOne() = runTest {
        val proxy = createFileProxy()
        val first = fileOf(patterned(1_000))
        val second = fileOf(patterned(5_000))
        offered.offering("upload-1", { Files.newByteChannel(first) }) { proxy.byName("upload-1") }

        offered.offering("upload-2", { Files.newByteChannel(second) }) { proxy.byName("upload-2", replace = true) }

        assertTrue(patterned(5_000).contentEquals(proxy.fileDatabase.readBytes("/a.bin")?.get()))
    }

    @Test
    fun anEmptyFile_isAnEmptyFile() = runTest {
        val proxy = createFileProxy()
        val source = fileOf(ByteArray(0))

        offered.offering("upload-1", { Files.newByteChannel(source) }) { proxy.byName("upload-1") }

        assertEquals(0, proxy.fileDatabase.readBytes("/a.bin")?.get()?.size)
    }

    /** ⚠⚠ The op is reachable by every connected app: a name nothing offers, or a path, opens nothing. */
    @Test
    fun aNameThatIsNotOffered_orAPath_isRefused() = runTest {
        val proxy = createFileProxy()
        val source = fileOf(patterned(100))

        assertFails { proxy.byName("upload-1") }
        assertFails { proxy.byName(source.toString()) }
        offered.offering("upload-1", { Files.newByteChannel(source) }) {
            assertFails { proxy.byName("upload-2") }
        }

        assertNull(proxy.fileDatabase.readBytes("/a.bin"))
    }

    @Test
    fun aName_resolvesOnlyWhileItIsOffered() = runTest {
        val proxy = createFileProxy()
        val source = fileOf(patterned(100))
        offered.offering("upload-1", { Files.newByteChannel(source) }) { proxy.byName("upload-1") }

        assertFails { proxy.byName("upload-1", fileName = "b.bin") }
        assertFails {
            offered.offering("upload-2", { Files.newByteChannel(source) }) { error("the upload failed") }
        }
        assertFails { proxy.byName("upload-2", fileName = "b.bin") }

        assertNull(proxy.fileDatabase.readBytes("/b.bin"))
    }

    @Test
    fun aNameOfferedTwiceAtOnce_isRefused() = runTest {
        val source = fileOf(patterned(100))

        offered.offering("upload-1", { Files.newByteChannel(source) }) {
            assertFails { offered.offering("upload-1", { Files.newByteChannel(source) }) {} }
        }
    }

    /** The watch above sees the other path: without it the first test proves nothing. */
    @Test
    fun aStoreWithNoIncomingArea_takesTheFileWhole() = runTest {
        val proxy = createFileProxy()
        val bytes = patterned(5_000)
        val source = fileOf(bytes)
        val watched = object : FileDatabase by proxy.fileDatabase {
            var wroteWhole = 0
            override fun writeByteArray(filePath: String, bytes: TByteArray) {
                if (filePath == "/a.bin") wroteWhole++
                proxy.fileDatabase.writeByteArray(filePath, bytes)
            }
            override fun incomingFiles(): IncomingFiles? = null
        }

        offered.offering("upload-1", { Files.newByteChannel(source) }) { proxy.byName("upload-1", database = watched) }

        assertTrue(bytes.contentEquals(proxy.fileDatabase.readBytes("/a.bin")?.get()))
        assertEquals(1, watched.wroteWhole)
    }

    /** What another app staged: opened by its name, and removed when the upload is over, refused or not. */
    @Test
    fun aStagedFile_isUploadedByItsName_once() = runTest {
        val proxy = createFileProxy()
        val staging = AppUploadStaging(Files.createTempDirectory(directory, "staging").toFile())
        val files = OfferedSourceFiles(staged = staging)
        val bytes = patterned(4_000)
        val name = staging.stage(fileOf(bytes))

        proxy.byName(name, files = files)

        assertTrue(bytes.contentEquals(proxy.fileDatabase.readBytes("/a.bin")?.get()))
        assertNull(staging.open(name))
        assertFails { proxy.byName(name, fileName = "b.bin", files = files) }

        val refused = staging.stage(fileOf(bytes))
        assertFails { proxy.byName(refused, files = files) }
        assertNull(staging.open(refused), "the name is taken, and the copy is removed all the same")
    }

    /** ⚠ A factory given no offered files has no such op, as before. */
    @Test
    fun withoutOfferedFiles_theDesktopHasNoUploadByName() = runTest {
        val proxy = createFileProxy()

        assertNull(jvmFileServiceProxyImplementationFactory(UploadSourceFile.ID, proxy.fileDatabase))
        assertNull(jvmFileServiceProxyImplementationFactory(ReplaceSourceFile.ID, proxy.fileDatabase))
    }

    @Test
    fun aSourceThatShrinksUnderTheUpload_failsIt_andStoresNothing() = runTest {
        val proxy = createFileProxy()
        val source = fileOf(patterned(FileContentChunkSizeBytes))
        // As long as it was when the upload began, and shorter by the time it is read.
        fun shrunk(): SeekableByteChannel {
            val real = Files.newByteChannel(source)
            return object : SeekableByteChannel by real {
                override fun size(): Long = real.size() + 1_000
            }
        }

        assertFails { offered.offering("upload-1", ::shrunk) { proxy.byName("upload-1") } }

        assertNull(proxy.fileDatabase.readBytes("/a.bin"))
        assertEquals(emptySet(), (proxy.fileDatabase.incomingFiles() as InMemoryIncomingFiles).names)
    }
}
