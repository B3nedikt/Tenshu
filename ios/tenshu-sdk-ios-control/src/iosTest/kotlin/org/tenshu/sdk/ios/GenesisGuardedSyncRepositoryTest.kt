package org.tenshu.sdk.ios

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * `ios-standalone-first-launch.md` §9.9: Control's onboarding never gives this phone a second
 * identity over one a Tenshu app made in the shared custody, and a new realm or a recovery holds the
 * standalone claim while it runs.
 */
class GenesisGuardedSyncRepositoryTest {

    private class Run(var identity: Boolean = false, var claimFree: Boolean = true) {
        var guard: GenesisGuardedSyncRepository? = null
        var taken = 0
        var released = 0
        var identityDuringRun: (() -> Unit)? = null
        var innerCalls = 0
    }

    private fun guarded(run: Run): GenesisGuardedSyncRepository {
        val inner = object : app.tenshu.control.data.SyncRepository by FakeControlSyncRepository() {
            override suspend fun createRealm(recoveryPhrase: String, deviceName: String): TResult<Data?> {
                run.innerCalls++
                assertEquals(run.taken, run.released + 1, "the claim is held while the realm is made")
                assertEquals(true, run.guard?.running, "Control's own genesis is running")
                return FakeControlSyncRepository().createRealm(recoveryPhrase, deviceName)
            }

            override suspend fun recoveryClaim(recoveryPhrase: String, deviceName: String): TResult<Data?> {
                run.innerCalls++
                assertEquals(run.taken, run.released + 1, "the claim is held while the recovery runs")
                return FakeControlSyncRepository().recoveryClaim(recoveryPhrase, deviceName)
            }
        }
        return GenesisGuardedSyncRepository(
            inner,
            foreignIdentity = { run.identity },
            claim = {
                if (!run.claimFree) {
                    null
                } else {
                    run.taken++
                    run.identityDuringRun?.invoke()
                    ({ run.released++ })
                }
            },
        ).also { run.guard = it }
    }

    private fun assertRefused(result: TResult<*>, what: String) {
        assertIs<TResult.Failure<*>>(result, "$what: refused")
    }

    @Test
    fun onAPhoneWithNoIdentityANewRealmAndARecoveryRunUnderTheClaim() = runTest {
        val run = Run()
        val repository = guarded(run)
        assertIs<TResult.Success<*>>(repository.createRealm("phrase", "iPhone"))
        assertIs<TResult.Success<*>>(repository.recoveryClaim("phrase", "iPhone"))
        assertEquals(2, run.innerCalls)
        assertEquals(2, run.released, "released after each")
        assertEquals(false, run.guard?.running, "and no longer running after")
    }

    @Test
    fun anIdentityAnAppMadeRefusesEveryWayOfSettingThePhoneUp() = runTest {
        val run = Run(identity = true)
        val repository = guarded(run)
        assertRefused(repository.createRealm("phrase", "iPhone"), "a new realm")
        assertRefused(repository.recoveryClaim("phrase", "iPhone"), "a recovery")
        assertRefused(repository.initiatePairing("owner", "secret", "iPhone", ByteArray(32)), "joining by a code")
        assertRefused(repository.offerPairing("iPhone"), "joining by an offer")
        assertEquals(0, run.innerCalls)
        assertEquals(0, run.taken, "refused before the claim")
    }

    @Test
    fun withNoIdentityJoiningByPairingRunsAndTakesNoClaim() = runTest {
        val run = Run()
        val repository = guarded(run)
        assertIs<TResult.Success<*>>(repository.initiatePairing("owner", "secret", "iPhone", ByteArray(32)))
        // The fake has no offer: reaching its "not supported" is the call going through.
        kotlin.test.assertFailsWith<NotImplementedError> { repository.offerPairing("iPhone") }
        assertEquals(0, run.taken, "its wait can outlast the claim: it holds none")
    }

    @Test
    fun theClaimGoesBackWhenTheRealmCallThrows() = runTest {
        val run = Run()
        val inner = object : app.tenshu.control.data.SyncRepository by FakeControlSyncRepository() {
            override suspend fun createRealm(recoveryPhrase: String, deviceName: String): TResult<Data?> =
                throw IllegalStateException("made-up failure")
        }
        val repository = GenesisGuardedSyncRepository(inner, foreignIdentity = { false }, claim = { run.taken++; { run.released++ } })
        kotlin.test.assertFailsWith<IllegalStateException> { repository.createRealm("phrase", "iPhone") }
        assertEquals(1, run.released)
    }

    @Test
    fun anAppSettingThePhoneUpNowHoldsOffANewRealm() = runTest {
        val run = Run(claimFree = false)
        assertRefused(guarded(run).createRealm("phrase", "iPhone"), "the claim is an app's")
        assertEquals(0, run.innerCalls)
    }

    @Test
    fun anIdentityThatLandsJustBeforeTheClaimIsTakenIsStillSeen() = runTest {
        // An app finished its mint between the first read and the claim.
        val run = Run()
        run.identityDuringRun = { run.identity = true }
        assertRefused(guarded(run).createRealm("phrase", "iPhone"), "read again under the claim")
        assertEquals(0, run.innerCalls)
        assertEquals(1, run.released, "the claim goes back")
    }
}
