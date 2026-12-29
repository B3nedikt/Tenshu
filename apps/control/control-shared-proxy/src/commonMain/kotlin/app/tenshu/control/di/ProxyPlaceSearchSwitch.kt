package app.tenshu.control.di

import app.tenshu.control.data.BundledAppManifestSource
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.app.AppIdentityResolver
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.preference.BooleanAdapter
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Setting

/**
 * Photos' *Find places by name online* switch: the device-scoped preference row Photos writes
 * (`photos-feature-onboarding.md` §19.3). ⚠⚠ Must equal the id Photos' own preference declares,
 * character for character: a mismatch refuses every lookup and nothing says why.
 */
internal const val PHOTOS_PLACE_SEARCH_ONLINE_PREFERENCE_ID = "photos.places.searchOnline"

/**
 * The `placeSearchAllowed` gate for `forwardGeocode`: true only when the caller resolves to Photos
 * through [identity] **and** this device's [PHOTOS_PLACE_SEARCH_ONLINE_PREFERENCE_ID] row holds
 * `true`. No device id, no row, a non-boolean value or a failed read are all a no (absence is no).
 *
 * The caller id is the transport's attested one (Android: the calling package; desktop: the
 * socket's code-signing identity), resolved through the same allowlist that registers apps, so
 * another app cannot borrow Photos' yes.
 */
internal fun photosPlaceSearchSwitch(
    identity: () -> AppIdentityResolver,
    currentDeviceId: () -> String?,
): suspend (SessionContext) -> Boolean = { ctx ->
    runCatching {
        val callerId = ctx.clientId ?: return@runCatching false
        if (identity().resolveAppId(callerId) != BundledAppManifestSource.PHOTOS_APP_ID) return@runCatching false
        val deviceId = currentDeviceId() ?: return@runCatching false
        ctx.placeSearchOnlineOn(deviceId)
    }.getOrDefault(false)
}

/** Whether [deviceId]'s Photos place-search row holds `true`; any other state is `false`. */
internal fun SessionContext.placeSearchOnlineOn(deviceId: String): Boolean =
    BooleanAdapter.fromData(readDeviceSettingValue(deviceId, PHOTOS_PLACE_SEARCH_ONLINE_PREFERENCE_ID)) == true

/**
 * The stored polymorphic `value` of the `(deviceId, preferenceId)` row, or `null`.
 *
 * ⚠ A local copy of `:file-service-proxy`'s internal `readDeviceSettingData`, for the same reason
 * `PrimaryHandlerPreference` copies its realm twin: sharing would mean a module for eight lines.
 */
private fun SessionContext.readDeviceSettingValue(deviceId: String, preferenceId: String): Data? {
    val dataId = DataId.StringDataId.create(
        context = context,
        type = DeviceSetting.ID,
        keyValue = DeviceSetting.compositeKey(deviceId, preferenceId),
    )
    val stored = database.getData(dataId) ?: return null
    return when (stored) {
        is Entity<*> -> runCatching { stored.getFieldValue<Data>(Setting.Field.VALUE) }.getOrNull()
        is Composite -> runCatching { stored.getField<Data>(Setting.Field.VALUE) }.getOrNull()
        else -> null
    }
}
