package app.tenshu.photos.ui.screens.places

import app.tenshu.photos.model.Photo
import app.tenshu.photos.model.groupIntoDays
import app.tenshu.photos.ui.screens.collections.photoCount

/**
 * The places map's pure rules (`photos-places-map.md` §4, PM-2): which photographs the screen
 * shows, how its list is grouped, and which photograph is the *current* one for a scroll position.
 *
 * ⚠ Compose-free, like `groupIntoDays`: each rule is arithmetic over a library already read, so it
 * is tested without a renderer and is there for a phone layout (PM-4) or an iOS shell to reuse.
 */

/**
 * One point of the heat map: where one photograph was taken, in E7 degrees (PM-D6).
 *
 * ⚠ Only a coordinate. The heat map draws where, not what: no path, no time, nothing a map
 * renderer could log that says more than the point itself.
 */
data class PhotoMapPoint(val latE7: Long, val lngE7: Long)

/**
 * The part of the map the user has on screen (PM-D7), in E7 degrees: the list shows the photographs
 * inside it. A rectangle in latitude; in longitude the span **from [westE7] eastwards to [eastE7]**.
 *
 * ⚠⚠ Across the antimeridian [westE7] is greater than [eastE7] (a view over Fiji is west 175°, east
 * -175°). [contains] handles that; a plain range test would hand back the rest of the world instead.
 *
 * ⚠ Only ever the map's report of where the user moved it. Nothing derived from it may move the map
 * (PM-D5): the list follows the camera, the camera never follows the list.
 */
data class PlacesMapArea(val southE7: Long, val westE7: Long, val northE7: Long, val eastE7: Long) {
    fun contains(latE7: Long, lngE7: Long): Boolean {
        if (latE7 < southE7 || latE7 > northE7) return false
        return if (westE7 <= eastE7) lngE7 in westE7..eastE7 else lngE7 >= westE7 || lngE7 <= eastE7
    }

    companion object {
        /** From degrees, as the map reports them. */
        fun ofDegrees(south: Double, west: Double, north: Double, east: Double): PlacesMapArea =
            PlacesMapArea(south.toE7(), west.toE7(), north.toE7(), east.toE7())

        private fun Double.toE7(): Long = kotlin.math.round(this * 1e7).toLong()
    }
}

/**
 * The photographs inside [area], in [photos]' order: the list that follows the map (PM-D7). A `null`
 * area is *Show all*: every photograph.
 *
 * ⚠ A photograph without both halves of a coordinate is never inside an area: [placesMapPhotos]
 * already dropped it, and this holds the rule again for a caller that did not.
 */
fun placesInArea(photos: List<Photo>, area: PlacesMapArea?): List<Photo> {
    if (area == null) return photos
    return photos.filter { photo ->
        val lat = photo.latE7
        val lng = photo.lngE7
        lat != null && lng != null && area.contains(lat, lng)
    }
}

/** One row of the places list: a day's header, or a photograph under it. */
sealed interface PlacesMapItem {
    /** Local midnight of the day ([dayStartMs]) and how many photographs with a location it holds. */
    data class DayHeader(val dayStartMs: Long, val count: Int) : PlacesMapItem

    data class Tile(val photo: Photo) : PlacesMapItem
}

/**
 * The photographs and videos this screen is about: **whatever carries a coordinate**, newest first.
 *
 * ⚠⚠ A photo with no coordinate is never on this screen (PM-D7). Most photos have none
 * (`Photo.latE7`'s KDoc), and a list of them beside a map would be a list the map cannot answer
 * for: the circle would have nowhere to go. A coordinate is BOTH halves; one half is no coordinate.
 *
 * Videos too (PM-D8): a video's coordinate is read from its own metadata at upload (`©xyz`, or an
 * iPhone's QuickTime location key), and its circle is drawn as a photograph's is, from its poster
 * thumbnail. ⚠ Only videos uploaded since that reader exists have one: the value is read from the
 * uploaded bytes, which are not kept, so there is no backfill (`photos-app.md` §17.4).
 *
 * ⚠ Sorted here rather than trusted: the list's order is what [currentPhotoAt] reads, and "newest
 * first" is the order every other Photos list keeps. Stable, so a tie keeps the read's order.
 */
fun placesMapPhotos(library: List<Photo>): List<Photo> =
    library
        .filter { it.latE7 != null && it.lngE7 != null }
        .sortedByDescending { it.capturedAtMs }

/** The heat map's points for [photos] (PM-D6): one per photograph, the photographs' own order. */
fun placesMapPoints(photos: List<Photo>): List<PhotoMapPoint> =
    photos.mapNotNull { photo ->
        val lat = photo.latE7 ?: return@mapNotNull null
        val lng = photo.lngE7 ?: return@mapNotNull null
        PhotoMapPoint(lat, lng)
    }

/**
 * The list, grouped **by day**, newest first: a header per day, then its photographs.
 *
 * ⚠ By day, not by place (`photos-places-map.md` §4.1): a place needs Timeline's `Place` rows, which a
 * Photos-only user does not have (§2), and a day is what Google's sheet groups by. Read as a trip, a
 * day spent in two towns is one header with the circle moving between them under it.
 *
 * ⚠ [dayStartOf] is injected (the shells pass `PhotoDates::dayStart`): which day an instant falls in
 * is a timezone question, answered by the shell, as `groupIntoDays` asks it.
 */
fun placesMapItems(photos: List<Photo>, dayStartOf: (Long) -> Long): List<PlacesMapItem> =
    photos.groupIntoDays(dayStartOf).flatMap { day ->
        listOf<PlacesMapItem>(PlacesMapItem.DayHeader(day.dayStartMs, day.photos.size)) +
            day.photos.map { PlacesMapItem.Tile(it) }
    }

/**
 * The **current photograph** for a list scrolled so that [firstVisibleIndex] is its first visible
 * row (PM-D5): the photograph the circle sits on.
 *
 * - On a photograph's row, that photograph: the top-left tile of the top visible row.
 * - On a day's header, the first photograph under it: the header names the day the circle is in.
 * - Past the end (an index a shrinking list has not caught up with), the last photograph.
 * - `null` only for a list with no photographs.
 *
 * ⚠ The index is the flat one a lazy list or grid reports, headers included: [items] is the exact
 * sequence the screen lays out, so the two cannot disagree.
 */
fun currentPhotoAt(items: List<PlacesMapItem>, firstVisibleIndex: Int): Photo? {
    if (items.isEmpty()) return null
    val from = firstVisibleIndex.coerceIn(0, items.size)
    for (i in from until items.size) {
        (items[i] as? PlacesMapItem.Tile)?.let { return it.photo }
    }
    for (i in from - 1 downTo 0) {
        (items[i] as? PlacesMapItem.Tile)?.let { return it.photo }
    }
    return null
}

/**
 * The day header [current] sits under in [items], as `dayStartMs`: what the phone sheet's header shows
 * while the list scrolls (PM-D4, as Google's sheet does). Null with no current photograph, or one not in
 * [items].
 */
fun currentDayAt(items: List<PlacesMapItem>, current: Photo?): Long? {
    if (current == null) return null
    var day: Long? = null
    for (item in items) {
        when (item) {
            is PlacesMapItem.DayHeader -> day = item.dayStartMs
            is PlacesMapItem.Tile -> if (item.photo.path == current.path) return day
        }
    }
    return null
}

/** Where the places list sits (PM-D4): beside the map, or in a sheet under it. */
enum class PlacesMapLayout { SIDE_BY_SIDE, MAP_OVER_SHEET }

/**
 * The layout for a screen [widthDp] wide. Under [PHONE_WIDTH_DP] (Material's compact width, a phone held
 * upright) the map takes the top and the list a sheet under it, Google's layout; wider, a phone on its
 * side, a tablet or a desktop window, they sit side by side. ⚠ By width, not by platform: a narrow
 * desktop window gets the sheet, and a tablet the desktop's layout.
 */
fun placesMapLayoutFor(widthDp: Float): PlacesMapLayout =
    if (widthDp < PHONE_WIDTH_DP) PlacesMapLayout.MAP_OVER_SHEET else PlacesMapLayout.SIDE_BY_SIDE

const val PHONE_WIDTH_DP = 600f

/** How much of the height the phone layout's sheet takes at rest, on every platform (Compose, SwiftUI). */
const val PLACES_SHEET_PEEK_FRACTION = 0.45f

/** What the places screen says. ⚠ No em dashes in user-facing copy. */
object PlacesMapCopy {
    /** The phone sheet's accessibility actions, for a user who cannot drag its handle. */
    const val SHEET_RAISE = "Show more photos"
    const val SHEET_LOWER = "Show more of the map"

    const val TITLE = "Places"

    /** The Collections tile that opens the screen. */
    const val TILE_TITLE = "Map"
    const val TILE_SUBTITLE = "Photos with a location"

    /** ⚠ Says what the screen shows: photos with a location, and only those. */
    fun subtitle(count: Int): String = "${photoCount(count)} with a location"

    const val LOADING = "Reading your library."
    const val FAILED = "Couldn't read your library."

    /** In [EMPTY]'s place while data is still arriving: what is not here yet is not "none". */
    const val SYNCING = "Your library is still syncing.\n" +
        "Photos with a location appear here as they arrive."
    const val EMPTY = "None of your photos has a location yet.\n" +
        "Photos taken with location turned on appear here."

    /** The bar while the list follows the map: how many of the photos with a location are in view. */
    fun inArea(count: Int, of: Int): String = "${photoCount(count)} of $of in this area"

    /** ⚠ An area with nothing in it, never "none of your photos has a location". */
    const val AREA_EMPTY = "No photos in this part of the map.\nMove the map, or show them all."

    /**
     * Over a map with no installed region for the library (§5): the opening is never streamed and no
     * world overview ships, so there is nothing to draw until one is downloaded.
     */
    const val NO_REGION = "No map is downloaded for where these photos were taken. " +
        "Download the region in Control to see them on the map."

    /** No catalog region covers any of these photos: nothing to download, nothing to stream. */
    const val NO_REGION_ANYWHERE = "There is no map yet for where these photos were taken."

    /** The same, over the blank map's own two choices (OB-D8): they say what to do, so this need not. */
    const val NO_REGION_HERE = "No map is downloaded for where these photos were taken."

    /** Back to the whole library (PM-D7). */
    const val SHOW_ALL = "Show all"

    /**
     * In place of the map on iOS while *Apple Maps* is off (`photos-feature-onboarding.md` §21, AP-D5): iOS
     * streams no map, so there is nothing else to draw. ⚠ Says what turning it on discloses (T-MR-05).
     */
    const val APPLE_MAPS_OFF = "Turn on Apple Maps to see these photos on a map. " +
        "Apple then sees which areas you look at on it."

    /** The button under [APPLE_MAPS_OFF]. */
    const val USE_APPLE_MAPS = "Use Apple Maps"
}
