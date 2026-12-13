@file:OptIn(DelicateCoroutinesApi::class)

package app.tenshu.sdk

import app.tenshu.sdk.internal.DocumentSearchPlugin
import app.tenshu.sdk.internal.JsRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ExtractedText
import org.tenshu.core.file.ExtractedTextCodec
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.file.proxy.liveContentIdsAt
import org.tenshu.inference.ExtractedTextMark
import kotlin.js.Date
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Searching inside documents in a browser (`drive-content-search.md` §27, CS-6a), end to end on the
 * real runtime: a mark arrives the way another device's does (a `SYNC_INGEST` save), its published
 * blob sits in the slot, and `DocumentSearch.filesContaining` finds the file by a word inside it.
 *
 * ⚠ The blob is written into the slot directly, as the on-demand resolver would after fetching it:
 * the relay here is [TEST_RELAY_SINK_URL]. That the resolver's own fetch fills this slot is the
 * common `ExtractedTextSlot` contract; what this pins is the browser's half (the mark is read, the
 * consent gates it, the index answers, and switching off empties both).
 *
 * ⚠ The jsTest suite shares one runtime: each test uses its own words and file names.
 */
class DocumentSearchWebTest : SdkRuntimeTest() {

    private fun word(n: Int = 10) = (1..n).map { ('a'..'z').random() }.joinToString("")

    private suspend fun ok(promise: Promise<dynamic>, what: String): dynamic {
        val result = promise.await()
        assertEquals(true, result.ok, "$what must succeed; got ${JSON.stringify(result)}")
        return result
    }

    @Test
    fun aPublishedText_isFoundByAWordInside_andSwitchingOffEmptiesTheIndexAndTheCache() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            val secret = word()
            val (path, contentId) = publishedDocument("$secret order for Friday, twelve jars.")

            ok(DocumentSearch.setRealm("documents", true), "realm on")
            val consent = ok(DocumentSearch.consent(), "consent")
            assertEquals("on", consent.documents.realm)
            assertEquals("on", consent.documents.device, "the realm switch turns this browser on with it")
            assertTrue(consent.scans.device != "on", "the documents switch leaves scans alone: ${JSON.stringify(consent.scans)}")

            reload()

            val found = ok(DocumentSearch.filesContaining(secret, 10), "search")
            val hits = found.hits.unsafeCast<Array<dynamic>>()
            assertEquals(listOf(path), hits.map { it.path as String }, "the file found by a word inside it")
            val snippet = hits.single().snippet as String
            assertTrue(secret in snippet && "\u0002" !in snippet, "the passage, markers removed: $snippet")

            // ⚠ The search starts a load of its own ([reload] does not stamp one as fresh), and since
            // CS-6b that load also walks the files a reader here takes: wait for it before asking.
            awaitIdle()
            val status = ok(DocumentSearch.status(), "status")
            assertEquals(false, status.loading, "no load running")
            assertEquals(true, status.completed, "the load went through the whole library")
            assertTrue((status.searchable as Int) >= 1)

            // ⚠ This browser off: the index is cleared and the cached blob deleted (the indexer's own
            // withdrawal, `dropLocalText`), and the search says it is switched off, never "no match".
            ok(DocumentSearch.setDevice("documents", false), "device off")
            reload()
            assertEquals(0, DocumentSearchPlugin.index.indexedCount(), "the in-memory index is emptied")
            assertNull(
                JsRuntime.fileDatabase.fileSize(FileBytesPropertyWriter.textPath(contentId, "layer")),
                "the cached blob is deleted from the origin's store",
            )
            val off = DocumentSearch.filesContaining(secret, 10).await()
            assertEquals(false, off.ok, JSON.stringify(off))
            assertEquals("unavailable", off.error.kind)
            assertEquals("noConsent", off.error.reason)
        }
    }

    @Test
    fun withTheSwitchOff_MiaSaysSoAndNamesDrive_notControl() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            ok(DocumentSearch.setRealm("documents", false), "realm off")
            reload()

            val result = Mia.askAt("which file mentions the ${word()} order", Date.now().toLong(), "UTC")
            assertEquals(true, result.ok, JSON.stringify(result))
            val explanation = result.turn.answer.explanation as String
            assertTrue("in Drive, under Settings" in explanation, explanation)
            assertTrue("Control" !in explanation, "a browser has no Control to point at: $explanation")
            assertEquals(0, result.turn.answer.hits.unsafeCast<Array<dynamic>>().size)
        }
    }

    @Test
    fun aBadFeature_isRefused_andWritesNothing() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            val refused = DocumentSearch.setRealm("everything", true).await()
            assertEquals(false, refused.ok)
            assertEquals("bad_value", refused.error.kind)
        }
    }

    /**
     * ⚠⚠ An off while a load runs clears **now**: the running load is cancelled and the forced one
     * clears the index and deletes the cache, with no later search. The load is held inside its
     * first fetch and never released, so only the switch can have done it.
     */
    @Test
    fun aSwitchOffDuringALoad_clearsTheIndexAndTheCache_withNoLaterSearch() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            val (_, contentId) = publishedDocument("${word()} order for Friday")
            ok(DocumentSearch.setRealm("documents", true), "realm on")
            awaitIdle()
            reloadHeldAtFirstFetch { true }
            try {
                ok(DocumentSearch.setDevice("documents", false), "device off mid-load")
                awaitIdle()
                assertEquals(0, DocumentSearchPlugin.index.indexedCount(), "the in-memory index is emptied")
                assertNull(
                    JsRuntime.fileDatabase.fileSize(FileBytesPropertyWriter.textPath(contentId, "layer")),
                    "the cached blob is deleted",
                )
            } finally {
                release()
            }
        }
    }

    /** A scans off mid-load drops the OCR copies; the document is still found by its text layer. */
    @Test
    fun aScansOffDuringALoad_dropsTheOcrText_andTheLayerStillAnswers() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            val secret = word()
            val (path, contentId) = publishedDocument("$secret order for Friday", ocrText = "$secret order, scanned")
            ok(DocumentSearch.setRealm("documents", true), "documents on")
            ok(DocumentSearch.setRealm("scans", true), "scans on")
            awaitIdle()
            reloadHeldAtFirstFetch { "ocr" in it }
            try {
                ok(DocumentSearch.setDevice("scans", false), "scans off mid-load")
                awaitIdle()
            } finally {
                release()
            }
            assertNull(
                JsRuntime.fileDatabase.fileSize(FileBytesPropertyWriter.textPath(contentId, "ocr")),
                "the OCR copy is deleted",
            )
            val hits = ok(DocumentSearch.filesContaining(secret, 10), "search").hits.unsafeCast<Array<dynamic>>()
            assertEquals(listOf(path), hits.map { it.path as String }.filter { it == path })
            assertEquals("textLayer", hits.first { it.path == path }.source, "found by the layer, not the scan")
            ok(DocumentSearch.setRealm("scans", false), "scans off again for the other tests")
        }
    }

    private var held = CompletableDeferred<Unit>()
    private var released = CompletableDeferred<Unit>()

    /** A load from scratch, held inside the first fetch [holds]; returns once it is held there. */
    private suspend fun reloadHeldAtFirstFetch(holds: (List<String>) -> Boolean) {
        held = CompletableDeferred()
        released = CompletableDeferred()
        DocumentSearchPlugin.loader.reset()
        DocumentSearchPlugin.index.clear()
        DocumentSearchPlugin.beforePrefetchForTest = { kinds ->
            if (holds(kinds) && held.complete(Unit)) released.await()
        }
        DocumentSearchPlugin.loader.ensureFresh(JsRuntime.sessionContext, force = true)
        withTimeout(10_000) { held.await() }
    }

    private fun release() {
        DocumentSearchPlugin.beforePrefetchForTest = null
        released.complete(Unit)
    }

    /** Waits, within a bound, for no load to be running. */
    private suspend fun awaitIdle() {
        var i = 0
        while (DocumentSearchPlugin.loader.running && i < 500) {
            delay(20); i++
        }
        assertTrue(!DocumentSearchPlugin.loader.running, "the load never finished")
    }

    /** A file whose text another device published: the mark row and the blob in its slot. */
    private suspend fun publishedDocument(text: String, ocrText: String? = null): Pair<String, String> {
        val name = "DocumentSearchWebTest-${Date.now().toLong()}-${word(4)}.pdf"
        assertTrue(FileSystem.uploadFile("/", name, text.encodeToByteArray()).await(), "upload $name")
        val path = "/$name"
        val sessionContext = JsRuntime.sessionContext
        val contentId = assertNotNull(sessionContext.liveContentIdsAt(listOf(path))[path], "content id of $path")
        JsRuntime.fileDatabase.writeRawByteArray(
            FileBytesPropertyWriter.textPath(contentId, "layer"),
            ExtractedTextCodec.encode(ExtractedText(extractor = "pdfbox/3", text = text, truncated = false)),
        )
        val tContext = JsRuntime.tenshuClient.environment.tContext
        sessionContext.saveData(
            Entity.create<ExtractedTextMark>(context = tContext, composite = ExtractedTextMark.create(tContext, contentId, "layer")),
            origin = WriteOrigin.SYNC_INGEST,
        )
        if (ocrText != null) {
            JsRuntime.fileDatabase.writeRawByteArray(
                FileBytesPropertyWriter.textPath(contentId, "ocr"),
                ExtractedTextCodec.encode(ExtractedText(extractor = "vision/1", text = ocrText, truncated = false)),
            )
            sessionContext.saveData(
                Entity.create<ExtractedTextMark>(context = tContext, composite = ExtractedTextMark.create(tContext, contentId, "ocr")),
                origin = WriteOrigin.SYNC_INGEST,
            )
        }
        return path to contentId
    }

    /** A load from scratch, awaited: what the next search after a switch, or a new visit, sees. */
    private suspend fun reload() {
        DocumentSearchPlugin.loader.reset()
        DocumentSearchPlugin.loader.load(JsRuntime.sessionContext)
    }

    /** As [ContentEmitFetchFailureTest]'s: a realm for the test, locked again afterwards. */
    private suspend fun withRealm(body: suspend () -> Unit) {
        val created = !JsRuntime.syncManager.isEnabled()
        if (created) Realm.create(Bip39.generateMnemonic(), "document-search-test-device").await()
        try {
            assertTrue(JsRuntime.syncManager.isEnabled(), "precondition: the runtime holds a realm")
            body()
        } finally {
            if (created) JsRuntime.syncManager.lock()
        }
    }
}
