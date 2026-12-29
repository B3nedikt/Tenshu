package app.tenshu.maps.data

import app.tenshu.maps.model.Place
import app.tenshu.maps.model.SavedList
import app.tenshu.reachability.ControlReachability
import app.tenshu.reachability.retryingOnThrow
import app.tenshu.reachability.UnreachableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.tenshu.core.TString
import org.tenshu.core.fold
import org.tenshu.core.equalTo
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.filter
import org.tenshu.core.collection.list.flow
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.place.LabelSource
import org.tenshu.core.place.recordPlace
import org.tenshu.core.time.UnixInstant
import kotlin.time.Clock
import org.tenshu.core.entity.Entity
import org.tenshu.core.number.TInteger
import org.tenshu.core.place.Place as SvcPlace
import org.tenshu.core.place.PlaceRole as SvcPlaceRole
import org.tenshu.core.place.RoleSource as SvcRoleSource
import org.tenshu.place.client.placeService

/**
 * The real [PlaceRepository] over a [TenshuClient]'s `:place-service` (Ph9, `maps-app.md` §6). Reads
 * the stored places reactively and projects them to the Maps UI model via [MapsPlaceProjection] —
 * so the same VM/UI that ran over [MockPlaceRepository] now renders real, synced places.
 *
 * **Thin-screens tradeoff (documented on [MapsPlaceProjection]):** the store carries only
 * `{placeId, latE7, lngE7, label}`, so [savedLists] is empty, [setSaved] is a no-op (no `saved`
 * field to persist), and all places project under **Yours** — the Saved / For-you tabs are empty and
 * detail loses photos/visit-history until `:place-service` graduates those fields.
 *
 * **It also writes:** [addPlace] and [renamePlace] go through `recordPlace`, which needs nothing the
 * store does not already carry.
 */
class PlaceProjectionRepository(
    private val client: TenshuClient,
    /**
     * The app's **shared** Control-reachability engine ([mapsControlReachability] — one signal
     * per app: the region repository feeds the same instance). ⚠ Required, never defaulted
     * (ADR 0025 §8.6): a silent probe-less fallback here is the inert-seam trap.
     */
    internal val reach: ControlReachability,
    /** Epoch milliseconds, for a new place's `capturedAt`. A parameter so a test can pin it. */
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : PlaceRepository {

    /**
     * Retry a read that threw, naming it — [app.tenshu.reachability.retryingOnThrow] carries why
     * this is not a `catch`, and why it does not report an outage.
     */
    private fun <T> Flow<T>.retrying(read: String): Flow<T> =
        retryingOnThrow(read) { message, _ -> println("[maps] $message") }

    override fun controlReachable(): StateFlow<Boolean?> = reach.state

    override fun controlUnreachableReason(): kotlinx.coroutines.flow.StateFlow<UnreachableReason?> = reach.reason

    override fun recheckControl() = reach.recheck()

    override fun places(): Flow<List<Place>> =
        reach.resubscribing {
            client.placeService.places.select { fields(*PLACE_FIELDS) }.flow()
                .map { r ->
                    // ⚠ Read per emission rather than `combine`d: the roles relation holds one row
                    // per roled place (a handful), and a second reactive source here would have to
                    // carry `mergesFlow`'s never-blank discipline or it could stall the map on an
                    // empty combine. Hoisted out of `fold` because that lambda is not a suspend
                    // context — so it also runs on the failure path, which costs one tiny read.
                    val roles = confirmedRoles()
                    r.fold(
                        onSuccess = { rows ->
                            rows.toList().map { placeInput(it, roles) }
                        },
                        onFailure = { reach.markUnreachable(); emptyList() },
                    )
                }
                // ⚠⚠ Was a `catch` that emitted an empty list. That is not "keep the screen
                // rendering" — `catch` COMPLETES the flow, so the screen kept rendering the empty
                // list and nothing else, forever, whatever the proxy did next. And the empty
                // emission was indistinguishable from "the realm holds no places".
                // [retryingOnThrow] carries the rest, including why a throw is not an outage.
                .retrying("places")
        }
            .map(MapsPlaceProjection::places)


    /**
     * `placeId → confirmed role token`. Tiny (one row per roled place) and **best-effort**: a failed
     * read degrades to "no place has a role", which renders exactly as before PR-4 rather than
     * blanking the map. Suggestions are filtered out here — only an answered role may change how a
     * place is drawn.
     */
    private suspend fun confirmedRoles(): Map<String, String> = try {
        client.placeService.roles.select { fields(*PLACE_ROLE_FIELDS) }.getAll()
            .fold(onSuccess = { it.toList() }, onFailure = { emptyList() })
            .mapNotNull { r ->
                val source = r.getFieldValue<TString>(SvcPlaceRole.Fields.ROLE_SOURCE).get()
                if (!SvcRoleSource.isUser(source)) return@mapNotNull null
                val role = r.getFieldValue<TString>(SvcPlaceRole.Fields.ROLE).get()
                if (role.isBlank() || role == ROLE_NONE) return@mapNotNull null
                r.getFieldValue<TString>(SvcPlaceRole.Fields.PLACE_ID).get() to role
            }
            .toMap()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("[maps] role read failed, rendering roleless: ${e::class.simpleName}: ${e.message}")
        emptyMap()
    }

    /** No saved-list store in `:place-service` → empty (the Saved tab's organiser has no source). */
    override fun savedLists(): Flow<List<SavedList>> = flowOf(emptyList())

    override suspend fun place(id: String): Place? =
        try {
            // Filtered in the store: each place projects from its own row, so one row answers.
            client.placeService.places.filter<SvcPlace> { placeId equalTo id }
                .select { fields(*PLACE_FIELDS) }.getAll()
                .fold(
                    onSuccess = { it.toList() },
                    onFailure = { reach.markUnreachable(); emptyList() },
                )
                .let { rows -> val roles = confirmedRoles(); rows.map { placeInput(it, roles) } }
                .map(MapsPlaceProjection::place)
                .find { it.id == id }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Same silence as `places()`: `null` here is indistinguishable from "no such place".
            println("[maps] place($id) read failed, reporting absent: ${e::class.simpleName}: ${e.message}")
            reach.markUnreachable()
            null
        }

    /** No `saved` field in the store → a bookmark has nowhere to persist. Documented no-op. */
    override suspend fun setSaved(id: String, saved: Boolean) = Unit

    /**
     * A place pinned and named in Maps, written through `recordPlace` — the same op and the same row
     * shape Timeline writes, so the place syncs and shows in every app that reads `:place-service`.
     * The label is [LabelSource.USER]: no later lookup may replace a name the user typed.
     *
     * The id is the coordinate ([PlaceDraft.placeId]). ⚠ A pin with the same name on a spot that
     * already has one is that place and is not written again; a pin with a **different** name there
     * is a new place under the next free id, never a rename of the first.
     *
     * ⚠ The row says [PIN_ACCURACY_M], not `0`: `0` reads as "accuracy unknown" and the place
     * service then treats anything within 100 m as possibly the same place. A hand-placed pin is
     * precise, so it is folded only within the service's 60 m floor (`PlaceProximity.radiusFor`).
     */
    override suspend fun addPlace(name: String, latitude: Double, longitude: Double): String? {
        val draft = PlaceDraft.of(name, latitude, longitude) ?: return null
        return writing("addPlace") {
            val id = freeIdFor(draft) ?: return@writing draft.placeId
            val stored = client.placeService.recordPlace(
                SvcPlace.create(
                    context = client.environment.tContext,
                    placeId = id,
                    latE7 = draft.latE7,
                    lngE7 = draft.lngE7,
                    capturedAt = UnixInstantDto(now()),
                    label = draft.name,
                    city = "",
                    countryCode = "",
                    labelSource = LabelSource.USER,
                    accuracyM = PIN_ACCURACY_M,
                ),
            ).fold(onSuccess = { true }, onFailure = { false })
            if (stored) id else null
        }
    }

    /**
     * The id to store [draft] under, or `null` when the place is already stored: a row at this
     * coordinate with this name.
     */
    private suspend fun freeIdFor(draft: PlaceDraft): String? {
        var candidate = draft.placeId
        var n = 1
        while (true) {
            val taken = storedRow(candidate) ?: return candidate
            if (candidate == draft.placeId && taken.text(SvcPlace.Fields.LABEL) == draft.name) return null
            n += 1
            candidate = "${draft.placeId}#$n"
        }
    }

    /**
     * A user-authored name for a stored place: the row is written again with the new label and
     * everything else as it stood. A place Timeline recorded can be renamed here too; it is the
     * same row.
     *
     * ⚠ Maps lists stored rows without folding merged ones (`maps-app.md` §7.2). A row the place
     * service has already folded into another takes the new name, but Timeline shows the surviving
     * row and so keeps the old one.
     */
    override suspend fun renamePlace(id: String, name: String): Boolean {
        val newName = name.trim()
        if (newName.isEmpty()) return false
        return writing("renamePlace") {
            val row = storedRow(id) ?: return@writing false
            client.placeService.recordPlace(
                SvcPlace.create(
                    context = client.environment.tContext,
                    placeId = id,
                    latE7 = row.number(SvcPlace.Fields.LAT_E7),
                    lngE7 = row.number(SvcPlace.Fields.LNG_E7),
                    capturedAt = row.getOptionalFieldValue<UnixInstant>(SvcPlace.Fields.CAPTURED_AT)
                        ?: UnixInstantDto(now()),
                    label = newName,
                    city = row.text(SvcPlace.Fields.CITY),
                    countryCode = row.text(SvcPlace.Fields.COUNTRY_CODE),
                    labelSource = LabelSource.USER,
                    accuracyM = row.number(SvcPlace.Fields.ACCURACY_M).toInt(),
                ),
            ).fold(onSuccess = { true }, onFailure = { false })
        } ?: false
    }

    /**
     * Runs a write and folds a throw to `null` ("not stored"). ⚠ The Swift caller reaches these
     * through a suspend bridge that declares no exception, where an escaped throw ends the process.
     */
    private suspend fun <T> writing(what: String, block: suspend () -> T?): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("[maps] $what failed: ${e::class.simpleName}: ${e.message}")
            null
        }

    /** The whole stored row for [id], or `null`. Every field, because a re-record replaces the row. */
    private suspend fun storedRow(id: String): Entity<out SvcPlace>? =
        client.placeService.places.filter<SvcPlace> { placeId equalTo id }
            .select { fields(*PLACE_ROW_FIELDS) }.getAll()
            .fold(onSuccess = { it.toList() }, onFailure = { emptyList() })
            .firstOrNull { it.getOptionalFieldValue<TString>(SvcPlace.Fields.PLACE_ID)?.get() == id }

    // ⚠ Optional reads: another app's build may have written the row without a field this build
    // knows (`Place.kt`, "Every one of them is nullable").
    private fun Entity<out SvcPlace>?.text(field: String): String =
        this?.getOptionalFieldValue<TString>(field)?.get().orEmpty()

    private fun Entity<out SvcPlace>?.number(field: String): Long =
        this?.getOptionalFieldValue<TInteger>(field)?.get() ?: 0L

    private fun placeInput(e: Entity<out SvcPlace>, roles: Map<String, String> = emptyMap()) = PlaceInput(
        id = e.getFieldValue<TString>(SvcPlace.Fields.PLACE_ID).get(),
        label = e.getFieldValue<TString>(SvcPlace.Fields.LABEL).get(),
        latE7 = e.getFieldValue<TInteger>(SvcPlace.Fields.LAT_E7).get(),
        lngE7 = e.getFieldValue<TInteger>(SvcPlace.Fields.LNG_E7).get(),
        role = roles[e.getFieldValue<TString>(SvcPlace.Fields.PLACE_ID).get()].orEmpty(),
    )

    private companion object {
        val PLACE_FIELDS = arrayOf(
            SvcPlace.Fields.PLACE_ID, SvcPlace.Fields.LAT_E7, SvcPlace.Fields.LNG_E7,
            SvcPlace.Fields.CAPTURED_AT, SvcPlace.Fields.LABEL,
        )
        /** Metres. What a pin put on a street map by hand is good to; see [addPlace]. */
        const val PIN_ACCURACY_M = 10

        val PLACE_ROW_FIELDS = arrayOf(
            SvcPlace.Fields.PLACE_ID, SvcPlace.Fields.LAT_E7, SvcPlace.Fields.LNG_E7,
            SvcPlace.Fields.CAPTURED_AT, SvcPlace.Fields.LABEL, SvcPlace.Fields.CITY,
            SvcPlace.Fields.COUNTRY_CODE, SvcPlace.Fields.LABEL_SOURCE, SvcPlace.Fields.ACCURACY_M,
        )
        val PLACE_ROLE_FIELDS = arrayOf(
            SvcPlaceRole.Fields.PLACE_ID, SvcPlaceRole.Fields.ROLE, SvcPlaceRole.Fields.ROLE_SOURCE,
        )
        const val ROLE_NONE = "none"
    }
}
