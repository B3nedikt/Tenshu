package app.tenshu.photos.ui.screens.places

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import app.tenshu.photos.settings.PlacesMapOnlineSettings
import app.tenshu.photos.ui.setup.SetupSheet
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import app.tenshu.photos.shared.resources.Res
import app.tenshu.photos.shared.resources.photos_places_download_failed
import app.tenshu.photos.shared.resources.photos_places_download_region
import app.tenshu.photos.shared.resources.photos_places_downloading
import app.tenshu.photos.shared.resources.photos_places_load_online
import app.tenshu.photos.shared.resources.photos_places_online_failed
import app.tenshu.diagnostics.Diagnostics
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.tenshu.ui.map.BasemapChrome
import app.tenshu.ui.map.BasemapCoord
import app.tenshu.ui.map.MapLoading
import app.tenshu.ui.map.PhotoMapStreamProvider
import app.tenshu.ui.map.PhotoPlacesBasemap
import app.tenshu.ui.map.RegionStreamSource
import org.tenshu.core.common.util.runCatchingCancellable

/**
 * The `:ui-map` photo scene (PM-1) over Control's installed regions, with the list following the map
 * (PM-3): the same code on the desktop and on Android phones (PM-4), where the scene's own actuals
 * differ only in the engine they draw with.
 *
 * ⚠⚠ §5, held here as well as in the scene:
 *  - The opening region is looked up at the library's **anchor** ([PlacesMapTiles.anchorFor]: a photo in
 *    the catalog region covering most of the library), else the centre of its extent, among the regions
 *    already on this device ([PlacesMapTiles.installedRegionFor]): nothing leaves the device for it.
 *  - The stream provider is handed to the scene, which asks it only after the user has moved the map,
 *    or for the opening view once the user turned the map online ([PlacesMapOnlineSettings], OB-D8).
 *    It is never called from here.
 *  - Over a blank map, the two choices the setup sheet's *Places* page offers: download the region that
 *    covers the library, or turn the map online. They write what the sheet writes.
 *  - The map is composed only once the region lookup has answered, so it opens once, on the archive
 *    it will keep until the user moves it.
 */
@Composable
internal fun PlacesMapScene(
    points: List<PhotoMapPoint>,
    current: PlacesMapCircle?,
    opening: Int,
    onVisibleArea: (PlacesMapArea) -> Unit,
    tiles: PlacesMapTiles?,
    modifier: Modifier,
    online: PlacesMapOnlineSettings? = null,
) {
    val coords = remember(points) { points.map { BasemapCoord(it.latE7 / E7, it.lngE7 / E7) } }
    val lookup = rememberPlacesLookup(coords, opening, tiles)
    val regionPath = lookup.regionPath
    // The installed region read in place (the desktop, `maps-region-delivery.md` §7.2): installed data like
    // [regionPath], so it may open the map. ⚠ Its reads are logged, never shown as the online map failing.
    val installedHandle = lookup.installed
    val installedRegion = remember(installedHandle) {
        installedHandle?.let { handle ->
            // ⚠⚠ Its own id: the engine keys a source's URL on id and size, and a stream of the same region would
            // otherwise take over this URL's reads, which may reach the tile host (found in review).
            RegionStreamSource("installed:${handle.regionId}", handle.totalSize) { offset, length ->
                val bytes = runCatchingCancellable { handle.readRange(offset, length) }
                if (bytes.getOrNull() == null) {
                    Diagnostics.w(DIAGNOSTICS_TAG, "an installed region range read gave no bytes", code = "places_installed_read_failed")
                }
                bytes.getOrThrow()
            }
        }
    }
    val offer = lookup.offer
    val anchor = lookup.anchor
    val covered = lookup.covered
    val anchorRegion = lookup.anchorRegion

    // ⚠⚠ The stored switch before the map opens: opening on the default and then reopening streamed
    // would draw a blank map first. Unreadable is off (absence is no).
    var openOnline by remember(online) { mutableStateOf(false) }
    var switchKnown by remember(online) { mutableStateOf(online == null) }
    LaunchedEffect(online) {
        if (online == null) return@LaunchedEffect
        openOnline = runCatchingCancellable { online.readOrNull() }.getOrNull() ?: false
        switchKnown = true
        online.observe().drop(1).collect { openOnline = it }
    }

    if (coords.isEmpty() || !lookup.done || !switchKnown) {
        // Before the library is read, or while the region is looked up: no map yet, so none to reopen.
        // ⚠ Said, not an empty square: on a PC this and the engine's start can take seconds (§6.1b).
        Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerLow).testTag(PLACES_MAP_PENDING_TAG)) {
            if (coords.isNotEmpty()) MapLoading()
        }
        return
    }

    val report by rememberUpdatedState(onVisibleArea)
    // ⚠⚠ Whether the online map failed: the switch would not save, or Control gave no stream or no bytes for
    // it. Without this the button "did nothing" (found on Windows, 2026-12-24): the map stayed blank and said
    // nothing. A failure keeps the button, which tries again.
    var onlineFailed by remember(online) { mutableStateOf(false) }
    var onlineTries by remember(online) { mutableIntStateOf(0) }
    // Only an online map's failure is said: a stream asked after a gesture with the switch off is §5's quiet path.
    val onlineNow by rememberUpdatedState(openOnline)
    val stream = remember(tiles, anchorRegion) {
        tiles?.let { t -> placesMapStream(t, anchorRegion) { if (onlineNow) onlineFailed = true } }
    }
    val circle = current?.let { BasemapCoord(it.latE7 / E7, it.lngE7 / E7) }
    // Whether streamed tiles draw: the words below say no region is installed, which then reads as if
    // nothing will show over a map that is showing it.
    var streaming by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var downloaded by remember(offer) { mutableStateOf<Long?>(null) }
    var downloadFailed by remember(offer) { mutableStateOf(false) }
    PhotoPlacesBasemap(
        points = coords,
        current = circle,
        currentThumbnail = current?.thumbnail,
        modifier = modifier,
        regionBundlePath = regionPath,
        installedRegion = installedRegion,
        // A retry of the online map reopens it: the switch is already on, so nothing else would.
        opening = opening + onlineTries,
        onVisibleArea = { a ->
            report(PlacesMapArea.ofDegrees(a.south, a.west, a.north, a.east))
        },
        onUserTouch = { lookup.hold() },
        streamAfterGesture = stream,
        onStreaming = { streaming = it },
        openOnline = openOnline,
        openOnlineAt = anchor,
    ) {
        BasemapChrome(showPin = false)
        if (showsNoRegionWords(hasTiles = tiles != null, installed = regionPath != null || installedHandle != null, streaming = streaming)) {
            // ⚠ Honest: there is no world overview to open on (§2), and the opening is never streamed.
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.align(Alignment.TopCenter).padding(16.dp),
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    val here = offer
                    // ⚠ No region covers any photo: there is nothing to download or stream, so neither is
                    // offered, and the words do not send the user to Control for a region that does not exist.
                    val nowhere = covered == false
                    val offersOnline = online != null && (!openOnline || onlineFailed) && !nowhere
                    Text(
                        when {
                            nowhere -> PlacesMapCopy.NO_REGION_ANYWHERE
                            here != null || offersOnline -> PlacesMapCopy.NO_REGION_HERE
                            else -> PlacesMapCopy.NO_REGION
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag(PLACES_MAP_NO_REGION_TAG),
                    )
                    val progress = downloaded
                    when {
                        here != null && progress != null -> Text(
                            stringResource(
                                Res.string.photos_places_downloading,
                                here.name,
                                (progress / 1_000_000L).toInt().coerceAtMost(SetupSheet.megabytes(here.byteSize).toInt()),
                                SetupSheet.megabytes(here.byteSize).toInt(),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp).testTag(PLACES_MAP_DOWNLOADING_TAG),
                        )
                        here != null && tiles != null -> TextButton(
                            onClick = {
                                downloaded = 0L
                                downloadFailed = false
                                scope.launch {
                                    val landed = runCatchingCancellable { tiles.download(here.regionId) { downloaded = it } }.getOrDefault(false)
                                    downloaded = null
                                    if (landed) lookup.again() else downloadFailed = true
                                }
                            },
                            modifier = Modifier.testTag(PLACES_MAP_DOWNLOAD_TAG),
                        ) {
                            Text(stringResource(Res.string.photos_places_download_region, here.name, SetupSheet.megabytes(here.byteSize).toInt()))
                        }
                    }
                    if (downloadFailed) {
                        Text(
                            stringResource(Res.string.photos_places_download_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (onlineFailed) {
                        Text(
                            stringResource(Res.string.photos_places_online_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 4.dp).testTag(PLACES_MAP_ONLINE_FAILED_TAG),
                        )
                    }
                    if (offersOnline && online != null) {
                        // ⚠ The user's yes, written where the sheet writes it; the map then reopens streamed.
                        // ⚠⚠ Opened from the write's own answer, never only from the switch's stream: an
                        // observer that misses the change (two observers of one chain share a stream id,
                        // `tech-debt.md`) left the button doing nothing.
                        TextButton(
                            onClick = {
                                scope.launch {
                                    val wasOn = openOnline
                                    onlineFailed = false
                                    if (runCatchingCancellable { online.set(true) }.getOrDefault(false)) {
                                        Diagnostics.i(DIAGNOSTICS_TAG, "map turned online", code = "places_online_on")
                                        openOnline = true
                                        if (wasOn) onlineTries++
                                    } else {
                                        Diagnostics.w(DIAGNOSTICS_TAG, "the online switch was not saved", code = "places_online_not_saved")
                                        onlineFailed = true
                                    }
                                }
                            },
                            modifier = Modifier.testTag(PLACES_MAP_ONLINE_TAG),
                        ) {
                            Text(stringResource(Res.string.photos_places_load_online))
                        }
                    }
                }
            }
        }
    }
}

/**
 * The map's stream provider over [tiles], streaming [anchorRegion] ([PlacesMapAnchor.regionId]) where it
 * holds the point the map asks at: the whole-world region for a library no one region holds.
 * [onFailed] hears Control giving no stream, or a range read giving no bytes; both are also logged.
 */
internal fun placesMapStream(
    tiles: PlacesMapTiles,
    anchorRegion: String?,
    onFailed: () -> Unit = {},
): PhotoMapStreamProvider =
    PhotoMapStreamProvider { at ->
        val found = runCatchingCancellable { tiles.streamFor(at.latitude, at.longitude, anchorRegion) }
        val handle = found.getOrNull()
        if (handle == null) {
            onFailed()
            Diagnostics.w(DIAGNOSTICS_TAG, "no region stream from Control", code = if (found.isFailure) "places_stream_threw" else "places_stream_none")
            found.getOrThrow()
            return@PhotoMapStreamProvider null
        }
        RegionStreamSource(handle.regionId, handle.totalSize, handle.onDevice) { offset, length ->
            val bytes = runCatchingCancellable { handle.readRange(offset, length) }
            if (bytes.getOrNull() == null) {
                onFailed()
                Diagnostics.w(DIAGNOSTICS_TAG, "a region range read gave no bytes", code = "places_stream_read_failed")
            }
            bytes.getOrThrow()
        }
    }

/**
 * Whether the map says no region is downloaded: there is a way to read tiles, none installed for the
 * library, and no stream drawing. ⚠⚠ Never over streamed tiles: it then reads as if nothing will show.
 */
internal fun showsNoRegionWords(hasTiles: Boolean, installed: Boolean, streaming: Boolean): Boolean =
    hasTiles && !installed && !streaming

/**
 * What the map opens on: the region that draws the library, or the one offered where none is installed.
 *
 * ⚠⚠ [hold] keeps it until the next opening. A grown library would be looked up again otherwise, which
 * takes the map away and gives back the opening camera, from under a user who has moved it (PM-D5).
 */
@Stable
internal class PlacesLookup {
    var done by mutableStateOf(false)
    var regionPath by mutableStateOf<String?>(null)

    /** An installed region read in place, where none was staged ([PlacesMapTiles.installedStreamFor]). */
    var installed by mutableStateOf<PlacesMapStream?>(null)
    var offer by mutableStateOf<PlacesMapOffer?>(null)

    /**
     * ⚠⚠ Where the map looks for its region: a photo inside the catalog region covering most of the
     * library, not the extent's centre. A library in Bavaria, Valencia and the Algarve has its centre near
     * the Pyrenees, where no region is: it found nothing to draw, stream or offer (found on a phone).
     */
    var anchor by mutableStateOf<BasemapCoord?>(null)

    /**
     * ⚠⚠ The region the anchor chose to stream ([PlacesMapAnchor.regionId]). A map draws one archive at a
     * time, so the region under the anchor alone would leave the rest of a wider library blank until the
     * user moved off it (`photos-places-map.md` §6.7). ⚠ Known before the map is composed ([done] waits for it),
     * so the first gesture never asks without it.
     */
    var anchorRegion by mutableStateOf<String?>(null)

    /** Whether a catalog region covers any photo at all; null while unknown (a failed read too). */
    var covered by mutableStateOf<Boolean?>(null)

    var hold: () -> Unit = {}
        internal set

    /** A download from the blank map looks again once it lands. */
    var again: () -> Unit = {}
        internal set
}

@Composable
internal fun rememberPlacesLookup(coords: List<BasemapCoord>, opening: Int, tiles: PlacesMapTiles?): PlacesLookup {
    // ⚠ All saved, [found] too: a grown library has another anchor, and the map is keyed on it. Coming back
    // from the viewer restores the user's camera only under the key it was saved with.
    val now = remember(coords) { extentCentre(coords) }
    var held by rememberSaveable(opening) { mutableStateOf(false) }
    var openedOn by rememberSaveable(opening, stateSaver = CoordSaver) { mutableStateOf(now) }
    var found by rememberSaveable(opening, stateSaver = FoundSaver) { mutableStateOf<PlacesFound?>(null) }
    val extent = if (held) openedOn else now
    SideEffect { if (!held) openedOn = now }

    var lookups by remember { mutableIntStateOf(0) }
    val lookup = remember(tiles, extent) { PlacesLookup().apply { done = tiles == null } }
    SideEffect {
        lookup.hold = { held = true }
        lookup.again = { lookups++ }
    }
    LaunchedEffect(tiles, extent, lookups) {
        if (tiles == null || extent == null) {
            lookup.done = true
            return@LaunchedEffect
        }
        val here = found?.takeIf { held }
            ?: runCatchingCancellable { tiles.anchorFor(coords.map { it.latitude to it.longitude }) }.getOrNull()
                ?.let { answer -> PlacesFound(answer.at?.let { BasemapCoord(it.first, it.second) }, answer.regionId) }
        found = here
        lookup.anchor = here?.at
        lookup.anchorRegion = here?.regionId
        lookup.covered = here?.let { it.at != null }
        val lookAt = here?.at ?: extent
        lookup.regionPath = runCatchingCancellable { tiles.installedRegionFor(lookAt.latitude, lookAt.longitude) }.getOrNull()
        lookup.installed = if (lookup.regionPath == null) {
            runCatchingCancellable { tiles.installedStreamFor(lookAt.latitude, lookAt.longitude) }.getOrNull()
        } else {
            null
        }
        lookup.done = true
        lookup.offer = if (lookup.regionPath == null && lookup.installed == null) {
            runCatchingCancellable { tiles.offerFor(lookAt.latitude, lookAt.longitude) }.getOrNull()
        } else {
            null
        }
    }
    return lookup
}

/**
 * The region lookup's answer: [at] a photo a region covers, or null where none covers any, and
 * [regionId] the region to stream.
 */
private class PlacesFound(val at: BasemapCoord?, val regionId: String? = null)

private val FoundSaver = listSaver<PlacesFound?, String>(
    save = { f ->
        if (f == null) emptyList() else listOf(f.regionId.orEmpty()) + (f.at?.let { listOf(it.latitude.toString(), it.longitude.toString()) } ?: emptyList())
    },
    restore = {
        if (it.isEmpty()) null
        else PlacesFound(if (it.size == 3) BasemapCoord(it[1].toDouble(), it[2].toDouble()) else null, it[0].ifEmpty { null })
    },
)

private val CoordSaver = listSaver<BasemapCoord?, Double>(
    save = { c -> if (c == null) emptyList() else listOf(c.latitude, c.longitude) },
    restore = { if (it.isEmpty()) null else BasemapCoord(it[0], it[1]) },
)

/** The centre of [coords]' bounding box, or null for none. */
private fun extentCentre(coords: List<BasemapCoord>): BasemapCoord? {
    if (coords.isEmpty()) return null
    return BasemapCoord(
        (coords.minOf { it.latitude } + coords.maxOf { it.latitude }) / 2.0,
        (coords.minOf { it.longitude } + coords.maxOf { it.longitude }) / 2.0,
    )
}

private const val E7 = 10_000_000.0

const val PLACES_MAP_PENDING_TAG = "placesMapPending"
const val PLACES_MAP_NO_REGION_TAG = "placesMapNoRegion"
const val PLACES_MAP_DOWNLOAD_TAG = "placesMapDownload"
const val PLACES_MAP_DOWNLOADING_TAG = "placesMapDownloading"
const val PLACES_MAP_ONLINE_TAG = "placesMapOnline"
const val PLACES_MAP_ONLINE_FAILED_TAG = "placesMapOnlineFailed"

/** The places map's lines in the app's diagnostics log; never a coordinate or a region id. */
private const val DIAGNOSTICS_TAG = "placesmap"
