package org.tenshu.timeline.proxy.transit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/**
 * Where a transit leg's names come from: map-region's stop and line lookups. An interface so the
 * resolver can be tested without a proxy, and so it never learns how a lookup reaches the network.
 */
interface TransitStopLookups {
    /** The nearest named stop, or `""` when there is none or the lookup failed. Sends the coordinate to a third party. */
    suspend fun stopNear(latE7: Long, lngE7: Long): String

    /** The rendered line(s) serving both ends, or `""`. Needs no third party. */
    suspend fun lineServing(fromLatE7: Long, fromLngE7: Long, toLatE7: Long, toLngE7: Long): String
}

/** What [TransitStopResolver] needs from a trace. */
data class TransitLeg(
    val traceId: String,
    val startLatE7: Long,
    val startLngE7: Long,
    val endLatE7: Long,
    val endLngE7: Long,
)

/**
 * Names transit legs for `resolveTransitStops`, once per leg rather than once per read
 * (`timeline-home-load-performance.md` §6). **One instance per Control**: it holds the memo, the
 * running lookups and the saved names.
 *
 * The deferred property re-resolves every row on every re-projection of the trace list (a live
 * capture write is enough, `core-deferred-properties.md` §10), so without this memo each one would
 * send every leg's endpoints to the geocoder again. [StopLookup] carries the retry budget and the
 * reasoning behind it; this class adds what the budget needs to hold under concurrency.
 *
 * ⚠⚠ **A started lookup always finishes and is counted.** It runs in [scope], never in the
 * resolution that asked: that one is cancelled whenever its stream closes or the list re-projects,
 * and a lookup cancelled after its coordinate left, but before its attempt was recorded, would be
 * asked again forever, which is the egress the budget exists to bound.
 *
 * ⚠ **Keyed on the opt-in too** (`traceId|allowed`). With it off the stops are never asked, so those
 * attempts are spent on the line alone; charged to the same entry, a user who opts in later would
 * find the budget gone.
 */
class TransitStopResolver(
    private val store: TransitStopNameStore? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val timeoutMs: Long = LOOKUP_TIMEOUT_MS,
) {
    private val lock = Mutex()
    private val memo = mutableMapOf<String, StopLookup>()
    private val inFlight = mutableMapOf<String, Deferred<StopLookup>>()
    private var loaded = false

    /**
     * The names for [leg], asking [lookups] only for the parts still missing and only while the
     * budget allows. Stop names are blank unless [allowGeocoding].
     */
    internal suspend fun resolve(leg: TransitLeg, allowGeocoding: Boolean, lookups: TransitStopLookups): StopLookup {
        ensureLoaded()
        val key = "${leg.traceId}|$allowGeocoding"
        val running = lock.withLock {
            inFlight[key] ?: run {
                val cached = memo[key]
                if (!StopLookup.shouldAsk(cached)) return cached!!
                scope.async {
                    try {
                        lookUp(leg, key, allowGeocoding, cached, lookups)
                    } finally {
                        withContext(NonCancellable) { lock.withLock { inFlight.remove(key) } }
                    }
                }.also { inFlight[key] = it }
            }
        }
        return running.await()
    }

    private suspend fun lookUp(
        leg: TransitLeg,
        key: String,
        allowGeocoding: Boolean,
        known: StopLookup?,
        lookups: TransitStopLookups,
    ): StopLookup {
        // A part already known, or one the opt-in forbids, is not asked. A timeout answers blank:
        // one hung call costs this leg one attempt and keeps whatever the others answered.
        suspend fun ask(needed: Boolean, call: suspend () -> String): String =
            if (!needed) "" else withTimeoutOrNull(timeoutMs) { call() }.orEmpty()

        val hasStart = leg.startLatE7 != 0L || leg.startLngE7 != 0L
        val hasEnd = leg.endLatE7 != 0L || leg.endLngE7 != 0L
        val answers = coroutineScope {
            val origin = async {
                ask(allowGeocoding && hasStart && known?.originStop.isNullOrBlank()) {
                    lookups.stopNear(leg.startLatE7, leg.startLngE7)
                }
            }
            val destination = async {
                ask(allowGeocoding && hasEnd && known?.destinationStop.isNullOrBlank()) {
                    lookups.stopNear(leg.endLatE7, leg.endLngE7)
                }
            }
            // §33 L5: independent of the stops, and of the opt-in. The overlay is joined by
            // coordinate on this device, so a leg whose ends the basemap cannot name can still be
            // named by its line.
            val line = async {
                ask(hasStart && hasEnd && known?.line.isNullOrBlank()) {
                    lookups.lineServing(leg.startLatE7, leg.startLngE7, leg.endLatE7, leg.endLngE7)
                }
            }
            listOf(origin.await(), destination.await(), line.await())
        }
        val resolved = lock.withLock {
            val cached = memo[key]
            StopLookup(
                originStop = answers[0],
                destinationStop = answers[1],
                line = answers[2],
                attempts = (cached?.attempts ?: 0) + 1,
            ).mergedOver(cached).also { memo[key] = it }
        }
        try {
            store?.save(key, resolved)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A name that could not be saved is still named for this process.
        }
        return resolved
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        val saved = withContext(Dispatchers.Default) {
            try {
                store?.load().orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyMap()
            }
        }
        lock.withLock {
            if (loaded) return
            saved.forEach { (key, names) -> memo.getOrPut(key) { names } }
            loaded = true
        }
    }

    companion object {
        /**
         * Per call. ⚠ Every resolution holds one of Control's four deferred-resolution permits while
         * it waits (shared with thumbnails and every other deferred property), so a hung geocoder
         * must not be allowed to hold one for long.
         */
        const val LOOKUP_TIMEOUT_MS = 8_000L
    }
}
