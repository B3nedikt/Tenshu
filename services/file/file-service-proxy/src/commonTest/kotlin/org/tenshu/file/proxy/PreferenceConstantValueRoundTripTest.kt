package org.tenshu.file.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.common.TestProxy
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.common.schema.GenericSlotViolation
import org.tenshu.core.file.FileCategory
import org.tenshu.core.file.sync.PathSyncOverride
import org.tenshu.core.file.sync.PathSyncOverrideSetAdapter
import org.tenshu.core.file.sync.SyncPolicy
import org.tenshu.file.test.createFileTestRegistry
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Setting
import org.tenshu.preference.common.preferenceServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Regression for the storage-layer gap that blocked storing a `TConstant` in the
 * polymorphic `genericData` `Setting.value` slot: the write serialised the constant
 * as a `StringValue` of its schema id, but the read routed every non-`ValueSchema`
 * genericData slot through a `LongValue` cast — throwing
 * `StringValue cannot be cast to LongValue`. The `DbEntryMapper` now handles
 * `ConstantSchema` on read (both the genericData and the positional constant-field
 * paths), so a constant round-trips through the real `DeviceSetting.value` DB path.
 *
 * Uses `SyncPolicy`, the constant family the slot holds. `FileCategory`, the constant that first
 * surfaced the failure, is not a preference value and the slot now refuses it.
 */
class PreferenceConstantValueRoundTripTest {

    private fun proxy(): TestProxy =
        TestProxy(
            schemaRegistry = createFileTestRegistry().apply {
                registerConfig(preferenceServiceCommonModule)
            }
        ).apply { sessionContext.initFileService() }

    @Test
    fun constantRoundTripsThroughDeviceSettingValue() {
        val proxy = proxy()
        val ctx = proxy.tContext

        proxy.sessionContext.saveData(
            Entity.create<DeviceSetting>(
                context = ctx,
                composite = DeviceSetting.create(
                    context = ctx,
                    deviceId = "phone",
                    preferenceId = "probe.constant",
                    value = SyncPolicy.KEEP_OFFLINE,
                ),
            )
        )

        val stored = proxy.sessionContext.database.getData(
            DataId.StringDataId.create(
                context = ctx,
                type = DeviceSetting.ID,
                keyValue = DeviceSetting.compositeKey("phone", "probe.constant"),
            )
        )

        val value: Data? = when (stored) {
            is Entity<*> -> runCatching { stored.getFieldValue<Data>(Setting.Field.VALUE) }.getOrNull()
            is Composite -> runCatching { stored.getField<Data>(Setting.Field.VALUE) }.getOrNull()
            else -> null
        }

        assertEquals(SyncPolicy.KEEP_OFFLINE, value, "constant round-trips through the DeviceSetting.value genericData slot")
    }

    /**
     * The two file-service types that opt in as preference values (`PreferenceValue`): dropping
     * the marker from either would refuse every write of the sync rules.
     */
    @Test
    fun theSyncRuleValuesAreWithinTheSlotsBound() {
        val proxy = proxy()
        val ctx = proxy.tContext

        SyncPolicy.entries.forEach { policy ->
            proxy.sessionContext.saveData(DeviceSetting.create(ctx, "phone", "probe.policy", policy))
        }
        proxy.sessionContext.saveData(
            DeviceSetting.create(
                context = ctx,
                deviceId = "phone",
                preferenceId = "probe.overrides",
                value = PathSyncOverrideSetAdapter.toData(
                    listOf(PathSyncOverride("/Photos", SyncPolicy.KEEP_OFFLINE)),
                    ctx,
                ),
            )
        )
    }

    @Test
    fun aConstantTheSlotDoesNotHoldIsRefused() {
        val proxy = proxy()

        assertFailsWith<GenericSlotViolation> {
            proxy.sessionContext.saveData(
                DeviceSetting.create(proxy.tContext, "phone", "probe.category", FileCategory.Video)
            )
        }
    }
}
