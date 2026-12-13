@file:OptIn(DelicateCoroutinesApi::class)

package app.tenshu.sdk

import app.tenshu.sdk.internal.DocumentSearchPlugin
import app.tenshu.sdk.internal.JsRuntime
import app.tenshu.sdk.internal.WebDocumentReading
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ExtractedText
import org.tenshu.core.file.ExtractedTextCodec
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.file.proxy.liveContentIdsAt
import org.tenshu.inference.AmountMention
import org.tenshu.inference.ExtractedTextMark
import org.tenshu.inference.InferenceService
import org.tenshu.inference.proxy.SyncedDocumentText
import org.tenshu.inference.proxy.SyncedText
import org.tenshu.inference.proxy.SyncedTextRead
import org.tenshu.inference.proxy.SyncedTextStore
import kotlin.js.Date
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A browser publishes the text of the files it holds (`drive-content-search.md` §27.7, CS-6b), end to
 * end on the real runtime: an upload through `FileSystem.uploadFile` is read by the common reader,
 * its text sealed into the slot and handed to the sync plane (journalled: the relay here is the
 * unreachable sink), then marked, and found by a word inside it.
 *
 * ⚠ Every CS-3 rule is the native `DocumentIndexer`'s, tested there; what this pins is that the
 * browser reaches it, with its own readers and bounds, and nowhere else.
 *
 * ⚠ The jsTest suite shares one runtime: each test uses its own words and file names, and leaves the
 * switches off.
 */
class DocumentPublishWebTest : SdkRuntimeTest() {

    private fun word(n: Int = 10) = (1..n).map { ('a'..'z').random() }.joinToString("")

    private suspend fun ok(promise: Promise<dynamic>, what: String): dynamic {
        val result = promise.await()
        assertEquals(true, result.ok, "$what must succeed; got ${JSON.stringify(result)}")
        return result
    }

    /** CS6-D14: the upload is read at once, published (blob, then mark), indexed, and found. */
    @Test
    fun aTextFileUploadedHere_isRead_published_marked_andFound() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            ok(DocumentSearch.setRealm("documents", true), "realm on")
            try {
                val secret = word()
                val (path, contentId) = upload("txt", "Notes: $secret for the Friday market.")
                awaitUploadsRead()

                val blob = assertNotNull(
                    ExtractedTextCodec.decode(JsRuntime.fileDatabase.readBytes(FileBytesPropertyWriter.textPath(contentId, "layer"))?.get()),
                    "the text is in the slot, as the sync plane reads it",
                )
                assertTrue(secret in blob.text, blob.text)
                assertEquals("plainText/1", blob.extractor, "the common reader's stamp, the one every native device writes")
                assertTrue(marks().isMarked(contentId, SyncedText.KIND_LAYER), "marked once handed over")

                val hits = ok(DocumentSearch.filesContaining(secret, 10), "search").hits.unsafeCast<Array<dynamic>>()
                assertEquals(listOf(path), hits.map { it.path as String })
            } finally {
                ok(DocumentSearch.setRealm("documents", false), "realm off again")
            }
        }
    }

    /** No consent, nothing read: no blob, no mark. */
    @Test
    fun withTheSwitchOff_anUploadIsNotRead() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            ok(DocumentSearch.setRealm("documents", false), "realm off")
            val (_, contentId) = upload("txt", "${word()} shopping list")
            awaitUploadsRead()
            assertNull(JsRuntime.fileDatabase.fileSize(FileBytesPropertyWriter.textPath(contentId, "layer")), "no blob")
            assertTrue(!marks().isMarked(contentId, SyncedText.KIND_LAYER), "no mark")
        }
    }

    /**
     * ⚠⚠ An off while an upload is being read publishes nothing: the read is held past the pass's
     * per-document consent check, the switch goes off, and only then is it let go.
     */
    @Test
    fun aSwitchOffDuringAnUploadRead_publishesNothing() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            ok(DocumentSearch.setRealm("documents", true), "realm on")
            val gate = CompletableDeferred<Unit>()
            var held = false
            WebDocumentReading.beforeReadForTest = { held = true; gate.await() }
            try {
                val (_, contentId) = upload("txt", "${word()} receipt for the bakery")
                var i = 0
                while (!held && i < 250) {
                    delay(20); i++
                }
                assertTrue(held, "precondition: the upload's read is past its consent check")
                ok(DocumentSearch.setDevice("documents", false), "device off mid-read")
                gate.complete(Unit)
                awaitUploadsRead()
                assertNull(JsRuntime.fileDatabase.fileSize(FileBytesPropertyWriter.textPath(contentId, "layer")), "no blob")
                assertTrue(!marks().isMarked(contentId, SyncedText.KIND_LAYER), "no mark")
            } finally {
                WebDocumentReading.beforeReadForTest = null
                gate.complete(Unit)
                ok(DocumentSearch.setDevice("documents", true), "device on again")
                ok(DocumentSearch.setRealm("documents", false), "realm off again")
            }
        }
    }

    /**
     * CS3-D4 and CS3-D5 case 1, through the browser: a content another device already published is
     * indexed from that text, and the browser neither reads it nor publishes over it.
     */
    @Test
    fun aContentAnotherDevicePublished_isNotReadOrPublishedOver() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            ok(DocumentSearch.setRealm("documents", false), "off while the other device publishes")
            val mine = word()
            val theirs = word()
            val (path, contentId) = upload("txt", "$mine in the bytes")
            awaitUploadsRead()
            // Another device's text for this content, as sync and the resolver would leave it.
            JsRuntime.fileDatabase.writeRawByteArray(
                FileBytesPropertyWriter.textPath(contentId, "layer"),
                ExtractedTextCodec.encode(ExtractedText(extractor = "plainText/1", text = "$theirs as published", truncated = false)),
            )
            mark(contentId)
            ok(DocumentSearch.setRealm("documents", true), "realm on")
            try {
                DocumentSearchPlugin.loader.readOne(JsRuntime.sessionContext, path)
                val blob = ExtractedTextCodec.decode(JsRuntime.fileDatabase.readBytes(FileBytesPropertyWriter.textPath(contentId, "layer"))?.get())
                assertEquals("$theirs as published", blob?.text, "the first writer's text stands")
                val theirsFound = ok(DocumentSearch.filesContaining(theirs, 10), "search").hits.unsafeCast<Array<dynamic>>()
                assertEquals(listOf(path), theirsFound.map { it.path as String }, "indexed from the published text")
                val mineFound = ok(DocumentSearch.filesContaining(mine, 10), "search").hits.unsafeCast<Array<dynamic>>()
                assertTrue(mineFound.none { it.path == path }, "the bytes were never read")
            } finally {
                ok(DocumentSearch.setRealm("documents", false), "realm off again")
            }
        }
    }

    /** CS6-D12: a PDF has no reader in a browser, so it is never read or published. */
    @Test
    fun aPdfUploadedHere_isNeverRead() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            ok(DocumentSearch.setRealm("documents", true), "realm on")
            try {
                val (path, contentId) = upload("pdf", "${word()} looks like text but is a PDF by name")
                DocumentSearchPlugin.loader.readOne(JsRuntime.sessionContext, path)
                assertNull(JsRuntime.fileDatabase.fileSize(FileBytesPropertyWriter.textPath(contentId, "layer")), "no blob")
                assertTrue(!marks().isMarked(contentId, SyncedText.KIND_LAYER), "no mark")
            } finally {
                ok(DocumentSearch.setRealm("documents", false), "realm off again")
            }
        }
    }

    /**
     * CS6-D14's second half: a file this browser holds and has not published (uploaded while the
     * switch was off) is read by the next load a search starts, through the same walk.
     */
    @Test
    fun aFileHeldHere_uploadedWhileOff_isPublishedByTheNextLoad() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            ok(DocumentSearch.setRealm("documents", false), "realm off")
            val secret = word()
            val (path, contentId) = upload("md", "# $secret\nagenda")
            awaitUploadsRead()
            ok(DocumentSearch.setRealm("documents", true), "realm on")
            try {
                DocumentSearchPlugin.loader.reset()
                DocumentSearchPlugin.loader.load(JsRuntime.sessionContext)
                assertTrue(marks().isMarked(contentId, SyncedText.KIND_LAYER), "published by the load")
                val hits = ok(DocumentSearch.filesContaining(secret, 10), "search").hits.unsafeCast<Array<dynamic>>()
                assertEquals(listOf(path), hits.map { it.path as String })
            } finally {
                ok(DocumentSearch.setRealm("documents", false), "realm off again")
            }
        }
    }

    /**
     * CS6-D15: what a browser reads, it writes the amounts of, as every native reader does. Without
     * it the realm would never have them: every other device indexes the published text and writes none.
     */
    @Test
    fun anInvoiceReadHere_hasItsAmountsWritten() = GlobalScope.promise {
        JsRuntime.awaitReady()
        withRealm {
            ok(DocumentSearch.setRealm("documents", true), "realm on")
            try {
                val (_, contentId) = upload("txt", "Invoice ${word()}\nGarden chairs\nTotal €123.45")
                awaitUploadsRead()
                assertTrue(marks().isMarked(contentId, SyncedText.KIND_LAYER), "published")
                assertTrue(mentionCount(contentId) > 0, "its amounts are realm rows")
            } finally {
                ok(DocumentSearch.setRealm("documents", false), "realm off again")
            }
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────

    /** This test's files, deleted when it ends. */
    private val uploaded = mutableListOf<String>()

    private suspend fun upload(extension: String, text: String): Pair<String, String> {
        val name = "DocumentPublishWebTest-${Date.now().toLong()}-${word(4)}.$extension"
        assertTrue(FileSystem.uploadFile("/", name, text.encodeToByteArray()).await(), "upload $name")
        val path = "/$name"
        uploaded += path
        val contentId = assertNotNull(JsRuntime.sessionContext.liveContentIdsAt(listOf(path))[path], "content id of $path")
        return path to contentId
    }

    private suspend fun awaitUploadsRead() {
        var i = 0
        // ⚠ Let the launched read start before asking whether it is done.
        delay(20)
        while (DocumentSearchPlugin.loader.readingUploads && i < 500) {
            delay(20); i++
        }
        assertTrue(!DocumentSearchPlugin.loader.readingUploads, "the upload's read never finished")
    }

    private fun mark(contentId: String) {
        val tContext = JsRuntime.tenshuClient.environment.tContext
        JsRuntime.sessionContext.saveData(
            Entity.create<ExtractedTextMark>(context = tContext, composite = ExtractedTextMark.create(tContext, contentId, "layer")),
            origin = WriteOrigin.SYNC_INGEST,
        )
    }

    /** The mark rows, read as the pass reads them. ⚠ The store is never touched by a read of marks. */
    private fun marks(): SyncedText.Session = SyncedText(NoStore).session(JsRuntime.sessionContext)

    private fun mentionCount(contentId: String): Int {
        val sessionContext: SessionContext = JsRuntime.sessionContext
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = sessionContext.context,
                type = TList.ID,
                relationId = InferenceService.Relations.AMOUNT_MENTIONS,
            ),
            isEntity = true,
            elementSchemaId = AmountMention.ID,
        )
        return sessionContext.getArrayData(ref)?.toList().orEmpty().count { it.text(AmountMention.Fields.CONTENT_ID) == contentId }
    }

    private fun Data.text(fieldId: String): String? = runCatching {
        (this as? Entity<*>)?.getFieldValue<TString>(fieldId)?.get()
    }.getOrNull()

    private object NoStore : SyncedTextStore {
        override fun canPublish() = false
        override suspend fun read(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): SyncedTextRead = error("unused")
        override suspend fun publish(sessionContext: SessionContext, filePath: String, contentId: String, kind: String, text: SyncedDocumentText) = error("unused")
        override suspend fun withdraw(sessionContext: SessionContext, filePath: String, contentId: String, kind: String) = error("unused")
        override fun dropLocalCopies() = error("unused")
        override fun dropLocalCopies(kind: String, contentIds: Collection<String>) = error("unused")
    }

    /**
     * As [DocumentSearchWebTest]'s: a realm for the test, locked again afterwards. ⚠ The test's files
     * are deleted first: the suite shares one runtime, and a marked file whose local text a realm off
     * dropped would otherwise be another suite's "text awaited" in its whole-library load.
     */
    private suspend fun withRealm(body: suspend () -> Unit) {
        val created = !JsRuntime.syncManager.isEnabled()
        if (created) Realm.create(Bip39.generateMnemonic(), "document-publish-test-device").await()
        try {
            assertTrue(JsRuntime.syncManager.isEnabled(), "precondition: the runtime holds a realm")
            body()
        } finally {
            uploaded.forEach { FileSystem.delete(it).await() }
            uploaded.clear()
            if (created) JsRuntime.syncManager.lock()
        }
    }
}
