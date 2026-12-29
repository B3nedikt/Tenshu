package org.tenshu.file.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.sync.FileSyncPreferences
import org.tenshu.core.file.sync.PathSyncOverrideSetAdapter
import org.tenshu.core.file.sync.SyncPolicy
import org.tenshu.core.file.sync.SyncRuleSet
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.LongAdapter
import org.tenshu.preference.Setting
import org.tenshu.preference.StringListAdapter

/**
 * Reads [deviceId]'s effective [SyncRuleSet] directly off the proxy DB — the
 * device-default policy + sparse overrides stored as the two `file.sync.*`
 * `DeviceSetting` rows. The in-proxy counterpart of the client-side
 * `FileSynchronisationSettings.fileSyncRuleSetFor`, used by the offline keeper
 * (`OfflineKeeperImplementation`). Mirrors `FileSyncSettingsRelationMaintainer`'s
 * read path.
 *
 * ⚠⚠ The files kept offline one by one ([FileSyncPreferences.PINNED_FILES_ID]) count like a rule of their own. Without them
 * the keeper would never fetch a new version of such a file, and would drop it like cache.
 */
internal fun SessionContext.readFileSyncRuleSet(deviceId: String): SyncRuleSet {
    // defaultPolicy is stored as the SyncPolicy constant itself (no codec); the
    // overrides value is a PathSyncOverrideSet composite the adapter unwraps.
    val defaultPolicy = readDeviceSettingValue(deviceId, FileSyncPreferences.DefaultPolicy.id)
        ?.let { it as? SyncPolicy }
        ?: FileSyncPreferences.DefaultPolicy.default
    val overrides = readDeviceSettingValue(deviceId, FileSyncPreferences.Overrides.id)
        ?.let { PathSyncOverrideSetAdapter.fromData(it) }
        ?: FileSyncPreferences.Overrides.default
    val pinned = StringListAdapter.fromData(readDeviceSettingValue(deviceId, FileSyncPreferences.PINNED_FILES_ID)).orEmpty()
    return SyncRuleSet(deviceDefault = defaultPolicy, overrides = overrides).withPinnedPaths(pinned.toSet())
}

/**
 * A `Long`-valued device setting, or [fallback] when unset — the local-cache
 * ceiling and free-disk floor (`retention-quota-model.md` Face B).
 *
 * ⚠ Decoded through [LongAdapter] itself rather than by re-casting to the
 * underlying `Data` type here — the two would otherwise be free to drift, and the
 * failure would be a setting that silently reads as its default. A value stored by
 * some other adapter decodes to `null` and falls back, which for the ceiling means
 * "unlimited": visibly inert rather than a coerced zero that would disable it.
 */
internal fun SessionContext.readLongDeviceSetting(
    deviceId: String,
    preferenceId: String,
    fallback: Long,
): Long = LongAdapter.fromData(readDeviceSettingValue(deviceId, preferenceId)) ?: fallback

/** The stored polymorphic `value` of the `(deviceId, preferenceId)` row, or null. */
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
