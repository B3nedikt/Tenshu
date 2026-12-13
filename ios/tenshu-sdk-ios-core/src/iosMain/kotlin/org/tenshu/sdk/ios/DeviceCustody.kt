@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import org.tenshu.core.common.delegate.ControlCustodyKeychain
import org.tenshu.core.common.delegate.IosSecureStorageDelegate
import org.tenshu.core.common.proxy.db.appGroupContainerDirectory
import org.tenshu.core.common.proxy.db.TENSHU_APP_GROUP
import org.tenshu.core.common.security.cryptoBackendsModule
import org.tenshu.sync.proxy.SyncManagerImpl
import org.koin.dsl.koinApplication
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.writeToFile

/**
 * This device's realm identity as every first-party app can see it (`ios-standalone-first-launch.md`
 * §4.6, §4.7, §9.4): the custody bucket in the shared Keychain group ([ControlCustodyKeychain]), the
 * forget marker in it, and the install sentinel in the App Group container.
 *
 * Read-only for the apps. Control (and, from S2b, the custodian that mints in an app) writes the
 * marker and the sentinel.
 */
object DeviceCustody {

    /** What the custody bucket says about this device. */
    enum class State {
        /** No realm identity on this device. */
        ABSENT,

        /** A realm identity, and nobody is removing it. */
        PRESENT,

        /** A realm identity that a forget (`ControlSurface.wipeDeviceState`) is removing, or left half-removed. */
        FORGETTING,
    }

    /**
     * Plain-string slot in the custody bucket: written first by a forget, removed after its custody
     * purge. ⚠ An app that sees it must never republish the bridge from custody: that would bring back
     * the identity being forgotten (§9.4).
     */
    const val FORGET_MARKER: String = "standalone.forget_in_progress"

    /** The App Group file that says "a Tenshu app has set this phone up since the App Group was created" (§4.6). */
    const val INSTALL_SENTINEL_NAME: String = "install.sentinel"

    /** The custody bucket's state, read through its own Keychain service. Cheap; any thread. */
    fun state(): State {
        val delegate = ControlCustodyKeychain.sharedGroupDelegate(crypto().get())
        // OWNER_ID is the realm-membership marker (`ControlSurface.hasResidentIdentity`). Judged by the
        // item, never by decrypting it: a secret that cannot be read is still an identity here.
        return stateOf(
            ownerItemPresent = delegate.hasSecretItem(SyncManagerImpl.Keys.OWNER_ID),
            forgetMarker = delegate.getString(FORGET_MARKER),
        )
    }

    /**
     * [ownerItemPresent] `null` is a Keychain that cannot tell (a launch before first unlock): read as
     * [State.PRESENT], so a probe that failed never licenses a wipe.
     */
    internal fun stateOf(ownerItemPresent: Boolean?, forgetMarker: String?): State = when {
        ownerItemPresent == false -> State.ABSENT
        forgetMarker != null -> State.FORGETTING
        else -> State.PRESENT
    }

    /** Mark a forget under way. Control's `wipeDeviceState`, before anything else. Control's process only. */
    fun beginForget() {
        controlDelegate().storeString(FORGET_MARKER, "1")
    }

    /**
     * No forget is under way any more: it finished (custody is gone), or Control published the bridge
     * again, which only an unlocked Control in ordinary use does, so the forget was abandoned (§9.4).
     * Control's process only. Idempotent.
     */
    fun endForget() {
        controlDelegate().remove(FORGET_MARKER)
    }

    /** Whether the App Group install sentinel exists. False when there is no App Group container. */
    fun installSentinelPresent(): Boolean {
        val path = sentinelPath() ?: return false
        return NSFileManager.defaultManager.fileExistsAtPath(path)
    }

    /** Write the App Group install sentinel. Idempotent; false when it could not be written. */
    fun markInstallSentinel(): Boolean {
        val path = sentinelPath() ?: return false
        if (NSFileManager.defaultManager.fileExistsAtPath(path)) return true
        @Suppress("CAST_NEVER_SUCCEEDS")
        return ("1\n" as NSString).writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)
    }

    private fun sentinelPath(): String? = appGroupContainerDirectory(TENSHU_APP_GROUP, INSTALL_SENTINEL_NAME)

    private fun crypto() = koinApplication { modules(cryptoBackendsModule()) }.koin

    /** Control's own delegate: resolving its group is Control's move into the shared group (S1). */
    private fun controlDelegate(): IosSecureStorageDelegate = ControlCustodyKeychain.delegate(crypto().get())
}
