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
 * (`ios-apple-maps-option.md` §8.6). Inline heroes stay on [MacMapSnapshotter].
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

    private fun Boolean.asInt() = if (this) 1 else 0
}
