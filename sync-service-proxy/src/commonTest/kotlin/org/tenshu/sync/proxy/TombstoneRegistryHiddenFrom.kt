package org.tenshu.sync.proxy

import org.tenshu.core.Data
import org.tenshu.core.common.proxy.LaneAwareDataObserver
import org.tenshu.core.common.proxy.ObserverPhase
import org.tenshu.core.common.proxy.ProxyContext
import org.tenshu.core.common.proxy.Session
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId

/**
 * Stands in for [registry] on [proxy]'s registry and hands it every write but the saves of the
 * session [hidden] names and the deletes made inside [unobserved]: a store an older build wrote,
 * where the tombstone registry observed only some sessions. Every other observer still sees those
 * writes, so the row is emitted and stamped as it was, and only the index entry is missing.
 *
 * A save is told apart by the session [LaneAwareDataObserver] hands it; a delete carries none, so a
 * test marks the hidden session's deletes with [unobserved].
 */
internal class TombstoneRegistryHiddenFrom(
    private val registry: TombstoneRegistry,
    private val hidden: () -> Session?,
) : LaneAwareDataObserver {

    private var hidingDeletes = false

    /** Runs [block] with its deletes hidden from the registry, as a delete through the hidden session was. */
    fun <T> unobserved(block: () -> T): T {
        hidingDeletes = true
        try {
            return block()
        } finally {
            hidingDeletes = false
        }
    }

    private fun hides(source: Session?): Boolean = source != null && source === hidden()

    override fun admitsToLane(data: Data, origin: WriteOrigin, syncLaneId: String, source: Session?): Boolean =
        hides(source) || registry.admitsToLane(data, origin, syncLaneId, source)

    override fun prepareSave(data: Data, origin: WriteOrigin, source: Session?): Any? =
        if (hides(source)) null else registry.prepareSave(data, origin, source)

    override fun onDataSaved(data: Data, origin: WriteOrigin, syncLaneId: String?, prepared: Any?, source: Session?) {
        if (!hides(source)) registry.onDataSaved(data, origin, syncLaneId, prepared, source)
    }

    override fun onDataSaved(data: Data, origin: WriteOrigin, syncLaneId: String?) = registry.onDataSaved(data, origin, syncLaneId)

    override fun onDataSaved(data: Data, origin: WriteOrigin) = registry.onDataSaved(data, origin)

    override fun beforeDataDeleted(dataId: DataId, origin: WriteOrigin) {
        if (!hidingDeletes) registry.beforeDataDeleted(dataId, origin)
    }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) {
        if (!hidingDeletes) registry.onDataDeleted(dataId, origin)
    }

    companion object {
        /** Replaces [registry] on [proxy]'s registry with a [TombstoneRegistryHiddenFrom] that hides [hidden]'s writes. */
        fun install(proxy: ProxyContext, registry: TombstoneRegistry, hidden: () -> Session?): TombstoneRegistryHiddenFrom =
            TombstoneRegistryHiddenFrom(registry, hidden).also {
                proxy.observerRegistry.remove(registry)
                proxy.observerRegistry.add(it, ObserverPhase.SYNC_CORE)
            }
    }
}
