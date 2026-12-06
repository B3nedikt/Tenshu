package org.tenshu.file.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.storeWideCopiesOf
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.sync.FileSyncPreferences
import org.tenshu.core.file.sync.FileSyncSetting
import org.tenshu.core.file.sync.SyncPolicy
import org.tenshu.file.test.createFileTestRegistry
import org.tenshu.preference.DeviceSetting
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `core-session-proxy-context.md` SC1a: `FileSyncSettingsRelationMaintainer` is one store-wide
 * copy on the proxy, so a `DeviceSetting` saved through any app's session, or with the ingest origin, is folded
 * into its device's projection exactly once.
 *
 * Exactly once is the two halves together: the proxy registry dispatches each of its observers
 * once per save through any context (`ProxyObserverRegistryTest`), and the maintainer is registered
 * there once and on no session's own registry (below).
 */
class FileSyncSettingsStoreWideTest {

    private val proxy = TestProxy(schemaRegistry = createFileTestRegistry())
    private val drive = proxy.clientRegistry.getExecutionContext("app.drive").apply { initFileService() }
    private val photos = proxy.clientRegistry.getExecutionContext("app.photos").apply { initFileService() }
    private val store = proxy.clientRegistry.proxy

    @Test
    fun theMaintainerIsOneCopyOnTheProxy_andOnNoSession() {
        assertEquals(
            listOf("proxy"),
            storeWideCopiesOf(store, listOf(drive, photos, store.caller)) {
                it::class.simpleName == "FileSyncSettingsRelationMaintainer"
            },
        )
    }

    @Test
    fun aSettingSavedThroughEitherSessionOrByIngest_isFolded() {
        drive.writeDefaultPolicy("phone", SyncPolicy.KEEP_OFFLINE)
        photos.writeDefaultPolicy("tablet", SyncPolicy.ONLINE_ONLY)
        // An ingest-origin write through a context with no observers of its own: the proxy caller.
        // Real ingest saves through the context that built the engine (a session like the two
        // above) until the design doc's SC3 moves it to the proxy caller; either way it reaches
        // the proxy's registry.
        store.caller.writeDefaultPolicy("laptop", SyncPolicy.KEEP_OFFLINE, WriteOrigin.SYNC_INGEST)

        assertEquals(listOf("laptop", "phone", "tablet"), devicesWithASetting())
    }

    private fun ExecutionContext.writeDefaultPolicy(
        deviceId: String,
        policy: SyncPolicy,
        origin: WriteOrigin = WriteOrigin.USER,
    ) {
        val preference = FileSyncPreferences.DefaultPolicy
        saveData(
            Entity.create<DeviceSetting>(
                context = context,
                composite = DeviceSetting.create(
                    context = context,
                    deviceId = deviceId,
                    preferenceId = preference.id,
                    value = preference.adapter.toData(policy, context),
                ),
            ),
            origin,
        )
    }

    private fun devicesWithASetting(): List<String?> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = proxy.tContext,
                type = TList.ID,
                relationId = FileSyncSetting.RELATION,
            ),
            isEntity = false,
            elementSchemaId = FileSyncSetting.ID,
        )
        return (proxy.database.getArrayData(ref)?.toList() ?: emptyList())
            .map { row -> row.deviceId() }
            .sortedBy { it }
    }

    private fun Data.deviceId(): String? = when (this) {
        is Entity<*> -> runCatching { getFieldValue<TString>(FileSyncSetting.Field.DEVICE_ID).get() }.getOrNull()
        is Composite -> runCatching { getField<TString>(FileSyncSetting.Field.DEVICE_ID).get() }.getOrNull()
        else -> null
    }
}
