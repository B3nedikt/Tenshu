package app.tenshu.control.di

import kotlinx.coroutines.runBlocking
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.JvmFileDatabase
import org.tenshu.inference.proxy.ExtractorStamp
import org.tenshu.inference.proxy.InMemoryTextIndex
import org.tenshu.inference.proxy.TextIndex
import org.tenshu.inference.proxy.fts.Fts5TextIndex
import java.io.File
import kotlin.io.path.createTempDirectory
import org.koin.core.qualifier.named
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Source-text audit: **content search is wired on the platforms that have an index, and on no
 * other** (`drive-content-search.md` §10.4) — `MediaLibraryWiringTest`'s method, one track over.
 *
 * ⚠⚠ Every seam here fails SILENTLY when absent, which is why it is audited rather than trusted:
 * - the factory's `contentSearch` defaults to `null`, and `null` is a legitimate answer — "this
 *   platform has no index". A platform that HAS one and forgets the argument answers `NO_INDEX`
 *   for ever, with every service test green (each builds its own factory call);
 * - a realm wipe that does not name the text index leaves the old realm's documents on disk, and
 *   reports success;
 * - an iOS graph that bound an index nobody verified would search with it.
 *
 * ⭐ `ContentSearchSeamsTest` proves what the bound pieces DO; this proves they are the ones bound.
 */
class ContentSearchWiringTest {

    @Test
    fun `the common module composes the document source and the pass from the bound seams`() {
        val text = file("src/commonMain/kotlin/app/tenshu/control/di/ProxyModule.kt").readText()

        assertTrue(
            Regex("""single<LiveDocuments>\s*\{\s*fileLiveDocuments\s*}""").containsMatchIn(text),
            "ProxyModule must bind `single<LiveDocuments> { fileLiveDocuments }`",
        )
        val source = Regex("""single<DocumentSource>\s*\{(.*?)\n    }""", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)
        assertTrue(source != null, "no `single<DocumentSource>` binding found — the scan is stale")
        assertTrue(
            "controlDocumentSource(" in source && Regex("""liveDocuments\s*=\s*get\(\)""").containsMatchIn(source),
            "the DocumentSource is not `controlDocumentSource(..., liveDocuments = get())`: its walk can never be complete",
        )
        // `drive-content-search.md` §24.9: without the marks a phone with no reader for a format never
        // walks it, so it neither searches another device's text for it nor withdraws it.
        assertTrue(
            Regex("""markedContents\s*=.*syncedText\.contentsToWalk\(context,\s*syncManager\.currentDeviceId\)""").containsMatchIn(source) &&
                Regex("""val syncedText\s*=\s*get<SyncedText>\(\)""").containsMatchIn(source),
            "the DocumentSource does not walk the contents the graph's SyncedText marks",
        )
        val indexer = calls(text, "DocumentIndexer(").singleOrNull()
        assertTrue(indexer != null, "expected exactly one DocumentIndexer(...) in ProxyModule")
        assertTrue(
            Regex("""index\s*=\s*getOrNull<TextIndex>\(\)""").containsMatchIn(indexer),
            "the DocumentIndexer is not built over the graph's own TextIndex singleton: a pass would fill an index no search reads",
        )
        assertTrue(
            Regex("""storeGate\s*=\s*get\(\)""").containsMatchIn(indexer),
            "the DocumentIndexer is not behind the graph's InferenceStoreGate",
        )
        assertTrue(
            Regex("""syncedText\s*=\s*get<SyncedText>\(\)""").containsMatchIn(indexer),
            "the DocumentIndexer does not share the graph's one SyncedText with the walk",
        )
        // `core-chain-aggregates.md` A3: without the writer no mention is ever written, and every test
        // that builds its own indexer stays green.
        assertTrue(
            Regex("""mentions\s*=.*AmountMentionWriter\(tombstoneEmitter\s*=\s*\{\s*holder\?\.emitter\s*}\)""", RegexOption.DOT_MATCHES_ALL)
                .containsMatchIn(indexer) && "TombstoneEmitterHolder" in indexer,
            "the DocumentIndexer writes no amount mentions, or deletes them without the graph's tombstone holder",
        )
        // ⚠ The op's components come from the same singleton, through one helper.
        val helper = Regex("""fun org\.koin\.core\.scope\.Scope\.contentSearchIfIndexedHere\(\)(.*?)\n\n""", RegexOption.DOT_MATCHES_ALL)
            .find(text)?.groupValues?.get(1)
        assertTrue(
            helper != null && "getOrNull<TextIndex>()" in helper && "liveDocuments = get()" in helper,
            "contentSearchIfIndexedHere() must build over `getOrNull<TextIndex>()` and `liveDocuments = get()`",
        )
        assertFalse("Fts5TextIndex" in text, "the common module names the FTS5 index: iOS cannot compile it")
    }

    @Test
    fun `android and desktop bind the FTS5 index hand it to the op and wipe it with the realm`() {
        val violations = INDEXED_PLATFORMS.flatMap { platform ->
            val text = module(platform)
            val factory = calls(text, "inferenceServiceProxyImplementationFactory(").singleOrNull()
            val wipe = calls(text, "wipeDerivedInferenceState(").singleOrNull()
            val binding = Regex("""single<org\.tenshu\.inference\.proxy\.TextIndex>\s*\{(.*?)\n    }""", RegexOption.DOT_MATCHES_ALL)
                .find(text)?.groupValues?.get(1)
            buildList {
                if (factory == null) {
                    add("$platform: no inferenceServiceProxyImplementationFactory(...) call found — the scan is stale")
                } else if (!Regex("""contentSearch\s*=\s*contentSearchIfIndexedHere\(\)""").containsMatchIn(factory)) {
                    add("$platform: does not pass `contentSearch = contentSearchIfIndexedHere()` — filesContaining answers NO_INDEX on a platform that has one")
                }
                if (wipe == null) {
                    add("$platform: no wipeDerivedInferenceState(...) call found — the scan is stale")
                } else if (!Regex("""textIndex\s*=\s*get<org\.tenshu\.inference\.proxy\.TextIndex>\(\)""").containsMatchIn(wipe)) {
                    add("$platform: the realm wipe does not take the text index (`textIndex = get<…TextIndex>()`)")
                }
                if (binding == null) {
                    add("$platform: binds no `single<org.tenshu.inference.proxy.TextIndex>` — there is no index to search")
                } else {
                    if ("Fts5TextIndex(" !in binding) add("$platform: the TextIndex binding is not the FTS5 index")
                    if ("TEXT_INDEX_FILE_NAME" !in binding) add("$platform: the index is not in its own `TEXT_INDEX_FILE_NAME` database file")
                    if ("objects.db" in binding) add("$platform: the index is inside the object store's database")
                    if ("DesktopAppPaths" in binding) add("$platform: the index is placed by package name, not beside the bound file store — wrong on a hub")
                    // ⚠⚠ Android: never inside `filesDir`, which a resumed legacy content move
                    // empties into the content root (`drive-content-search.md` §13.2).
                    if (platform == "android" && (".filesDir" in binding || "TEXT_INDEX_DIRECTORY" !in binding)) {
                        add("$platform: the index is not in its own directory outside filesDir")
                    }
                }
            }
        }

        assertTrue(violations.isEmpty(), "Content search wired to nothing:\n" + violations.joinToString("\n"))
    }

    /**
     * ⚠⚠ **The index follows the bound file store, not the package name.** The hub runs the
     * desktop module with `FileDatabase` re-bound to its own `<data-dir>/content`; an index placed
     * by `DesktopAppPaths` would sit in `~/.tenshu`, outside the directory the hub's operator put
     * on an encrypted volume. Resolved from the production desktop module, the way `HubRuntime`
     * assembles it.
     */
    @Test
    fun `the desktop index sits beside whatever content root is bound and nowhere else`() = runBlocking<Unit> {
        val dataRoot = createTempDirectory("hub-data-root").toFile()
        val koin = koinApplication {
            modules(
                buildPlatformProxyModule(),
                module { single<FileDatabase> { JvmFileDatabase(File(dataRoot, "content")) } },
            )
        }.koin
        try {
            val index = koin.get<TextIndex>()
            assertTrue(index is Fts5TextIndex, "a durable file store must get the durable index, got ${index::class.simpleName}")
            assertFalse(File(dataRoot, TEXT_INDEX_FILE_NAME).exists(), "resolving the binding touched the disk")

            assertTrue(index.put(index.generation(), "c1", ExtractorStamp("plainText", 1), "apricots", "textLayer", false))

            assertTrue(File(dataRoot, TEXT_INDEX_FILE_NAME).isFile, "the index is not at <data root>/$TEXT_INDEX_FILE_NAME")
            assertFalse(File(dataRoot, "content/$TEXT_INDEX_FILE_NAME").exists(), "the index is INSIDE the content root")
            (index as Fts5TextIndex).close()
        } finally {
            koin.close()
            dataRoot.deleteRecursively()
        }
    }

    /**
     * ⚠⚠ CS-5a (`drive-content-search.md` §18): scans are read only where the engine runs, only under
     * `TEXT_IN_IMAGES`, and the switch is offered exactly where they are. This JVM has no FFM, so the
     * desktop graph resolved here must bind NO engine and say it reads no scans; `VisionScannedPdfTest`
     * in `:control-desktop` resolves the same binding on a Mac's JDK 25 and finds Vision.
     */
    @Test
    fun `scans are read only where an engine runs, under text in images, and the switch says so`() {
        val common = file("src/commonMain/kotlin/app/tenshu/control/di/ProxyModule.kt").readText()
        val source = Regex("""single<DocumentSource>\s*\{(.*?)\n    }""", RegexOption.DOT_MATCHES_ALL).find(common)?.groupValues?.get(1).orEmpty()
        // ⚠ As a function, asked per walk: a downloaded engine lands while Control runs (CS5-D25).
        assertTrue(Regex("""ocrExtractors\s*=\s*\{\s*ocrTextExtractors\(\)\s*}""").containsMatchIn(source), "the document source is not given the OCR extractors per walk")
        assertTrue(
            Regex("""ocrAllowed\s*=.*hasInferenceConsent\([^)]*TEXT_IN_IMAGES""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(source),
            "the OCR walk is not gated on TEXT_IN_IMAGES consent",
        )
        assertTrue(
            Regex("""readsTextInImagesNow\s*=\s*\{\s*ocrTextExtractors\(\)\s*!=\s*null\s*}""").containsMatchIn(common),
            "the Models screen is not told, each time it asks, whether scans are read here",
        )
        val desktop = module("desktop")
        val binding = Regex("""named\(PLATFORM_OCR_TEXT_EXTRACTORS\)\)\s*\{(.*?)\n    }""", RegexOption.DOT_MATCHES_ALL).find(desktop)?.groupValues?.get(1)
        assertTrue(binding != null && "isAvailable" in binding && "PdfBoxTextExtractor(ocr = " in binding, "the desktop binds no guarded OCR reader")
        // CS-5c: a factory, so a model that lands is read from the next walk, and off a Mac only.
        assertTrue(Regex("""factory<List<[\w.]*TextExtractor>>\(named\(PLATFORM_OCR_TEXT_EXTRACTORS\)\)""").containsMatchIn(desktop), "the desktop's OCR readers are not asked per use")
        assertTrue(binding != null && "RecogniserPageOcr.current(" in binding && Regex("""isMacOsHost\(\)\s*->\s*emptyList\(\)""").containsMatchIn(binding), "the model is not the engine off a Mac only")
        // ⚠ And offered off a Mac only: a Mac reads with Vision and never looks for the model.
        assertTrue(Regex("""!(?:isMacOsHost\(\)|macOs)\s*->\s*SUPPORTED_RUNTIMES\s*\+\s*[\w.]*TextRecognitionModel\.RUNTIME""").containsMatchIn(desktop), "the text model is offered where Vision reads")
        // CS-5c (§26.7): Android reads with the downloaded model alone, asked per walk, at the phone's cap.
        val android = module("android")
        val androidOcr = Regex("""factory<List<[\w.]*TextExtractor>>\(named\(PLATFORM_OCR_TEXT_EXTRACTORS\)\)\s*\{(.*?)\n    }""", RegexOption.DOT_MATCHES_ALL).find(android)?.groupValues?.get(1)
        assertTrue(
            androidOcr != null && "RecogniserPageOcr.current(" in androidOcr &&
                Regex("""if \([\w.]*AndroidPdfOcrTextExtractor\.isAvailable\)\s*\{\s*listOf\([\w.]*AndroidPdfOcrTextExtractor\(model\)""").containsMatchIn(androidOcr) &&
                "AndroidImageOcrTextExtractor(model)" in androidOcr,
            "Android binds no model-backed OCR readers, not per walk, or its PDF reader below Android 11",
        )
        assertTrue(Regex("""maxDetectorSide\s*=\s*[\w.]*TextDetection\.MAX_SIDE_PHONE""").containsMatchIn(android), "Android's engine is not held to the phone's detector cap")
        assertTrue(Regex("""\+\s*[\w.]*TextRecognitionModel\.RUNTIME""").containsMatchIn(android), "the text model is not offered on Android")
        // §20: Android reads PDFs, behind the release that has the call.
        val androidPdf = Regex("""named\(PLATFORM_TEXT_EXTRACTORS\)\)\s*\{(.*?)\n    }""", RegexOption.DOT_MATCHES_ALL).find(android)?.groupValues?.get(1)
        assertTrue(androidPdf != null && Regex("""^\s*if \((org\.tenshu\.file\.proxy\.)?AndroidPdfTextExtractor\.isAvailable\)\s*\{\s*listOf\((org\.tenshu\.file\.proxy\.)?AndroidPdfTextExtractor\(\)\)""").containsMatchIn(androidPdf), "Android binds no guarded PDF reader")

        // ⚠ Asked each time, never read once into a field (CS5-D25).
        assertTrue(
            Regex("""override val readsTextInImages: Boolean get\(\) = readsTextInImagesNow\(\)""")
                .containsMatchIn(file("src/commonMain/kotlin/app/tenshu/control/inference/RunnerDocumentIndexSource.kt").readText()),
            "the document source reads whether scans are read once",
        )
        assertTrue(
            Regex("""override val capabilities: ModelsCapabilities get\(\) = controlModelsCapabilities\(""")
                .containsMatchIn(File("../control-shared-logic/src/commonMain/kotlin/app/tenshu/control/ui/screens/models/ModelsRepository.kt").readText()),
            "the Models repository reads its capabilities once",
        )

        // ⚠⚠ The engine is a stand-in: off a Mac the real one reads the user's model store.
        var revision: String? = null
        val engine = object : org.tenshu.inference.proxy.TextRecogniser {
            override fun revision(): String? = revision
            override fun read(width: Int, height: Int, argb: IntArray) = emptyList<org.tenshu.inference.proxy.RecognisedText>()
        }
        val standIn = org.koin.dsl.module {
            single<org.tenshu.inference.proxy.TextRecogniser>(org.koin.core.qualifier.named(TEXT_RECOGNISER)) { engine }
        }
        val koin = koinApplication { allowOverride(true); modules(buildProxyModule(), buildPlatformProxyModule(), standIn) }.koin
        fun ocr() = koin.get<List<org.tenshu.file.proxy.TextExtractor>>(org.koin.core.qualifier.named(PLATFORM_OCR_TEXT_EXTRACTORS))
        try {
            assertEquals(emptyList(), ocr(), "no model yet")
            revision = "ppocr-v5-mobile-latin-1"
            val mac = System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)
            // This JVM has no FFM, so a Mac reads nothing; off a Mac the model that just landed reads.
            assertEquals(if (mac) 0 else 2, ocr().size, "a model that lands is read from the next ask")
        } finally {
            koin.close()
        }
    }

    /**
     * ⚠⚠ The desktop's PDF reader reaches the pass. `ProxyModule` joins a platform's extractors by
     * a Koin name and treats an absent one as "none here" — so a renamed or dropped binding would
     * ship a desktop that silently indexes no PDF. Resolved from the two production modules.
     */
    @Test
    fun `the desktop graph reads plain text, office documents and pdf text layers`() {
        val koin = koinApplication { modules(buildProxyModule(), buildPlatformProxyModule()) }.koin
        try {
            val extractors = koin.get<org.tenshu.file.proxy.TextExtractors>()

            assertEquals("pdfTextLayer", extractors.forName("Invoice 2024-113.PDF")?.id)
            assertEquals("plainText", extractors.forName("notes.txt")?.id)
            assertEquals("office", extractors.forName("Budget 2024.xlsx")?.id)
            // A photo is read for its caption alone: no plain reader takes its pixels (CAP-D4).
            assertEquals("embeddedCaption", extractors.forName("photo.jpg")?.id)
        } finally {
            koin.close()
        }
    }

    /**
     * ⚠⚠ The scheduled document pass (`drive-content-search.md` §14), from the production modules:
     * it is composed, it holds the SAME pass slot as the image runner, and both platforms that
     * have an index register its schedule. A pass that is built and never scheduled — or scheduled
     * with a slot of its own — is the failure this exists for, and neither is a compile error.
     */
    @Test
    fun `the document pass is composed over the image runner's slot and scheduled where there is an index`() {
        // The two helpers resolve from inside a definition, as the platform factory calls them.
        val probe = module {
            single(named("probe.documentPass")) { Optional(documentPassIfIndexedHere()) }
            single(named("probe.passSlot")) { passSlot() }
        }
        val koin = koinApplication { modules(buildProxyModule(), buildPlatformProxyModule(), probe) }.koin
        try {
            val components = koin.get<Optional<org.tenshu.inference.proxy.DocumentPassComponents>>(named("probe.documentPass")).value
            assertTrue(components != null, "the desktop graph composes no document pass")
            val slot = koin.get<org.tenshu.inference.proxy.PassExclusion>(named("probe.passSlot"))
            assertTrue(components.runner.exclusion === slot, "the document pass has a pass slot of its own")
            // §17 — the press and the schedule go through ONE runner: the Models screen's source,
            // and the components the factory gets, name the same instance.
            assertTrue(
                components.runner === koin.get<org.tenshu.inference.proxy.DocumentPassRunner>(),
                "the scheduled pass has a runner of its own: a press would walk beside it",
            )
            val screen = koin.get<app.tenshu.control.inference.DocumentIndexSource>()
            assertTrue(screen.indexedHere, "the desktop graph's Models screen is told it has no text index")
        } finally {
            koin.close()
        }
        // ⚠ The runner's half: the comparison above proves the slot is one instance, not that the
        // image runner takes it. Read from the composition, where `exclusion =` is written once per pass.
        val composition = file("src/commonMain/kotlin/app/tenshu/control/di/ProxyModule.kt").readText()
        assertEquals(
            2, Regex("""exclusion\s*=\s*passSlot\(\)""").findAll(composition).count(),
            "the image runner and the document pass must both take `passSlot()`",
        )
        for (platform in INDEXED_PLATFORMS) {
            val text = module(platform)
            assertTrue("registerDocumentIndexSchedule()" in text, "$platform does not schedule the document pass")
            assertTrue("documentPass = documentPassIfIndexedHere()" in text, "$platform hands the factory no document pass")
        }
    }

    /** ⚠ A harness that binds an in-memory file store must never get an index on the real disk. */
    @Test
    fun `an in-memory file store gets an in-memory index`() {
        val koin = koinApplication {
            modules(buildPlatformProxyModule(), module { single<FileDatabase> { InMemoryFileDatabase() } })
        }.koin
        try {
            assertTrue(koin.get<TextIndex>() is InMemoryTextIndex)
        } finally {
            koin.close()
        }
    }

    /**
     * ⚠⚠ iOS has two indexes, each in its own app's container: **Drive's** (`drive-content-search.md`
     * §21), bound by `ownedTextIndexModule` behind its own realm custody, and **Photos'**
     * (`photos-ios-text-search.md`), photos only, bound by `photosTextIndexModule` under the custody
     * Photos' stores already have. The shared module binds none, and its factory resolves search and
     * the pass from whatever the graph binds, so every other app answers `noIndex`.
     */
    @Test
    fun `ios binds the text index only in drive's and photos' graphs, behind a custody that clears it`() {
        val text = module("ios")
        val owned = file("src/iosMain/kotlin/app/tenshu/control/di/OwnedInferenceStores.kt").readText()
        val drive = file("src/iosMain/kotlin/app/tenshu/control/di/OwnedTextIndex.kt").readText()
        val driveRuntime = file("../../../ios/tenshu-sdk-ios-drive/src/iosMain/kotlin/org/tenshu/sdk/ios/DriveLocalRuntime.kt")
        val photosRuntime = file("../../../ios/tenshu-sdk-ios-photos/src/iosMain/kotlin/org/tenshu/sdk/ios/PhotosLocalRuntime.kt")
        val factory = calls(text, "inferenceServiceProxyImplementationFactory(").singleOrNull()
        val wipe = calls(text, "wipeDerivedInferenceState(").singleOrNull()
        val custody = calls(drive, "InferenceStoreCustody(").firstOrNull { "files =" in it }
        // Up to the blank line that ends it: its signature and its body.
        val relinquish = Regex("""fun relinquish\((.*?)\n\n""", RegexOption.DOT_MATCHES_ALL).find(drive)?.value
        val boundIndex = Regex("""single<[\w.]*TextIndex>""")

        assertTrue(factory != null && wipe != null && custody != null && relinquish != null, "the iOS scan is stale")
        assertTrue(driveRuntime.isFile && photosRuntime.isFile, "the iOS runtime paths are stale")
        assertFalse(
            boundIndex.containsMatchIn(text) || boundIndex.containsMatchIn(owned),
            "the shared iOS module or Photos' stores bind a TextIndex: every app's graph would hold one",
        )
        assertTrue(Regex("""single<TextIndex>\s*\{\s*Fts5TextIndex\(""").containsMatchIn(drive), "Drive's graph binds no FTS5 index")
        assertTrue(
            Regex("""named\(PLATFORM_OCR_TEXT_EXTRACTORS\)\)\s*\{[^}]*IosPdfTextExtractor\(ocr = ocr\), IosImageOcrTextExtractor\(ocr\)""").containsMatchIn(drive) &&
                "pageOcr: () -> IosPageOcr? = { VisionTextRecognition.takeIf { it.isAvailable } }" in drive,
            "Drive's graph reads no scans or images with Vision (§23)",
        )
        assertTrue(Regex("""textIndex\s*=\s*get\(\)""").containsMatchIn(custody), "Drive's custody is not handed the index it must clear")
        assertTrue(
            Regex("""single<InferenceStoreGate>\s*\{\s*get<InferenceStoreCustody>\(\)""").containsMatchIn(drive),
            "Drive's custody is not the gate search and the pass ask",
        )
        assertTrue("eraseAtRest(" in relinquish && "INDEX_PATH" in relinquish, "a sign-out without a graph leaves the index")
        assertTrue(
            Regex("""contentSearch\s*=\s*contentSearchIfIndexedHere\(\)""").containsMatchIn(factory) &&
                Regex("""documentPass\s*=\s*documentPassIfIndexedHere\(\)""").containsMatchIn(factory),
            "the iOS factory does not resolve search and the pass from the graph",
        )
        assertTrue(
            Regex("""textIndex\s*=\s*getOrNull<org\.tenshu\.inference\.proxy\.TextIndex>\(\)""").containsMatchIn(wipe),
            "the iOS realm wipe must pass `textIndex = getOrNull<…TextIndex>()`",
        )
        assertTrue("ownedTextIndexModule(" in driveRuntime.readText(), "Drive's runtime does not install its index")
        assertTrue("OwnedTextIndex.relinquish(" in driveRuntime.readText(), "Drive's sign-out does not take its index")
        // Photos (PTS-D1…D3): its own module, never Drive's, under its stores' custody.
        assertFalse("ownedTextIndexModule" in photosRuntime.readText(), "Photos' graph would hold Drive's index and custody")
        assertTrue("photosTextIndexModule(" in photosRuntime.readText(), "Photos' runtime does not install its index")
        val photosModule = Regex("""fun photosTextIndexModule\((.*?)\n}""", RegexOption.DOT_MATCHES_ALL).find(drive)?.value
        assertTrue(photosModule != null, "the Photos module scan is stale")
        assertTrue(Regex("""single<TextIndex>\s*\{\s*Fts5TextIndex\(OwnedTextIndex\.indexPath\(root\)\)""").containsMatchIn(photosModule), "Photos binds no FTS5 index under its root")
        assertTrue("single<DocumentWalkScope>" in photosModule, "Photos' pass would walk every document (PTS-D2)")
        assertTrue("listOf(IosImageOcrTextExtractor(ocr))" in photosModule && "IosPdfTextExtractor" !in photosModule, "Photos reads more than images")
        assertTrue("InferenceStoreCustody(" !in photosModule, "Photos' index must join its stores' custody, not bring one")
        val photosCustody = calls(owned, "InferenceStoreCustody(").firstOrNull { "files =" in it }
        assertTrue(photosCustody != null && Regex("""textIndex\s*=\s*getOrNull\(\)""").containsMatchIn(photosCustody), "Photos' custody is not handed its index")
        assertTrue("get<DocumentPassRunner>().cancelRunningPass()" in photosCustody, "a realm change would clear the index under a running document pass")
        assertTrue("OwnedTextIndex.indexFiles" in owned, "a sign-out without a graph leaves Photos' index")
        assertTrue("documents?.cancelRunningPass()" in owned, "a stopped Photos graph's document pass keeps writing")
        // PTS-D2/D6, in the common module every graph runs: the walk asks the graph's scope, and the
        // setup counts a platform's OCR reader as needing no model (Vision is no inference backend).
        val common = file("src/commonMain/kotlin/app/tenshu/control/di/ProxyModule.kt").readText()
        assertTrue("walks = getOrNull<DocumentWalkScope>()" in common, "the document walk ignores the graph's scope")
        assertTrue(
            Regex("""runsWithoutModel = \{[^}]*TEXT_IN_IMAGES && ocrTextExtractors\(\) != null""").containsMatchIn(common),
            "the setup refuses text in images where Vision reads it: the sheet says *Finish setting this up* (§21.4)",
        )
        // ⚠ What no simulator test reaches: UIKit's activation, a real battery, a graph stop.
        assertTrue(
            Regex("""IosIndexingSignals\.observe\(\)\s*\n\s*ForegroundIndexingConditions""").containsMatchIn(drive),
            "Drive's bar reads the battery with monitoring off: \"battery not low\" never holds",
        )
        assertTrue("DriveForeground.onActive = { indexDocuments() }" in driveRuntime.readText(), "nothing starts a pass at a cold launch")
        assertTrue(
            Regex("""onCurrentGraphStop \{[^}]*OwnedTextIndex\.stopPass\(""").containsMatchIn(driveRuntime.readText()),
            "a stopped graph's pass keeps walking",
        )
    }

    /**
     * §22: Drive's iOS search asks the index of the graph that holds it, and only the route-1
     * install hands it a source. ⚠⚠ The EPC client registers no inference service, so a source over
     * it would throw at `getService`: that install, and the fakes', must put back `NotBuiltHere`.
     */
    @Test
    fun `ios drive search asks for documents only over its route-1 graph`() {
        val runtime = file("../../../ios/tenshu-sdk-ios-drive/src/iosMain/kotlin/org/tenshu/sdk/ios/DriveLocalRuntime.kt").readText()
        val surface = file("../../../ios/tenshu-sdk-ios-drive/src/iosMain/kotlin/org/tenshu/sdk/ios/DriveReadSurface.kt").readText()
        val install = calls(runtime, "DriveReadSurface.installDocumentSearch(").singleOrNull()
        val realClient = Regex("""fun installRealClient\((.*?)\n    }""", RegexOption.DOT_MATCHES_ALL).find(surface)?.value
        val fakes = Regex("""fun installFakes\((.*?)\n    }""", RegexOption.DOT_MATCHES_ALL).find(surface)?.value

        assertTrue(install != null && realClient != null && fakes != null, "the iOS Drive scan is stale")
        assertTrue("TenshuDocumentTextSearch(" in install, "the route-1 install hands search no document source")
        assertTrue("DocumentSearchRepository.over(" in install, "Settings' switch is not over this graph's client")
        val reset = Regex("""installDocumentSearch\(DocumentTextSource\.NotBuiltHere,\s*settings = null\)""")
        assertTrue(reset.containsMatchIn(realClient), "the EPC install keeps a source its client cannot serve")
        assertTrue(reset.containsMatchIn(fakes), "the fakes keep a source over a graph that is gone")
    }

    /** Every `name(…)` call in [text], each up to its closing `)` at the call's own depth. */
    private fun calls(text: String, name: String): List<String> {
        val out = mutableListOf<String>()
        var from = 0
        while (true) {
            val start = text.indexOf(name, from).takeIf { it >= 0 } ?: return out
            var depth = 0
            var end = -1
            for (i in start until text.length) {
                when (text[i]) {
                    '(' -> depth++
                    ')' -> if (--depth == 0) { end = i; break }
                }
            }
            if (end < 0) return out
            out += text.substring(start, end + 1)
            from = end + 1
        }
    }

    private fun module(platform: String): String {
        val f = file("src/${platform}Main/kotlin/app/tenshu/control/di/PlatformProxyModule.kt")
        // ⚠ Anti-vacuity: a scan that finds no file passes for the wrong reason.
        assertTrue(f.isFile, "no PlatformProxyModule for $platform at ${f.path}; the scan paths are stale")
        return f.readText()
    }

    private fun file(path: String) = File(path)

    private companion object {
        val INDEXED_PLATFORMS = listOf("android", "desktop")
    }
}

/** A nullable value Koin can hold. */
private class Optional<T>(val value: T?)
