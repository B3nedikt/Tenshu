@file:OptIn(ExperimentalForeignApi::class)

package app.tenshu.control.di

import kotlin.concurrent.AtomicLong
import kotlin.concurrent.Volatile
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.core.module.dsl.onClose
import org.koin.core.module.dsl.withOptions
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.core.common.epc.RealmKeyMaterialBridge
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.IosFileDatabase
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.file.proxy.EmbeddedCaptionTextExtractor
import org.tenshu.file.proxy.TextExtractor
import org.tenshu.file.proxy.ios.IosImageOcrTextExtractor
import org.tenshu.file.proxy.ios.IosPageOcr
import org.tenshu.file.proxy.ios.IosPdfTextExtractor
import org.tenshu.file.proxy.ios.VisionTextRecognition
import org.tenshu.inference.proxy.DocumentPassRunner
import org.tenshu.inference.proxy.DocumentPassStart
import org.tenshu.inference.proxy.ForegroundIndexingConditions
import org.tenshu.inference.proxy.IndexingConditions
import org.tenshu.inference.proxy.InferenceStoreCustody
import org.tenshu.inference.proxy.InferenceStoreGate
import org.tenshu.inference.proxy.TextIndex
import org.tenshu.inference.proxy.UnownedEmbeddingStore
import org.tenshu.inference.proxy.UnownedFaceTemplateStore
import org.tenshu.inference.proxy.coreml.IosIndexingSignals
import org.tenshu.inference.proxy.fts.Fts5TextIndex
import org.tenshu.sync.common.SyncManager
import platform.Foundation.NSDate
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSThread
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * The document text index on iOS, owned by **Drive** (`drive-content-search.md` §21).
 *
 * ⚠⚠ **One owner, and it is Drive.** On route 1 every app runs its own proxy, and an index is a
 * file one app holds: Drive's search is what reads it, so Drive's private container holds it, as
 * Photos' holds the vectors. Every other iOS graph binds no [TextIndex] and answers `noIndex`.
 *
 * ⚠⚠ **Behind a realm custody** ([InferenceStoreCustody], threat model A47): the index is the words
 * of one realm's documents, and Control's reset does not reach Drive's container. The custody's
 * stamp names the realm (owner and the shared store's epoch); a pass or a search that finds
 * another realm clears the index first. It is this graph's [InferenceStoreGate], which the pass
 * and `filesContaining` both ask.
 *
 * ⚠ The directory is **excluded from backup** ([OwnedInferenceStores.openDatabase]); the index sits
 * under its `inference/` tree, so a failed exclusion purges it with the stamp and nothing is stored.
 *
 * @param foreground whether Drive is in front now; what the pass's per-document bar reads.
 * @param runtimeServes a test's seam; `null` (production) asks this graph's `SyncManager`.
 * @param cancelPass a test's seam; `null` (production) stops this graph's document pass.
 * @param pageOcr the engine scans and images are read with (§23); `null` binds no OCR reader: `TEXT_IN_IMAGES`
 *   is still offered, said as finding what other devices read (CS5-D22). Vision, where this device
 *   runs its pinned revision.
 */
fun ownedTextIndexModule(
    root: String = OwnedTextIndex.privateRoot(),
    deviceRealmOwner: () -> String? = { RealmKeyMaterialBridge.read()?.ownerId },
    excludeFromBackup: (String) -> String? = OwnedInferenceStores::excludeFromBackup,
    storeEpoch: (() -> Long?)? = null,
    foreground: () -> Boolean = DriveForeground::active,
    runtimeServes: ((org.tenshu.inference.proxy.InferenceRealm) -> Boolean)? = null,
    cancelPass: (suspend () -> Unit)? = null,
    pageOcr: () -> IosPageOcr? = { VisionTextRecognition.takeIf { it.isAvailable } },
): Module = module {
    single<FileDatabase>(named(OWNED_TEXT_INDEX_FILES)) { OwnedInferenceStores.openDatabase(root, excludeFromBackup) }
    // ⚠ Closed with its graph: a rebuilt graph opens its own, and the old connection would stay open.
    single<TextIndex> { Fts5TextIndex(OwnedTextIndex.indexPath(root)) } withOptions {
        onClose { index -> (index as? Fts5TextIndex)?.let { CoroutineScope(Dispatchers.Default).launch { it.close() } } }
    }
    // The PDFs this phone reads (CS-2, PDFKit). Plain text comes from the common set.
    single<List<TextExtractor>>(named(PLATFORM_TEXT_EXTRACTORS)) { listOf(IosPdfTextExtractor()) }
    // CS-5a/5b on the iPhone (§23): a scan's pages and images read by Vision, used by the walk only
    // while `TEXT_IN_IMAGES` is on. ⚠ Empty without an engine; the switch is then said as finding what others read.
    single<List<TextExtractor>>(named(PLATFORM_OCR_TEXT_EXTRACTORS)) {
        val ocr = pageOcr() ?: return@single emptyList()
        listOf(IosPdfTextExtractor(ocr = ocr), IosImageOcrTextExtractor(ocr))
    }
    single {
        InferenceStoreCustody(
            files = get(named(OWNED_TEXT_INDEX_FILES)),
            // ⚠ The image stores are Photos': this custody holds the text index alone.
            embeddings = UnownedEmbeddingStore,
            faces = UnownedFaceTemplateStore,
            cancelPass = cancelPass ?: { get<DocumentPassRunner>().cancelRunningPass() },
            readRealm = {
                OwnedInferenceStores.realmReading(deviceRealmOwner, storeEpoch) { runCatching { get<ObjectStore>() }.getOrNull() }
            },
            runtimeServes = runtimeServes ?: { realm -> get<SyncManager>().residentOwnerId == realm.ownerId },
            textIndex = get(),
        )
    }
    single<InferenceStoreGate> { get<InferenceStoreCustody>() }
    // ⚠⚠ The manual bar, per document: Drive in front, not hot, not Low Power Mode, battery not low.
    // The scheduled bar is never yes: nothing wakes Drive to index.
    single<IndexingConditions>(named("indexingConditions")) {
        // ⚠ Battery monitoring on, or iOS reports no level and "battery not low" never holds.
        IosIndexingSignals.observe()
        ForegroundIndexingConditions(read = { IosIndexingSignals.read(foreground()) })
    }
}

/**
 * Photos' own text index on iOS (`photos-ios-text-search.md` PTS-D1…D5): the words in its photos
 * (Vision) and the captions saved in their files, for Photos' search.
 *
 * ⚠⚠ **No custody of its own.** The index sits under Photos' inference root and joins the custody
 * `ownedInferenceStoresModule` already binds there (PTS-D3): one stamp, one gate for every Photos
 * store, and its `cancelPass` stops the document pass too. Install it beside that module, never alone.
 *
 * ⚠⚠ **Photos only** ([DocumentWalkScope], PTS-D2): the walk lists the names the caption reader
 * claims, so this copy of A47 never holds a document's words and no PDF reader is bound.
 *
 * @param root the inference root `ownedInferenceStoresModule` was given; the index is under its `inference/`.
 * @param foreground whether Photos is in front now; what [bar]'s per-document check reads.
 * @param bar whether this module binds the pass's bar. ⚠ `false` where the on-device AI module is
 *   installed: it binds the one bar both passes read (which also counts a continued task).
 * @param pageOcr the engine images are read with; `null` binds no OCR reader (captions only).
 */
fun photosTextIndexModule(
    root: String,
    foreground: () -> Boolean,
    bar: Boolean,
    pageOcr: () -> IosPageOcr? = { VisionTextRecognition.takeIf { it.isAvailable } },
): Module = module {
    // ⚠ Closed with its graph, as Drive's.
    single<TextIndex> { Fts5TextIndex(OwnedTextIndex.indexPath(root)) } withOptions {
        onClose { index -> (index as? Fts5TextIndex)?.let { CoroutineScope(Dispatchers.Default).launch { it.close() } } }
    }
    single<DocumentWalkScope> {
        val captions = EmbeddedCaptionTextExtractor()
        DocumentWalkScope { name -> captions.handles(name) }
    }
    // Images only: no PDF reader, plain or scanned.
    single<List<TextExtractor>>(named(PLATFORM_OCR_TEXT_EXTRACTORS)) {
        val ocr = pageOcr() ?: return@single emptyList()
        listOf(IosImageOcrTextExtractor(ocr))
    }
    // ⚠ Battery monitoring on, or iOS reports no level and "battery not low" never holds.
    if (bar) {
        single<IndexingConditions>(named("indexingConditions")) {
            IosIndexingSignals.observe()
            ForegroundIndexingConditions(read = { IosIndexingSignals.read(foreground()) })
        }
    }
}

/** The qualifier of the database the custody keeps its stamp in, in Drive's container. */
const val OWNED_TEXT_INDEX_FILES: String = "ownedTextIndexFiles"

/** What Drive's runtime calls on [ownedTextIndexModule]'s graph. */
object OwnedTextIndex {

    /** `<Application Support>/drive-private` in Drive's own container, never the App Group. */
    fun privateRoot(): String = OwnedInferenceStores.privateRoot(ROOT_DIRECTORY)

    /** ⚠ Under `inference/`: the tree a failed backup exclusion purges. */
    fun indexPath(root: String): String = "$root$INDEX_PATH"

    /** The index's logical paths under a root, sidecars included: what an erase by path removes. */
    val indexFiles: List<String> get() = SIDECARS.map { INDEX_PATH + it }

    /**
     * A pass while Drive is in front, at most once per [MIN_INTERVAL_MS] ([PassThrottle]): what a
     * foreground of Drive's starts. `null` when it was not asked (too soon). ⚠ Every refusal (no
     * consent, paused, the phone not ready) is the runner's answer, returned, never thrown.
     */
    suspend fun startPass(koin: Koin, now: Long = nowMillis()): DocumentPassStart? = throttle.run(now) {
        val context: SessionContext =
            koin.get<ClientRegistry>().getSessionContext(koin.get<String>(named("platformPackageName")))
        koin.get<DocumentPassRunner>().start(context).also { println("OwnedTextIndex -> document pass: $it") }
    }

    /** Stops this graph's running pass, if any; what Drive's graph stop calls. Returns at once. */
    fun stopPass(koin: Koin) {
        val runner = runCatching { koin.getOrNull<DocumentPassRunner>() }.getOrNull() ?: return
        CoroutineScope(Dispatchers.Default).launch { runner.cancelRunningPass() }
    }

    /**
     * Clears the index for a sign-out. Blocking and bounded, as [OwnedInferenceStores.relinquish]:
     * the custody's own clear with a graph, else the files by path.
     *
     * @return `false` when something could not be cleared now; the next check clears it.
     */
    fun relinquish(koin: Koin?, root: String = privateRoot()): Boolean = runCatching {
        val custody: InferenceStoreCustody? = koin?.getOrNull()
        val cleared = custody != null && runCatching {
            runBlocking { withTimeoutOrNull(OwnedInferenceStores.RELINQUISH_BUDGET_MS) { custody.relinquish(); true } } == true
        }.getOrDefault(false)
        // ⚠ By path, in a plain database: erasing must not wait on the backup exclusion.
        if (!cleared) InferenceStoreCustody.eraseAtRest(IosFileDatabase(root), SIDECARS.map { INDEX_PATH + it })
    }.onFailure { println("OwnedTextIndex -> relinquish failed, the next check clears: $it") }.isSuccess

    private val throttle = PassThrottle(MIN_INTERVAL_MS)

    private fun nowMillis(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

    /** A walk of a library whose documents are all current reads no bytes, but it walks. */
    const val MIN_INTERVAL_MS: Long = 30 * 60 * 1000L

    private const val ROOT_DIRECTORY = "drive-private"
    private const val INDEX_PATH = "/inference/text-index.db"

    /** The database and what SQLite may leave beside it, as `Fts5TextIndex` removes them. */
    private val SIDECARS = listOf("", "-journal", "-wal", "-shm")
}

/**
 * At most one pass per [intervalMs]. ⚠⚠ Only a pass that **started** spends the interval: a refusal
 * (not in front yet, no consent, paused) or a failure leaves the next foreground free to try, or a
 * launch that came a moment before the app was active would index nothing for half an hour.
 * ⚠ A clock that went backwards ends the interval, rather than stretching it by the jump.
 */
class PassThrottle(private val intervalMs: Long) {
    private val lastStart = AtomicLong(NEVER)

    /** [start] unless a pass started less than [intervalMs] before [now]; `null` when not asked. */
    suspend fun run(now: Long, start: suspend () -> DocumentPassStart): DocumentPassStart? {
        val last = lastStart.value
        if (last != NEVER && now >= last && now - last < intervalMs) return null
        return start().also { if (it == DocumentPassStart.STARTED) lastStart.value = now }
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE
    }
}

/**
 * Whether Drive is in front, from UIKit's own notifications. ⚠ `false` until told: a process is not
 * assumed to be in the foreground (a background launch is not).
 */
object DriveForeground {
    @Volatile
    var active: Boolean = false
        private set

    @Volatile
    private var observing = false

    /**
     * Called on the main queue each time Drive becomes active, after [active] is set: what starts
     * the pass at a cold launch, where the app is not active yet when its graph is assembled.
     */
    @Volatile
    var onActive: (() -> Unit)? = null

    /** Starts listening, once per process, and reads the state now. Any thread. */
    fun observe() {
        if (observing) return
        observing = true
        val center = NSNotificationCenter.defaultCenter
        center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) { _ ->
            active = true
            onActive?.invoke()
        }
        center.addObserverForName(UIApplicationWillResignActiveNotification, null, NSOperationQueue.mainQueue) { _ -> active = false }
        // ⚠ `applicationState` is main-thread-only. Read now when on it: the launch's pass is asked
        // before the main queue runs again.
        val read = { active = UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive }
        if (NSThread.isMainThread) read() else dispatch_async(dispatch_get_main_queue()) { read() }
    }
}
