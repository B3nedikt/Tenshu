package org.tenshu.core.common.proxy

import kotlinx.coroutines.flow.Flow
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.TList
import org.tenshu.core.core.TComponent
import org.tenshu.core.core.TContext
import org.tenshu.core.entity.DataId

/**
 * Extension point for resolving a property whose schema declares
 * `Syncable(SyncStrategy.OnDemand)`.
 *
 * When [SessionContext.resolveDynamicPropertyAsync] gets a null result from
 * the local resolution chain (i.e. the bytes haven't been synced yet), it
 * looks up the `OnDemandResolution` component registered on the
 * [TContext] and calls [resolve] to materialise the property. After the
 * suspend call returns, the local resolution is retried — if the resolver
 * successfully wrote bytes / SyncBlocks into the local database the second
 * resolve produces the real value.
 *
 * `:core-common` defines only the abstract component; concrete
 * implementations live in the sync layer (e.g. `:sync-service-proxy`'s
 * `OnDemandResolutionImpl`, which routes through `relay.fetchEntityBlocks`
 * and `SyncProcessor`). This keeps `:core-common` ignorant of the sync
 * transport while still providing transparent OnDemand fetching to SDK
 * callers.
 *
 * Registered globally on the [TContext] (rather than per-schema as a
 * [org.tenshu.core.trait.Trait]) because the trait-resolution lookup
 * requires the trait to appear in a schema's `traits` list — we don't
 * want every `Syncable(OnDemand)`-bearing relation to also have to
 * declare `OnDemandResolution` explicitly. The `Syncable` trait remains
 * the per-schema marker; this component is the one-and-only behaviour
 * the resolver dispatches to when that marker says OnDemand.
 */
interface OnDemandResolution : TComponent {

    /**
     * Materialise the OnDemand-declared property identified by [entityId]
     * + [propertyId] for the caller [sessionContext]. Returns
     * [TResult.Failure] for unrecoverable errors (network failure, decode
     * error) that should propagate to the caller. Returns [TResult.Success]
     * when the resolver ran successfully regardless of whether anything was
     * actually fetched — the caller re-reads the property afterwards to
     * determine the materialised value.
     */
    suspend fun resolve(
        sessionContext: SessionContext,
        entityId: DataId,
        propertyId: String,
        params: TList<Data>?
    ): TResult<Data?>

    /**
     * D2b streaming (`docs/proposals/drive-streaming-preview.md` §3.5): open a **seekable
     * content stream** for the OnDemand byte property [entityId] + [propertyId], instead of
     * the whole-file reassemble [resolve] performs. The resolver fetches the file's manifest
     * (the same realm-routed fetch [resolve] uses) and registers a session keyed by the
     * returned [ContentStreamOpening.handle], without materialising the whole file. Subsequent
     * [readContentRange] calls decrypt only the chunks a range touches.
     *
     * Returns `null` if the manifest isn't available (entity/bytes unsynced, locked, or this
     * resolver doesn't support streaming — the default). The default impls keep non-streaming
     * resolvers (and test fakes) compiling unchanged; `OnDemandResolutionImpl` overrides them.
     */
    suspend fun openContentStream(
        sessionContext: SessionContext,
        entityId: DataId,
        propertyId: String,
    ): ContentStreamOpening? = null

    /**
     * Read up to [length] plaintext bytes at [offset] from the stream [handle] opened by
     * [openContentStream]. Returns the bytes (≤ the requested length; clamped at EOF), or `null`
     * if the handle is unknown/closed or a chunk in range fails its per-chunk integrity gate.
     */
    suspend fun readContentRange(
        handle: String,
        offset: Long,
        length: Int,
    ): ByteArray? = null

    /** Close the stream [handle] and release its decrypted-chunk buffers. Idempotent. */
    fun closeContentStream(handle: String): Boolean = false

    /**
     * How far [resolve] has got fetching the OnDemand byte property `(entityType, entityKey, propertyId)`
     * (`drive-content-preview.md` §2.2): the current [ContentFetchProgressSnapshot] while a fetch runs, `null`
     * while none does. Emits the current value first, then every change.
     *
     * Observes only: the fetch is whatever [resolve] a reader started. `null` (the default) means this resolver
     * does not report progress, which keeps non-reporting resolvers and test fakes compiling unchanged.
     */
    fun contentFetchProgress(
        entityType: String,
        entityKey: String,
        propertyId: String,
    ): Flow<ContentFetchProgressSnapshot?>? = null

    companion object {
        const val ID = "tenshu/core/onDemandResolution"
    }
}

/** The result of [OnDemandResolution.openContentStream]: an opaque stream handle + the file's size. */
data class ContentStreamOpening(
    val handle: String,
    val totalSize: Long,
)

/**
 * One running content fetch: [writtenBytes] of [totalBytes] reassembled so far. [totalBytes] is
 * [UNKNOWN_TOTAL] until the file's manifest names its size.
 */
data class ContentFetchProgressSnapshot(
    val writtenBytes: Long,
    val totalBytes: Long,
) {
    companion object {
        const val UNKNOWN_TOTAL = -1L
    }
}

fun TContext.onDemandResolution(): OnDemandResolution? =
    components[OnDemandResolution.ID] as? OnDemandResolution
