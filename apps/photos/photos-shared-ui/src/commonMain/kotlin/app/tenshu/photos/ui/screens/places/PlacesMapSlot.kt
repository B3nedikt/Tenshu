package app.tenshu.photos.ui.screens.places

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.ImageBitmap

/**
 * The one circle on the places map (`photos-places-map.md` PM-D6): where the current photograph was
 * taken, and its thumbnail once loaded.
 *
 * @param thumbnail `null` while it loads, or when it never arrives; the circle is drawn either way.
 */
@Immutable
data class PlacesMapCircle(
    val latE7: Long,
    val lngE7: Long,
    val thumbnail: ImageBitmap? = null,
)

/**
 * Where the places map's tiles come from (`photos-places-map.md` §5, PM-3): Control's installed regions,
 * and its region stream once the user has moved the map. Bound on desktop and Android over the shared
 * region terminus; absent in tests, where the map draws without it.
 *
 * ⚠⚠ The two halves are not interchangeable. [installedRegionFor] reads only what is already on this
 * device and may serve the opening camera. [streamFor] reaches the tile host through Control and may be
 * asked only after a user gesture, with the centre of the view the user moved to.
 */
interface PlacesMapTiles {
    /** The staged `.pmtiles` path of an installed region covering the point, or null. Never streams. */
    suspend fun installedRegionFor(latitude: Double, longitude: Double): String?

    /**
     * An installed region covering the point, **read in place** through Control rather than staged
     * (`maps-region-delivery.md` §7.2, the desktop), or null. Asked only where [installedRegionFor] had
     * nothing. ⚠⚠ Installed data like [installedRegionFor]: its reads never reach the tile host, so it may
     * serve the opening camera. Never [streamFor]'s stream.
     */
    suspend fun installedStreamFor(latitude: Double, longitude: Double): PlacesMapStream? = null

    /** Control's stream for the catalog region covering the point, or null. ⚠⚠ After a gesture only. */
    suspend fun streamFor(latitude: Double, longitude: Double): PlacesMapStream?

    /**
     * [streamFor], streaming [prefer] ([PlacesMapAnchor.regionId]) where that region holds the point: the
     * whole-world region for a library no one region holds, so the first stream an opening gets draws all of it
     * (a map draws one archive at a time; a later move off a regional stream asks again, `photos-places-map.md` §6.7).
     */
    suspend fun streamFor(latitude: Double, longitude: Double, prefer: String?): PlacesMapStream? =
        streamFor(latitude, longitude)

    /**
     * The catalog region covering the point, for the blank map's *Download* offer (OB-D8), or null.
     * ⚠ A catalog read and a local match: nothing about the point leaves the device.
     */
    suspend fun offerFor(latitude: Double, longitude: Double): PlacesMapOffer? = null

    /**
     * The library point a catalog region covers, in the region that covers most of the library (an
     * installed one first). The map looks up its region, its offer and its opening stream there.
     * ⚠ Null is **unknown** (no catalog, or none bound), never "nothing covers": that is
     * [PlacesMapAnchor.at] null. A catalog read and a local match only.
     */
    suspend fun anchorFor(points: List<Pair<Double, Double>>): PlacesMapAnchor? = null

    /** Downloads [regionId] into Control on Wi-Fi, reporting bytes written; `true` once installed. */
    suspend fun download(regionId: String, onBytes: (Long) -> Unit): Boolean = false
}

/**
 * Where the map anchors: [at] as `latitude to longitude`, null when no catalog region covers any photo.
 * [regionId] is the region to stream: one that holds every photo, else the whole-world region where the
 * catalog has it (`maps-region-delivery.md` §6.1); null where unknown.
 */
data class PlacesMapAnchor(val at: Pair<Double, Double>?, val regionId: String? = null)

/** The region a blank map offers to download. */
data class PlacesMapOffer(val regionId: String, val name: String, val byteSize: Long)

/**
 * The map-online switch, read where the map draws (OB-D8); null where none is bound, and then the
 * opening is never streamed.
 */
val LocalPlacesMapOnline = staticCompositionLocalOf<app.tenshu.photos.settings.PlacesMapOnlineSettings?> { null }

/**
 * A lazy region stream, its reads riding Control's `streamRegionRange`. Neutral: no `:ui-map` type.
 * [onDevice]: the region is downloaded to this device, so its reads reach no tile host.
 */
class PlacesMapStream(
    val regionId: String,
    val totalSize: Long,
    val onDevice: Boolean = false,
    val readRange: suspend (offset: Long, length: Int) -> ByteArray?,
)

/** The map's tile sources: [PlacesMapTiles] where bound, else null and the map shows what it can. */
val LocalPlacesMapTiles = staticCompositionLocalOf<PlacesMapTiles?> { null }

/**
 * The map beside (desktop) or above (phone) the places list: the `:ui-map` photo scene (PM-1). The
 * list never needs the map: where it cannot draw, the list still works.
 *
 * ⚠⚠ **The contract, and it binds whatever is drawn here** (`photos-places-map.md` PM-D5, §5):
 *  1. **The camera never moves on its own.** A new [current] moves the circle, and only the circle.
 *     Nothing here may pan, zoom, fit or animate a camera because [current] (or [points]) changed:
 *     a camera that follows the list fetches tiles along the library's whole history and tells the
 *     tile host where the user's photographs were taken. When [current] is outside the visible area
 *     the circle sits at the map's edge pointing at it; a tap on that may pan, because the user chose.
 *  2. **The opening camera comes from installed data only** and is never streamed, unless the user
 *     turned the map online (OB-D8, threat model T-MR-03's consented library-extent case). Otherwise a
 *     stream attaches only after a user gesture, where the installed data has nothing (§5, PM-3).
 *     Outside an installed region the map is blank, says so, and offers both choices in place.
 *  3. **The list follows the map, never the reverse** (PM-D7): [onVisibleArea] reports where the user
 *     moved it. Nothing done with that report may reach [points] or [opening].
 *  4. **MapLibre only** (§2): never the Apple Maps election, never `appleMapsDrawHere()`. Apple Maps
 *     draws the places map only as [PlacesAppleMap], behind its own switch (`photos-feature-onboarding.md`
 *     §21), and then this scene is not composed at all.
 *  5. Changing any of these needs a threat-model amendment (House Rule 2), not a PR to this file.
 *
 * @param points every photograph with a location, the heat map's input (PM-D6). Drawn where it is,
 *   never used to choose a camera.
 * @param current the circle, or `null` when the list has no photographs.
 * @param opening the opening generation: a new value reopens the map at the library's extent (*Show all*).
 * @param onVisibleArea where the user moved the map, once the move settles; never before one.
 */
@Composable
fun PlacesMap(
    points: List<PhotoMapPoint>,
    current: PlacesMapCircle?,
    opening: Int,
    onVisibleArea: (PlacesMapArea) -> Unit,
    modifier: Modifier = Modifier,
) {
    PlacesMapScene(points, current, opening, onVisibleArea, LocalPlacesMapTiles.current, modifier, LocalPlacesMapOnline.current)
}

/**
 * Photos' places map drawn by **Apple Maps** (`photos-feature-onboarding.md` §21, AP-2): macOS draws it
 * over a live `MKMapView`; Android never does (AP-D2), and nothing calls it there.
 *
 * ⚠⚠ Composed only while the places map's *Apple Maps* switch ([app.tenshu.photos.settings.PlacesAppleMapsSettings])
 * is on, and [enabled] is that switch as stored now: creating the map is what sends the areas the user
 * looks at to Apple (threat model T-MR-05). With it off the places map is [PlacesMap], on Tenshu's tiles.
 * ⚠⚠ The camera fits the library only for a new [opening] (PM-D5); [onVisibleArea] reports only the
 * user's own moves (PM-D7).
 *
 * @param photos every located photo, one pin each ([PlacesMapUiState.mapPhotos]).
 * @param onOpen a photo clicked on the map.
 */
@Composable
internal expect fun PlacesAppleMap(
    enabled: Boolean,
    photos: List<app.tenshu.photos.model.Photo>,
    current: app.tenshu.photos.model.Photo?,
    opening: Int,
    onVisibleArea: (PlacesMapArea) -> Unit,
    onOpen: (app.tenshu.photos.model.Photo) -> Unit,
    loadPreview: app.tenshu.photos.ui.components.PreviewLoader,
    modifier: Modifier,
)

/**
 * What [PlacesMapScreen] draws in the map's place where Apple Maps may draw it (§21, AP-2): `null` for
 * Tenshu's own map (the switch unbound or off), Apple Maps while [settings] is on, and an empty box until
 * the switch has answered, so neither map is made for a switch not yet read.
 */
@Composable
fun rememberPlacesNativeMap(
    settings: app.tenshu.photos.settings.PlacesAppleMapsSettings?,
    state: PlacesMapUiState,
    onVisibleArea: (PlacesMapArea) -> Unit,
    onOpen: (app.tenshu.photos.model.Photo) -> Unit,
    loadPreview: app.tenshu.photos.ui.components.PreviewLoader,
): (@Composable (Modifier) -> Unit)? {
    val on by androidx.compose.runtime.produceState<Boolean?>(if (settings == null) false else null, settings) {
        settings?.observe()?.collect { value = it }
    }
    return when (on) {
        null -> { m -> androidx.compose.foundation.layout.Box(m) }
        true -> { m ->
            PlacesAppleMap(
                enabled = on == true,
                photos = state.mapPhotos,
                current = state.current,
                opening = state.opening,
                onVisibleArea = onVisibleArea,
                onOpen = onOpen,
                loadPreview = loadPreview,
                modifier = m.testTag(PLACES_APPLE_MAP_TAG),
            )
        }
        false -> null
    }
}

/** On the Apple Maps view only, so a test can tell it from the waiting box (`PlacesNativeMapTest`). */
const val PLACES_APPLE_MAP_TAG = "places_apple_map"
