package app.tenshu.macos

import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

/**
 * A live `MKMapView` inside a Compose window: the elected **full-screen** Apple map
 * (`ios-apple-maps-option.md` §8.6), and Photos' places map behind its own *Apple Maps* switch
 * ([createPlaces], `photos-feature-onboarding.md` §21, AP-2). Inline heroes stay on [MacMapSnapshotter].
 *
 * ⚠⚠ **Availability is not permission.** [isAvailable] only checks that the bridge file exists and never
 * loads it. The bridge is loaded by the first [create], and every caller must have gated on the renderer
 * election before that: creating a view is what sends the viewed region to Apple (A35(f), T-MR-05).
 * ⚠ `MapKit.framework` may already be in the process for unrelated reasons, so "MapKit is not loaded" is
 * not a consent signal. The gate is on creating the view.
 *
 * Every call is safe from the AWT event thread and none blocks on AppKit. Every failure is a value:
 * [create] returns null and [status] reports [Status.Failed], so a surface can fall back to its no-map
 * state rather than take the screen down.
 */
object MacLiveMapView {

    enum class Status { Pending, Ready, Failed, Gone }

    /** Set in a release bundle by `embedMasNativeLibraries`, which signs the bundle-local copy. */
    private const val LIBRARY_PROPERTY = "tenshu.mapview.library"
    private const val LIBRARY_RESOURCE = "/libtenshu-map-view.dylib"

    private val isMac = System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)

    /** Whether this build carries the bridge. Reads no native code. */
    fun isAvailable(): Boolean {
        if (!isMac) return false
        val bundled = System.getProperty(LIBRARY_PROPERTY)
        if (bundled != null) return File(bundled).isFile
        return MacLiveMapView::class.java.getResource(LIBRARY_RESOURCE) != null
    }

    private class Bridge(private val lookup: SymbolLookup, private val linker: Linker) {
        private val long = ValueLayout.JAVA_LONG
        private val int = ValueLayout.JAVA_INT
        private val double = ValueLayout.JAVA_DOUBLE
        private val pointer = ValueLayout.ADDRESS

        private fun bind(name: String, descriptor: FunctionDescriptor): MethodHandle =
            linker.downcallHandle(lookup.find(name).orElseThrow(), descriptor)

        val create = bind(
            "tenshu_mapview_create",
            FunctionDescriptor.of(long, long, pointer, pointer, int, int, int, int, double, double, double, double, double),
        )
        val setFrame = bind("tenshu_mapview_set_frame", FunctionDescriptor.ofVoid(long, double, double, double, double))
        val setHidden = bind("tenshu_mapview_set_hidden", FunctionDescriptor.ofVoid(long, int))
        val setDark = bind("tenshu_mapview_set_dark", FunctionDescriptor.ofVoid(long, int))
        val status = bind("tenshu_mapview_status", FunctionDescriptor.of(int, long))
        val destroy = bind("tenshu_mapview_destroy", FunctionDescriptor.ofVoid(long))

        val placesCreate = bind(
            "tenshu_placesmap_create",
            FunctionDescriptor.of(long, long, pointer, pointer, pointer, int, int, int, double, double, double, double),
        )
        val placesSetPoints = bind("tenshu_placesmap_set_points", FunctionDescriptor.ofVoid(long, pointer, pointer, pointer, int))
        val placesSetCurrent = bind("tenshu_placesmap_set_current", FunctionDescriptor.ofVoid(long, int))
        val placesSetThumbnail = bind("tenshu_placesmap_set_thumbnail", FunctionDescriptor.ofVoid(long, int, pointer, int))
        val placesFit = bind("tenshu_placesmap_fit", FunctionDescriptor.ofVoid(long))
        val placesNextEvent = bind("tenshu_placesmap_next_event", FunctionDescriptor.of(int, long, pointer))
    }

    /** ⚠ Lazy: this is the line that brings the bridge, and with it MapKit, into the process. */
    private val bridge: Bridge? by lazy {
        if (!isMac) return@lazy null
        runCatching {
            val path = System.getProperty(LIBRARY_PROPERTY)?.let(::File) ?: extractLibrary() ?: return@lazy null
            Bridge(SymbolLookup.libraryLookup(path.toPath(), Arena.global()), Linker.nativeLinker())
        }.getOrNull()
    }

    /** Dev runs only. A release bundle has the signed copy, because library validation refuses this one. */
    private fun extractLibrary(): File? {
        val stream = MacLiveMapView::class.java.getResourceAsStream(LIBRARY_RESOURCE) ?: return null
        return stream.use { input ->
            File.createTempFile("libtenshu-map-view", ".dylib").apply {
                deleteOnExit()
                outputStream().use { input.copyTo(it) }
            }
        }
    }

    /**
     * Queues a new map in the `NSWindow` [windowHandle], at [x], [y], [width], [height] in window content
     * points from the top-left. Returns its id, or null when the bridge cannot be loaded.
     */
    fun create(
        windowHandle: Long,
        latitudes: DoubleArray,
        longitudes: DoubleArray,
        rgb: Int,
        dark: Boolean,
        hidden: Boolean,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        maxZoom: Double,
    ): Long? {
        val native = bridge ?: return null
        if (latitudes.size != longitudes.size) return null
        return runCatching {
            Arena.ofConfined().use { arena ->
                val lat: MemorySegment = arena.allocateFrom(ValueLayout.JAVA_DOUBLE, *latitudes)
                val lng: MemorySegment = arena.allocateFrom(ValueLayout.JAVA_DOUBLE, *longitudes)
                native.create.invokeWithArguments(
                    windowHandle, lat, lng, latitudes.size, rgb, dark.asInt(), hidden.asInt(), x, y, width, height, maxZoom,
                ) as Long
            }
        }.getOrNull()
    }

    fun setFrame(id: Long, x: Double, y: Double, width: Double, height: Double) {
        runCatching { bridge?.setFrame?.invokeWithArguments(id, x, y, width, height) }
    }

    fun setHidden(id: Long, hidden: Boolean) {
        runCatching { bridge?.setHidden?.invokeWithArguments(id, hidden.asInt()) }
    }

    fun setDark(id: Long, dark: Boolean) {
        runCatching { bridge?.setDark?.invokeWithArguments(id, dark.asInt()) }
    }

    fun status(id: Long): Status {
        val value = runCatching { bridge?.status?.invokeWithArguments(id) as Int? }.getOrNull() ?: return Status.Failed
        return when (value) {
            0 -> Status.Pending
            1 -> Status.Ready
            2 -> Status.Failed
            else -> Status.Gone
        }
    }

    fun destroy(id: Long) {
        runCatching { bridge?.destroy?.invokeWithArguments(id) }
    }

    /** What the places map has to say, read by [nextPlacesEvent]. */
    sealed interface PlacesEvent {
        /** Where the user moved the map to, in degrees. Never after a fit, only after the user's own move. */
        data class Area(val south: Double, val west: Double, val north: Double, val east: Double) : PlacesEvent

        /**
         * A photo was clicked: its index in the list numbered [generation] (0 the one given at creation, then
         * one more for each [setPlacesPoints]). ⚠ An index means nothing under another list.
         */
        data class Open(val index: Int, val generation: Int) : PlacesEvent

        /**
         * A photo's pin came into view without a thumbnail: hand it one with [setPlacesThumbnail], or empty
         * bytes if it could not be loaded, so it is asked for again later. [generation] as for [Open].
         */
        data class Thumbnail(val index: Int, val generation: Int) : PlacesEvent
    }

    /**
     * Queues the places map: one pin per photo, at [latitudes]/[longitudes], [times] (capture time, ms)
     * choosing a group's thumbnail. It fits the library once it has a size. [setFrame], [setHidden],
     * [setDark], [status] and [destroy] serve it as they serve the route map.
     *
     * ⚠⚠ The caller gates this on the places map's *Apple Maps* switch: creating the view is what sends
     * the areas the user looks at to Apple (threat model T-MR-05).
     */
    fun createPlaces(
        windowHandle: Long,
        latitudes: DoubleArray,
        longitudes: DoubleArray,
        times: LongArray,
        dark: Boolean,
        hidden: Boolean,
        x: Double,
        y: Double,
        width: Double,
        height: Double,
    ): Long? {
        val native = bridge ?: return null
        if (latitudes.size != longitudes.size || latitudes.size != times.size) return null
        return runCatching {
            Arena.ofConfined().use { arena ->
                val (lat, lng, time) = points(arena, latitudes, longitudes, times)
                native.placesCreate.invokeWithArguments(
                    windowHandle, lat, lng, time, latitudes.size, dark.asInt(), hidden.asInt(), x, y, width, height,
                ) as Long
            }
        }.getOrNull()
    }

    /** A new list of photos (a re-read). ⚠ Never moves the camera, and the current photo is set again after. */
    fun setPlacesPoints(id: Long, latitudes: DoubleArray, longitudes: DoubleArray, times: LongArray) {
        val native = bridge ?: return
        if (latitudes.size != longitudes.size || latitudes.size != times.size) return
        runCatching {
            Arena.ofConfined().use { arena ->
                val (lat, lng, time) = points(arena, latitudes, longitudes, times)
                native.placesSetPoints.invokeWithArguments(id, lat, lng, time, latitudes.size)
            }
        }
    }

    /** The highlighted photo, by index; -1 for none. */
    fun setPlacesCurrent(id: Long, index: Int) {
        runCatching { bridge?.placesSetCurrent?.invokeWithArguments(id, index) }
    }

    /** An encoded thumbnail for the photo at [index]. */
    fun setPlacesThumbnail(id: Long, index: Int, bytes: ByteArray) {
        val native = bridge ?: return
        runCatching {
            Arena.ofConfined().use { arena ->
                // An empty array still needs an address; its length of 0 says there is no image.
                val buffer = arena.allocateFrom(ValueLayout.JAVA_BYTE, *(bytes.takeIf { it.isNotEmpty() } ?: ByteArray(1)))
                native.placesSetThumbnail.invokeWithArguments(id, index, buffer, bytes.size)
            }
        }
    }

    /** Frames the whole library: the opening and *Show all*, never anything else (PM-D5). */
    fun fitPlaces(id: Long) {
        runCatching { bridge?.placesFit?.invokeWithArguments(id) }
    }

    /** The next event the places map holds, or null for none. Never blocks. */
    fun nextPlacesEvent(id: Long): PlacesEvent? {
        val native = bridge ?: return null
        return runCatching {
            Arena.ofConfined().use { arena ->
                val out = arena.allocate(ValueLayout.JAVA_DOUBLE, 4)
                val kind = native.placesNextEvent.invokeWithArguments(id, out) as Int
                fun at(i: Long) = out.getAtIndex(ValueLayout.JAVA_DOUBLE, i)
                when (kind) {
                    1 -> PlacesEvent.Area(at(0), at(1), at(2), at(3))
                    2 -> PlacesEvent.Open(at(0).toInt(), at(1).toInt())
                    3 -> PlacesEvent.Thumbnail(at(0).toInt(), at(1).toInt())
                    else -> null
                }
            }
        }.getOrNull()
    }

    private fun points(arena: Arena, latitudes: DoubleArray, longitudes: DoubleArray, times: LongArray) = Triple(
        // A zero-length array has no address to hand over; one spare slot keeps every pointer real.
        arena.allocateFrom(ValueLayout.JAVA_DOUBLE, *(if (latitudes.isEmpty()) DoubleArray(1) else latitudes)),
        arena.allocateFrom(ValueLayout.JAVA_DOUBLE, *(if (longitudes.isEmpty()) DoubleArray(1) else longitudes)),
        arena.allocateFrom(ValueLayout.JAVA_LONG, *(if (times.isEmpty()) LongArray(1) else times)),
    )

    private fun Boolean.asInt() = if (this) 1 else 0
}
