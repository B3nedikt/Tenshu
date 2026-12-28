package org.tenshu.sdk.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.runBlocking
import org.tenshu.core.TByteArray
import org.tenshu.core.collection.list.relations
import org.tenshu.core.collection.list.search
import org.tenshu.core.collection.list.select
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.IosFileDatabase
import org.tenshu.core.common.util.wholeFileHashOf
import org.tenshu.core.entity.get
import org.tenshu.core.equalTo
import org.tenshu.core.file.File
import org.tenshu.core.file.Thumbnail
import org.tenshu.core.file.ThumbnailLarge
import org.tenshu.core.file.files
import org.tenshu.core.file.path
import org.tenshu.core.getOrNull
import org.tenshu.core.relation.Property
import org.tenshu.core.resolve
import org.tenshu.file.client.fileService
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.create
import platform.Foundation.writeToFile
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * A picked file on iPhone is copied into the store a chunk at a time and its poster is made from
 * the stored file (`file-streaming-upload.md` D6): the Kotlin/Native half, on the real upload path.
 *
 * ⚠⚠ Only here can this run. The upload's own tests are `:file-service-proxy`'s, whose simulator
 * tests are switched off, and the poster is AVFoundation's, which no JVM has.
 */
@OptIn(ExperimentalForeignApi::class)
class StreamedPickerUploadTest {

    @AfterTest
    fun stopTestGraphs() = TestGraphs.stopAll()

    private fun temporaryDirectory(prefix: String): String {
        val path = NSTemporaryDirectory() + prefix + Random.nextLong().toString(16)
        NSFileManager.defaultManager.createDirectoryAtPath(path, withIntermediateDirectories = true, attributes = null, error = null)
        return path
    }

    private fun write(path: String, bytes: ByteArray) {
        val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.convert()) }
        assertTrue(data.writeToFile(path, atomically = true))
    }

    @Test
    fun aPickedVideo_isStoredAsItIs_andCarriesAPosterMadeFromTheStoredFile() = runBlocking {
        val replica = temporaryDirectory("streamed-pick-")
        val runtime = DriveLocalRuntime.assemble(replica, InMemorySecureStorageDelegate())
        val source = temporaryDirectory("streamed-pick-src-") + "/clip.mp4"
        write(source, TinyVideoFixture.bytes)

        val uploaded = runtime.client.filesRepository.uploadFile(uriString = source, parentPath = "/", fileName = "clip.mp4")
        assertTrue(uploaded is app.tenshu.drive.data.RepositoryResult.Success, "upload failed: $uploaded")

        suspend fun stored(property: Property.Dynamic<TByteArray>): ByteArray? =
            runtime.client.tenshuClient.fileService.defaultFileSystem.root.files
                .search<File> { this.path equalTo "/clip.mp4" }
                .select { relations(property) }
                .resolve().getOrNull()?.get(property)?.getOrNull()

        for ((name, property) in listOf("LIST" to File.Thumbnail, "LARGE" to File.ThumbnailLarge)) {
            val bytes = stored(property)
            assertTrue(bytes != null && bytes.isNotEmpty(), "$name was not minted from the stored video")
        }
        val incoming = NSFileManager.defaultManager.contentsOfDirectoryAtPath("$replica/${IosFileDatabase.INCOMING_SUBDIRECTORY}", error = null)
        assertEquals(emptyList<Any?>(), incoming.orEmpty(), "the copy became the stored file")
    }

    @Test
    fun staging_copiesTheFile_andHashesWhatItWrote() = runBlocking {
        val store = IosFileDatabase(temporaryDirectory("stage-store-") + "/files")
        val source = temporaryDirectory("stage-src-") + "/clip.mp4"
        write(source, TinyVideoFixture.bytes)
        val incoming = store.incomingFiles()

        val staged = IosPhotoUploadSource.stage(source, incoming)!!

        assertEquals(wholeFileHashOf(TinyVideoFixture.bytes), staged.contentHash)
        assertTrue(TinyVideoFixture.bytes.contentEquals(incoming.readRange(staged.name, 0L, TinyVideoFixture.bytes.size + 10)))
    }

    /** ⚠ The upload's own refusals come before the copy: a file of gigabytes is not written to be refused. */
    @Test
    fun staging_asksToBeAdmittedWithTheSize_beforeItWritesAnything() = runBlocking {
        val root = temporaryDirectory("stage-store-")
        val store = IosFileDatabase("$root/files")
        val source = temporaryDirectory("stage-src-") + "/clip.mp4"
        write(source, TinyVideoFixture.bytes)
        var asked: Long? = null
        var writtenWhenAsked: List<Any?>? = null

        assertFails {
            IosPhotoUploadSource.stage(source, store.incomingFiles()) { size ->
                asked = size
                writtenWhenAsked = NSFileManager.defaultManager.contentsOfDirectoryAtPath("$root/files.incoming", error = null).orEmpty()
                error("the destination is taken")
            }
        }

        assertEquals(TinyVideoFixture.bytes.size.toLong(), asked)
        assertEquals(emptyList<Any?>(), writtenWhenAsked)
        assertEquals(emptyList<Any?>(), NSFileManager.defaultManager.contentsOfDirectoryAtPath("$root/files.incoming", error = null).orEmpty())
    }

    @Test
    fun staging_anEmptyFile_isAnEmptyFile() = runBlocking {
        val store = IosFileDatabase(temporaryDirectory("stage-store-") + "/files")
        val source = temporaryDirectory("stage-src-") + "/empty.txt"
        assertTrue(NSFileManager.defaultManager.createFileAtPath(source, contents = null, attributes = null))

        val staged = IosPhotoUploadSource.stage(source, store.incomingFiles())!!

        assertEquals(wholeFileHashOf(ByteArray(0)), staged.contentHash)
        assertEquals(0L, store.incomingFiles().size(staged.name))
    }

    /** ⚠ A document package is a directory: refused with a reason, and nothing left behind. */
    @Test
    fun staging_refusesADirectory_andLeavesNoFile() = runBlocking {
        val root = temporaryDirectory("stage-store-")
        val store = IosFileDatabase("$root/files")
        val packageDirectory = temporaryDirectory("Deck.key-")

        assertFails { IosPhotoUploadSource.stage(packageDirectory, store.incomingFiles()) }

        val left = NSFileManager.defaultManager.contentsOfDirectoryAtPath("$root/files.incoming", error = null)
        assertEquals(emptyList<Any?>(), left.orEmpty())
    }
}
