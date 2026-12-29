package app.tenshu.maps.data

import app.tenshu.maps.model.Coord
import app.tenshu.maps.model.GeoPoint
import app.tenshu.maps.model.Place
import app.tenshu.maps.model.PlaceCategory
import app.tenshu.maps.model.PlaceSection
import app.tenshu.maps.model.SavedList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-memory [PlaceRepository] over [MapsMockData] (Ph2, docs/proposals/maps-app.md §6). The
 * swappable seam — the real on-device `:place-service` store replaces this behind the
 * interface with one Koin binding. Reads are synchronous over held state; [setSaved] mutates
 * the backing [MutableStateFlow], which re-emits to every collector (the four tabs + detail).
 */
class MockPlaceRepository : PlaceRepository {

    private val places = MutableStateFlow(MapsMockData.places)
    private val savedLists = MutableStateFlow(MapsMockData.savedLists)

    override fun places(): Flow<List<Place>> = places.asStateFlow()

    override fun savedLists(): Flow<List<SavedList>> = savedLists.asStateFlow()

    override suspend fun place(id: String): Place? = places.value.firstOrNull { it.id == id }

    override suspend fun setSaved(id: String, saved: Boolean) {
        places.value = places.value.map { if (it.id == id) it.copy(saved = saved) else it }
    }

    override suspend fun addPlace(name: String, latitude: Double, longitude: Double): String? {
        val draft = PlaceDraft.of(name, latitude, longitude) ?: return null
        // As the real store: the same name on a taken spot is that place, another name is a new one.
        var id = draft.placeId
        var n = 1
        while (true) {
            val taken = places.value.firstOrNull { it.id == id } ?: break
            if (id == draft.placeId && taken.name == draft.name) return id
            n += 1
            id = "${draft.placeId}#$n"
        }
        val added = Place(
            id = id,
            name = draft.name,
            category = PlaceCategory.Store,
            section = PlaceSection.Yours,
            address = "",
            coord = Coord(0.5, 0.5),
            location = GeoPoint(latitude = draft.latE7 / 1e7, longitude = draft.lngE7 / 1e7),
            seed = 0,
            saved = false,
            visitCount = 0,
        )
        places.value = places.value + added
        return added.id
    }

    override suspend fun renamePlace(id: String, name: String): Boolean {
        val newName = name.trim()
        if (newName.isEmpty() || places.value.none { it.id == id }) return false
        places.value = places.value.map { if (it.id == id) it.copy(name = newName) else it }
        return true
    }
}
