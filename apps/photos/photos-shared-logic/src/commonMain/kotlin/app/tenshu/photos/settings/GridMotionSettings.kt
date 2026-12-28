package app.tenshu.photos.settings

import app.tenshu.ingest.DeviceIdentity
import kotlinx.coroutines.flow.Flow
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.preference.BooleanAdapter
import org.tenshu.preference.Preference
import org.tenshu.preference.PreferenceScope
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.readForDevice
import org.tenshu.preference.client.readOnceForDevice
import org.tenshu.preference.client.readOnceForDeviceOrNull
import org.tenshu.preference.client.setForDevice

/**
 * Photos' own preferences — the ones no other app reads (contrast `IngestPreferences`, which is
 * shared with Drive's drain and therefore lives in `:app-ingest`).
 */
object PhotosPreferences {

    /**
     * *"Play videos in the grid"* — the one switch behind the feed's rotating player
     * (`photos-video-support.md` §5.4 / D2). **On by default**, and deliberately **not** a policy
     * matrix: no Wi-Fi rule, no battery rule. The rotation puts at most one ~90 KB clip in flight
     * at any moment regardless of library size, which is a bounded cost that does not vary, so the
     * only honest knob is the taste one — for people who simply dislike motion.
     *
     * ⚠ DEVICE-scoped: a phone the user watches in bed and a desktop on a desk are different
     * questions, and the cost, small as it is, is this device's.
     */
    val PlayVideosInGrid = Preference(
        id = "photos.grid.playVideos",
        scope = PreferenceScope.DEVICE,
        default = true,
        adapter = BooleanAdapter,
    )

    /**
     * *Show captions* in the viewer (`photos-embedded-captions.md` CAP-D5): the photo's caption over
     * the bottom of the picture. **Off by default**: it reads the file on every page the user stops on.
     *
     * ⚠ DEVICE-scoped, like [PlayVideosInGrid]: the cost is this device's, and a phone and a desktop
     * are different questions.
     */
    val ShowCaptionsInViewer = Preference(
        id = "photos.viewer.showCaptions",
        scope = PreferenceScope.DEVICE,
        default = false,
        adapter = BooleanAdapter,
    )

    /**
     * Whether the first-run feature offer has been answered on this device, either way
     * (`control-settings-topics.md` ST-3). ⚠ DEVICE-scoped, because the feature page's switch is per
     * device too: answering on a phone says nothing about the desktop.
     */
    val FeatureOfferAnswered = Preference(
        id = "photos.onboarding.featureOfferAnswered",
        scope = PreferenceScope.DEVICE,
        default = false,
        adapter = BooleanAdapter,
    )

    /**
     * *Load the map online where none is downloaded* (`photos-feature-onboarding.md` OB-D8): the places
     * map may stream its **opening view** where no installed region covers the library.
     *
     * ⚠⚠ **Off by default, and absence is no.** With it on, the tile host learns roughly where the
     * library was taken (threat model T-MR-03, the consented library-extent case); off, the opening view
     * is never streamed (`photos-places-map.md` §5). DEVICE-scoped: the tile host sees this device's
     * fetches, and a yes on one device says nothing about another.
     */
    val PlacesMapOnline = Preference(
        id = "photos.places.mapOnline",
        scope = PreferenceScope.DEVICE,
        default = false,
        adapter = BooleanAdapter,
    )

    /**
     * *Find places by name online* (`photos-feature-onboarding.md` §19, PM-D2): the place words of a
     * search that neither the user's places nor the country table could answer are looked up through
     * Control's geocoder.
     *
     * ⚠⚠ **Off by default, and absence is no.** ⚠⚠ The id is read by Control's map-region proxy too,
     * which refuses `forwardGeocode` unless the calling device's row says yes: renaming it here turns
     * the feature off with no error. DEVICE-scoped: this device is what sends the words.
     */
    val PlaceSearchOnline = Preference(
        id = "photos.places.searchOnline",
        scope = PreferenceScope.DEVICE,
        default = false,
        adapter = BooleanAdapter,
    )
}

/**
 * One device-scoped switch, read and written on this device's own row: the shape the places online
 * switches share. ⚠ [readOrNull] is unknown on `null`, never "off".
 */
interface DeviceSwitch {
    /** The stored value, then every change; the declared default (off) first. */
    fun observe(): Flow<Boolean>

    /** `null` when it cannot be read: unknown, never "off". */
    suspend fun readOrNull(): Boolean?

    /** `true` once written. */
    suspend fun set(on: Boolean): Boolean
}

/** [DeviceSwitch] over one boolean [preference] on this device's own row. */
open class DeviceSwitchStore(
    private val client: TenshuClient,
    private val preference: Preference<Boolean>,
    private val identity: DeviceIdentity = DeviceIdentity(client),
) : DeviceSwitch {

    override fun observe(): Flow<Boolean> = identity.observe(preference.default) { id ->
        client.preferenceService.readForDevice(preference, id)
    }

    override suspend fun readOrNull(): Boolean? {
        val id = identity.awaitOrNull() ?: return null
        return client.preferenceService.readOnceForDeviceOrNull(preference, id)
    }

    override suspend fun set(on: Boolean): Boolean {
        val id = identity.awaitOrNull() ?: return false
        return stored { client.preferenceService.setForDevice(preference, on, id) }
    }
}

/**
 * Whether [write] reached the store. ⚠⚠ Control's refusal is a **returned** [TResult.Failure], not a
 * throw: a write judged by "nothing was thrown" counts a store that was not ready as stored.
 */
internal suspend fun stored(write: suspend () -> TResult<*>): Boolean =
    runCatchingCancellable { write() }.getOrNull() is TResult.Success

/** The places map's online switch, read and written on this device's own row. */
interface PlacesMapOnlineSettings : DeviceSwitch

class PlacesMapOnlineStore(
    client: TenshuClient,
    identity: DeviceIdentity = DeviceIdentity(client),
) : DeviceSwitchStore(client, PhotosPreferences.PlacesMapOnline, identity), PlacesMapOnlineSettings

/** *Find places by name online* (§19), read and written on this device's own row. */
interface PlaceSearchOnlineSettings : DeviceSwitch

class PlaceSearchOnlineStore(
    client: TenshuClient,
    identity: DeviceIdentity = DeviceIdentity(client),
) : DeviceSwitchStore(client, PhotosPreferences.PlaceSearchOnline, identity), PlaceSearchOnlineSettings

/**
 * *Apple Maps* for the places map, on iOS and macOS (`photos-feature-onboarding.md` §21, AP-D1): Apple
 * draws the map, everywhere, instead of Tenshu's own tiles.
 *
 * ⚠⚠ **Off by default, and absence is no**, whatever the setup sheet pre-selects: only the user's *Done*
 * with Apple Maps chosen, or Settings, writes yes. With it on, Apple learns which areas the user looks at
 * on this map (threat model T-MR-05).
 * ⚠⚠ **Device-local, never a Control preference** (`ios-apple-maps-option.md` D3): a synced row could be
 * written from another device, which would open a third-party channel on a phone that never chose it.
 * Each platform keeps it beside its own hero election (iOS `UserDefaults`, macOS `Preferences`), as a
 * separate key: the hero election of Maps, Fit and Timeline stays off by default (D1).
 */
interface PlacesAppleMapsSettings : DeviceSwitch

/** The feed's motion switch, read and written on this device's own row. */
interface GridMotionSettings {

    /** The stored value, then every change — declared default first, so a screen has something at once. */
    fun observePlayVideosInGrid(): Flow<Boolean>

    suspend fun readPlayVideosInGrid(): Boolean

    suspend fun setPlayVideosInGrid(enabled: Boolean)
}

/** The `IngestSettingsStore` shape, for the same reasons it has that shape. */
class GridMotionSettingsStore(
    private val client: TenshuClient,
    private val identity: DeviceIdentity = DeviceIdentity(client),
) : GridMotionSettings {

    override fun observePlayVideosInGrid(): Flow<Boolean> = identity.observe(PhotosPreferences.PlayVideosInGrid.default) { id ->
        client.preferenceService.readForDevice(PhotosPreferences.PlayVideosInGrid, id)
    }

    /** ⚠ Falls back to the declared default (**on**) while this device's identity has not resolved. */
    override suspend fun readPlayVideosInGrid(): Boolean {
        val id = identity.awaitOrNull() ?: return PhotosPreferences.PlayVideosInGrid.default
        return client.preferenceService.readOnceForDevice(PhotosPreferences.PlayVideosInGrid, id)
    }

    override suspend fun setPlayVideosInGrid(enabled: Boolean) {
        val id = identity.awaitOrNull() ?: return
        client.preferenceService.setForDevice(PhotosPreferences.PlayVideosInGrid, enabled, id)
    }
}
