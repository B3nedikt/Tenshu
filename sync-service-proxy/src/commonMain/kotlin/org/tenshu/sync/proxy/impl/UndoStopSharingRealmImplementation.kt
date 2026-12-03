package org.tenshu.sync.proxy.impl

import kotlinx.coroutines.sync.withLock

import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.sync.UndoStopSharingRealm
import org.tenshu.sync.common.RealmContext
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.proxy.RealmRegistry
import org.tenshu.sync.proxy.SharedRealmGrantException
import org.tenshu.sync.proxy.SharedRealmGrantManager

/**
 * Owner-side `UndoStopSharingRealm` (`shared-realm-lifecycle.md` §6.2): wraps [SharedRealmStopper.undo].
 */
internal class UndoStopSharingRealmImplementation(
    private val syncManager: SyncManager,
    private val cryptoManager: SyncCryptoManager,
    private val relay: SyncRelay,
    private val realmRegistry: RealmRegistry,
    private val grantedRelayFactory: (RealmContext) -> SyncRelay?,
    private val nowMs: () -> Long,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        executionContext: ExecutionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val realmId = (params?.get(UndoStopSharingRealm.Params.REALM_ID) as? TString)?.get()
            ?: error("UndoStopSharingRealm requires realmId")
        fun manager() = SharedRealmGrantManager(
            executionContext = executionContext,
            syncManager = syncManager,
            cryptoManager = cryptoManager,
            relay = relay,
            realmRegistry = realmRegistry,
            grantedRelayFactory = grantedRelayFactory,
            nowMs = nowMs,
        )
        @Suppress("unused")
        fun stopper() = realmRegistry.sharedRealmStopper
            ?: throw SharedRealmGrantException("this device cannot stop sharing folders")
        realmRegistry.grantOps.withLock {
            stopper().undo(realmId)
        }
        return null as T
    }
}
