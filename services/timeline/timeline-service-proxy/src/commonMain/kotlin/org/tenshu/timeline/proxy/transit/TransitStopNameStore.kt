package org.tenshu.timeline.proxy.transit

/**
 * Where [TransitStopNameStore] keeps its entries: a flat, device-local set of string payloads.
 * Control backs it with a directory of files (`FileOutboxStore`) where it has one.
 */
interface TransitStopNameBackend {
    /** Every saved payload. */
    fun payloads(): List<String>

    /** Saves [payload] under [id], replacing what was there. */
    fun put(id: String, payload: String)
}

/**
 * Transit-leg names this device has already resolved, kept across Control restarts
 * (`timeline-home-load-performance.md` §5.3, moved into Control by §6).
 *
 * Without it every Control start asked again for every transit leg's two stops and its line —
 * 45 legs took 51 s on a phone. With it a start reads what it already knew and asks only for the
 * rest.
 *
 * ⚠ Device-local, never synced. The names are not facts about the trip: they depend on this
 * device's geocoding opt-in, its installed regions and the retry rules ([StopLookup]), so they
 * belong in a cache, not on the `MovementTrace` row.
 *
 * ⚠ A leg that is not fully named reloads with all but one attempt spent, so each cold start
 * retries it once. Most legs have no line, so reloading them with a fresh budget would re-ask
 * every one of them three times per start, through the geocoder fallback. One retry still lets a
 * transient failure heal, which is why [StopLookup] has a budget at all, and it is a third of the
 * egress a cold start cost before anything was saved. A blank answer is saved for the same reason.
 *
 * Keys are [TransitStopResolver]'s `traceId|consent`, so a name looked up under the opt-in is never shown
 * once the opt-in is off.
 */
class TransitStopNameStore(private val store: TransitStopNameBackend) {

    internal fun load(): Map<String, StopLookup> =
        store.payloads().mapNotNull { payload -> decode(payload) }.toMap()

    internal fun save(key: String, lookup: StopLookup) {
        store.put(key, encode(key, lookup))
    }

    internal companion object {
        /** ASCII unit separator: cannot occur in a stop name, a line or a trace id. */
        private const val SEP = '\u001F'

        // ⚠ The key rides inside the payload: the file store sanitises ids into file names, so
        // `entries()` hands back a mangled id that no longer matches the repository's key.
        fun encode(key: String, lookup: StopLookup): String =
            listOf(key, lookup.originStop, lookup.destinationStop, lookup.line).joinToString(SEP.toString())

        fun decode(payload: String): Pair<String, StopLookup>? {
            val parts = payload.split(SEP)
            if (parts.size != 4 || parts[0].isBlank()) return null
            val names = StopLookup(
                originStop = parts[1],
                destinationStop = parts[2],
                line = parts[3],
                attempts = 0,
            )
            return parts[0] to if (names.isResolved) names else names.copy(attempts = StopLookup.MAX_ATTEMPTS - 1)
        }
    }
}
