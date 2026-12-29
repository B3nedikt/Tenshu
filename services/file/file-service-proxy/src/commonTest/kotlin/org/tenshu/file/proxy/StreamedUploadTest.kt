package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.common.FakeClock
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.InMemoryIncomingFiles
import org.tenshu.core.common.proxy.IncomingFiles
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.util.wholeFileHashOf
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.ContentHash
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.DurationMs
import org.tenshu.core.file.File
import org.tenshu.core.file.PixelWidth
import org.tenshu.core.file.Size
import org.tenshu.core.file.system.AlreadyExistsError
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.number.TInteger
import org.tenshu.file.impl.StagedUploadSource
import org.tenshu.file.impl.UploadFileImplementation
import org.tenshu.file.impl.UploadSource
import org.tenshu.file.test.createFileProxy
import org.tenshu.file.test.exifJpegAt
import org.tenshu.storage.InsufficientStorageError
import org.tenshu.storage.proxy.StorageFigures
import org.tenshu.storage.proxy.StorageCapacityHolder
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An upload from a source that is not in memory (`file-streaming-upload.md` D2 and D3): written
 * and hashed in one pass into a file of its own, which takes the destination's name only once the
 * upload is going to succeed.
 */
class StreamedUploadTest {

    /** Not an array in hand. Counts what it is asked for, and can fail part-way. */
    private class Streamed(
        private val bytes: ByteArray,
        private val failAtOffset: Long? = null,
        /** Run at every read, with its offset: what happens elsewhere while the file is written. */
        private val meanwhile: (Long) -> Unit = {},
    ) : UploadSource {
        var bytesRead = 0L
        var largestRead = 0
        override val size: Long get() = bytes.size.toLong()
        override fun readRange(offset: Long, length: Int): ByteArray {
            if (failAtOffset != null && offset >= failAtOffset) error("the source went away")
            meanwhile(offset)
            bytesRead += length
            largestRead = maxOf(largestRead, length)
            return bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
    }

    private fun patterned(size: Int, seed: Int = 0) = ByteArray(size) { ((it + seed) % 251).toByte() }

    private fun TestProxy.incoming() = fileDatabase.incomingFiles() as InMemoryIncomingFiles

    private fun TestProxy.text(path: String, propertyId: String): String? {
        val row = sessionContext.database.getData(DataId.StringDataId.create(context = tContext, type = File.ID, keyValue = path))
            ?: return null
        return (sessionContext.resolveProperty(row, propertyRef(propertyId)) as? TString)?.get()
    }

    private fun TestProxy.number(path: String, propertyId: String): Long? {
        val row = sessionContext.database.getData(DataId.StringDataId.create(context = tContext, type = File.ID, keyValue = path))
            ?: return null
        return (sessionContext.resolveProperty(row, propertyRef(propertyId)) as? TInteger)?.get()
    }

    @Test
    fun aStreamedUpload_storesTheFile_readOnce_aChunkAtATime() = runTest {
        val proxy = createFileProxy()
        // Several chunks and a short last one.
        val bytes = patterned(2 * FileContentChunkSizeBytes + 12_345)
        val source = Streamed(bytes)

        val result = UploadFileImplementation(proxy.fileDatabase).uploadFile(proxy.sessionContext, "/", "film.bin", source)

        assertTrue(result is TResult.Success)
        assertTrue(bytes.contentEquals(proxy.fileDatabase.readBytes("/film.bin")?.get()))
        assertEquals(wholeFileHashOf(bytes), proxy.text("/film.bin", File.ContentHash.id), "the hash folded while writing is the file's")
        assertEquals(bytes.size.toLong(), proxy.number("/film.bin", File.Size.id))
        assertEquals(bytes.size.toLong(), source.bytesRead, "one pass over the source")
        assertEquals(FileContentChunkSizeBytes, source.largestRead, "never more than a chunk in hand")
        assertEquals(emptySet(), proxy.incoming().names, "its own file became the stored one")
    }

    @Test
    fun aStreamedEmptyFile_isStoredAsAnEmptyFile() = runTest {
        val proxy = createFileProxy()

        assertTrue(UploadFileImplementation(proxy.fileDatabase).uploadFile(proxy.sessionContext, "/", "empty.txt", Streamed(ByteArray(0))) is TResult.Success)

        assertEquals(0, proxy.fileDatabase.readBytes("/empty.txt")?.get()?.size)
        assertEquals(wholeFileHashOf(ByteArray(0)), proxy.text("/empty.txt", File.ContentHash.id))
    }

    @Test
    fun aSourceThatFailsPartWay_leavesTheStoredFileAndItsRowAsTheyWere() = runTest {
        val proxy = createFileProxy()
        val upload = UploadFileImplementation(proxy.fileDatabase)
        val stored = patterned(3 * FileContentChunkSizeBytes)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "kept.bin", stored) is TResult.Success)
        val before = proxy.text("/kept.bin", File.ContentId.id)

        assertFails {
            upload.uploadFile(
                proxy.sessionContext, "/", "kept.bin",
                Streamed(patterned(3 * FileContentChunkSizeBytes, seed = 9), failAtOffset = FileContentChunkSizeBytes.toLong()),
                replaceExisting = true,
            )
        }

        assertTrue(stored.contentEquals(proxy.fileDatabase.readBytes("/kept.bin")?.get()), "half a file never has the name")
        assertEquals(before, proxy.text("/kept.bin", File.ContentId.id))
        assertEquals(emptySet(), proxy.incoming().names, "and what it had written is gone")
    }

    @Test
    fun aStreamedOverwrite_ofAnotherSize_readsTheSourceOnce() = runTest {
        val proxy = createFileProxy()
        val upload = UploadFileImplementation(proxy.fileDatabase)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "doc.bin", patterned(1_000)) is TResult.Success)
        val before = proxy.text("/doc.bin", File.ContentId.id)
        val next = patterned(5_000, seed = 3)
        val source = Streamed(next)

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "doc.bin", source, replaceExisting = true) is TResult.Success)

        assertTrue(next.contentEquals(proxy.fileDatabase.readBytes("/doc.bin")?.get()))
        assertTrue(proxy.text("/doc.bin", File.ContentId.id) != before, "new bytes are new content")
        assertEquals(next.size.toLong(), source.bytesRead, "a different size cannot be the no-op, so nothing is read to find out")
    }

    @Test
    fun aStreamedOverwrite_ofTheSameSizeButOtherBytes_isWritten() = runTest {
        val proxy = createFileProxy()
        val upload = UploadFileImplementation(proxy.fileDatabase)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "doc.bin", patterned(5_000)) is TResult.Success)
        val next = patterned(5_000, seed = 3)
        val source = Streamed(next)

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "doc.bin", source, replaceExisting = true) is TResult.Success)

        assertTrue(next.contentEquals(proxy.fileDatabase.readBytes("/doc.bin")?.get()))
        assertEquals(wholeFileHashOf(next), proxy.text("/doc.bin", File.ContentHash.id))
        assertEquals(2L * next.size, source.bytesRead, "the only case that reads twice: once to learn it differs, once to write")
    }

    @Test
    fun aStreamedUnchangedOverwrite_writesNothing() = runTest {
        val proxy = createFileProxy()
        val upload = UploadFileImplementation(proxy.fileDatabase)
        val bytes = patterned(300_000)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "same.bin", bytes) is TResult.Success)
        val before = proxy.text("/same.bin", File.ContentId.id)
        var staged = 0
        proxy.incoming().now = { staged++; 0L }
        val source = Streamed(bytes)

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "same.bin", source, replaceExisting = true) is TResult.Success)

        assertEquals(before, proxy.text("/same.bin", File.ContentId.id))
        assertEquals(0, staged, "no byte went to a file of its own")
        assertEquals(2L * bytes.size, source.bytesRead, "read for the hash, then against the stored copy")
    }

    /** ⚠ The gate is ahead of the write: a file that does not fit never costs its size in disk first. */
    @Test
    fun aStreamedUploadOverQuota_isRefusedBeforeAByteIsRead() = runTest {
        val full = StorageCapacityHolder().apply { figures = StorageFigures(hasStorage = true, usedBytes = 995L, limitBytes = 1_000L) }
        val proxy = createFileProxy(storageCapacityHolder = full)
        val source = Streamed(patterned(10_000))

        val refusal = assertFailsWith<TenshuException> {
            UploadFileImplementation(proxy.fileDatabase, storageCapacityHolder = full)
                .uploadFile(proxy.sessionContext, "/", "big.bin", source)
        }

        assertTrue(refusal.error is InsufficientStorageError, "the quota's own refusal: ${refusal.error}")
        assertEquals(emptySet(), proxy.incoming().names)
        assertEquals(0L, source.bytesRead)
        assertNull(proxy.fileDatabase.readBytes("/big.bin"))
    }

    /** The single-block emit takes the file as one value: such a proxy takes bytes only. */
    @Test
    fun aProxyWithoutTheContentEmitter_refusesAStreamedSource_beforeReadingIt() = runTest {
        val proxy = createFileProxy()
        val source = Streamed(patterned(10_000))

        assertFailsWith<IllegalStateException> {
            UploadFileImplementation(proxy.fileDatabase, syncBlockEmitterHolder = SyncBlockEmitterHolder())
                .uploadFile(proxy.sessionContext, "/", "film.bin", source)
        }

        assertEquals(0L, source.bytesRead)
        assertNull(proxy.fileDatabase.readBytes("/film.bin"))
    }

    @Test
    fun aStreamedPhotograph_getsItsMetadata_fromTheStoredFile() = runTest {
        val proxy = createFileProxy()
        val photo = exifJpegAt(43.77, 11.255, pixelWidth = 4032, pixelHeight = 3024)

        assertTrue(UploadFileImplementation(proxy.fileDatabase).uploadFile(proxy.sessionContext, "/", "holiday.jpg", Streamed(photo)) is TResult.Success)

        assertEquals(4032L, proxy.number("/holiday.jpg", File.PixelWidth.id))
    }

    /** ⚠ Over the budget the upload still succeeds: the file is stored, and says nothing about itself. */
    @Test
    fun aStreamedFileOverTheWholeFileBudget_isStoredWithoutDerivedData() = runTest {
        val proxy = createFileProxy()
        val photo = exifJpegAt(43.77, 11.255, pixelWidth = 4032, pixelHeight = 3024)
        val upload = UploadFileImplementation(proxy.fileDatabase).apply { derivedFromWholeFileMaxBytes = photo.size - 1L }

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "huge.jpg", Streamed(photo)) is TResult.Success)

        assertTrue(photo.contentEquals(proxy.fileDatabase.readBytes("/huge.jpg")?.get()))
        assertNull(proxy.number("/huge.jpg", File.PixelWidth.id))
    }

    /** A movie of [samples] bytes of sample data and 15 seconds, its `moov` after the samples as a phone writes it. */
    private fun movie(samples: Int): ByteArray {
        fun be32(value: Int) = ByteArray(4) { (value ushr (8 * (3 - it))).toByte() }
        val ftyp = be32(16) + "ftypisom".encodeToByteArray() + be32(0)
        val mdat = be32(samples + 8) + "mdat".encodeToByteArray() + patterned(samples)
        // mvhd, version 0: creation, modification, timescale 600, duration 9000, then the rest.
        val mvhd = be32(0) + be32(0) + be32(0) + be32(600) + be32(9000) + ByteArray(80)
        val moov = be32(8 + 8 + mvhd.size) + "moov".encodeToByteArray() + be32(8 + mvhd.size) + "mvhd".encodeToByteArray() + mvhd
        return ftyp + mdat + moov
    }

    /** Counts the whole-file reads an upload makes of the file at [path]. */
    private class CountingWholeReads(private val real: FileDatabase, private val path: String = "/film.mp4") : FileDatabase by real {
        var wholeReads = 0
        override fun readBytes(filePath: String) = real.readBytes(filePath).also { if (filePath == path) wholeReads++ }
        override fun incomingFiles(): IncomingFiles? = real.incomingFiles()
    }

    /** ⚠⚠ A long video is exactly the file over the budget, and how long it is must not be the price. */
    @Test
    fun aStreamedMovieOverTheWholeFileBudget_stillSaysHowLongItIs() = runTest {
        val proxy = createFileProxy()
        val film = movie(samples = 100_000)
        val upload = UploadFileImplementation(proxy.fileDatabase).apply { derivedFromWholeFileMaxBytes = 10L }

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "film.mp4", Streamed(film)) is TResult.Success)

        assertEquals(15_000L, proxy.number("/film.mp4", File.DurationMs.id))
    }

    /** ⚠⚠ On an iPhone an array of a video's size is the end of the process. */
    @Test
    fun whereStillsComeFromTheStoredFile_aStreamedMovieIsNeverReadWhole() = runTest {
        val proxy = createFileProxy()
        val files = CountingWholeReads(proxy.fileDatabase)
        val film = movie(samples = 100_000)

        val result = UploadFileImplementation(files, stillsFromStoredFile = true)
            .uploadFile(proxy.sessionContext, "/", "film.mp4", Streamed(film))

        assertTrue(result is TResult.Success)
        assertEquals(0, files.wholeReads)
        assertEquals(15_000L, proxy.number("/film.mp4", File.DurationMs.id))
        assertTrue(film.contentEquals(proxy.fileDatabase.readBytes("/film.mp4")?.get()))
    }

    /**
     * A Mac has no video decoder: a movie that said how long it is by range is not read whole for
     * stills every rung of which would be declined. ⚠ A photo there still is.
     */
    @Test
    fun whereNoFrameCanBeTakenFromAVideo_aStreamedMovieIsNeverReadWhole() = runTest {
        val proxy = createFileProxy()
        val films = CountingWholeReads(proxy.fileDatabase)
        val photos = CountingWholeReads(proxy.fileDatabase, path = "/photo.jpg")

        val film = UploadFileImplementation(films, videoStills = false)
            .uploadFile(proxy.sessionContext, "/", "film.mp4", Streamed(movie(samples = 100_000)))
        val photo = UploadFileImplementation(photos, videoStills = false).uploadFile(
            proxy.sessionContext, "/", "photo.jpg", Streamed(exifJpegAt(43.77, 11.255, pixelWidth = 4032, pixelHeight = 3024)),
        )

        assertTrue(film is TResult.Success && photo is TResult.Success)
        assertEquals(0, films.wholeReads)
        assertEquals(15_000L, proxy.number("/film.mp4", File.DurationMs.id))
        assertEquals(1, photos.wholeReads)
        assertEquals(4032L, proxy.number("/photo.jpg", File.PixelWidth.id))
    }

    /**
     * ⚠⚠ The limit is the upload's own, whatever handed it the file: content larger than the relay
     * can be told about is never freed again. Refused before a byte is read, and at the limit taken.
     */
    @Test
    fun aSourceOverTheLargestUpload_isRefusedUnread_onEveryPath() = runTest {
        val proxy = createFileProxy()
        class Sized(override val size: Long) : UploadSource {
            var reads = 0
            override fun readRange(offset: Long, length: Int): ByteArray = error("read").also { reads++ }
        }
        val over = Sized(org.tenshu.core.common.util.LargestUploadBytes + 1)

        val refusal = assertFails { UploadFileImplementation(proxy.fileDatabase).uploadFile(proxy.sessionContext, "/", "a.bin", over) }
        assertTrue("uploads are limited to" in refusal.message.orEmpty(), refusal.message)
        assertEquals(0, over.reads)
        assertFails {
            UploadFileImplementation(proxy.fileDatabase).admit(proxy.sessionContext, "/", "a.bin", over.size)
        }
        // At the limit the size is no objection: it gets as far as reading the source.
        val at = Sized(org.tenshu.core.common.util.LargestUploadBytes)
        val reached = assertFails { UploadFileImplementation(proxy.fileDatabase).uploadFile(proxy.sessionContext, "/", "b.bin", at) }
        assertTrue("uploads are limited to" !in reached.message.orEmpty(), reached.message)
    }

    /** A photo is no movie: it is still read whole for what it says, as it is small. */
    @Test
    fun whereStillsComeFromTheStoredFile_aStreamedPhotoStillSaysItsSize() = runTest {
        val proxy = createFileProxy()
        val photo = exifJpegAt(43.77, 11.255, pixelWidth = 4032, pixelHeight = 3024)

        val result = UploadFileImplementation(proxy.fileDatabase, stillsFromStoredFile = true)
            .uploadFile(proxy.sessionContext, "/", "photo.jpg", Streamed(photo))

        assertTrue(result is TResult.Success)
        assertEquals(4032L, proxy.number("/photo.jpg", File.PixelWidth.id))
    }

    /** Without a renderer no clip can come of it, so nothing is read for one. */
    @Test
    fun aStreamedMovie_isNotReadWholeForAMotionThumbnailNothingRenders() = runTest {
        val proxy = createFileProxy()
        val files = CountingWholeReads(proxy.fileDatabase)

        assertTrue(UploadFileImplementation(files).uploadFile(proxy.sessionContext, "/", "film.mp4", Streamed(movie(1_000))) is TResult.Success)

        assertEquals(1, files.wholeReads, "once for the stills, and not again for a clip")
    }

    /** Writes [bytes] into the incoming area as its writer would, and answers the source for it. */
    private fun TestProxy.staged(bytes: ByteArray, name: String = "export1", hash: String = wholeFileHashOf(bytes)): StagedUploadSource {
        incoming().writeRange(name, 0L, bytes)
        return StagedUploadSource(incoming(), name, hash)
    }

    @Test
    fun aStagedFile_isTakenAsItIs_underTheHashItCameWith() = runTest {
        val proxy = createFileProxy()
        val bytes = patterned(FileContentChunkSizeBytes + 7)
        val source = proxy.staged(bytes)
        // ⚠ Written long ago by the proxy's clock: the upload that takes it must not sweep it first.
        var names = emptySet<String>()
        val watched = object : FileDatabase by proxy.fileDatabase {
            override fun writeRawByteArray(filePath: String, bytes: ByteArray) {
                names = proxy.incoming().names
                proxy.fileDatabase.writeRawByteArray(filePath, bytes)
            }
            override fun incomingFiles(): IncomingFiles = proxy.incoming()
        }

        val result = UploadFileImplementation(watched).uploadFile(proxy.sessionContext, "/", "film.bin", source)

        assertTrue(result is TResult.Success)
        assertTrue(names.all { it == "export1" }, "no second copy was written beside the staged file: $names")
        assertTrue(bytes.contentEquals(proxy.fileDatabase.readBytes("/film.bin")?.get()))
        assertEquals(wholeFileHashOf(bytes), proxy.text("/film.bin", File.ContentHash.id))
        assertEquals(emptySet(), proxy.incoming().names, "the staged file itself became the stored one")
    }

    /** ⚠ The file was handed over for keeps: an upload that never moves it must still remove it. */
    @Test
    fun aStagedFileThatIsRefused_doesNotStay() = runTest {
        val proxy = createFileProxy()
        val upload = UploadFileImplementation(proxy.fileDatabase)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "a.bin", patterned(10)) is TResult.Success)

        assertFails { upload.uploadFile(proxy.sessionContext, "/", "a.bin", proxy.staged(patterned(500, seed = 3))) }

        assertEquals(emptySet(), proxy.incoming().names)
        assertTrue(patterned(10).contentEquals(proxy.fileDatabase.readBytes("/a.bin")?.get()))
    }

    @Test
    fun aStagedFileThatChangesNothing_doesNotStay_andWritesNothing() = runTest {
        val proxy = createFileProxy()
        val upload = UploadFileImplementation(proxy.fileDatabase)
        val bytes = patterned(5_000)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "a.bin", bytes) is TResult.Success)
        val contentId = proxy.text("/a.bin", File.ContentId.id)

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "a.bin", proxy.staged(bytes), replaceExisting = true) is TResult.Success)

        assertEquals(contentId, proxy.text("/a.bin", File.ContentId.id), "the same content, not a new write")
        assertEquals(emptySet(), proxy.incoming().names)
    }

    @Test
    fun aStagedFileFromAnotherStore_isRefused_andStillRemoved() = runTest {
        val proxy = createFileProxy()
        val elsewhere = InMemoryIncomingFiles { _, _ -> error("not this store") }
        elsewhere.writeRange("export9", 0L, patterned(100))

        assertFails {
            UploadFileImplementation(proxy.fileDatabase)
                .uploadFile(proxy.sessionContext, "/", "a.bin", StagedUploadSource(elsewhere, "export9", wholeFileHashOf(patterned(100))))
        }

        assertEquals(emptySet(), elsewhere.names)
        assertNull(proxy.fileDatabase.readBytes("/a.bin"))
    }

    // ── admit: the refusals that need no bytes ──

    @Test
    fun admit_refusesATakenDestination_beforeAnythingIsRead() = runTest {
        val proxy = createFileProxy()
        val upload = UploadFileImplementation(proxy.fileDatabase)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "a.bin", patterned(10)) is TResult.Success)

        val refusal = assertFailsWith<TenshuException> { upload.admit(proxy.sessionContext, "/", "a.bin", size = 5L) }

        assertTrue(refusal.error is AlreadyExistsError, "${refusal.error}")
        upload.admit(proxy.sessionContext, "/", "a.bin", size = 5L, replaceExisting = true)
        upload.admit(proxy.sessionContext, "/", "b.bin", size = 5L)
    }

    @Test
    fun admit_refusesWhatTheRealmHasNoRoomFor_butNotAReplacement() = runTest {
        val full = StorageCapacityHolder().apply { figures = StorageFigures(hasStorage = true, usedBytes = 995L, limitBytes = 1_000L) }
        val proxy = createFileProxy(storageCapacityHolder = full)
        val upload = UploadFileImplementation(proxy.fileDatabase, storageCapacityHolder = full)

        val refusal = assertFailsWith<TenshuException> { upload.admit(proxy.sessionContext, "/", "big.bin", size = 1_000L) }

        assertTrue(refusal.error is InsufficientStorageError, "${refusal.error}")
        // ⚠ One that changes nothing is taken on a full realm, and that is not known yet.
        upload.admit(proxy.sessionContext, "/", "big.bin", size = 1_000L, replaceExisting = true)
    }

    @Test
    fun admit_refusesAMissingParentFolder() = runTest {
        val proxy = createFileProxy()

        assertFails { UploadFileImplementation(proxy.fileDatabase).admit(proxy.sessionContext, "/no/such/folder", "a.bin", size = 1L) }
    }

    /** Where a clip can come of it, a streamed video is still read for one. */
    @Test
    fun aStreamedMovie_isReadForItsMotionThumbnail_whereOneIsRendered_andANonMovieIsNot() = runTest {
        val proxy = createFileProxy()
        val files = CountingWholeReads(proxy.fileDatabase)
        var rendered = 0
        val upload = UploadFileImplementation(files, motionThumbnailRenderer = { _, _ -> rendered++; ByteArray(0) })

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "film.mp4", Streamed(movie(1_000))) is TResult.Success)
        assertEquals(1, rendered)
        assertEquals(2, files.wholeReads, "once for the stills, once for the clip")

        val notes = CountingWholeReads(proxy.fileDatabase, path = "/notes.txt")
        val other = UploadFileImplementation(notes, motionThumbnailRenderer = { _, _ -> rendered++; ByteArray(0) })
        assertTrue(other.uploadFile(proxy.sessionContext, "/", "notes.txt", Streamed(patterned(500))) is TResult.Success)
        assertEquals(1, rendered)
        assertEquals(1, notes.wholeReads, "for its stills and metadata alone")
    }

    /** ⚠⚠ A phone's heap is smaller than a long video: the clip is made from the file where it lies. */
    @Test
    fun whereTheRendererReadsAStoredFile_aStreamedMoviesClipComesFromItsPath_andNothingIsReadWhole() = runTest {
        val proxy = createFileProxy()
        val reads = CountingWholeReads(proxy.fileDatabase)
        val files = object : FileDatabase by reads {
            override fun incomingFiles(): IncomingFiles? = proxy.fileDatabase.incomingFiles()
            override fun localPath(filePath: String): String? = "/on/disk$filePath"
        }
        val asked = mutableListOf<String>()
        val renderer = object : MotionThumbnailRenderer {
            override fun render(videoBytes: ByteArray, maxBytes: Int): ByteArray? = error("the clip was asked from an array")
            override val rendersStoredFiles: Boolean get() = true
            override fun renderStored(storedPath: String, maxBytes: Int): ByteArray? = byteArrayOf(7, 7, 7).also { asked += storedPath }
        }
        val upload = UploadFileImplementation(files, motionThumbnailRenderer = renderer, stillsFromStoredFile = true)

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "film.mp4", Streamed(movie(100_000))) is TResult.Success)

        assertEquals(listOf("/on/disk/film.mp4"), asked)
        assertEquals(0, reads.wholeReads)
        val contentId = assertNotNull(proxy.text("/film.mp4", File.ContentId.id))
        assertContentEquals(byteArrayOf(7, 7, 7), proxy.fileDatabase.readBytes(FileBytesPropertyWriter.thumbnailPath(contentId, ThumbnailClasses.MOTION.id))?.get())
    }

    /** A renderer that takes an array only is still handed one, where the file is small enough. */
    @Test
    fun whereTheRendererTakesAnArrayOnly_aStoredPathIsNotAskedOfIt() = runTest {
        val proxy = createFileProxy()
        val files = object : FileDatabase by proxy.fileDatabase {
            override fun incomingFiles(): IncomingFiles? = proxy.fileDatabase.incomingFiles()
            override fun localPath(filePath: String): String? = "/on/disk$filePath"
        }
        var fromArray = 0
        val upload = UploadFileImplementation(files, motionThumbnailRenderer = { _, _ -> fromArray++; ByteArray(0) }, stillsFromStoredFile = true)

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "film.mp4", Streamed(movie(1_000))) is TResult.Success)

        assertEquals(1, fromArray)
    }

    @Test
    fun aStagedFileThatIsGone_isAFailure_notAnEmptyUpload() = runTest {
        val proxy = createFileProxy()

        assertFails { StagedUploadSource(proxy.incoming(), "never-written", "00") }
    }

    /** Records what the content emitter is handed, and can fail the first hand-off. */
    private class RecordingEmitter(private var interruptFirst: Boolean = false) : FileContentSyncEmitter {
        val handedOff = mutableListOf<Pair<String, String?>>()
        val journalled = mutableListOf<String?>()

        override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String): Boolean {
            if (interruptFirst) {
                interruptFirst = false
                error("interrupted before the content was handed off")
            }
            handedOff += filePath to null
            return true
        }

        /** ⚠ The relay "has" it: a no-op then hands nothing off, so only a real write shows up in [handedOff]. */
        override suspend fun ensureContentOnRelay(targetEntityId: DataId, propertyId: String, filePath: String, contentId: String): Boolean = true

        override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String): Boolean = true
    }

    private fun proxyWith(emitter: FileContentSyncEmitter) =
        createFileProxy(syncBlockEmitterHolder = SyncBlockEmitterHolder().apply { fileContentEmitter = emitter })

    private fun TestProxy.uploader(emitter: FileContentSyncEmitter) =
        UploadFileImplementation(fileDatabase, syncBlockEmitterHolder = SyncBlockEmitterHolder().apply { fileContentEmitter = emitter })

    @Test
    fun aStreamedUpload_handsItsStoredFileToTheContentEmitter() = runTest {
        val emitter = RecordingEmitter()
        val proxy = proxyWith(emitter)
        val bytes = patterned(50_000)

        assertTrue(proxy.uploader(emitter).uploadFile(proxy.sessionContext, "/", "film.bin", Streamed(bytes)) is TResult.Success)

        assertEquals(listOf("/film.bin"), emitter.handedOff.map { it.first })
        assertTrue(bytes.contentEquals(proxy.fileDatabase.readBytes("/film.bin")?.get()), "what the emitter reads is the file")
    }

    /**
     * ⚠⚠ A write interrupted between saving the row and handing its bytes over leaves row and bytes
     * matching with nothing uploaded. Retrying the same overwrite is what finishes it, so it must
     * not be taken for "nothing changed".
     */
    @Test
    fun aStreamedRetry_afterAnInterruptedHandOff_isNotTheNoOp() = runTest {
        val emitter = RecordingEmitter(interruptFirst = true)
        val proxy = proxyWith(emitter)
        val upload = proxy.uploader(emitter)
        val bytes = patterned(50_000)
        assertFails { upload.uploadFile(proxy.sessionContext, "/", "film.bin", Streamed(bytes)) }
        assertEquals(emptyList(), emitter.handedOff)

        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "film.bin", Streamed(bytes), replaceExisting = true) is TResult.Success)

        assertEquals(listOf("/film.bin"), emitter.handedOff.map { it.first }, "the retry is what uploads it")
    }

    @Test
    fun aStreamedUploadCancelledWhileWriting_leavesNothing() = runTest {
        val proxy = createFileProxy()
        val upload = UploadFileImplementation(proxy.fileDatabase)
        val stored = patterned(1_000)
        assertTrue(upload.uploadFile(proxy.sessionContext, "/", "kept.bin", stored) is TResult.Success)
        lateinit var job: kotlinx.coroutines.Job
        val source = Streamed(patterned(3 * FileContentChunkSizeBytes, seed = 5), meanwhile = { offset -> if (offset > 0) job.cancel() })

        job = launch { upload.uploadFile(proxy.sessionContext, "/", "kept.bin", source, replaceExisting = true) }
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(source.bytesRead < source.size, "stopped part-way")
        assertTrue(stored.contentEquals(proxy.fileDatabase.readBytes("/kept.bin")?.get()))
        assertEquals(emptySet(), proxy.incoming().names)
    }

    /** ⚠ A move that fails must not cost the file that was there. */
    @Test
    fun aMoveIntoPlaceThatFails_leavesTheStoredFile_andNoFileOfItsOwn() = runTest {
        val proxy = createFileProxy()
        assertTrue(UploadFileImplementation(proxy.fileDatabase).uploadFile(proxy.sessionContext, "/", "kept.bin", patterned(100)) is TResult.Success)
        val real = proxy.incoming()
        val failingMove = object : IncomingFiles by real {
            override fun moveInto(name: String, toPath: String): Boolean = error("the disk refused the rename")
        }
        val files = object : FileDatabase by proxy.fileDatabase {
            override fun incomingFiles(): IncomingFiles = failingMove
        }

        assertFails {
            UploadFileImplementation(files).uploadFile(proxy.sessionContext, "/", "kept.bin", Streamed(patterned(5_000, seed = 2)), replaceExisting = true)
        }

        assertTrue(patterned(100).contentEquals(proxy.fileDatabase.readBytes("/kept.bin")?.get()))
        assertEquals(emptySet(), real.names)
    }

    @Test
    fun whatAnUploadThatDiedLeftBehind_isClearedByTheNextStreamedUpload_butOnlyWhenOld() = runTest {
        val clock = FakeClock(initial = 10L * 24 * 60 * 60 * 1000)
        val proxy = createFileProxy(clock = clock)
        val incoming = proxy.incoming()
        incoming.now = { clock.nowEpochMillis() - 25L * 60 * 60 * 1000 }
        incoming.writeRange("abandoned", 0L, byteArrayOf(1))
        incoming.now = { clock.nowEpochMillis() - 60_000L }
        incoming.writeRange("another-upload-right-now", 0L, byteArrayOf(2))
        incoming.now = { clock.nowEpochMillis() }

        assertTrue(UploadFileImplementation(proxy.fileDatabase).uploadFile(proxy.sessionContext, "/", "a.bin", Streamed(patterned(10))) is TResult.Success)

        assertEquals(setOf("another-upload-right-now"), incoming.names)
    }
}
