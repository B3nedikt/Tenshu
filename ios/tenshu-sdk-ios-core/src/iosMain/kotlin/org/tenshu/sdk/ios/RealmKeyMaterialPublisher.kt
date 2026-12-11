package org.tenshu.sdk.ios

import org.tenshu.core.common.epc.RealmKeyMaterial
import org.tenshu.core.common.epc.RealmKeyMaterialBridge
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.proxy.personalRealmOnRelay
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Publishes this realm's key material — `derivedKeys` (sharedIdentity + sharedVolume), the A4 device
 * signing key and A13 — into the **shared `app.tenshu.shared` Keychain group** ([RealmKeyMaterialBridge]),
 * where every first-party route-1 app adopts it. Requires an **unlocked** realm (the in-memory
 * `currentRealmContext()`).
 *
 * In `:tenshu-sdk-ios-core` rather than Control's SDK because from S2 of `ios-standalone-first-launch.md`
 * the app that mints the realm publishes too (§9.2). ⚠ Durably shares realm key material with every
 * first-party app — threat model A4, Decision C.
 */
object RealmKeyMaterialPublisher {

    /** Returns a non-secret fingerprint summary (so a harness can confirm the apps read the *same* bytes), or why nothing was published. */
    @OptIn(ExperimentalEncodingApi::class)
    fun publish(syncManager: SyncManager): String {
        val context = syncManager.currentRealmContext() ?: return "no realm context (locked / not set up)"
        val a4 = syncManager.getDeviceSigningKeyPair()
        val deviceBlob = Base64.encode(a4.publicKey) + "|" + Base64.encode(a4.privateKey)
        // A13: the realm encryption keypair — what seals contact invites; derivable on an unlocked
        // host or held by a joiner. Without it the apps' sharing cluster is read-only.
        val a13 = syncManager.getRealmEncryptionKeyPair()
        val material = RealmKeyMaterial(
            sharedIdentityKey = context.derivedKeys.sharedIdentityKey,
            sharedVolumeKey = context.derivedKeys.sharedVolumeKey,
            deviceSigningBlob = deviceBlob.encodeToByteArray(),
            ownerId = context.ownerId,
            deviceId = context.deviceId,
            realmEncryptionPublicKey = a13?.publicKey,
            realmEncryptionPrivateKey = a13?.privateKey,
            // Read by the apps' own runtimes, which hold no account state of their own (§17.5 of
            // `drive-shared-placements.md`). ⚠ Published once per process (at its first unlock or onboarding), so it can
            // go stale after an account is made; the shared replica's pull cursor (`lastSyncTimestamp`) then carries it,
            // as the first personal pull by Control or the app flips `personalRealmOnRelay()` for both.
            personalRealmOnRelay = syncManager.personalRealmOnRelay(),
        )
        if (!RealmKeyMaterialBridge.publish(material)) return "publish failed"
        return "published  id=${RealmKeyMaterialBridge.fingerprint(material.sharedIdentityKey)}" +
            "  vol=${RealmKeyMaterialBridge.fingerprint(material.sharedVolumeKey)}" +
            "  a4=${RealmKeyMaterialBridge.fingerprint(material.deviceSigningBlob)}"
    }
}
