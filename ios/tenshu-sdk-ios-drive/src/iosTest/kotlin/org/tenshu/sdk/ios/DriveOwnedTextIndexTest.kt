@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import app.tenshu.control.di.OwnedTextIndex
import app.tenshu.control.di.PassThrottle
import app.tenshu.control.di.PLATFORM_OCR_TEXT_EXTRACTORS
import app.tenshu.control.di.PLATFORM_TEXT_EXTRACTORS
import app.tenshu.control.di.ownedTextIndexModule
import kotlinx.coroutines.runBlocking
import org.koin.core.Koin
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.tenshu.file.proxy.OcrPiece
import org.tenshu.file.proxy.TextExtractor
import org.tenshu.file.proxy.ios.IosPageOcr
import org.tenshu.file.proxy.ios.VisionTextRecognition
import platform.CoreGraphics.CGImageRef
import org.tenshu.inference.proxy.DocumentPassStart
import org.tenshu.inference.proxy.ExtractorStamp
import org.tenshu.inference.proxy.InferenceStoreGate
import org.tenshu.inference.proxy.TextIndex
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Drive's own document text index on iOS (`drive-content-search.md` §21): the module Drive's
 * runtime installs, over a real FTS5 index in a temporary container.
 */
class DriveOwnedTextIndexTest {

    private val files = NSFileManager.defaultManager
    private val stamp = ExtractorStamp("plainText", 1)

    private class Device(var owner: String? = "owner-a", var epoch: Long = 1, var excluded: Boolean = true)

    private fun graph(root: String, device: Device, pageOcr: IosPageOcr? = null): Koin = koinApplication {
        modules(
            ownedTextIndexModule(
                root = root,
                deviceRealmOwner = { device.owner },
                excludeFromBackup = { if (device.excluded) null else "refused" },
                storeEpoch = { device.epoch },
                foreground = { true },
                runtimeServes = { true },
                cancelPass = {},
                pageOcr = { pageOcr },
            ),
        )
    }.koin

    private fun root(): String = NSTemporaryDirectory() + "drive-private-" + Random.nextLong().toString(16)

    private suspend fun Koin.index(contentId: String, text: String) {
        val index = get<TextIndex>()
        val generation = index.generation()
        assertTrue(index.put(generation, contentId, stamp, text, "textLayer", false))
        assertTrue(index.link(generation, "/$contentId.pdf", contentId))
    }

    private suspend fun Koin.finds(term: String): Boolean = get<TextIndex>().search(listOf(term), 10, 0, 160).isNotEmpty()

    private suspend fun Koin.open(): Boolean = get<InferenceStoreGate>().open(fromPass = false)

    @Test
    fun theIndexIsDrivesOwn_inItsContainer_underTheTreeAPurgeRemoves() {
        val path = OwnedTextIndex.indexPath(OwnedTextIndex.privateRoot())
        assertTrue("/Application Support/drive-private/inference/" in path, path)
        assertFalse("group." in path, "never the App Group: $path")
    }

    @Test
    fun itReadsPdfs() {
        val koin = graph(root(), Device())
        assertTrue(koin.get<List<TextExtractor>>(named(PLATFORM_TEXT_EXTRACTORS)).any { it.handles("invoice.pdf") })
    }

    /**
     * §23: with an engine, scans and images have readers in the OCR set, the engine's id in each
     * stamp; without one the set is empty, which is what keeps `TEXT_IN_IMAGES` from being offered.
     */
    @Test
    fun scansAndImages_haveReadersOnlyWithAnEngine() {
        val engine = object : IosPageOcr {
            override val id = "fake1"
            override fun read(image: CGImageRef): List<OcrPiece> = emptyList()
        }
        val readers = graph(root(), Device(), pageOcr = engine).get<List<TextExtractor>>(named(PLATFORM_OCR_TEXT_EXTRACTORS))
        for (name in listOf("scan.pdf", "receipt.jpg", "screenshot.PNG", "photo.heic")) assertTrue(readers.any { it.handles(name) }, name)
        assertTrue(readers.all { "fake1" in it.id }, readers.map { it.id }.toString())

        assertEquals(emptyList(), graph(root(), Device()).get<List<TextExtractor>>(named(PLATFORM_OCR_TEXT_EXTRACTORS)))
        // ⚠ The production default: this simulator's Vision runs the pinned revision.
        assertTrue(VisionTextRecognition.isAvailable)
    }

    /** ⚠⚠ The words of one realm's documents are never answered in the next one. */
    @Test
    fun anotherRealm_clearsTheIndex_beforeAnythingReadsIt() = runBlocking {
        val device = Device()
        val koin = graph(root(), device)
        assertTrue(koin.open())
        koin.index("c1", "marmalade invoice")
        assertTrue(koin.finds("marmalade"))

        // The same owner after a reset: the shared store's epoch moved.
        device.epoch = 2
        assertTrue(koin.open())
        assertFalse(koin.finds("marmalade"), "a reset realm's index answered")

        koin.index("c2", "apricot receipt")
        device.owner = "owner-b"
        assertTrue(koin.open())
        assertFalse(koin.finds("apricot"), "another owner's index answered")
    }

    @Test
    fun noRealm_opensNothing() = runBlocking {
        assertFalse(graph(root(), Device(owner = null)).open())
    }

    /** ⚠ A directory that cannot be excluded from backup stores nothing. */
    @Test
    fun aContainerThatWouldBeBackedUp_opensNothing() = runBlocking {
        val root = root()
        val koin = graph(root, Device(excluded = false))
        assertFalse(koin.open())
        assertFalse(files.fileExistsAtPath(OwnedTextIndex.indexPath(root)))
    }

    @Test
    fun aSignOut_takesTheIndexWithIt_withOrWithoutAGraph() = runBlocking {
        val root = root()
        val koin = graph(root, Device())
        assertTrue(koin.open())
        koin.index("c1", "marmalade invoice")
        assertTrue(files.fileExistsAtPath(OwnedTextIndex.indexPath(root)))
        assertTrue(OwnedTextIndex.relinquish(koin, root))
        assertFalse(files.fileExistsAtPath(OwnedTextIndex.indexPath(root)), "the index survived a sign-out")

        // Without a graph (a sign-out found at launch): the files by path.
        val other = graph(root, Device())
        assertTrue(other.open())
        other.index("c1", "marmalade invoice")
        other.get<TextIndex>().let { (it as? org.tenshu.inference.proxy.fts.Fts5TextIndex)?.close() }
        assertTrue(OwnedTextIndex.relinquish(koin = null, root = root))
        assertFalse(files.fileExistsAtPath(OwnedTextIndex.indexPath(root)), "the index survived a sign-out with no graph")
    }

    /** ⚠⚠ Only a pass that started spends the interval; a refusal or a failure leaves the next free. */
    @Test
    fun aPassStartsAtMostOncePerInterval_andOnlyAStartSpendsIt() = runBlocking {
        val throttle = PassThrottle(intervalMs = 1_000)
        var asked = 0
        suspend fun at(now: Long, answer: DocumentPassStart = DocumentPassStart.STARTED) =
            throttle.run(now) { asked++; answer }

        assertEquals(DocumentPassStart.NOT_READY, at(0, DocumentPassStart.NOT_READY))
        assertEquals(DocumentPassStart.NO_CONSENT, at(1, DocumentPassStart.NO_CONSENT))
        assertTrue(runCatching { throttle.run(2) { asked++; error("no graph") } }.isFailure)
        assertEquals(DocumentPassStart.STARTED, at(3))
        assertEquals(4, asked, "a refusal or a failure spent the interval")

        assertNull(at(3 + 999), "a second start within the interval")
        assertEquals(4, asked)
        assertEquals(DocumentPassStart.STARTED, at(3 + 1_000))
        assertEquals(5, asked)

        // A clock set back ends the interval rather than stretching it.
        assertEquals(DocumentPassStart.STARTED, at(500))
        assertEquals(6, asked)
    }
}
