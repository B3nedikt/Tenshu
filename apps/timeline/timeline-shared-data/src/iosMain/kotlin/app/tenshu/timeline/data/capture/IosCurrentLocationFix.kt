@file:OptIn(ExperimentalForeignApi::class)

package app.tenshu.timeline.data.capture

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreLocation.CLLocation
import platform.CoreLocation.CLLocationManager
import platform.CoreLocation.CLLocationManagerDelegateProtocol
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedAlways
import platform.CoreLocation.kCLAuthorizationStatusAuthorizedWhenInUse
import platform.CoreLocation.kCLAuthorizationStatusDenied
import platform.CoreLocation.kCLAuthorizationStatusRestricted
import platform.CoreLocation.kCLLocationAccuracyHundredMeters
import platform.Foundation.NSError
import platform.Foundation.timeIntervalSince1970
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * **One fix of where the device is now**, for [CurrentPlaceVisit] (`timeline-movement-capture.md`
 * §41): `CLLocationManager.requestLocation`, which powers the radio up once and stops.
 *
 * A manager of its own, so its fix never reaches the capture delegate's movement stream: there a
 * lone fix would start a journey from wherever the user happens to be sitting.
 *
 * It never asks for authorization. While that is undetermined it waits for the answer to the
 * capture's own request (`IosLocationCapture.start`), which is the consent moment; a refusal
 * answers every waiting caller with no fix.
 */
internal class IosCurrentLocationFix {

    /** The fix, or null when there is none to be had; `moving` when the device reports travel. */
    fun request(onResult: (fix: CapturedFix?, moving: Boolean) -> Unit) {
        dispatch_async(dispatch_get_main_queue()) {
            waiting += onResult
            if (manager != null) return@dispatch_async // one request serves every caller waiting on it
            val d = Delegate()
            val m = CLLocationManager()
            delegate = d
            manager = m
            m.desiredAccuracy = kCLLocationAccuracyHundredMeters // a place's grid cell is ~74 x 111 m
            m.delegate = d
            d.proceed(m)
        }
    }

    // Main queue only, as every manager call. The delegate is retained here: the manager's is weak.
    private var manager: CLLocationManager? = null
    private var delegate: Delegate? = null
    private val waiting = ArrayList<(CapturedFix?, Boolean) -> Unit>()

    private fun finish(location: CLLocation?) {
        manager?.delegate = null
        manager = null
        delegate = null
        val callers = waiting.toList()
        waiting.clear()
        // ⚠ A fix iOS marks invalid (negative accuracy), or one too coarse to say which place this
        // is (Precise Location off answers to within kilometres), is no fix: a place written from
        // it would sit somewhere the user is not.
        val usable = location?.takeIf { it.horizontalAccuracy >= 0 && it.horizontalAccuracy <= MAX_ACCURACY_M }
        val fix = usable?.toCapturedFix()
        val moving = usable != null && usable.speed > MOVING_SPEED_MPS
        callers.forEach { it(fix, moving) }
    }

    private inner class Delegate : NSObject(), CLLocationManagerDelegateProtocol {
        private var asked = false

        fun proceed(manager: CLLocationManager) {
            when (manager.authorizationStatus) {
                kCLAuthorizationStatusAuthorizedAlways, kCLAuthorizationStatusAuthorizedWhenInUse ->
                    if (!asked) {
                        asked = true
                        manager.requestLocation()
                    }
                kCLAuthorizationStatusDenied, kCLAuthorizationStatusRestricted -> finish(null)
                else -> Unit // undetermined: wait for the answer
            }
        }

        override fun locationManagerDidChangeAuthorization(manager: CLLocationManager) = proceed(manager)

        override fun locationManager(manager: CLLocationManager, didUpdateLocations: List<*>) {
            finish(didUpdateLocations.filterIsInstance<CLLocation>().lastOrNull())
        }

        // ⚠ Required: `requestLocation` raises an Objective-C exception on a delegate without it.
        override fun locationManager(manager: CLLocationManager, didFailWithError: NSError) {
            finish(null)
        }
    }

    private companion object {
        /** Above a brisk walk (`CLLocation.speed`, m/s; negative when iOS does not know). */
        const val MOVING_SPEED_MPS = 2.0

        /** Twice the widest radius a stay's cluster may take (`VisitDetectionConfig.maxAnchorRadiusM`). */
        const val MAX_ACCURACY_M = 500.0
    }
}

internal fun CLLocation.toCapturedFix(): CapturedFix {
    val (lat, lng) = coordinate.useContents { latitude to longitude }
    return CapturedFix(
        latE7 = (lat * 1e7).roundToLong(),
        lngE7 = (lng * 1e7).roundToLong(),
        timestampMs = (timestamp.timeIntervalSince1970 * 1000).roundToLong(),
        accuracyM = horizontalAccuracy.takeIf { it >= 0 }?.roundToInt() ?: 0,
    )
}
