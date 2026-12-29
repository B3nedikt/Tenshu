package app.tenshu.photos.di

import app.tenshu.mapregion.app.LatLng
import app.tenshu.mapregion.app.RegionTerminus
import app.tenshu.photos.ui.screens.places.PlacesMapAnchor
import app.tenshu.photos.ui.screens.places.PlacesMapOffer
import app.tenshu.photos.ui.screens.places.PlacesMapStream
import app.tenshu.photos.ui.screens.places.PlacesMapTiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The places map's tiles over the shared region terminus (`:map-region-app`), reaching Control's
 * `MapRegionService` (`photos-places-map.md` §5, PM-3).
 *
 * ⚠⚠ The installed halves read a region **already installed** in Control: local bytes, nothing fetched.
 * Where the terminus has a stager (Android) [installedRegionFor] drains it into Photos' own folder;
 * where it has none (the desktop) [installedStreamFor] reads it in place, a range at a time, and nothing
 * is copied (`maps-region-delivery.md` §7.2). Only a region covering the library's centre is used
 * (`requireCovering`): the terminus would otherwise pick the first installed region, possibly gigabytes,
 * which the renderer then refuses for missing the library (found in review). [streamFor] is the only
 * half that can reach the tile host, and the map asks it only after a user gesture, or for the opening
 * once the user turned the map online (OB-D8).
 */
internal class TerminusPlacesMapTiles(private val terminus: RegionTerminus) : PlacesMapTiles {

    override suspend fun installedRegionFor(latitude: Double, longitude: Double): String? =
        withContext(Dispatchers.IO) {
            terminus.renderableRegionPathFor(LatLng(latitude, longitude), requireCovering = true)
        }

    override suspend fun installedStreamFor(latitude: Double, longitude: Double): PlacesMapStream? {
        if (!terminus.readsInstalledInPlace) return null
        val handle = terminus.installedStream(LatLng(latitude, longitude), requireCovering = true) ?: return null
        return PlacesMapStream(handle.regionId, handle.totalSize, handle.onDevice, handle.readRange)
    }

    override suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream? =
        streamFor(latitude, longitude, prefer = null)

    override suspend fun streamFor(latitude: Double, longitude: Double, prefer: String?): PlacesMapStream? {
        // ⚠ The catalog's stream only: no catalog is "no stream", which the map says (`onlineFailed`), never an
        // installed region standing in for it (found in review). The installed half is [installedStreamFor].
        val handle = terminus.renderableStream(LatLng(latitude, longitude), prefer, installedWithoutCatalog = false)
            ?: return null
        return PlacesMapStream(handle.regionId, handle.totalSize, handle.onDevice, handle.readRange)
    }

    override suspend fun offerFor(latitude: Double, longitude: Double): PlacesMapOffer? {
        val offer = terminus.offerFor(LatLng(latitude, longitude)) ?: return null
        if (offer.installed || offer.byteSize <= 0) return null
        return PlacesMapOffer(offer.regionId, offer.name, offer.byteSize)
    }

    override suspend fun anchorFor(points: List<Pair<Double, Double>>): PlacesMapAnchor? =
        terminus.anchorFor(points.map { LatLng(it.first, it.second) })
            ?.let { found -> PlacesMapAnchor(found.at?.let { it.latitude to it.longitude }, found.regionId) }

    override suspend fun download(regionId: String, onBytes: (Long) -> Unit): Boolean = coroutineScope {
        val ticks = launch { terminus.downloadProgress(regionId).collect { onBytes(it) } }
        try {
            terminus.download(regionId)
        } finally {
            ticks.cancel()
        }
    }
}
