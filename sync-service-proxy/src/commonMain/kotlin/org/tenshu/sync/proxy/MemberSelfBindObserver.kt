package org.tenshu.sync.proxy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.identity.MemberAuthorityKey
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.sync.common.MemberDeviceBinding
import org.tenshu.sync.common.RealmContext
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.common.deviceIdForPublicKey
import org.tenshu.sync.common.SyncRelay
import org.tenshu.sync.common.membershipCapabilityFromStored

/**
 * GR-3 / D9-b cross-device self-bind: the sibling of [SharedRealmJoinObserver] for
 * **cross-user grants**. When a member accepts a grant on device 1, their
 * [MemberAuthorityKey] (A26, with the master-signed capability) + their
 * [SharedRealmMembership] (Kr) sync to device 2 via their personal realm. Device 2
 * must then **self-bind**: mint its own fresh per-realm device key, register the
 * realm with that key (D2 unlinkability — *not* the personal A4 the plain
 * [SharedRealmJoinObserver] would use), sign a [MemberDeviceBinding] with the synced
 * A26 private key, and `POST /sync/realm-member/admit`. Without this, device 2's JWT
 * for the shared `ownerId` is rejected and it cannot sync the shared realm at all.
 *
 * Acts **only on [WriteOrigin.SYNC_INGEST]** — the accepting device already bound
 * itself in `SharedRealmGrantManager.accept` (a `USER`-origin write), so it must not
 * re-bind. Fires on either the authority key or the membership row arriving and
 * proceeds once **both** are present (arrival order is non-deterministic). Registers
 * the realm with the per-realm key this device keeps at rest, then admits it unless the
 * relay already has. A once-per-realm in-memory guard avoids re-binding within a session.
 */
@OptIn(ExperimentalStdlibApi::class)
class MemberSelfBindObserver(
    private val executionContext: ExecutionContext,
    private val syncManager: SyncManager,
    private val cryptoManager: SyncCryptoManager,
    private val realmRegistry: RealmRegistry,
    private val grantedRelayFactory: (RealmContext) -> SyncRelay?,
    private val nowMs: () -> Long,
    /** Scope the suspend relay admission launches on (the observer callback is non-suspend). */
    private val coroutineScope: CoroutineScope,
) : DataObserver {

    private val boundRealms = mutableSetOf<String>()
    private val boundAuthority = HashMap<String, ByteArray>()
    private val boundAtEnd = HashMap<String, Long>()

    override fun onDataSaved(data: Data, origin: WriteOrigin) {
        if (origin != WriteOrigin.SYNC_INGEST) return
        val realmId = data.realmIdOrNull() ?: return
        selfBind(realmId)
    }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit

    /**
     * Register [realmId] under this device's kept per-realm key, and admit it unless the relay
     * already has. ⚠ Also how a member's realm comes back after a restart ([SharedRealmRestorer]).
     */
    internal fun selfBind(realmId: String) {
        // ⚠ Before anything mints a key: one stored now would outlive the identity being forgotten.
        if (realmRegistry.isForgetting) return
        // ⚠⚠ Access ended here, and the rows are mid-cleanup: binding would undo it.
        if (realmRegistry.isEnded(realmId)) return
        // ⚠ A binding from before an end says nothing about the access that follows it: a re-invitation accepted on
        // this device must not look like another device's new key, or it would be rebound under a fresh device key.
        val endCount = realmRegistry.endCount(realmId)
        if (boundAtEnd[realmId] != endCount) {
            boundRealms.remove(realmId)
            boundAuthority.remove(realmId)
            boundAtEnd[realmId] = endCount
        }
        val authority = readAuthority(realmId) ?: return
        // A new key got past the check above, so any notice about the old one no longer applies here.
        realmRegistry.sharedRealmEnder?.onRejoined(realmId)
        // ⚠⚠ Another of this user's devices accepted a new invitation. The relay ties a device id to the
        // authority that admitted it, so this device joins again under a new per-realm key.
        val previous = boundAuthority[realmId]
        if (previous != null && !previous.contentEquals(authority.publicKey.get())) {
            realmRegistry.unregister(realmId)
            syncManager.removeRealmDeviceKey(realmId)
            boundRealms.remove(realmId)
        }
        if (realmId in boundRealms && realmRegistry.isRegistered(realmId)) return

        val membership = readMembership(realmId) ?: return
        val myEnc = syncManager.getRealmEncryptionKeyPair() ?: return

        val kr = try {
            cryptoManager.unwrapKeyForIdentity(membership.wrappedMasterKey.get(), myEnc.privateKey)
        } catch (_: Exception) {
            return // wrapped to a different member — not for us
        }
        boundRealms.add(realmId)
        boundAuthority[realmId] = authority.publicKey.get()

        val stored = syncManager.realmDeviceKeyOrMint(
            cryptoManager,
            realmId,
            personalPublicKey = syncManager.getDeviceSigningKeyPair().publicKey,
        )
        val deviceKey = stored.keyPair
        val running = realmRegistry.runtimeFor(realmId)
        // The plain join observer may have registered this same key a moment ago, for the same save.
        val realmContext =
            running?.context?.takeIf { it.deviceSigningKeyPair.publicKey.contentEquals(deviceKey.publicKey) }
                ?: RealmContext(
                    ownerId = realmId,
                    deviceId = deviceIdForPublicKey(deviceKey.publicKey),
                    derivedKeys = cryptoManager.deriveSharedRealmKeys(kr),
                    deviceSigningKeyPair = deviceKey,
                    masterKeyPair = null,
                    retiredKeys = buildRealmKeyring(executionContext, cryptoManager, realmId, myEnc.privateKey),
                ).also { realmRegistry.register(it, grantedRelayFactory(it)) }

        if (!stored.admitted) admit(realmContext, authority)
    }

    /** Admit this device again under its kept key, after the relay refused its token. */
    internal fun readmit(realmId: String) {
        val realm = realmRegistry.runtimeFor(realmId)?.context ?: return
        if (realm.masterKeyPair != null) return
        admit(realm, readAuthority(realmId) ?: return)
    }

    /**
     * Over the per-realm relay (admitMember is unauthenticated: the capability chain is the
     * credential). Suspend, so launched. A failure (offline) releases the guard and leaves the key
     * marked unadmitted, so the next synced save or restart retries.
     */
    private fun admit(realm: RealmContext, authority: MemberAuthorityKey) {
        val realmId = realm.ownerId
        val relay = realmRegistry.runtimeFor(realmId)?.relay
        val authorityPub = authority.publicKey.get()
        val capability = membershipCapabilityFromStored(realmId, authorityPub, authority.capability.get())
        val boundAt = nowMs()
        val binding = MemberDeviceBinding(
            realmId = realmId,
            deviceId = realm.deviceId,
            perRealmDevicePublicKey = realm.deviceSigningKeyPair.publicKey,
            boundAt = boundAt,
            signature = cryptoManager.signEd25519(
                authority.privateKey.get(),
                MemberDeviceBinding.message(realmId, realm.deviceId, realm.deviceSigningKeyPair.publicKey, boundAt),
            ),
        )
        coroutineScope.launch {
            val admitted = try {
                relay?.admitMember(
                    realmId, capability, binding,
                    admittedAtHlc = realmRegistry.admissionStampFor(realmId, executionContext.context),
                ) is TResult.Success<*>
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (admitted) {
                // ⚠ Only flips the entry it finds: this reply can land after "Forget this device".
                runCatching {
                    syncManager.markRealmDeviceKeyAdmitted(realmId, realm.deviceSigningKeyPair.publicKey)
                }
            } else {
                boundRealms.remove(realmId)
            }
        }
    }

    private fun Data.realmIdOrNull(): String? = when (this) {
        is MemberAuthorityKey -> sharedRealmId.get()
        is SharedRealmMembership -> sharedRealmId.get()
        is Entity<*> -> when (type.get()) {
            MemberAuthorityKey.ID -> getFieldValue<TString>(MemberAuthorityKey.Fields.SHARED_REALM_ID).get()
            SharedRealmMembership.ID -> getFieldValue<TString>(SharedRealmMembership.Fields.SHARED_REALM_ID).get()
            else -> null
        }
        else -> null
    }

    private fun readAuthority(realmId: String): MemberAuthorityKey? =
        executionContext.database.getData(
            DataId.StringDataId.create(executionContext.context, MemberAuthorityKey.ID, realmId),
        ) as? MemberAuthorityKey

    private fun readMembership(realmId: String): SharedRealmMembership? =
        executionContext.database.getData(
            DataId.StringDataId.create(executionContext.context, SharedRealmMembership.ID, realmId),
        ) as? SharedRealmMembership
}
