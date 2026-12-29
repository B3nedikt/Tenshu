package org.tenshu.sdk.ios

import app.tenshu.photos.settings.PlacesAppleMapsSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import platform.Foundation.NSUserDefaults

/**
 * The places map on iOS (`photos-feature-onboarding.md` §21, AP-1): this phone's *Apple Maps* switch,
 * which the setup sheet's *Places* page and Settings write and the map screen reads.
 *
 * ⚠⚠ Off by default, and absence is no (AP-D1): only the sheet's *Done* with Apple Maps chosen, or
 * Settings, writes yes. With it off the map screen creates no map at all, since iOS streams none (AP-D5).
 * ⚠⚠ **In `UserDefaults`, never a Control preference** (`ios-apple-maps-option.md` D3): a synced row
 * could be written from another device and open a channel to Apple on a phone that never chose it. Its
 * own key, beside `MapRendererControl`'s hero election and separate from it: that one stays off by
 * default in Maps, Fit and Timeline (D1, D9).
 */
object PhotosPlacesMap : PlacesAppleMapsSettings {

    internal const val KEY = "tenshu_photos_places_apple_maps"

    private val defaults get() = NSUserDefaults.standardUserDefaults
    private val on = MutableStateFlow(defaults.boolForKey(KEY))

    /** The stored value, then every change. */
    override fun observe(): Flow<Boolean> = on

    /** Never unknown: the phone's own defaults always answer, and a missing key is off. */
    override suspend fun readOrNull(): Boolean = defaults.boolForKey(KEY)

    override suspend fun set(on: Boolean): Boolean {
        defaults.setBool(on, KEY)
        this.on.value = on
        return true
    }

    /** For Swift: the stored value, then every change. */
    fun appleMapsOn(): Flow<Boolean> = on

    /** For Swift: Settings' switch and the empty map's *Use Apple Maps*. */
    fun setAppleMaps(on: Boolean) {
        defaults.setBool(on, KEY)
        this.on.value = on
    }
}
