package app.tenshu.photos.di

import app.tenshu.mapregion.app.LatLng
import app.tenshu.mapregion.app.RegionTerminus
import app.tenshu.photos.data.PhotosRepository
import app.tenshu.photos.ui.screens.places.placesMapPhotos
import app.tenshu.photos.ui.screens.places.placesMapPoints
import app.tenshu.photos.ui.setup.PlacesRegions
import app.tenshu.photos.ui.setup.PlacesSetupSource
import app.tenshu.photos.ui.setup.SetupSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToLong

/**
 * The *Places* page's regions over the shared region terminus (`photos-feature-onboarding.md` OB-D8).
 *
 * ⚠⚠ **Worked out on this device.** The library's coordinates are read here and matched against the
 * catalog's coverage boxes in memory; nothing about where the photos were taken leaves the device. Only
 * the download, once the user chose it, tells the tile host which regions were fetched (T-MR-03's
 * region-level pattern).
 *
 * The library is read once per run and pairing (the cost `photos-places-map.md` PM-D8 accepts for the map), and only
 * a library with located photos is kept: a first run whose library is still arriving reads again.
 */
internal class TerminusPlacesSetup(
    private val terminus: RegionTerminus,
    private val repository: () -> PhotosRepository?,
) : PlacesSetupSource {

    @kotlin.concurrent.Volatile
    private var points: List<LatLng>? = null

    override fun forget() {
        points = null
    }

    override suspend fun regions(): PlacesRegions {
        val located = points ?: readPoints()?.also { if (it.isNotEmpty()) points = it }
        if (located.isNullOrEmpty()) return PlacesRegions(emptyList(), ready = false)
        val offers = terminus.offersForRoute(located)
        // ⚠ Unknown install state offers nothing rather than a download that may already have happened.
        val missing = terminus.missingForRoute(located)?.toSet() ?: return PlacesRegions(emptyList(), ready = false)
        val toDownload = offers.filter { it.regionId in missing && it.byteSize > 0 }
            .map { SetupSheet.MapRegion(it.regionId, it.name, it.byteSize) }
        return PlacesRegions(toDownload, ready = offers.isNotEmpty() && missing.isEmpty())
    }

    override suspend fun download(regionId: String, allowsCellular: Boolean, onBytes: (Long) -> Unit): Boolean = coroutineScope {
        val ticks = launch { terminus.downloadProgress(regionId).collect { onBytes(it) } }
        try {
            terminus.download(regionId, allowMetered = allowsCellular)
        } finally {
            ticks.cancel()
        }
    }

    /** Every located photo, one point per ~1 km cell: the coverage boxes are regions, not streets. */
    private suspend fun readPoints(): List<LatLng>? {
        val repo = repository() ?: return null
        val library = withTimeoutOrNull(LIBRARY_READ_MS) { withContext(Dispatchers.IO) { repo.allMediaRead() } } ?: return null
        return placesMapPoints(placesMapPhotos(library))
            .distinctBy { (it.latE7 / CELL_E7) to (it.lngE7 / CELL_E7) }
            .map { LatLng(it.latE7 / E7, it.lngE7 / E7) }
    }

    private companion object {
        const val E7 = 10_000_000.0
        val CELL_E7 = (0.01 * E7).roundToLong()
        const val LIBRARY_READ_MS = 60_000L
    }
}
