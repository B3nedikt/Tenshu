package org.tenshu.sync.proxy

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.entity.DataId
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.identity.IdentityService
import org.tenshu.identity.MemberAuthorityKey
import org.tenshu.identity.OwnedRealmMaster
import org.tenshu.identity.RetainedRealmKey
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.sync.common.RealmDeviceKey
import org.tenshu.sync.common.SyncManager

/**
 * Rebuilds this device's shared realms from the memberships it has stored.
 *
 * [RealmRegistry] is in memory, and a realm enters it through a create, an accept or a membership
 * save. So after a restart, or when the client session that elected the sync engine goes away,
 * every shared realm was gone while its rows remained. A read of a shared file then fell through to
 * the **personal** relay and answered 404, and the realm stopped syncing.
 *
 * Each realm returns through the path that would have joined it, under the per-realm device key kept
 * at rest ([SyncManager.realmDeviceKey]), so the relay sees the device it already admitted.
 *
 * ⚠ A device that starts locked has no A13 and can open nothing, so this is asked again on every
 * sync tick and before a read that names an unregistered realm. It costs one store read when
 * nothing is missing.
 *
 */
internal class SharedRealmRestorer(
    internal val executionContext: ExecutionContext,
    private val syncManager: SyncManager,
    private val realmRegistry: RealmRegistry,
    internal val joinObserver: SharedRealmJoinObserver,
    internal val selfBindObserver: MemberSelfBindObserver?,
) {
    /** A tick, a read and startup can all ask at once, and each realm must be joined only once. */
    private val lock = reentrantLock()

    /** The realms this store holds a membership for that have no runtime yet. */
    fun missingRealmIds(): List<String> = storedRealmIds().filterNot(realmRegistry::isRegistered)

    fun restoreMissing() {
        if (realmRegistry.isForgetting) return
        // ⚠ Before the A13 read: on a host that derives it from the phrase, every tick.
        if (storedRealmIds().all(realmRegistry::isRegistered)) return
        lock.withLock {
            if (syncManager.getRealmEncryptionKeyPair() == null) return
            storedRealmIds().filterNot(realmRegistry::isRegistered).forEach(::restore)
        }
    }

    /**
     * Move each running realm onto the key its stored membership holds.
     *
     * ⚠⚠ iOS route 1 runs one runtime per app over one shared store, so a rotation in one app changes
     * the row without firing an observer in the others. Left alone, an owner's runtime goes on sealing
     * under the retired key, which a removed member still holds (T-GR-02).
     */
    fun adoptStoredKeys() {
        if (realmRegistry.isForgetting) return
        lock.withLock {
            if (syncManager.getRealmEncryptionKeyPair() == null) return
            storedRealmIds().filter(realmRegistry::isRegistered).forEach { realmId ->
                try {
                    joinObserver.join(realmId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    println("SharedRealmRestorer -> could not refresh the key of $realmId: ${e.message}")
                }
            }
        }
    }

    /** Ask the relay to admit this member device again, after it refused the device's token. */
    fun readmitMember(realmId: String) {
        selfBindObserver?.readmit(realmId)
    }

    private fun restore(realmId: String) {
        try {
            // ⚠ A rotation landed partly before the process died: the retired-key row is here and the
            // new membership is not. Registering now would seal new content under the key a removed
            // member still holds (T-GR-02). The join observer picks the realm up when the row arrives.
            val membership = readRow<SharedRealmMembership>(SharedRealmMembership.ID, realmId) ?: return
            val keyId = sha256(membership.wrappedMasterKey.get()).toHexLower()
            val retiredRow = RetainedRealmKey.compositeKey(realmId, keyId)
            if (readRow<RetainedRealmKey>(RetainedRealmKey.ID, retiredRow) != null) return
            val isMemberHere = readRow<OwnedRealmMaster>(OwnedRealmMaster.ID, realmId) == null &&
                readRow<MemberAuthorityKey>(MemberAuthorityKey.ID, realmId) != null
            if (isMemberHere && selfBindObserver != null) {
                selfBindObserver.selfBind(realmId)
            } else {
                joinObserver.join(realmId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // One unreadable realm must not stop the others. The next tick asks again.
            println("SharedRealmRestorer -> could not restore $realmId: ${e.message}")
        }
    }

    private fun storedRealmIds(): List<String> {
        // A wiring without the identity service declares no such relation, and has no memberships.
        val memberships = runCatching {
            executionContext.relationReference(IdentityService.Relations.SHARED_REALM_MEMBERSHIPS)
        }.getOrNull() ?: return emptyList()
        return executionContext.database.getArrayData(memberships)
            ?.toList().orEmpty()
            .mapNotNull { (it as? SharedRealmMembership)?.sharedRealmId?.get() }
    }

    private inline fun <reified T> readRow(type: String, realmId: String): T? =
        executionContext.database.getData(
            DataId.StringDataId.create(executionContext.context, type, realmId),
        ) as? T
}

/**
 * This device's stored key for [realmId], or a new one, kept before anything uses it.
 *
 * ⚠ Never the personal A4 ([personalPublicKey]), which would link the share to the personal realm
 * (T-GR-05).
 */
internal fun SyncManager.realmDeviceKeyOrMint(
    cryptoManager: SyncCryptoManager,
    realmId: String,
    personalPublicKey: ByteArray,
): RealmDeviceKey {
    try {
        val key = getOrStoreRealmDeviceKey(realmId) { cryptoManager.generateDeviceSigningKeyPair() }
        if (!key.keyPair.publicKey.contentEquals(personalPublicKey)) return key
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("SharedRealmRestorer -> could not read the device key for $realmId: ${e.message}")
    }
    val minted = cryptoManager.generateDeviceSigningKeyPair()
    keepRealmDeviceKey(realmId, minted, admitted = false)
    return RealmDeviceKey(minted, admitted = false)
}

/**
 * Store a realm device key, surviving a storage failure: the key still works for this session, and
 * the cost is one more device admission after the next restart.
 */
internal fun SyncManager.keepRealmDeviceKey(
    realmId: String,
    keyPair: SyncCryptoManager.KeyPair,
    admitted: Boolean,
) {
    try {
        storeRealmDeviceKey(realmId, keyPair, admitted)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("SharedRealmRestorer -> could not keep the device key for $realmId: ${e.message}")
    }
}
