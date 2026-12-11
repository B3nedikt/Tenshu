package org.tenshu.sdk.ios

import app.tenshu.control.data.SyncRepository
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.common.impl.GenericErrorDto
import org.tenshu.core.common.impl.ResultFailureDto
import org.tenshu.sync.OfferPairingSession
import org.tenshu.sync.PairingInitiation

/**
 * Control's onboarding on a phone a Tenshu app may already have set up
 * (`ios-standalone-first-launch.md` §9.9). The custody is shared: an app that made a realm while
 * Control sat on Welcome wrote it where Control's own genesis writes. So every call that gives this
 * phone an identity first asks whether the custody already holds one, and refuses when it does: a
 * second identity strands the first one's data.
 *
 * - A new realm and a recovery also hold the standalone claim for their run, as an app's genesis
 *   does, so no app mints, takes a claim over, or purges custody meanwhile. [claim] answers the
 *   release, or null when the claim is taken: an app is setting the phone up now.
 * - Joining by pairing is checked when it starts. Its wait can outlast the claim's stale time, so it
 *   holds none. Nor does a new realm or a recovery that outlasts that time (its relay step, before
 *   it writes custody): an app minting in either window is the one case left (§9.9).
 *
 * ⚠ [foreignIdentity] is an identity in the custody that Control's own manager does not hold. One
 * it holds is Control's: a genesis writes it before its relay step, which can fail and be retried.
 * ⚠ The custody is read before the claim and again under it: the claim says nothing about an
 * identity an app finished making before it was taken.
 */
internal class GenesisGuardedSyncRepository(
    private val inner: SyncRepository,
    private val foreignIdentity: () -> Boolean,
    private val claim: () -> (() -> Unit)?,
) : SyncRepository by inner {

    override suspend fun createRealm(recoveryPhrase: String, deviceName: String): TResult<Data?> =
        claimed("a new realm") { inner.createRealm(recoveryPhrase, deviceName) }

    override suspend fun recoveryClaim(recoveryPhrase: String, deviceName: String): TResult<Data?> =
        claimed("a recovery") { inner.recoveryClaim(recoveryPhrase, deviceName) }

    override suspend fun initiatePairing(
        ownerId: String,
        pairingSecret: String,
        deviceName: String,
        otherDevicePublicKey: ByteArray,
    ): TResult<PairingInitiation> =
        refusal("joining by pairing") ?: inner.initiatePairing(ownerId, pairingSecret, deviceName, otherDevicePublicKey)

    override suspend fun offerPairing(deviceName: String): TResult<OfferPairingSession> =
        refusal("joining by pairing") ?: inner.offerPairing(deviceName)

    /**
     * Control's own genesis or recovery is running. It writes custody a moment before its manager
     * holds the keys, so an identity seen meanwhile is Control's own, not an app's (§9.9).
     */
    @kotlin.concurrent.Volatile
    var running: Boolean = false
        private set

    private suspend fun claimed(what: String, run: suspend () -> TResult<Data?>): TResult<Data?> {
        refusal<Data?>(what)?.let { return it }
        val release = claim() ?: return failure(what, "a Tenshu app is setting this iPhone up now")
        try {
            refusal<Data?>(what)?.let { return it }
            running = true
            return run()
        } finally {
            running = false
            release()
        }
    }

    private fun <T : Data?> refusal(what: String): TResult<T>? =
        if (foreignIdentity()) failure(what, "this iPhone already holds an identity Control has not loaded") else null

    private fun <T : Data?> failure(what: String, why: String): TResult<T> {
        println("[genesis-guard] $what refused: $why")
        return ResultFailureDto(GenericErrorDto("$MESSAGE: $why"))
    }

    internal companion object {
        const val MESSAGE = "Not set up"
    }
}
