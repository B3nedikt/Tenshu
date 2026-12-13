@file:OptIn(ExperimentalJsExport::class, DelicateCoroutinesApi::class)

package app.tenshu.sdk

import app.tenshu.sdk.internal.DocumentSearchPlugin
import app.tenshu.sdk.internal.JsRuntime
import app.tenshu.sdk.internal.failureResult
import app.tenshu.sdk.internal.okResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.toList
import org.tenshu.core.fold
import org.tenshu.core.getOrNull
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.FilesContaining
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.client.inferenceService
import org.tenshu.inference.filesContaining
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.set
import org.tenshu.preference.client.setForDevice
import kotlin.js.Promise

/**
 * Searching inside documents in this browser (`drive-content-search.md` §27, CS-6a): the consent
 * pair, the search, and how far the in-memory index has loaded.
 *
 * ⚠⚠ **The same two switches as every device (CS6-D3)**: `TEXT_IN_DOCUMENTS` and, nested in it,
 * `TEXT_IN_IMAGES`, each with the realm's answer and this browser's own; absence is no. The browser
 * reads no file itself: it finds the text the realm's other devices published.
 *
 * ⚠⚠ **The write order is a safety property** (Control's `ModelsViewModel.setRealmConsent`): the
 * realm on first and then this browser; this browser off first and then the realm. Interrupted
 * anywhere, what is left asks for less, never more.
 */
@JsExport
object DocumentSearch {

    // ⚠ Serialised: each write is a read-then-write over two rows.
    private val writes = Mutex()

    /** `{ ok, documents: { realm, device }, scans: { realm, device } }`, each `on | off | unset`. */
    fun consent(): Promise<dynamic> = GlobalScope.promise {
        JsRuntime.awaitReady()
        val deviceId = deviceIdOrNull() ?: return@promise failureResult("no_device", "no sync device id yet")
        val stored = storedConsents(deviceId) ?: return@promise failureResult("read_failed", "the consent rows did not read")
        okResult {
            it.documents = stored.getValue(Feature.DOCUMENTS).toJs()
            it.scans = stored.getValue(Feature.SCANS).toJs()
        }
    }

    /**
     * The realm's answer for [feature] (`documents` | `scans`). ⚠ On also turns this browser on; off
     * turns this browser off first, then the realm, which withdraws the realm's published text on
     * every device (CS3-D6).
     */
    fun setRealm(feature: String, on: Boolean): Promise<dynamic> = GlobalScope.promise {
        JsRuntime.awaitReady()
        val capability = Feature.of(feature)?.capability ?: return@promise failureResult("bad_value", "feature '$feature'")
        val deviceId = deviceIdOrNull() ?: return@promise failureResult("no_device", "no sync device id yet")
        writes.withLock {
            val failed = if (on) {
                writeRealm(capability, true) ?: writeDevice(capability, true, deviceId)
            } else {
                writeDevice(capability, false, deviceId) ?: writeRealm(capability, false)
            }
            afterWrite()
            failed ?: okResult()
        }
    }

    /** This browser's own answer for [feature]. ⚠ Off clears the index and the cache here. */
    fun setDevice(feature: String, on: Boolean): Promise<dynamic> = GlobalScope.promise {
        JsRuntime.awaitReady()
        val capability = Feature.of(feature)?.capability ?: return@promise failureResult("bad_value", "feature '$feature'")
        val deviceId = deviceIdOrNull() ?: return@promise failureResult("no_device", "no sync device id yet")
        writes.withLock {
            val failed = writeDevice(capability, on, deviceId)
            afterWrite()
            failed ?: okResult()
        }
    }

    /**
     * `{ ok, hits: [{ path, snippet, source }] }`, best first, or `{ ok: false, error: { kind, reason? } }`:
     * `kind: 'unavailable'` with a `ContentSearchUnavailable` reason (`noConsent`, `notIndexed`,
     * `indexOutOfStep`, `noIndex`, `queryTooShort`), or `failed`.
     *
     * ⚠ Answers from what is indexed now and asks the index to load what is new (CS6-D4); read
     * [status] for how much is still loading. ⚠ `limit` is clamped to the op's own cap.
     */
    fun filesContaining(text: String, limit: Int): Promise<dynamic> = GlobalScope.promise {
        JsRuntime.awaitReady()
        val capped = limit.coerceIn(0, FilesContaining.MAX_RESULTS)
        try {
            when (val result = JsRuntime.tenshuClient.inferenceService.filesContaining(text, capped)) {
                is TResult.Success -> {
                    val hits = result.value?.toList().orEmpty()
                        .map { it.filePath.get() to it }
                        // ⚠ One row per path: a pass writing between two pages can return a file twice.
                        .distinctBy { it.first }
                        .map { (path, match) ->
                            val hit: dynamic = js("({})")
                            hit.path = path
                            hit.snippet = displayableSnippet(match.snippet.get())
                            hit.source = match.source.get()
                            hit
                        }
                    okResult { it.hits = hits.toTypedArray() }
                }
                else -> {
                    val error = (result as? TResult.Failure<*>)?.error
                    val reason = (error as? ContentSearchUnavailable)?.reason?.get()
                    if (reason != null) unavailable(reason) else failureResult("failed", error?.toString())
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            failureResult("failed", failure.message)
        }
    }

    /**
     * `{ ok, loading, total, done, awaiting, completed, failed, searchable }`: whether the index is
     * loading, how far, how many published texts could not be fetched now, whether the last load went
     * through the whole library or failed part-way, and how many documents can be searched. ⚠ Starts nothing.
     */
    fun status(): Promise<dynamic> = GlobalScope.promise {
        JsRuntime.awaitReady()
        val status = DocumentSearchPlugin.loader.status.value
        val searchable = try {
            DocumentSearchPlugin.index.indexedCount()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            0
        }
        okResult {
            it.loading = status.loading
            it.total = status.total
            it.done = status.done
            it.awaiting = status.awaiting
            it.completed = status.completed
            it.failed = status.failed
            it.searchable = searchable
        }
    }

    // ── internals ─────────────────────────────────────────────────────────────────────────────

    internal enum class Feature(val token: String, val capability: InferenceCapability) {
        DOCUMENTS("documents", InferenceCapability.TEXT_IN_DOCUMENTS),
        SCANS("scans", InferenceCapability.TEXT_IN_IMAGES),
        ;

        companion object {
            fun of(token: String): Feature? = entries.firstOrNull { it.token == token }
        }
    }

    /** `true` / `false` as stored, `null` where no row exists (which means no). */
    internal data class StoredConsent(val realm: Boolean?, val device: Boolean?) {
        fun toJs(): dynamic {
            val out: dynamic = js("({})")
            out.realm = word(realm)
            out.device = word(device)
            return out
        }

        private fun word(value: Boolean?): String = when (value) {
            true -> "on"
            false -> "off"
            null -> "unset"
        }
    }

    internal suspend fun storedConsents(deviceId: String): Map<Feature, StoredConsent>? {
        val preferences = JsRuntime.tenshuClient.preferenceService
        val realmRows = preferences.realmSettings.getAll().getOrNull()?.toList() ?: return null
        val deviceRows = preferences.deviceSettings.getAll().getOrNull()?.toList() ?: return null
        return Feature.entries.associateWith { feature ->
            val realmPref = feature.capability.realmConsent
            val devicePref = feature.capability.deviceConsent
            val key = DeviceSetting.compositeKey(deviceId, devicePref.id)
            StoredConsent(
                realm = realmRows.firstOrNull { it.preferenceId.get() == realmPref.id }?.let { realmPref.adapter.fromData(it.value) },
                device = deviceRows.firstOrNull { it.compositeKey.get() == key }?.let { devicePref.adapter.fromData(it.value) },
            )
        }
    }

    /** `null` on success, else the failure to answer with. */
    private suspend fun writeRealm(capability: InferenceCapability, on: Boolean): dynamic =
        write { JsRuntime.tenshuClient.preferenceService.set(capability.realmConsent, on) }

    private suspend fun writeDevice(capability: InferenceCapability, on: Boolean, deviceId: String): dynamic =
        write { JsRuntime.tenshuClient.preferenceService.setForDevice(capability.deviceConsent, on, deviceId) }

    private suspend fun write(block: suspend () -> TResult<org.tenshu.core.Data?>): dynamic =
        block().fold(onSuccess = { null }, onFailure = { failureResult("write_failed", it.toString()) })

    /**
     * ⚠ A switch moved: the loader runs at once, so an off clears the index and the cache now (the
     * indexer's own withdrawal), and an on starts loading.
     */
    private fun afterWrite() {
        DocumentSearchPlugin.loader.ensureFresh(JsRuntime.sessionContext, force = true)
    }

    private fun unavailable(reason: String): dynamic {
        val failure = failureResult("unavailable", null)
        failure.error.reason = reason
        return failure
    }

    private fun deviceIdOrNull(): String? =
        runCatching { JsRuntime.syncManager.currentDeviceId }.getOrNull()?.takeIf { it.isNotBlank() }
}

/**
 * A passage as a row shows it: the index's match markers (STX / ETX) removed and line breaks folded,
 * as native Drive's `displayable` does.
 */
internal fun displayableSnippet(snippet: String): String =
    snippet.replace("\u0002", "").replace("\u0003", "").replace(Regex("\\s+"), " ").trim()
