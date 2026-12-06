package org.tenshu.core.common

import org.tenshu.core.Data
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import kotlin.test.Test
import kotlin.test.assertEquals

/** [storeWideCopiesOf] reports copies that exist, once per registry, never one per context. */
class StoreWideObserversTest {

    private class Probe : DataObserver {
        override fun onDataSaved(data: Data, origin: WriteOrigin) = Unit
        override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
    }

    private val home = TestProxy(schemaRegistry = createSyntheticTestRegistry())
    private val other = TestProxy(schemaRegistry = createSyntheticTestRegistry())
    private val store = home.clientRegistry.proxy

    @Test
    fun aContextOnAnotherProxyWhoseRegistryHasNoCopy_isNotReported() {
        store.observerRegistry.add(Probe())
        val contexts = listOf(home.clientRegistry.getExecutionContext("a"), other.clientRegistry.getExecutionContext("b"))

        assertEquals(listOf("proxy"), storeWideCopiesOf(store, contexts) { it is Probe })
    }

    @Test
    fun twoContextsOnOneOtherProxy_reportItsCopyOnce() {
        store.observerRegistry.add(Probe())
        other.clientRegistry.proxy.observerRegistry.add(Probe())
        val contexts = listOf(other.clientRegistry.getExecutionContext("b"), other.clientRegistry.getExecutionContext("c"))

        assertEquals(listOf("proxy", "b"), storeWideCopiesOf(store, contexts) { it is Probe })
    }
}
