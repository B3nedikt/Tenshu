package app.tenshu.photos.data

import app.tenshu.photos.model.OnlinePlace
import app.tenshu.photos.model.OnlinePlaceLookup
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.core.mapregion.ForwardGeocode
import org.tenshu.core.mapregion.PlaceCandidate
import org.tenshu.core.mapregion.forwardGeocode
import org.tenshu.mapregion.client.mapRegionService

/**
 * [OnlinePlaceLookup] over Control's `forwardGeocode` (`photos-feature-onboarding.md` §19): the words go
 * to Control, which asks the geocoder through its own egress (Photos has no network of its own) and
 * answers only while this device's *Find places by name online* is on.
 *
 * ⚠ A failed call is `null` (could not look), and that includes Control refusing the caller or not
 * reaching the geocoder (`PlaceSearchUnavailableError`); an empty list is only "nothing found".
 */
class MapRegionOnlinePlaceLookup(private val client: TenshuClient) : OnlinePlaceLookup {

    override suspend fun lookUp(words: String, language: String): List<OnlinePlace>? {
        val result = runCatchingCancellable { client.mapRegionService.forwardGeocode(words, language, CANDIDATES) }
            .getOrNull() ?: return null
        if (result !is TResult.Success) return null
        val list = result.value ?: return null
        return list.toList().map { it.toOnlinePlace() }
    }

    private fun PlaceCandidate.toOnlinePlace() = OnlinePlace(
        name = name.get(),
        kind = kind.get(),
        countryCode = countryCode.get(),
        country = country.get(),
        minLat = minLatE7.get() / E7,
        minLng = minLngE7.get() / E7,
        maxLat = maxLatE7.get() / E7,
        maxLng = maxLngE7.get() / E7,
    )

    companion object {
        /** §19.1 step 3: up to five candidates, best first (at most [ForwardGeocode.MAX_LIMIT]). */
        const val CANDIDATES = 5L

        private const val E7 = 1e7
    }
}
