package app.tenshu.macos

import app.tenshu.macos.ffi.ObjC
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Scroll events as AppKit sees them, before AWT flattens them.
 *
 * ⚠⚠ `MouseWheelEvent` carries no phase or precision, so a trackpad and a notched wheel look the same
 * once AWT has them. An `NSEvent` local monitor reads the real fields and can withhold an event from
 * AWT entirely. It goes through FFM with AppKit only: no dylib to sign, no entitlement, and nothing
 * that touches MapKit.
 *
 * Listeners run on the AppKit main thread and must not block on the AWT thread.
 */
object MacScrollMonitor {

    /** One scroll event. Deltas are in points, already following the user's scroll direction. */
    class Sample(
        val windowHandle: Long,
        val hasPreciseDeltas: Boolean,
        val phase: Long,
        val momentumPhase: Long,
        val commandOrOption: Boolean,
        val deltaX: Double,
        val deltaY: Double,
    )

    /** Returns true to withhold the event from AWT. */
    fun interface Listener {
        fun onScroll(sample: Sample): Boolean
    }

    private const val SCROLL_WHEEL_MASK = 1L shl 22
    private const val OPTION_FLAG = 1L shl 19
    private const val COMMAND_FLAG = 1L shl 20

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val lock = Any()
    private var token: MemorySegment = MemorySegment.NULL

    private val doubleGetter: MethodHandle? by lazy {
        ObjC.msgSend(FunctionDescriptor.of(ValueLayout.JAVA_DOUBLE, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
    }

    /** The upcall lives in the global arena, so one block serves every install. */
    private val block: MemorySegment by lazy {
        val target = MethodHandles.lookup()
            .findVirtual(
                MacScrollMonitor::class.java, "onEvent",
                MethodType.methodType(MemorySegment::class.java, MemorySegment::class.java, MemorySegment::class.java),
            )
            .bindTo(this)
        ObjC.globalBlock(FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), target)
    }

    /** Null when the monitor cannot be installed, so the caller keeps its default scroll handling. */
    fun add(listener: Listener): AutoCloseable? = runCatching {
        synchronized(lock) {
            if (!ObjC.isAvailable || ObjC.framework("AppKit") == null) return null
            if (doubleGetter == null) return null
            if (ObjC.isNull(token) && !install()) return null
            listeners += listener
        }
        AutoCloseable { remove(listener) }
    }.getOrNull()

    private fun install(): Boolean {
        val type = ObjC.cls("NSEvent")
        if (ObjC.isNull(type) || ObjC.isNull(block)) return false
        val monitor = ObjC.autoreleasePool {
            val created = ObjC.sendWithLongAndPointers(
                type, "addLocalMonitorForEventsMatchingMask:handler:", SCROLL_WHEEL_MASK, block,
            )
            if (ObjC.isNull(created)) created else ObjC.send(created, "retain")
        }
        token = monitor
        return !ObjC.isNull(monitor)
    }

    private fun remove(listener: Listener) {
        synchronized(lock) {
            listeners -= listener
            if (listeners.isNotEmpty() || ObjC.isNull(token)) return
            val monitor = token
            token = MemorySegment.NULL
            runCatching {
                ObjC.sendVoid(ObjC.cls("NSEvent"), "removeMonitor:", monitor)
                ObjC.release(monitor)
            }
        }
    }

    /** ⚠⚠ An exception escaping an upcall kills the JVM, so any failure hands the event back to AWT. */
    @Suppress("unused", "TooGenericExceptionCaught")
    fun onEvent(@Suppress("UNUSED_PARAMETER") self: MemorySegment, event: MemorySegment): MemorySegment = try {
        val sample = if (listeners.isEmpty()) null else read(event)
        if (sample != null && listeners.any { it.onScroll(sample) }) MemorySegment.NULL else event
    } catch (_: Throwable) {
        event
    }

    private fun read(event: MemorySegment): Sample? {
        val window = ObjC.send(event, "window")
        if (ObjC.isNull(window)) return null
        val flags = ObjC.sendLong(event, "modifierFlags")
        return Sample(
            windowHandle = window.address(),
            hasPreciseDeltas = ObjC.sendBool(event, "hasPreciseScrollingDeltas"),
            phase = ObjC.sendLong(event, "phase"),
            momentumPhase = ObjC.sendLong(event, "momentumPhase"),
            commandOrOption = flags and (COMMAND_FLAG or OPTION_FLAG) != 0L,
            deltaX = double(event, "scrollingDeltaX"),
            deltaY = double(event, "scrollingDeltaY"),
        )
    }

    private fun double(event: MemorySegment, selector: String): Double =
        doubleGetter!!.invokeWithArguments(event, ObjC.sel(selector)) as Double
}
