package app.tenshu.ui.map.desktop

import java.awt.Window
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import javax.swing.JComponent
import javax.swing.RootPaneContainer
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.tan

/**
 * A Mac trackpad pinch, from the JDK's own gesture API.
 *
 * ⚠⚠ Compose Desktop never reports a pinch as a pointer event, so MapLibre's scale handling cannot see
 * one. `com.apple.eawt.event` is not exported by `java.desktop`: each map app passes
 * `--add-exports java.desktop/com.apple.eawt.event=ALL-UNNAMED`, and reflection keeps this class
 * loadable where that package does not exist. If anything is missing, pinch is simply unavailable.
 */
internal object MacPinchGesture {
    private const val PACKAGE = "com.apple.eawt.event"

    fun attach(window: Window, onMagnify: (Double) -> Unit): AutoCloseable? = runCatching {
        val component = (window as? RootPaneContainer)?.rootPane ?: return null
        val utilities = Class.forName("$PACKAGE.GestureUtilities")
        val listenerType = Class.forName("$PACKAGE.GestureListener")
        val listener = magnificationListener(onMagnify)
        utilities.getMethod("addGestureListenerTo", JComponent::class.java, listenerType)
            .invoke(null, component, listener)
        AutoCloseable {
            runCatching {
                utilities.getMethod("removeGestureListenerFrom", JComponent::class.java, listenerType)
                    .invoke(null, component, listener)
            }
        }
    }.getOrNull()

    internal fun magnificationListener(onMagnify: (Double) -> Unit): Any {
        val type = Class.forName("$PACKAGE.MagnificationListener")
        val eventType = Class.forName("$PACKAGE.MagnificationEvent")
        val magnification = eventType.getMethod("getMagnification")
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "magnify" -> onMagnify(magnification.invoke(args!![0]) as Double)
                "hashCode" -> return@InvocationHandler System.identityHashCode(proxy)
                "equals" -> return@InvocationHandler proxy === args?.get(0)
                "toString" -> return@InvocationHandler "MacPinchListener"
            }
            null
        }
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type), handler)
    }
}

internal data class PinchedCamera(val latitude: Double, val longitude: Double, val zoom: Double)

/**
 * The camera after a pinch of [magnification], keeping the place under the cursor where it is.
 * [anchorDx] and [anchorDy] are the cursor's offset from the map's centre, in dp.
 */
internal fun pinchedCamera(
    latitude: Double,
    longitude: Double,
    zoom: Double,
    magnification: Double,
    anchorDx: Double,
    anchorDy: Double,
    maxZoom: Double,
): PinchedCamera {
    val scale = (1.0 + magnification).coerceAtLeast(MIN_PINCH_SCALE)
    val newZoom = (zoom + log2(scale)).coerceIn(0.0, maxZoom)
    val before = WORLD_DP * 2.0.pow(zoom)
    val after = WORLD_DP * 2.0.pow(newZoom)
    val anchorX = mercatorX(longitude) + anchorDx / before
    val anchorY = mercatorY(latitude) + anchorDy / before
    return PinchedCamera(
        latitude = latitudeOf(anchorY - anchorDy / after),
        longitude = longitudeOf(anchorX - anchorDx / after),
        zoom = newZoom,
    )
}

/** MapLibre's zoom 0 is one 512 dp world. */
internal const val WORLD_DP = 512.0
private const val MIN_PINCH_SCALE = 0.1
private const val MAX_MERCATOR_LATITUDE = 85.05112878

internal fun mercatorX(longitude: Double) = (longitude + 180.0) / 360.0

internal fun mercatorY(latitude: Double): Double {
    val radians = latitude.coerceIn(-MAX_MERCATOR_LATITUDE, MAX_MERCATOR_LATITUDE) * PI / 180.0
    return (1.0 - ln(tan(PI / 4.0 + radians / 2.0)) / PI) / 2.0
}

internal fun longitudeOf(x: Double): Double {
    val longitude = x * 360.0 - 180.0
    return ((longitude + 180.0).mod(360.0)) - 180.0
}

internal fun latitudeOf(y: Double): Double =
    (2.0 * atan(exp((1.0 - 2.0 * y.coerceIn(0.0, 1.0)) * PI)) - PI / 2.0) * 180.0 / PI
