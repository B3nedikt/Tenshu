package app.tenshu.control.di

import org.tenshu.file.proxy.walkDocumentLibrary
import app.tenshu.control.inference.wipeDerivedInferenceState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.FileService
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.deleteFile
import org.tenshu.core.file.system.moveFile
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.get
import org.tenshu.file.proxy.TextExtractors
import org.tenshu.file.proxy.confirmsContent
import org.tenshu.file.proxy.fileServiceProxyImplementationFactory
import org.tenshu.file.proxy.initFileService
import org.tenshu.file.test.createFileTestRegistry
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.FileTextMatch
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.proxy.hasInferenceConsent
import org.tenshu.inference.InferenceService
import org.tenshu.inference.client.inferenceServiceClientModule
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.inference.filesContaining
import org.tenshu.inference.proxy.ArrivalQueue
import org.tenshu.inference.proxy.ContentSearchComponents
import org.tenshu.inference.proxy.DefaultEmbeddingStore
import org.tenshu.inference.proxy.DefaultFaceTemplateStore
import org.tenshu.inference.proxy.DocumentIndexer
import org.tenshu.inference.proxy.DocumentPassResult
import org.tenshu.inference.proxy.DocumentSource
import org.tenshu.inference.proxy.IndexingConditions
import org.tenshu.inference.proxy.InferenceBackendRegistry
import org.tenshu.inference.proxy.InMemoryEmbeddingStore
import org.tenshu.inference.proxy.MediaIndexRunner
import org.tenshu.inference.proxy.MediaIndexer
import org.tenshu.inference.proxy.MediaSource
import org.tenshu.inference.proxy.fts.Fts5TextIndex
import org.tenshu.inference.proxy.inferenceServiceProxyImplementationFactory
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Preference
import org.tenshu.preference.RealmSetting
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.BeforeTest
import kotlin.test.Test
import org.tenshu.inference.proxy.DocumentText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * **CS-1 end to end, over the PRODUCTION pieces** (`drive-content-search.md` §10): a real file
 * service, [controlDocumentSource] and [fileLiveDocuments] exactly as `ProxyModule` binds them, the
 * real plain-text extractor, the real FTS5 index in a database file, and `filesContaining` asked
 * over the op wire from another session. Nothing here stands in for the realm, the extractor or
 * the index; `DocumentIndexerTest` and `FilesContainingOperationTest` prove the two halves against
 * stand-ins, and this proves they meet.
 *
 * ⚠⚠ What it cannot prove is that a device ever runs the pass: nothing in production calls
 * `DocumentIndexer.index` yet (§10.5). The pass here is called by the test.
 */
class ContentSearchSeamsTest {

    /**
     * ⚠ The first standard-14 font a JVM makes has PDFBox scan and cache every system font. On a
     * fresh Windows runner that took longer than `runTest`'s one-minute limit, failing whichever PDF
     * test ran first, so it is paid here, outside any test's clock.
     */
    @BeforeTest
    fun loadPdfFontsOutsideTheTestClock() {
        org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA)
    }

    private val thisDevice = "device-a"

    /** Counts ranged reads per path — the document pass's only byte read. */
    private class CountingFiles(val inner: FileDatabase) : FileDatabase by inner {
        val reads = HashMap<String, Int>()
        val total: Int get() = reads.values.sum()

        override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? {
            reads[filePath] = (reads[filePath] ?: 0) + 1
            return inner.readBytesRange(filePath, offset, length)
        }

        override fun readBytes(filePath: String): TByteArray? {
            reads[filePath] = (reads[filePath] ?: 0) + 1
            return inner.readBytes(filePath)
        }
    }

    private inner class Device(scope: TestScope) {
        val indexFile: String = createTempDirectory("content-search").resolve(TEXT_INDEX_FILE_NAME).toString()
        val index = Fts5TextIndex(indexFile)

        val proxy: TestProxy = TestProxy(
            schemaRegistry = createFileTestRegistry().apply {
                registerConfig(inferenceServiceCommonModule)
                registerConfig(inferenceServiceClientModule)
            },
            coroutineScope = scope,
        ) { id, proxy ->
            fileServiceProxyImplementationFactory(id = id, fileDatabase = proxy.fileDatabase)
                ?: inferenceServiceProxyImplementationFactory(
                    id = id,
                    registry = InferenceBackendRegistry.Empty,
                    embeddings = InMemoryEmbeddingStore(),
                    deviceId = thisDevice,
                    // ⚠ What `contentSearchIfIndexedHere()` builds: the index and the production predicate.
                    contentSearch = ContentSearchComponents(index, fileLiveDocuments),
                )
        }.apply { sessionContext.initFileService(fileDatabase = fileDatabase) }

        val bytes = CountingFiles(proxy.fileDatabase)

        /** ⚠ The production source, over the proxy's own file bytes and the default extractors. */
        val source: DocumentSource = controlDocumentSource(bytes, TextExtractors.Default, fileLiveDocuments)

        /** The same source with the desktop's own extractor set (CS-2): plain text and PDF text layers. */
        val desktopSource: DocumentSource = controlDocumentSource(
            bytes,
            TextExtractors(TextExtractors.Default.all + org.tenshu.file.proxy.jvm.PdfBoxTextExtractor()),
            fileLiveDocuments,
        )

        val indexer = DocumentIndexer(index, deviceId = { thisDevice })

        /** Control's session — where a pass would run. */
        val control: SessionContext = proxy.clientRegistry.getSessionContext("app.tenshu.control")

        /** Drive's session — where the search is asked. */
        private val drive: SessionContext = proxy.clientRegistry.getSessionContext("app.tenshu.drive")

        val files: FileService = environment(proxy.sessionContext).getService(FileService.ID)
        val inference: InferenceService = environment(drive).getService(InferenceService.ID)

        private fun environment(session: SessionContext): TenshuEnvironment {
            val executor = LocalTaskExecutor(session)
            return TenshuEnvironment(
                taskExecutor = executor,
                schemaRegistry = proxy.schemaRegistry,
                requestChainFactory = { context -> LocalRequestChain(executor, context) },
                tContext = proxy.tContext,
            )
        }

        init {
            write(InferenceCapability.TEXT_IN_DOCUMENTS.realmConsent, true)
            write(InferenceCapability.TEXT_IN_DOCUMENTS.deviceConsent, true, deviceId = thisDevice)
        }

        suspend fun seed(vararg documents: Pair<String, String>) {
            check(files.defaultFileSystem.createFolder("/docs") is TResult.Success)
            check(files.defaultFileSystem.createFolder("/Trash") is TResult.Success)
            documents.forEach { (name, text) -> upload(name, text.encodeToByteArray()) }
        }

        suspend fun upload(name: String, content: ByteArray) =
            check(files.defaultFileSystem.uploadFile("/docs", name, content) is TResult.Success) { "seeding /docs/$name" }

        suspend fun pass(): DocumentPassResult = indexer.index(control, source.walk(control))

        suspend fun search(text: String, limit: Int = 10): List<FileTextMatch> {
            val result = inference.filesContaining(text, limit)
            assertTrue(result is TResult.Success, "filesContaining failed: $result")
            return (result.value as TList<*>).toList().filterIsInstance<FileTextMatch>()
        }

        suspend fun refusal(text: String): String {
            val result = inference.filesContaining(text, 10)
            val error = (result as? TResult.Failure)?.error as? ContentSearchUnavailable
                ?: error("expected ContentSearchUnavailable, got $result")
            return error.reason.get()
        }

        fun <T> write(preference: Preference<T>, value: T, deviceId: String? = null) {
            val tContext = proxy.tContext
            proxy.sessionContext.saveData(
                if (deviceId == null) {
                    Entity.create<RealmSetting>(
                        context = tContext,
                        composite = RealmSetting.create(
                            context = tContext,
                            preferenceId = preference.id,
                            value = preference.adapter.toData(value, tContext),
                        ),
                    )
                } else {
                    Entity.create<DeviceSetting>(
                        context = tContext,
                        composite = DeviceSetting.create(
                            context = tContext,
                            deviceId = deviceId,
                            preferenceId = preference.id,
                            value = preference.adapter.toData(value, tContext),
                        ),
                    )
                },
            )
        }
    }

    private fun onDisk(device: Device): String = File(device.indexFile).readBytes().toString(Charsets.ISO_8859_1)

    @Test
    fun aTextFileIsFoundByWhatIsInItFromAnotherSession() = runTest {
        val device = Device(this)
        device.seed(
            "letter.txt" to "Dear aunt, thank you for the socks.",
            "breakfast.md" to "Toast, butter, and a spoon of marmalade from Seville.",
        )

        val pass = device.pass()
        val hit = device.search("marmalade").single()

        assertEquals(2, pass.indexed, pass.summaryLine())
        assertEquals("/docs/breakfast.md", hit.filePath.get())
        assertTrue("marmalade" in hit.snippet.get(), hit.snippet.get())
        assertEquals(FileTextMatch.Sources.TEXT_LAYER, hit.source.get())
        // The trigram index: a substring of a word, and a term too short for it.
        assertEquals("/docs/breakfast.md", device.search("armala").single().filePath.get())
        assertEquals(listOf("/docs/letter.txt"), device.search("thank you").map { it.filePath.get() })
    }

    /**
     * CS-4 (`drive-content-search.md` §25): an Office document reaches the index through the
     * default set every platform has, with no reader of the platform's own.
     */
    @Test
    fun anOfficeDocumentIsFoundByWhatIsInItWithTheDefaultReaders() = runTest {
        val device = Device(this)
        device.seed("letter.txt" to "nothing here")
        val workbook = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("xl/workbook.xml"))
                zip.write("<workbook/>".encodeToByteArray())
                zip.putNextEntry(java.util.zip.ZipEntry("xl/sharedStrings.xml"))
                zip.write("<sst><si><t>Lighthouse renovation</t></si></sst>".encodeToByteArray())
                zip.putNextEntry(java.util.zip.ZipEntry("xl/worksheets/sheet1.xml"))
                zip.write("<worksheet><sheetData><row><c t=\"s\"><v>0</v></c><c><v>1234.5</v></c></row></sheetData></worksheet>".encodeToByteArray())
            }
        }.toByteArray()
        device.upload("Budget.xlsx", workbook)

        val pass = device.pass()
        val hit = device.search("renovation").single()

        assertEquals(2, pass.indexed, pass.summaryLine())
        assertEquals("/docs/Budget.xlsx", hit.filePath.get())
        assertEquals(FileTextMatch.Sources.TEXT_LAYER, hit.source.get())
    }

    /** ⚠⚠ Counted at the file store: a second pass over an unchanged library reads no bytes. */
    @Test
    fun aSecondPassOverAnUnchangedLibraryReadsNoBytes() = runTest {
        val device = Device(this)
        device.seed("a.txt" to "apricots", "b.md" to "quinces", "photo.jpg" to "not a document")
        device.pass()
        val afterFirst = device.bytes.total
        // Two per document — one to extract, one to confirm the bytes are still the content they
        // will be filed under (`confirmsContent`; a small file is one hash chunk) — and the image's
        // the same, read for its caption (`photos-embedded-captions.md` CAP-D4).
        assertEquals(mapOf("/docs/a.txt" to 2, "/docs/b.md" to 2, "/docs/photo.jpg" to 2), device.bytes.reads, "precondition")

        val second = device.pass()

        assertEquals(afterFirst, device.bytes.total, "the second pass read bytes: ${device.bytes.reads}")
        assertEquals(3, second.alreadyCurrent)
    }

    /**
     * ⚠⚠ Only files an extractor reads are walked, and never by the wrong one: a PDF is not walked
     * here, and an image is walked for its caption alone, so its bytes are never decoded as text.
     */
    @Test
    fun filesNoExtractorReadsAreNotIndexed() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "the word marmalade", "scan.pdf" to "marmalade in a pdf", "photo.jpg" to "marmalade")

        val pass = device.pass()

        assertEquals(2, pass.documentsWalked)
        assertEquals(listOf("/docs/notes.txt"), device.search("marmalade").map { it.filePath.get() })
    }

    /**
     * ⚠⚠ A deleted document is not quoted — at once, by the read filter — and its words leave the
     * index file at the next complete pass.
     */
    @Test
    fun aDeletedDocumentIsNotReturnedAndItsTextLeavesTheDisk() = runTest {
        val device = Device(this)
        device.seed("kept.txt" to "marmalade on toast", "secret.txt" to "marmalade and the word zanzibar")
        device.pass()
        assertEquals(2, device.search("marmalade").size, "precondition")

        check(device.files.defaultFileSystem.deleteFile("/docs/secret.txt") is TResult.Success)

        assertEquals(listOf("/docs/kept.txt"), device.search("marmalade").map { it.filePath.get() })
        assertEquals(emptyList(), device.search("zanzibar"), "a trashed file was quoted before any pass ran")

        val pass = device.pass()
        device.index.close()

        assertEquals(1, pass.contentsForgotten, pass.summaryLine())
        assertFalse("zanzibar" in onDisk(device), "the deleted document's text is still in the index file")
    }

    /** ⚠⚠ CS-D8: a rename costs no read, and the result follows the file to its new path. */
    @Test
    fun aRenamedDocumentIsFoundAtItsNewPathWithoutBeingReadAgain() = runTest {
        val device = Device(this)
        device.seed("draft.txt" to "the marmalade chapter", "other.txt" to "an unrelated note")
        device.pass()
        val readsBefore = device.bytes.total

        check(device.files.defaultFileSystem.moveFile("/docs/draft.txt", "/docs/final.txt") is TResult.Success)
        // ⚠ Until a pass links the new path the file is not found: the old path is gone, and the
        // index does not know the new one. A miss, never a result at a path that no longer exists.
        assertEquals(emptyList(), device.search("marmalade"))
        val pass = device.pass()

        assertEquals(readsBefore, device.bytes.total, "a rename read the file again: ${device.bytes.reads}")
        assertEquals(2, pass.alreadyCurrent)
        assertEquals(listOf("/docs/final.txt"), device.search("marmalade").map { it.filePath.get() })
    }

    /**
     * ⚠⚠ An overwrite: the path stays live and carries other content. Its old text is not quoted
     * for it, before any pass; the pass then indexes the new text and forgets the old.
     */
    @Test
    fun anOverwrittenDocumentIsNeverAnsweredWithItsOldText() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "the old text mentions zanzibar", "other.txt" to "something else entirely")
        device.pass()
        assertEquals(1, device.search("zanzibar").size, "precondition")

        check(device.files.defaultFileSystem.replaceFile("/docs", "notes.txt", "the new text mentions madagascar".encodeToByteArray()) is TResult.Success)

        assertEquals(emptyList(), device.search("zanzibar"), "the replaced file was answered with its old text")

        val pass = device.pass()
        assertEquals(1, pass.indexed, pass.summaryLine())
        assertEquals(listOf("/docs/notes.txt"), device.search("madagascar").map { it.filePath.get() })
        assertEquals(emptyList(), device.search("zanzibar"))
    }

    /**
     * ⚠⚠ The bytes are read by path and filed under the content id the WALK saw. A file overwritten
     * between the two must not have its new text filed under its old content: a copy still carries
     * that content, would be answered with words it does not contain, and — being stamped current —
     * would never be read again.
     */
    @Test
    fun aFileOverwrittenBetweenTheWalkAndTheRead_doesNotLendItsNewTextToItsCopy() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "both files say zanzibar", "copy.txt" to "both files say zanzibar")
        val walkBeforeTheOverwrite = device.source.walk(device.control)

        check(device.files.defaultFileSystem.replaceFile("/docs", "notes.txt", "only notes says madagascar".encodeToByteArray()) is TResult.Success)
        val stale = device.indexer.index(device.control, walkBeforeTheOverwrite)

        assertEquals(emptyList(), device.search("madagascar").map { it.filePath.get() }, stale.summaryLine())
        assertTrue(stale.readFailed >= 1, "the overwritten file was not left for the next pass: ${stale.summaryLine()}")

        device.pass()
        assertEquals(listOf("/docs/notes.txt"), device.search("madagascar").map { it.filePath.get() })
        assertEquals(listOf("/docs/copy.txt"), device.search("zanzibar").map { it.filePath.get() })
    }

    /**
     * ⚠⚠ A liveness read that cannot answer is "wait", never a verdict: thrown out of `text()` it
     * would be taken for an extractor failure, and the content stamped as having no text for good.
     */
    @Test
    fun aLivenessReadThatCannotAnswer_leavesTheDocumentForTheNextPass_unstamped() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "the text mentions zanzibar")
        val unanswering = controlDocumentSource(
            device.bytes,
            TextExtractors.Default,
            fileLiveDocuments,
            confirm = { _, _, _, _ -> error("the store cannot say") },
        )

        val pass = device.indexer.index(device.control, unanswering.walk(device.control))

        assertEquals(0, pass.failed, pass.summaryLine())
        assertEquals(1, pass.readFailed, pass.summaryLine())
        assertEquals(1, device.pass().indexed, "it was stamped as textless and never read again")
    }

    /**
     * ⚠⚠ An upload in flight: `UploadFile` writes the new bytes BEFORE it saves the row, so for a
     * moment the row still names the old content over the new bytes. Text read then must not be
     * filed under the old content — a copy carrying it would be found by words it does not contain.
     */
    @Test
    fun anUploadCaughtBetweenItsBytesAndItsRow_doesNotLendItsTextToTheOldContent() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "both files say zanzibar", "copy.txt" to "both files say zanzibar")
        // The new bytes are on disk; the row has not been saved yet.
        device.proxy.fileDatabase.writeRawByteArray("/docs/notes.txt", "only notes says madagascar".encodeToByteArray())

        val caught = device.pass()

        assertEquals(emptyList(), device.search("madagascar").map { it.filePath.get() }, caught.summaryLine())
        assertTrue("/docs/copy.txt" in device.search("zanzibar").map { it.filePath.get() }, "the copy keeps its own text")
        assertTrue(caught.readFailed >= 1, "the document caught mid-upload was not left for the next pass: ${caught.summaryLine()}")
    }

    /**
     * ⚠ An A-B-A: the bytes that were extracted are gone again by the time they are hashed, and
     * what the hash sees is the row's content once more. The hash agrees; the text is still not
     * from those bytes. The file's size and modification time, taken before the read and after
     * the hash, are what notice.
     */
    @Test
    fun bytesThatChangeBackBeforeTheHash_doNotPassWithTheTextOfWhatWasInBetween() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "the row's text says zanzibar")
        val original = checkNotNull(device.proxy.fileDatabase.readBytesRange("/docs/notes.txt", 0, 1 shl 20))
        // B is on disk when the read happens; the original is back before the hash.
        device.proxy.fileDatabase.writeRawByteArray("/docs/notes.txt", "a failed upload left madagascar here".encodeToByteArray())
        val restoring = controlDocumentSource(device.bytes, TextExtractors.Default, fileLiveDocuments) { context, store, path, contentId ->
            device.proxy.fileDatabase.writeRawByteArray(path, original)
            context.confirmsContent(store, path, contentId)
        }

        val pass = device.indexer.index(device.control, restoring.walk(device.control))

        assertEquals(0, pass.indexed, pass.summaryLine())
        // No text was filed at all. ⚠ And the read that failed leaves `notIndexed`, not an empty
        // answer: nothing was learned about that document (`drive-content-search.md` §17.1).
        assertEquals(ContentSearchUnavailable.Reasons.NOT_INDEXED, device.refusal("madagascar"))
        assertEquals(0, device.index.indexedCount())
    }

    /**
     * The reverse: the row already names newer content, the bytes here are still the old ones (a
     * peer's overwrite whose row has synced and whose bytes have not). The old text must not be
     * filed under the new content either.
     */
    @Test
    fun aRowAheadOfItsLocalBytes_isNotIndexedFromThem() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "the old text says zanzibar")
        val old = checkNotNull(device.proxy.fileDatabase.readBytesRange("/docs/notes.txt", 0, 1 shl 20))
        check(device.files.defaultFileSystem.replaceFile("/docs", "notes.txt", "the new text says madagascar".encodeToByteArray()) is TResult.Success)
        // The row and its content id are the new ones; the bytes on this device go back to the old.
        device.proxy.fileDatabase.writeRawByteArray("/docs/notes.txt", old)

        val pass = device.pass()

        assertEquals(0, pass.indexed, pass.summaryLine())
        assertEquals(1, pass.readFailed, pass.summaryLine())
        // Nothing was filed: the old bytes' text is not under the new content, nor anywhere else.
        // ⚠ `notIndexed`, not an empty answer: the failed read is no verdict on the content (§17.1).
        assertEquals(ContentSearchUnavailable.Reasons.NOT_INDEXED, device.refusal("zanzibar"))
        assertEquals(0, device.index.indexedCount())
    }

    /** ⚠⚠ A document whose bytes are not on this device is counted, never fetched, and looked at again later. */
    @Test
    fun aDocumentStoredOnlyElsewhereIsCountedNotDownloaded() = runTest {
        val device = Device(this)
        device.seed("remote.txt" to "marmalade", "local.txt" to "quinces")
        device.proxy.fileDatabase.deleteFile("/docs/remote.txt")

        val pass = device.pass()

        assertEquals(1, pass.notOnDevice, pass.summaryLine())
        assertEquals(1, pass.indexed)
        assertEquals(emptyList(), device.search("marmalade"))

        device.proxy.fileDatabase.writeRawByteArray("/docs/remote.txt", "marmalade".encodeToByteArray())
        assertEquals(1, device.pass().indexed, "the bytes arrived and the next pass did not look")
        assertEquals(listOf("/docs/remote.txt"), device.search("marmalade").map { it.filePath.get() })
    }

    /** A binary file with a text name fails in the extractor: counted, stamped, and not read again. */
    @Test
    fun aFileThatIsNotTextIsCountedOnceAndNotReadAgain() = runTest {
        val device = Device(this)
        device.seed("fine.txt" to "marmalade")
        device.upload("binary.txt", byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0, 0, 0, 0, 1, 2, 3))

        val first = device.pass()
        val readsAfterFirst = device.bytes.total
        val second = device.pass()

        assertEquals(1, first.failed, first.summaryLine())
        assertEquals(1, first.indexed)
        assertEquals(readsAfterFirst, device.bytes.total, "the unreadable file was read again")
        assertEquals(2, second.alreadyCurrent)
    }

    /** A file longer than the cap is indexed up to it, and says so. */
    @Test
    fun aFileLongerThanTheCapIsIndexedUpToIt() = runTest {
        val device = Device(this)
        val cap = org.tenshu.file.proxy.PlainTextExtractor.DEFAULT_MAX_BYTES
        val long = ("early marmalade " + "x".repeat(cap) + " late zanzibar").encodeToByteArray()
        device.seed()
        device.upload("long.txt", long)

        val pass = device.pass()

        assertEquals(1, pass.truncated, pass.summaryLine())
        assertEquals(1, device.search("marmalade").size)
        assertEquals(emptyList(), device.search("zanzibar"), "text past the cap was indexed")
    }

    /** ⚠⚠ Consent is the pass's own gate, and the op's: with none, nothing is read and nothing is answered. */
    @Test
    fun withoutConsentNothingIsReadAndTheSearchRefuses() = runTest {
        val device = Device(this)
        device.seed("a.txt" to "marmalade")
        device.write(InferenceCapability.TEXT_IN_DOCUMENTS.deviceConsent, false, deviceId = thisDevice)

        val pass = device.pass()

        assertEquals(0, device.bytes.total)
        assertEquals(1, pass.skippedNoConsent)
        assertEquals(ContentSearchUnavailable.Reasons.NO_CONSENT, device.refusal("marmalade"))
    }

    /**
     * ⚠⚠ **A realm reset takes the text index with it** (`inference-service.md` §34.6, threat model
     * A47): the function every platform's `onLocalStoreWiped` calls removes the index FILE, so the
     * old realm's documents are not on disk and not in an answer.
     */
    @Test
    fun aRealmResetRemovesTheIndexFileAndTheSearchSaysNothingIsIndexed() = runTest {
        val device = Device(this)
        device.seed("a.txt" to "the word zanzibar")
        device.pass()
        device.index.close()
        assertTrue("zanzibar" in onDisk(device), "precondition: the text is on disk before the reset")

        val stores = InMemoryFileDatabase()
        val embeddings = DefaultEmbeddingStore(stores, "/inference/embeddings.log")
        val faces = DefaultFaceTemplateStore(stores, "/inference/faces.log")
        val runner = MediaIndexRunner(
            indexer = MediaIndexer(
                registry = InferenceBackendRegistry.Empty,
                deviceId = { thisDevice },
                embeddings = embeddings,
                conditions = IndexingConditions { true },
            ),
            source = MediaSource { emptyList() },
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()),
        )

        wipeDerivedInferenceState(
            runner = runner,
            embeddings = embeddings,
            faces = faces,
            arrivals = ArrivalQueue(stores, "/inference/arrivals.queue"),
            textIndex = device.index,
        )

        assertFalse(File(device.indexFile).exists(), "the index file survived the realm reset")
        assertEquals(ContentSearchUnavailable.Reasons.NOT_INDEXED, device.refusal("zanzibar"))
        assertEquals(0, Fts5TextIndex(device.indexFile).indexedCount(), "a new process finds an empty index")
    }

    /** One store that will not clear must not keep the text index's content: every store is tried. */
    @Test
    fun aVectorStoreThatWillNotClearDoesNotKeepTheTextIndex() = runTest {
        val device = Device(this)
        device.seed("a.txt" to "the word zanzibar")
        device.pass()
        val stores = InMemoryFileDatabase()
        val failing = object : org.tenshu.inference.proxy.EmbeddingStore by InMemoryEmbeddingStore() {
            override suspend fun clear(): Unit = error("the disk refused")
        }
        val runner = MediaIndexRunner(
            indexer = MediaIndexer(
                registry = InferenceBackendRegistry.Empty,
                deviceId = { thisDevice },
                embeddings = failing,
                conditions = IndexingConditions { true },
            ),
            source = MediaSource { emptyList() },
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job()),
        )

        val thrown = runCatching {
            wipeDerivedInferenceState(
                runner = runner,
                embeddings = failing,
                faces = DefaultFaceTemplateStore(stores, "/inference/faces.log"),
                arrivals = ArrivalQueue(stores, "/inference/arrivals.queue"),
                textIndex = device.index,
            )
        }.exceptionOrNull()

        assertTrue(thrown != null, "a store that would not clear was reported as cleared")
        assertFalse(File(device.indexFile).exists(), "the text index was left behind by another store's failure")
    }

    // ── CS-2: a PDF's text layer ─────────────────────────────────────────────────────────────

    private fun pdfSaying(vararg pages: String): ByteArray =
        org.apache.pdfbox.pdmodel.PDDocument().use { document ->
            pages.forEach { text ->
                val page = org.apache.pdfbox.pdmodel.PDPage().also(document::addPage)
                org.apache.pdfbox.pdmodel.PDPageContentStream(document, page).use { stream ->
                    stream.beginText()
                    stream.setFont(
                        org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA),
                        12f,
                    )
                    stream.newLineAtOffset(72f, 700f)
                    stream.showText(text)
                    stream.endText()
                }
            }
            java.io.ByteArrayOutputStream().also(document::save).toByteArray()
        }

    /** The whole of CS-2 on the desktop: a PDF goes in as bytes and is found by a phrase on its second page. */
    @Test
    fun aPdfIsFoundByWordsOnAnyOfItsPages_withASnippet_andTheSourceSaysTextLayer() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "nothing to do with invoices")
        device.upload("statement.pdf", pdfSaying("Account statement, March", "Reference invoice 2024-113 for the marmalade order"))

        val pass = device.indexer.index(device.control, device.desktopSource.walk(device.control))

        assertEquals(2, pass.indexed, pass.summaryLine())
        val hit = device.search("marmalade").single()
        assertEquals("/docs/statement.pdf", hit.filePath.get())
        // ⚠ "marmal", not "marmalade": under the trigram tokenizer the index's snippet is some 45 to
        // 65 characters wide and can cut the matched word itself (`drive-content-search.md` §12.4).
        assertTrue("marmal" in hit.snippet.get(), hit.snippet.get())
        assertEquals(FileTextMatch.Sources.TEXT_LAYER, hit.source.get())
        assertEquals(listOf("/docs/statement.pdf"), device.search("2024-113").map { it.filePath.get() })
    }

    /** ⚠ Without a PDF extractor the same file is not a document at all: never read, never counted as failed. */
    @Test
    fun withoutAPdfExtractor_aPdfIsNotWalked() = runTest {
        val device = Device(this)
        device.seed()
        device.upload("statement.pdf", pdfSaying("invoice 2024-113"))

        val pass = device.pass()

        assertEquals(0, pass.documentsWalked, pass.summaryLine())
    }

    /**
     * ⚠⚠ ...unless another device published text for it (§24.9): a phone with no PDF reader walks the
     * PDF for that text alone, never reading its bytes.
     */
    @Test
    fun withoutAPdfExtractor_aPdfWithPublishedTextIsWalked_andNotRead() = runTest {
        val device = Device(this)
        device.seed()
        device.upload("statement.pdf", pdfSaying("invoice 2024-113"))
        var statement: String? = null
        device.control.walkDocumentLibrary { name, contentId ->
            if (name == "statement.pdf") statement = contentId
            false
        }
        val marked = setOf(checkNotNull(statement))
        val source = controlDocumentSource(device.bytes, TextExtractors.Default, fileLiveDocuments, markedContents = { marked })

        val pass = device.indexer.index(device.control, source.walk(device.control))

        assertEquals(1, pass.documentsWalked, pass.summaryLine())
        assertEquals(1, pass.noReader, pass.summaryLine())
        assertEquals(emptyMap(), device.bytes.reads)
    }

    /** A file named `.pdf` that is not one is counted as failed once, stamped, and not parsed again. */
    @Test
    fun aFileNamedPdfThatIsNotOne_isCountedOnce_andNotParsedAgain() = runTest {
        val device = Device(this)
        device.seed()
        device.upload("broken.pdf", "this was never a pdf".encodeToByteArray())

        val first = device.indexer.index(device.control, device.desktopSource.walk(device.control))
        val second = device.indexer.index(device.control, device.desktopSource.walk(device.control))

        assertEquals(1, first.failed, first.summaryLine())
        assertEquals(1, second.alreadyCurrent, second.summaryLine())
    }

    /**
     * ⚠⚠ An extractor's "not now" (memory ran out, time ran out before anything was read) leaves the
     * document unstamped: the next pass reads it again. Stamped, it would be unsearchable for good.
     */
    @Test
    fun anExtractorThatCouldNotSayThisTime_leavesTheDocumentForTheNextPass() = runTest {
        val device = Device(this)
        device.seed()
        device.upload("statement.pdf", pdfSaying("invoice 2024-113"))
        var starved = true
        var clock = 0L
        val source = controlDocumentSource(
            device.bytes,
            TextExtractors(listOf(org.tenshu.file.proxy.jvm.PdfBoxTextExtractor(budgetMillis = 100, nowMillis = { if (starved) clock.also { clock += 500 } else 0L }))),
            fileLiveDocuments,
        )

        val first = device.indexer.index(device.control, source.walk(device.control))
        assertEquals(1, first.readFailed, first.summaryLine())
        assertEquals(0, first.failed + first.empty, first.summaryLine())

        starved = false
        val second = device.indexer.index(device.control, source.walk(device.control))
        assertEquals(1, second.indexed, second.summaryLine())
        assertEquals(listOf("/docs/statement.pdf"), device.search("2024-113").map { it.filePath.get() })
    }
    // ── CS-5a: a scan's pages, read by an engine (`drive-content-search.md` §18) ────────────────

    /** A one-page PDF with nothing on its page: a scan, as far as its text layer goes. */
    private fun blankPdf(): ByteArray =
        org.apache.pdfbox.pdmodel.PDDocument().use { document ->
            document.addPage(org.apache.pdfbox.pdmodel.PDPage())
            java.io.ByteArrayOutputStream().also(document::save).toByteArray()
        }

    /** An engine that reads every page as the same receipt line. ⚠ The real one is Vision, on a Mac only. */
    private val engine = object : org.tenshu.file.proxy.PageOcr {
        override val id = "fake1"
        override fun read(width: Int, height: Int, argb: IntArray) =
            listOf(org.tenshu.file.proxy.OcrPiece("Gesamtbetrag marmalade 45,90 EUR", 1f, 10.0, 10.0, 600.0, 30.0))
    }

    /** The desktop source as `ProxyModule` builds it where an engine is bound. */
    private fun Device.ocrSource(
        engineHere: () -> Boolean = { true },
        allowed: suspend (SessionContext) -> Boolean = { context ->
            context.hasInferenceConsent(InferenceCapability.TEXT_IN_IMAGES, thisDevice)
        },
    ): DocumentSource {
        val plain = TextExtractors(TextExtractors.Default.all + org.tenshu.file.proxy.jvm.PdfBoxTextExtractor())
        return controlDocumentSource(
            bytes,
            plain,
            fileLiveDocuments,
            ocrExtractors = {
                if (engineHere()) {
                    TextExtractors(
                        listOf(org.tenshu.file.proxy.jvm.PdfBoxTextExtractor(ocr = engine), org.tenshu.file.proxy.jvm.ImageOcrTextExtractor(engine)) + plain.all,
                    )
                } else {
                    null
                }
            },
            ocrAllowed = allowed,
        )
    }

    /**
     * ⚠⚠ The whole of CS5-D5/D6 through the real seam: a scan stamped "no text" is read once text in
     * images is switched on, found as OCR text, and hidden then deleted when it is switched off.
     */
    @Test
    fun aScanIsReadOnceTextInImagesIsOn_andItsTextGoesWhenItIsOff() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "plain marmalade notes")
        device.upload("scan.pdf", blankPdf())
        val source = device.ocrSource()

        val off = device.indexer.index(device.control, source.walk(device.control))
        assertEquals(1, off.empty, off.summaryLine())
        assertEquals(listOf("/docs/notes.txt"), device.search("marmalade").map { it.filePath.get() })

        device.write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, true)
        device.write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, true, deviceId = thisDevice)
        val on = device.indexer.index(device.control, source.walk(device.control))
        assertEquals(1, on.indexed, on.summaryLine())
        assertEquals(1, on.alreadyCurrent, "the text file reads the same either way: ${on.summaryLine()}")
        val scan = device.search("Gesamtbetrag").single()
        assertEquals("/docs/scan.pdf", scan.filePath.get())
        assertEquals(FileTextMatch.Sources.OCR, scan.source.get())

        device.write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, false, deviceId = thisDevice)
        assertEquals(emptyList(), device.search("Gesamtbetrag"), "hidden at once")
        val after = device.indexer.index(device.control, source.walk(device.control))
        assertEquals(1, after.empty, after.summaryLine())
        assertEquals(0, device.index.contentIdsFrom(FileTextMatch.Sources.OCR).size)
    }

    /**
     * ⚠⚠ CS5-D25: the engine is a model that lands while Control runs. Switched on before it is
     * there, the scan is walked as unreadable; the first walk after it lands reads it, with no
     * restart.
     */
    @Test
    fun aModelThatLandsWhileControlRuns_readsTheScanFromTheNextWalk() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "plain marmalade notes")
        device.upload("scan.pdf", blankPdf())
        device.write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, true)
        device.write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, true, deviceId = thisDevice)
        var landed = false
        val source = device.ocrSource(engineHere = { landed })

        val before = device.indexer.index(device.control, source.walk(device.control))
        assertEquals(1, before.empty, before.summaryLine())

        landed = true
        val after = device.indexer.index(device.control, source.walk(device.control))
        assertEquals(1, after.indexed, after.summaryLine())
        assertEquals(FileTextMatch.Sources.OCR, device.search("Gesamtbetrag").single().source.get())
    }

    /** ⚠⚠ CS5-D7: switched off between the walk and the read, a scan is left unread — never read from pixels. */
    @Test
    fun switchedOffAfterTheWalk_noDocumentIsReadFromPixels_butATextFileStillIs() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "plain marmalade notes")
        device.upload("scan.pdf", blankPdf())
        var walking = true
        val source = device.ocrSource(allowed = { walking })

        val walk = source.walk(device.control)
        walking = false
        val pass = device.indexer.index(device.control, walk)

        assertEquals(1, pass.readFailed, pass.summaryLine())
        assertEquals(1, pass.indexed, pass.summaryLine())
        assertEquals(0, device.index.contentIdsFrom(FileTextMatch.Sources.OCR).size)
    }

    /**
     * ⚠⚠ CS5-D10 through the real seam: a scan's amounts are marked as read from pixels, and a PDF
     * with a text layer has its amounts from that layer alone, unmarked, as a device without OCR reads it.
     */
    @Test
    fun aScansMentionsComeFromPixels_aMixedPdfsFromItsTextLayerAlone() = runTest {
        val device = Device(this)
        device.seed()
        device.upload("scan.pdf", blankPdf())
        device.upload("mixed.pdf", pdfSaying("Total due 12.00 EUR", ""))
        device.write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, true)
        device.write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, true, deviceId = thisDevice)

        val read = device.ocrSource().walk(device.control).documents.associate { it.filePath to it.text() }

        val scan = assertIs<DocumentText.Extracted>(read.getValue("/docs/scan.pdf"))
        assertTrue(scan.mentionsFromPixels)
        assertTrue("45,90" in scan.mentionText, scan.mentionText)
        val mixed = assertIs<DocumentText.Extracted>(read.getValue("/docs/mixed.pdf"))
        assertEquals(FileTextMatch.Sources.OCR, mixed.source)
        assertTrue("45,90" in mixed.text, mixed.text)
        assertFalse(mixed.mentionsFromPixels)
        assertTrue("12.00" in mixed.mentionText && "45,90" !in mixed.mentionText, mixed.mentionText)
    }

    /**
     * `photos-ios-text-search.md` PTS-D2: a graph narrowed to photos (Photos' iOS index) walks the
     * photos and nothing else. A text file and a PDF with published text are never listed or read,
     * so that copy of the index holds no document's words; the photo is still read from its pixels.
     */
    @Test
    fun aWalkNarrowedToPhotos_listsThePhotosAlone() = runTest {
        val device = Device(this)
        device.seed("notes.txt" to "plain apricot notes")
        device.upload("receipt.png", photoPng())
        device.upload("statement.pdf", blankPdf())
        device.write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, true)
        device.write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, true, deviceId = thisDevice)
        var statement: String? = null
        device.control.walkDocumentLibrary { name, contentId ->
            if (name == "statement.pdf") statement = contentId
            false
        }
        val captions = org.tenshu.file.proxy.EmbeddedCaptionTextExtractor()
        val photosOnly = controlDocumentSource(
            device.bytes,
            TextExtractors.Default,
            fileLiveDocuments,
            ocrExtractors = { TextExtractors(listOf(org.tenshu.file.proxy.jvm.ImageOcrTextExtractor(engine)) + TextExtractors.Default.all) },
            ocrAllowed = { true },
            // ⚠ Marked: walked on any other graph for its published text alone.
            markedContents = { setOf(checkNotNull(statement)) },
            walks = DocumentWalkScope { captions.handles(it) },
        )

        val walk = photosOnly.walk(device.control)
        assertEquals(listOf("/docs/receipt.png"), walk.documents.map { it.filePath })
        val pass = device.indexer.index(device.control, walk)

        assertEquals(1, pass.indexed, pass.summaryLine())
        assertEquals(listOf("/docs/receipt.png"), device.search("marmalade").map { it.filePath.get() })
        assertEquals(emptyList(), device.search("apricot"), "a text file was read into a photos-only index")
        assertEquals(null, device.bytes.reads["/docs/notes.txt"])
    }

    /** A small PNG: what the engine is handed is the fake's business; this is only something to decode. */
    private fun photoPng(): ByteArray =
        java.io.ByteArrayOutputStream().also {
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(200, 100, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", it)
        }.toByteArray()

    /**
     * ⚠⚠ CS-5b through the real seam: an image's PIXELS are read only while text in images is on,
     * and its amounts then need a total (CS5-D13). With it off the image is still walked, for its
     * caption alone (`photos-embedded-captions.md` CAP-D4): no pixels, no amounts, and no layer
     * for a photo that has no caption.
     */
    @Test
    fun anImageIsWalkedOnlyWhileTextInImagesIsOn_andItsAmountsNeedATotal() = runTest {
        val device = Device(this)
        device.seed()
        device.upload("receipt.jpg", photoPng())
        val source = device.ocrSource()

        val captionOnly = source.walk(device.control).documents.single()
        assertEquals("embeddedCaption", captionOnly.extractor.id)
        assertTrue(!captionOnly.readsPixels, "a caption is not read from pixels")
        val captionRead = assertIs<DocumentText.Extracted>(captionOnly.text())
        assertEquals(FileTextMatch.Sources.TEXT_LAYER, captionRead.source)
        assertTrue(captionRead.layerGiven && captionRead.layer == null && captionRead.mentionText.isEmpty(), "$captionRead")

        device.write(InferenceCapability.TEXT_IN_IMAGES.realmConsent, true)
        device.write(InferenceCapability.TEXT_IN_IMAGES.deviceConsent, true, deviceId = thisDevice)
        val photo = source.walk(device.control).documents.single()
        assertEquals("/docs/receipt.jpg", photo.filePath)
        assertTrue(photo.extractor.id.endsWith(org.tenshu.file.proxy.CaptionedImageOcrExtractor.CAPTION_SUFFIX) && photo.readsPixels, "${photo.extractor}")
        val read = assertIs<DocumentText.Extracted>(photo.text())
        assertEquals(FileTextMatch.Sources.OCR, read.source)
        assertTrue(read.mentionsNeedATotal && read.mentionsFromPixels, "$read")

        val pass = device.indexer.index(device.control, source.walk(device.control))
        assertEquals(1, pass.indexed, pass.summaryLine())
        assertEquals("/docs/receipt.jpg", device.search("marmalade").single().filePath.get())
    }
}
