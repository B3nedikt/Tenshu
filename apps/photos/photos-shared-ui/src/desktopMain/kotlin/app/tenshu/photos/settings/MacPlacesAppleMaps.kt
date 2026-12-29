package app.tenshu.photos.settings

import app.tenshu.ui.map.DesktopMapRendererControl
import java.util.prefs.Preferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The places map on macOS (`photos-feature-onboarding.md` §21, AP-2): this Mac's *Apple Maps* switch,
 * which the setup sheet's *Places* page and Settings write and the places map reads.
 *
 * ⚠⚠ Off by default, and absence is no (AP-D1): only the sheet's *Done* with Apple Maps chosen, or
 * Settings, writes yes. Off, the map draws Tenshu's own tiles and nothing goes to Apple.
 * ⚠⚠ **In the app's own `Preferences` node, never a Control preference** (`ios-apple-maps-option.md` D3):
 * a synced row could be written from another device and open a channel to Apple on a Mac that never
 * chose it. Beside [DesktopMapRendererControl]'s hero election, in the same per-app node, under its own
 * key: the hero election stays off by default (D1, D9) and this switch never reads or writes it.
 */
class MacPlacesAppleMaps internal constructor(private val node: Preferences) : PlacesAppleMapsSettings {

    constructor() : this(Preferences.userRoot().node("app/tenshu/${DesktopMapRendererControl.appId()}/basemap"))

    private val on = MutableStateFlow(node.getBoolean(KEY, false))

    /** The stored value, then every change. ⚠ A state flow: its first value is the stored one, at once. */
    override fun observe(): StateFlow<Boolean> = on

    /** Never unknown: the node always answers, and a missing key is off. */
    override suspend fun readOrNull(): Boolean = node.getBoolean(KEY, false)

    /** Persists before it publishes, so the map never runs ahead of the store. Off removes the key. */
    override suspend fun set(on: Boolean): Boolean {
        val stored = runCatching {
            if (on) node.putBoolean(KEY, true) else node.remove(KEY)
            node.flush()
        }.isSuccess
        if (stored) this.on.value = on
        return stored
    }

    internal companion object {
        /** ⚠ Not `renderer`, the hero election's key in the same node. */
        const val KEY = "placesAppleMaps"
    }
}
