package org.tenshu.sdk.ios

import app.tenshu.photos.model.OnlinePlaceLookup
import app.tenshu.photos.settings.PlaceSearchOnlineSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * *Find places by name online* on iOS (`photos-feature-onboarding.md` §19.9, OB-6b): the device
 * switch for Settings, and the lookup and switch [PhotosSurface.search] hands its view model.
 *
 * ⚠ Installed by [PhotosLocalRuntime] for every connected graph, not only where on-device AI is
 * admitted: the lookup is Control's map-region op over this app's in-process proxy, which needs no
 * model. Not connected, nothing is installed: Settings draws no switch, and search never asks online.
 * ⚠⚠ The switch here is what the user sees; the in-process proxy reads the same row before any word
 * leaves (`ProxyPlaceSearchSwitch.kt`), so a bug on this side cannot send without it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object PhotosPlaceSearch {

    private class Installed(
        val switch: PlaceSearchOnlineSettings,
        val lookup: OnlinePlaceLookup,
        val scope: CoroutineScope,
    )

    private val installed = MutableStateFlow<Installed?>(null)

    internal fun install(switch: PlaceSearchOnlineSettings, lookup: OnlinePlaceLookup, scope: CoroutineScope) {
        installed.value = Installed(switch, lookup, scope)
    }

    internal fun uninstall() {
        installed.value = null
    }

    internal val switch: PlaceSearchOnlineSettings? get() = installed.value?.switch
    internal val lookup: OnlinePlaceLookup? get() = installed.value?.lookup

    /** Whether Settings has a switch to draw: only over a connected graph. */
    fun available(): Flow<Boolean> = installed.map { it != null }

    /** What a failed write says the row still holds, so a switch the user flipped flips back. */
    private val unwritten = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)

    /** The stored value, then every change; off while nothing is installed. */
    fun on(): Flow<Boolean> = merge(
        installed.flatMapLatest { it?.switch?.observe() ?: flowOf(false) },
        unwritten,
    )

    /**
     * Settings' switch. ⚠ A write that fails changes no row, so [on] would say nothing and a Toggle the
     * user flipped would stay flipped over a row that is off: the stored value is sent again instead.
     */
    fun setOn(on: Boolean) {
        val now = installed.value ?: run { unwritten.tryEmit(!on); return }
        now.scope.launch {
            if (!now.switch.set(on)) unwritten.emit(now.switch.readOrNull() ?: !on)
        }
    }
}
