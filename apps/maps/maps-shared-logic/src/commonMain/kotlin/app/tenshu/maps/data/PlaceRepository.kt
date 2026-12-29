package app.tenshu.maps.data

import app.tenshu.maps.model.Place
import app.tenshu.maps.model.SavedList
import kotlinx.coroutines.flow.Flow

/**
 * The Maps data seam (docs/proposals/maps-app.md §6; handoff `maps-agent.md` §7). View
 * models depend on this interface only; the shells bind the `:place-service`-backed
 * implementation and previews and tests bind [MockPlaceRepository] — no VM/UI change.
 *
 * Named `PlaceRepository` (not `MapsRepository`) per the handoff — the store *is*
 * `:place-service`; Maps is one consumer of it. Observable collections are `Flow` (the mock
 * backs them with `StateFlow`); the single-entity lookup is a `suspend` getter returning
 * null when absent; mutations re-emit through the held state.
 */
interface PlaceRepository {

    /**
     * Whether the last IPC read actually reached Control — `null` until a first outcome. The
     * real repository derives it from read outcomes plus a slow probe (`:app-reachability`,
     * fit-app.md §9.14); the app shell renders the "Can't reach Tenshu Control" banner off
     * `false` — without this, an unreachable Control folds every read to an empty list and the
     * app is silently blank. Defaults to always-reachable for
     * implementations that are not IPC-backed (the mock, previews).
     */
    fun controlReachable(): kotlinx.coroutines.flow.StateFlow<Boolean?> =
        kotlinx.coroutines.flow.MutableStateFlow(true)

    /**
     * *Why* Control is unreachable (`core-schema-skew-surface.md` SK-1b) — `null` while it is fine
     * or not yet known. [controlReachable] decides **whether** the banner shows; this decides what
     * it says, because a proxy that is answering and refusing on a schema version needs the user
     * to update something, and a dead channel does not.
     *
     * Defaults to a permanent `null`, which renders the generic unreachable copy.
     */
    fun controlUnreachableReason(): kotlinx.coroutines.flow.StateFlow<app.tenshu.reachability.UnreachableReason?> =
        app.tenshu.reachability.NO_UNREACHABLE_REASON

    /**
     * The user asked to check again ("Try again" on the checking gate's retry wall): re-probe Control
     * and re-read the realm now rather than at the next poll. A no-op without an engine.
     */
    fun recheckControl() = Unit

    /** Every place, across all sections — the VM filters into the four Places tabs (§1.1). */
    fun places(): Flow<List<Place>>

    /** The Saved tab's organizing lists (Coffee & books / Weekend / To try). */
    fun savedLists(): Flow<List<SavedList>>

    /** A place by id, with its visit history — the canonical, embeddable detail (D2). */
    suspend fun place(id: String): Place?

    /** Toggle a place's bookmark (Saved-tab toggle + detail header + "For you" Save). Re-emits. */
    suspend fun setSaved(id: String, saved: Boolean)

    /**
     * Create a place the user pinned on the map and named, and answer its id — `null` when it was
     * not stored. [places] re-emits with it.
     *
     * ⚠ Defaults to `null`, never to a pretend success: an implementation with no store (the
     * not-connected surface) must make the screen say the place was not saved.
     */
    suspend fun addPlace(name: String, latitude: Double, longitude: Double): String? = null

    /** Give a place a user-authored name. `false` when nothing was written (same rule as [addPlace]). */
    suspend fun renamePlace(id: String, name: String): Boolean = false
}

/**
 * What the user typed and pinned, checked and converted to what the place store carries
 * (`:place-service` keeps coordinates as E7 integers). [of] answers `null` for anything that must not
 * be stored: a blank name, a coordinate off the globe, or `(0, 0)`, which reads as "no coordinate"
 * everywhere else in Maps (the detail's map is gated on it).
 */
data class PlaceDraft(val name: String, val latE7: Long, val lngE7: Long) {

    /**
     * The id of a place pinned in Maps: its own coordinate. Pinning the same spot twice under one
     * name, on one device or on two before they sync, is then one place and not two. The store
     * gives a second, differently named pin on a taken spot an id derived from this one.
     */
    val placeId: String get() = "pin:$latE7,$lngE7"

    companion object {
        private const val E7 = 1e7

        fun of(name: String, latitude: Double, longitude: Double): PlaceDraft? {
            val trimmed = name.trim()
            if (trimmed.isEmpty()) return null
            if (latitude.isNaN() || longitude.isNaN()) return null
            if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
            val latE7 = kotlin.math.round(latitude * E7).toLong()
            val lngE7 = kotlin.math.round(longitude * E7).toLong()
            if (latE7 == 0L && lngE7 == 0L) return null
            return PlaceDraft(name = trimmed, latE7 = latE7, lngE7 = lngE7)
        }
    }
}
