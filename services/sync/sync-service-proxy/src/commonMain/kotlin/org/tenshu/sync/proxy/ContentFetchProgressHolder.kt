package org.tenshu.sync.proxy

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import org.tenshu.core.common.proxy.ContentFetchProgressSnapshot
import org.tenshu.core.common.proxy.ContentFetchProgressSnapshot.Companion.UNKNOWN_TOTAL
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The OnDemand content fetches running in this process and how far each has got (`drive-content-preview.md` §2.2).
 * Device-local and in memory only: it names files being opened, so it never touches the synced store.
 *
 * Keyed by the resolve triple `(entityType, entityKey, propertyId)`, so a thumbnail fetch of a file never shows under
 * that file's content key.
 *
 * ⚠⚠ One key can have several fetches at once: nothing single-flights `getRemoteFile`, and the viewer and *keep
 * offline* both call it. Each [start] returns its own [Fetch], and a key's entry goes only when its **last** fetch
 * [finish]es, so one finishing never reads as the other being done. While several run, the key shows the one
 * furthest along.
 */
class ContentFetchProgressHolder {

    data class Key(val entityType: String, val entityKey: String, val propertyId: String)

    /** One fetch's handle, and where it reports. Identity is what tells two fetches of one key apart. */
    class Fetch internal constructor(val key: Key, private val holder: ContentFetchProgressHolder) :
        ContentFetchProgressSink {
        override fun total(totalBytes: Long) = holder.total(this, totalBytes)
        override fun written(writtenBytes: Long) = holder.written(this, writtenBytes)
    }

    private val fetches = MutableStateFlow<Map<Key, Map<Fetch, ContentFetchProgressSnapshot>>>(emptyMap())

    /** How many collectors watch this holder now; a stream op's collector is one. */
    internal val watchers: StateFlow<Int> get() = fetches.subscriptionCount

    /** Every key with a running fetch. A key is absent while none runs. */
    val progress: StateFlow<Map<Key, Map<Fetch, ContentFetchProgressSnapshot>>> get() = fetches

    /** Records a fetch of [key] that has started and knows no size yet. */
    fun start(key: Key): Fetch {
        val fetch = Fetch(key, this)
        fetches.update { all ->
            all + (key to ((all[key] ?: emptyMap()) + (fetch to ContentFetchProgressSnapshot(0L, UNKNOWN_TOTAL))))
        }
        return fetch
    }

    /** The manifest names [fetch]'s size. */
    fun total(fetch: Fetch, totalBytes: Long) = set(fetch) { it.copy(totalBytes = totalBytes) }

    /** [fetch] has reassembled [writtenBytes] so far. */
    fun written(fetch: Fetch, writtenBytes: Long) = set(fetch) { it.copy(writtenBytes = writtenBytes) }

    /** [fetch] ended, however it ended. Idempotent. */
    fun finish(fetch: Fetch) {
        fetches.update { all ->
            val remaining = (all[fetch.key] ?: return@update all) - fetch
            if (remaining.isEmpty()) all - fetch.key else all + (fetch.key to remaining)
        }
    }

    /** The current value for [key]: `null` while no fetch of it runs. */
    fun current(key: Key): ContentFetchProgressSnapshot? = fetches.value[key]?.values?.let(::furthest)

    /** [current] for [key], now and on every change. */
    fun observe(key: Key): Flow<ContentFetchProgressSnapshot?> =
        fetches.map { it[key]?.values?.let(::furthest) }.distinctUntilChanged()

    private inline fun set(fetch: Fetch, crossinline change: (ContentFetchProgressSnapshot) -> ContentFetchProgressSnapshot) {
        fetches.update { all ->
            val forKey = all[fetch.key] ?: return@update all
            // A finished fetch stays finished: a late report must not bring its key back.
            val old = forKey[fetch] ?: return@update all
            all + (fetch.key to (forKey + (fetch to change(old))))
        }
    }

    private fun furthest(values: Collection<ContentFetchProgressSnapshot>): ContentFetchProgressSnapshot? =
        values.maxWithOrNull(compareBy({ it.totalBytes != UNKNOWN_TOTAL }, { it.writtenBytes }))
}

/**
 * Where [FileContentManifestApplier.apply] reports the fetch it is running, installed by
 * `OnDemandResolutionImpl.resolve` for the duration of one resolve. ⚠ Reported only for a manifest of
 * [propertyId]: the entity-keyed fallback fetch applies every manifest the entity has, its thumbnails' too.
 */
class ContentFetchProgressElement(
    val propertyId: String,
    val sink: ContentFetchProgressSink,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ContentFetchProgressElement>
}

/** Receives one fetch's progress. */
interface ContentFetchProgressSink {
    /** The manifest names the plaintext size. */
    fun total(totalBytes: Long)

    /** [writtenBytes] of it are reassembled so far. */
    fun written(writtenBytes: Long)
}
