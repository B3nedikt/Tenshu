@file:OptIn(DelicateCoroutinesApi::class)

package app.tenshu.sdk.internal

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.id
import org.tenshu.sync.proxy.SyncObserver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** [WebVersionCaps] reaches the sync engine, and its literals name real services and types. */
class WebVersionCapsTest {

    @Test
    fun theSyncEngineIsBuiltWithTheCaps() = GlobalScope.promise {
        JsRuntime.awaitReady()
        val observer = assertIs<SyncObserver>(JsRuntime.tombstoneEmitterHolder.emitter)
        assertEquals(WebVersionCaps, observer.versionCaps, "an unwired cap stops every older app at the first write")
    }

    @Test
    fun everyCapNamesADeclaredServiceAheadOfItAndTypesThatServiceOwns() = GlobalScope.promise {
        JsRuntime.awaitReady()
        val schemas: SchemaRegistry = JsRuntime.schemaRegistry
        val declared = schemas.serviceSchemas().associate { it.id.get() to it.version }
        for (cap in WebVersionCaps) {
            val version = declared[cap.serviceId] ?: error("${cap.serviceId} is not declared")
            assertTrue(cap.version < version, "${cap.serviceId}: the cap v${cap.version} holds nothing back from v$version")
            for (type in cap.typesSince) assertEquals(cap.serviceId, schemas.owningServiceOf(type), type)
        }
    }
}
