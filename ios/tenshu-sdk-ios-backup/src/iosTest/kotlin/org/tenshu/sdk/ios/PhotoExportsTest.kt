package org.tenshu.sdk.ios

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.tenshu.core.common.proxy.InMemoryIncomingFiles
import org.tenshu.core.common.proxy.IncomingFiles
import org.tenshu.core.common.util.wholeFileHashOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** [PhotoExports]: one export per backup item, and none left behind (`file-streaming-upload.md` §1a). */
class PhotoExportsTest {

    private val incoming = InMemoryIncomingFiles { _, _ -> }

    /** Stands in for PhotoKit: an original is its uri's bytes, repeated to [sizes]`[uri]`. */
    private inner class Library(private val sizes: Map<String, Int> = emptyMap()) {
        val exported = mutableListOf<String>()
        val admitted = mutableListOf<Long>()
        var failing: String? = null

        fun bytesOf(uri: String) = ByteArray(sizes[uri] ?: 100) { (uri.hashCode() + it).toByte() }

        val copiesAsked = mutableListOf<Int>()
        var failAfterWriting = false
        var noRoom = false

        suspend fun export(uri: String, into: IncomingFiles, name: String, copies: Int, admit: suspend (Long) -> Unit): ExportedOriginal {
            copiesAsked += copies
            if (noRoom) throw NotEnoughSpaceOnDeviceException()
            if (uri == failing) error("PhotoKit could not deliver the original")
            val bytes = bytesOf(uri)
            admit(bytes.size.toLong())
            admitted += bytes.size.toLong()
            into.writeRange(name, 0L, bytes)
            if (failAfterWriting) throw kotlinx.coroutines.CancellationException("cancelled as the export returned")
            exported += uri
            return ExportedOriginal(name, wholeFileHashOf(bytes), bytes.size.toLong())
        }
    }

    private var freeBytes: Long? = null
    private val shortOfSpace = mutableSetOf<String>()

    private fun exports(library: Library, keptBytes: Long = 1_000, unclaimedAfterMs: Long = 60_000) =
        PhotoExports(
            incomingFiles = { incoming },
            export = library::export,
            noteShortOfSpace = { uri, short -> if (short) shortOfSpace += uri else shortOfSpace -= uri },
            requireRoomFor = { size, _ -> freeBytes?.let { if (size > it) throw NotEnoughSpaceOnDeviceException() } },
            unclaimedAfterMs = unclaimedAfterMs,
            keptBytes = keptBytes,
        )

    @Test
    fun theFileMadeForTheHash_isTheOneTheUploadTakes() = runBlocking {
        val library = Library()
        val exports = exports(library)

        val hash = exports.hashOf("phasset://a")
        val staged = exports.take("phasset://a", incoming) {}

        assertEquals(listOf("phasset://a"), library.exported, "exported once for both questions")
        assertEquals(wholeFileHashOf(library.bytesOf("phasset://a")), hash)
        assertEquals(hash, staged.contentHash)
        assertTrue(library.bytesOf("phasset://a").contentEquals(incoming.readRange(staged.name, 0L, 1_000)))
        assertEquals(0, exports.keptCount(), "it is the upload's now")
        assertEquals(setOf(staged.name), incoming.names)
    }

    @Test
    fun anUploadNothingWasHashedFor_exportsThen_andIsAskedToAdmitIt() = runBlocking {
        val library = Library()
        val asked = mutableListOf<Long>()

        val staged = exports(library).take("phasset://a", incoming) { asked += it }

        assertEquals(listOf(100L), asked)
        assertEquals(setOf(staged.name), incoming.names)
    }

    /** ⚠⚠ An asset the realm already holds is hashed and never uploaded: its export must not stay. */
    @Test
    fun whatWasHashedAndThenPassedOver_isDropped_whenALaterOneIsTaken() = runBlocking {
        val library = Library()
        val exports = exports(library)
        exports.hashOf("phasset://held")
        exports.hashOf("phasset://new")

        val staged = exports.take("phasset://new", incoming) {}

        assertEquals(setOf(staged.name), incoming.names, "the passed-over export is gone")
        assertEquals(0, exports.keptCount())
    }

    @Test
    fun whatNothingTakes_isDroppedAfterAWhile() = runBlocking {
        val exports = exports(Library(), unclaimedAfterMs = 50)
        exports.hashOf("phasset://held")
        assertEquals(1, incoming.names.size)

        // ⚠ Waited for, not slept through: a loaded simulator is slow by seconds.
        withTimeout(20_000) { while (incoming.names.isNotEmpty()) delay(20) }

        assertEquals(emptySet(), incoming.names)
        assertEquals(0, exports.keptCount())
    }

    /** A video is far over the budget: it stays alone, and what was kept before it goes. */
    @Test
    fun aLargeExport_pushesOutTheOlderOnes_andStaysItself() = runBlocking {
        val library = Library(sizes = mapOf("phasset://video" to 5_000))
        val exports = exports(library, keptBytes = 1_000)
        exports.hashOf("phasset://photo1")
        exports.hashOf("phasset://photo2")
        assertEquals(2, exports.keptCount(), "a batch of photos within the budget stays")

        exports.hashOf("phasset://video")

        assertEquals(1, exports.keptCount())
        assertEquals(1, incoming.names.size)
        val staged = exports.take("phasset://video", incoming) {}
        assertEquals(5_000L, incoming.size(staged.name))
        assertEquals(3, library.exported.size, "the video was not exported again")
    }

    /** ⚠ The store sweeps its incoming files by age: a kept export that is gone is made again. */
    @Test
    fun aKeptExportThatIsGone_isExportedAgain() = runBlocking {
        val library = Library()
        val exports = exports(library)
        exports.hashOf("phasset://a")
        incoming.names.forEach(incoming::delete)

        val staged = exports.take("phasset://a", incoming) {}

        assertEquals(2, library.exported.size)
        assertEquals(100L, incoming.size(staged.name))
    }

    @Test
    fun aKeptExportTheUploadRefuses_doesNotStay() = runBlocking {
        val exports = exports(Library())
        exports.hashOf("phasset://a")

        assertFails { exports.take("phasset://a", incoming) { error("the destination is taken") } }

        assertEquals(emptySet(), incoming.names)
        assertEquals(0, exports.keptCount())
    }

    @Test
    fun anExportThatFails_keepsNothing_andIsTheCallersFailure() = runBlocking {
        val library = Library().apply { failing = "phasset://a" }
        val exports = exports(library)

        assertFails { exports.hashOf("phasset://a") }
        assertFails { exports.take("phasset://a", incoming) {} }

        assertEquals(0, exports.keptCount())
        assertEquals(emptySet(), incoming.names)
    }

    @Test
    fun hashingTheSameAssetTwice_exportsItOnce() = runBlocking {
        val library = Library()
        val exports = exports(library)

        assertEquals(exports.hashOf("phasset://a"), exports.hashOf("phasset://a"))

        assertEquals(1, library.exported.size)
    }

    // ── the disk ──

    /** ⚠ The likely case: the duplicate check's one copy fits, the upload's second does not. */
    @Test
    fun aKeptExportRefusedForWantOfRoom_isRemembered_untilTheItemIsTriedAgain() = runBlocking {
        val exports = exports(Library())
        exports.hashOf("phasset://a")
        freeBytes = 10
        assertFailsWith<NotEnoughSpaceOnDeviceException> { exports.take("phasset://a", incoming) {} }
        assertEquals(setOf("phasset://a"), shortOfSpace)

        freeBytes = null
        exports.hashOf("phasset://a")

        assertEquals(emptySet(), shortOfSpace, "a new attempt answers afresh")
    }

    @Test
    fun aFreshExportRefusedForWantOfRoom_isRemembered() = runBlocking {
        val library = Library().apply { noRoom = true }
        val exports = exports(library)

        assertFailsWith<NotEnoughSpaceOnDeviceException> { exports.take("phasset://a", incoming) {} }

        assertEquals(setOf("phasset://a"), shortOfSpace)
    }

    /** ⚠ The upload may then fail for something else, which must not be blamed on the disk. */
    @Test
    fun aDuplicateCheckRefusedForWantOfRoom_isNotRemembered_norIsAnotherFailure() = runBlocking {
        val library = Library().apply { noRoom = true }
        val exports = exports(library)
        assertFails { exports.hashOf("phasset://a") }
        assertEquals(emptySet(), shortOfSpace)

        library.noRoom = false
        assertFails { exports.take("phasset://a", incoming) { error("the realm is full") } }

        assertEquals(emptySet(), shortOfSpace)
    }

    private val mib = 1024L * 1024

    @Test
    fun anExportNeedsItsSizeTwiceOver_andAMarginLeftFree() {
        val margin = IosPhotoLibrary.FREE_SPACE_MARGIN_BYTES
        IosPhotoLibrary.requireRoomFor(size = 1_000 * mib, available = 2_000 * mib + margin)
        assertFailsWith<NotEnoughSpaceOnDeviceException> {
            IosPhotoLibrary.requireRoomFor(size = 1_000 * mib, available = 2_000 * mib + margin - 1)
        }
    }

    @Test
    fun anOriginalOfUnknownSize_isHeldToTheMarginAlone_andAnUnknownDiskToNothing() {
        IosPhotoLibrary.requireRoomFor(size = null, available = IosPhotoLibrary.FREE_SPACE_MARGIN_BYTES)
        assertFailsWith<NotEnoughSpaceOnDeviceException> {
            IosPhotoLibrary.requireRoomFor(size = null, available = IosPhotoLibrary.FREE_SPACE_MARGIN_BYTES - 1)
        }
        IosPhotoLibrary.requireRoomFor(size = 1_000 * mib, available = 1_000 * mib + IosPhotoLibrary.FREE_SPACE_MARGIN_BYTES, copies = 1)
        IosPhotoLibrary.requireRoomFor(size = 50_000 * mib, available = null)
    }

    /** A duplicate check needs the file once; an upload needs it twice. */
    @Test
    fun aHashAsksForOneCopy_andAnUploadForTwo() = runBlocking {
        val library = Library()
        val exports = exports(library)

        exports.hashOf("phasset://a")
        exports.take("phasset://b", incoming) {}

        assertEquals(listOf(1, 2), library.copiesAsked)
    }

    @Test
    fun aKeptExportTheDiskCannotUpload_isRefused_andDoesNotStay() = runBlocking {
        val exports = exports(Library())
        exports.hashOf("phasset://a")
        freeBytes = 10

        assertFailsWith<NotEnoughSpaceOnDeviceException> { exports.take("phasset://a", incoming) {} }

        assertEquals(emptySet(), incoming.names)
    }

    /** ⚠ A cancellation can land after the file is whole: it must not stay. */
    @Test
    fun anExportThatThrowsAfterItWrote_leavesNoFile() = runBlocking {
        val library = Library().apply { failAfterWriting = true }
        val exports = exports(library)

        assertFails { exports.hashOf("phasset://a") }
        assertFails { exports.take("phasset://a", incoming) {} }

        assertEquals(emptySet(), incoming.names)
        assertEquals(0, exports.keptCount())
    }
}
