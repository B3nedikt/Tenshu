package app.tenshu.sdk.internal

import kotlinx.coroutines.CancellationException
import org.tenshu.core.Data
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.file.ExtractedText
import org.tenshu.file.proxy.ExtractedTextSlot
import org.tenshu.file.proxy.liveContentIdsAt
import org.tenshu.inference.FilesContaining
import org.tenshu.inference.proxy.AmountMentionWriter
import org.tenshu.inference.proxy.ContentSearchComponents
import org.tenshu.inference.proxy.DocumentIndexer
import org.tenshu.inference.proxy.InMemoryTextIndex
import org.tenshu.inference.proxy.IndexableDocument
import org.tenshu.inference.proxy.LiveDocuments
import org.tenshu.inference.proxy.SyncedDocumentText
import org.tenshu.inference.proxy.SyncedText
import org.tenshu.inference.proxy.SyncedTextRead
import org.tenshu.inference.proxy.SyncedTextStore
import org.tenshu.inference.proxy.filesContainingImplementation

/**
 * Searching inside documents in a browser (`drive-content-search.md` §27, CS-6a): `filesContaining`
 * over an in-memory index of the text the realm's other devices published (CS-3), and since CS-6b
 * (§27.7) of the plain-text and Office files this browser holds and reads itself, whose text it
 * publishes as any device does ([WebDocumentReading]).
 *
 * ⚠⚠ **One op, and nothing at init.** An upload asks for a read ([readUploaded]); nothing else does. The inference service stays sync-only on the web
 * (`SyncedServicePlugins.kt`): no backend, no model, no media pass. This plugin answers
 * [FilesContaining.ID] and nothing else (`DocumentSearchPluginTest`), and installs no observer
 * (`NoBackgroundWorkInATabTest`): the index fills when something asks it ([WebDocumentLoader]).
 *
 * ⚠⚠ **The index is [InMemoryTextIndex] (CS6-D2), so it dies with the tab.** What persists is the
 * cache of published blobs, sealed ([SealedTextFileDatabase]), so a later visit fetches only what is
 * new and rebuilds locally. A realm wipe ([forget]) clears the index; the cache goes with the
 * origin's file store.
 *
 * ⚠ The op answers Mia's chain too: `askMia` runs in the tab and dispatches `filesContaining` through
 * the same factory chain, so Mia searches inside documents wherever Drive does (CS6-D5).
 */
internal object DocumentSearchPlugin : JsRuntimePlugin {
    override val id: String = "documentSearch"

    /** ⚠ One per runtime: the op reads it and the loader's indexer writes it (the factory's rule). */
    val index: InMemoryTextIndex = InMemoryTextIndex()

    private val liveDocuments = LiveDocuments { sessionContext, paths -> sessionContext.liveContentIdsAt(paths) }

    private val components = ContentSearchComponents(index = index, liveDocuments = liveDocuments)

    private fun deviceId(): String = JsRuntime.syncManager.currentDeviceId

    private val syncedText: SyncedText by lazy {
        SyncedText(
            store = SlotTextStore(ExtractedTextSlot(fileDatabase = JsRuntime.fileDatabase, syncBlockEmitterHolder = JsRuntime.syncBlockEmitterHolder)),
            tombstoneEmitter = { JsRuntime.tombstoneEmitterHolder.emitter },
        )
    }

    /**
     * ⚠⚠ The amounts a document's text mentions (CS6-D15), written where this browser reads the bytes
     * itself, as every native reader writes them. Without it a browser's publish would cost the realm
     * those rows for good: every other device indexes a marked content from its published text and
     * writes none (CS3-D5 case 1), on the rule that the publisher did.
     */
    private val mentions: AmountMentionWriter by lazy {
        AmountMentionWriter(tombstoneEmitter = { JsRuntime.tombstoneEmitterHolder.emitter })
    }

    private val loaderLazy: Lazy<WebDocumentLoader> = lazy {
        WebDocumentLoader(
            indexer = DocumentIndexer(index = index, deviceId = ::deviceId, mentions = mentions, syncedText = syncedText),
            index = index,
            syncedText = syncedText,
            deviceId = ::deviceId,
            walk = { sessionContext, marked -> WebDocumentReading.walk(sessionContext, JsRuntime.fileDatabase, marked, liveDocuments) },
            one = ::uploadedDocument,
            prefetch = ::prefetch,
            scope = JsRuntime.serviceScope,
            nowMs = JsRuntime.nowMs,
        )
    }

    val loader: WebDocumentLoader get() = loaderLazy.value

    /** Runs before each fetch: a test holds a load mid-batch with it. Never set in production. */
    internal var beforePrefetchForTest: (suspend (kinds: List<String>) -> Unit)? = null

    /** Fetches [document]'s published text into the sealed cache, OCR first. ⚠ Never throws. */
    private suspend fun prefetch(sessionContext: SessionContext, document: IndexableDocument, kinds: List<String>) {
        beforePrefetchForTest?.invoke(kinds)
        val contentId = document.contentId ?: return
        for (kind in kinds) {
            val read = try {
                syncedText.store.read(sessionContext, document.filePath, contentId, kind)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Throwable) {
                // ⚠ The indexer reads again and counts it; a prefetch only warms the cache.
                SyncedTextRead.NotNow
            }
            // ⚠ The OCR slot holds the whole document (§24.10): its layer is not needed then.
            if (read is SyncedTextRead.Present) return
        }
    }

    /** The file just uploaded to [path], as one document a reader here takes, or `null`. */
    private fun uploadedDocument(sessionContext: SessionContext, path: String): IndexableDocument? {
        val contentId = sessionContext.liveContentIdsAt(listOf(path))[path] ?: return null
        return WebDocumentReading.uploaded(sessionContext, JsRuntime.fileDatabase, path, contentId)
    }

    /**
     * Reads a file this browser just uploaded and publishes its text (CS-6b, CS6-D14). ⚠ Costs nothing
     * for a file no reader here takes (a photo): the name is asked before anything is built.
     */
    fun readUploaded(path: String) {
        if (WebDocumentReading.extractors.forName(path.substringAfterLast('/')) == null) return
        loader.readUploaded(JsRuntime.sessionContext, path)
    }

    override fun operationFactory(ctx: RuntimeContext) =
        OperationImplementationFactory { id -> if (id == FilesContaining.ID) LoadingFilesContaining else null }

    /**
     * Drops the index and stops any load: the realm's local state is being wiped
     * ([JsRuntime.purgeRealmStorage]). ⚠ The cache is in the file store that wipe clears.
     */
    suspend fun forget() {
        // ⚠ Not built only to be thrown away: the wipe runs before anything may have searched.
        if (loaderLazy.isInitialized()) loader.reset()
        index.clear()
    }

    /**
     * `filesContaining`, after asking the loader to bring the index up to date. ⚠ The search does not
     * wait for it: it answers from what is indexed now (CS6-D4), and the caller reads the loader's
     * status to say how much is still loading.
     */
    private object LoadingFilesContaining : AsyncOperationImplementation {
        override suspend fun <T : Data?> execute(
            sessionContext: SessionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?,
        ): T {
            loader.ensureFresh(JsRuntime.sessionContext)
            return filesContainingImplementation(components, deviceId()).execute(sessionContext, operationContext, implementationFactory, caller, params)
        }
    }
}

/**
 * [SyncedTextStore] over the file's extracted-text slots: Control's `ProxySyncedTextStore`, which the
 * SDK cannot depend on, for the same slot.
 */
private class SlotTextStore(private val slot: ExtractedTextSlot) : SyncedTextStore {

    override fun canPublish(): Boolean = slot.canPublish()

    override suspend fun read(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): SyncedTextRead =
        when (val read = slot.read(sessionContext, filePath, contentId, kind)) {
            is ExtractedTextSlot.Read.Present ->
                SyncedTextRead.Present(SyncedDocumentText(read.text.text, read.text.extractor, read.text.truncated))
            ExtractedTextSlot.Read.Missing -> SyncedTextRead.Missing
            ExtractedTextSlot.Read.NotNow -> SyncedTextRead.NotNow
        }

    override suspend fun publish(sessionContext: SessionContext, filePath: String, contentId: String, kind: String, text: SyncedDocumentText): Boolean =
        slot.publish(sessionContext, filePath, contentId, kind, ExtractedText(extractor = text.extractor, text = text.text, truncated = text.truncated))

    override suspend fun withdraw(sessionContext: SessionContext, filePath: String, contentId: String, kind: String): Boolean =
        slot.withdraw(sessionContext, filePath, contentId, kind)

    override fun dropLocalCopies() = slot.dropLocalCopies()

    override fun dropLocalCopies(kind: String, contentIds: Collection<String>) = slot.dropLocalCopies(kind, contentIds)
}
