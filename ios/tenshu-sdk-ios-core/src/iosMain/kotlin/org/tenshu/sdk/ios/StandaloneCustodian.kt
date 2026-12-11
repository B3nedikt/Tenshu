package org.tenshu.sdk.ios

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.koin.dsl.koinApplication
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.delegate.ControlCustodyKeychain
import org.tenshu.core.common.delegate.SecureStorageDelegate
import org.tenshu.core.common.delegate.StandaloneClaim
import org.tenshu.core.common.epc.RealmKeyMaterialBridge
import org.tenshu.core.common.security.cryptoBackendsModule
import org.tenshu.core.common.util.Bip39
import org.tenshu.core.common.util.getPlatformDeviceName
import org.tenshu.sync.client.syncService
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.createRealm
import org.tenshu.sync.proxy.SyncManagerImpl

/**
 * What a [StandaloneCustodian] call did.
 *
 * ⚠⚠ Never the recovery phrase (§4.4, v0.10): it stays in this phone's custody (A9), and Tenshu Control
 * shows it as the first step of turning on sync, the moment it starts to restore anything. An app's
 * first launch shows no phrase, so the words never pass through an app's memory. [detail] never
 * carries it either.
 */
class StandaloneOutcome internal constructor(val kind: Kind, val detail: String) {
    enum class Kind {
        /** This app created the realm; the bridge is published. */
        MINTED,

        /** The bridge was missing and is published again from this phone's custody. */
        REPUBLISHED,

        /** The bridge is there: nothing to do, adopt it. */
        ALREADY_PROVISIONED,

        /** Another app holds the claim on minting: wait for the bridge, then adopt it. */
        ANOTHER_APP_IS_MINTING,

        /** This phone already has a realm identity: [StandaloneCustodian.republish], never mint. */
        IDENTITY_PRESENT,

        /** No identity to republish. */
        NO_IDENTITY,

        /** The realm is locked by a passphrase or Face ID in Control: only Control can open it. */
        LOCKED_IN_CONTROL,

        /** Control is removing this phone's identity (the forget marker, §9.4). */
        BEING_REMOVED,

        /** It went wrong; [detail] says where. Nothing published. */
        FAILED,
    }

    /**
     * What the first-run screen does next (`ios-onboarding`'s `SetUpHereResult`), as a plain string so
     * the shared Swift, which is compiled into every app and imports none of their frameworks, needs
     * no per-app mapping: `ready` (route on the bridge, a realm just created included),
     * `wait` (another app is minting), `locked` / `removing` (only Control can go on), `failed`.
     */
    val route: String
        get() = when (kind) {
            Kind.MINTED, Kind.REPUBLISHED, Kind.ALREADY_PROVISIONED -> "ready"
            Kind.LOCKED_IN_CONTROL -> "locked"
            Kind.BEING_REMOVED -> "removing"
            // Another app's setup landed (or a forget ended) between two reads: try again shortly.
            Kind.ANOTHER_APP_IS_MINTING, Kind.IDENTITY_PRESENT, Kind.NO_IDENTITY -> "wait"
            Kind.FAILED -> "failed"
        }

    override fun toString(): String = "$kind: $detail"
}

/** The claim on minting, for one call (§4.3). */
internal interface CustodianClaim {
    fun take(): Boolean
    fun stillHeld(): Boolean
    fun release()
}

/**
 * A first-party app standing in for Control (`ios-standalone-first-launch.md` §9.3), so that it runs on
 * a phone with no Control installed (App Review 4.2.3(i)):
 *
 * - [mint]: genesis, exactly Control's default path (a new BIP-39 phrase and `createRealm`, no lock),
 *   over this phone's custody bucket in the shared group, then the bridge published and the install
 *   sentinel written. The app then adopts the bridge as it does Control's.
 * - [republish]: custody present and no bridge (an app deleted and reinstalled, the bridge lost): the
 *   realm unlocks itself from its custody, as Control's does at launch, and the bridge is published.
 *
 * Both run a short-lived graph of their own ([FirstPartyLocalRuntime.assembleCustodian]), closed before
 * they return, and hold the claim while they do. Call them **before** the app assembles its own graph.
 */
class StandaloneCustodian internal constructor(
    private val runtime: FirstPartyLocalRuntime,
    private val custody: () -> SecureStorageDelegate,
    private val deviceCustody: () -> DeviceCustody.State,
    private val bridgePresent: () -> Boolean,
    private val claim: () -> CustodianClaim,
    private val declareSqlite: () -> Unit,
    private val publish: (SyncManager) -> Boolean,
    private val markInstalled: () -> Unit,
    private val newPhrase: () -> String,
    private val deviceName: () -> String,
    private val relayBaseUrl: String?,
    private val unlockWaitMs: Long,
    /** Where the graph is assembled and closed: the main thread in production (the binding's install requires it). */
    private val mainContext: kotlin.coroutines.CoroutineContext = Dispatchers.Main,
) {

    /**
     * The first-run screen's one call: republish when this phone already has an identity, mint when
     * it has none. (A forget under way, or a lock, is answered by either.)
     */
    suspend fun setUp(): StandaloneOutcome =
        try {
            if (deviceCustody() == DeviceCustody.State.PRESENT) republish() else mint()
        } catch (c: kotlin.coroutines.cancellation.CancellationException) {
            throw c
        } catch (t: Throwable) {
            // ⚠ Swift sees only a cancellation thrown from a suspend call: anything else would end
            // the app. A Keychain, claim or close failure is a setup that did not land.
            failed("${t::class.simpleName}: ${t.message}")
        }

    /** Create this phone's realm in this app. */
    suspend fun mint(): StandaloneOutcome {
        if (bridgePresent()) return outcome(StandaloneOutcome.Kind.ALREADY_PROVISIONED, "the bridge is there")
        when (deviceCustody()) {
            DeviceCustody.State.PRESENT -> return outcome(StandaloneOutcome.Kind.IDENTITY_PRESENT, "this phone has a realm identity: republish it")
            DeviceCustody.State.FORGETTING -> return outcome(StandaloneOutcome.Kind.BEING_REMOVED, "a forget is under way")
            DeviceCustody.State.ABSENT -> Unit
        }
        return withClaim { held ->
            // Again under the claim: another app may have finished minting between the reads above
            // and the claim.
            if (bridgePresent() || deviceCustody() != DeviceCustody.State.ABSENT) {
                return@withClaim outcome(StandaloneOutcome.Kind.ANOTHER_APP_IS_MINTING, "another app set this phone up meanwhile")
            }
            // ⚠⚠ §4.3: every custody write re-checks the claim. An app suspended mid-genesis (in the
            // Argon2 stretch, before its first write) whose claim was taken over must never write
            // over the winner's custody: its writes throw, and `createRealm` fails.
            withCustodianGraph(ClaimGatedCustody(custody(), held::stillHeld)) { koin ->
                val phrase = newPhrase()
                if (!held.stillHeld()) return@withCustodianGraph failed("the claim was taken over before genesis")
                // ⚠⚠ §9.9: the sentinel before the first custody write. A mint killed anywhere after
                // it must not leave a realm that exists only here under no sentinel: RG-1 would offer
                // to start over from it. A genesis that then fails leaves a sentinel over no identity,
                // which RG-1 reads as a fresh phone.
                markInstalled()
                val created = koin.get<TenshuClient>().syncService.createRealm(phrase, deviceName())
                (created as? TResult.Failure<*>)?.let { return@withCustodianGraph failed("createRealm failed: ${it.error}") }
                // ⚠ The custody is written by now. A claim taken over during genesis means this run
                // outlived STALE_AFTER_MS and another app may be minting too: never publish over it.
                if (!held.stillHeld()) {
                    return@withCustodianGraph failed("⚠ the claim was taken over during genesis: the bridge is not published")
                }
                if (!publish(koin.get())) return@withCustodianGraph failed("the bridge could not be published")
                StandaloneOutcome(StandaloneOutcome.Kind.MINTED, "realm created in this app")
                    .also { log("[standalone] realm created in this app, bridge published") }
            }
        }
    }

    /** Publish the bridge again from this phone's custody. */
    suspend fun republish(): StandaloneOutcome {
        if (bridgePresent()) return outcome(StandaloneOutcome.Kind.ALREADY_PROVISIONED, "the bridge is there")
        when (deviceCustody()) {
            DeviceCustody.State.ABSENT -> return outcome(StandaloneOutcome.Kind.NO_IDENTITY, "no identity on this phone")
            DeviceCustody.State.FORGETTING -> return outcome(StandaloneOutcome.Kind.BEING_REMOVED, "a forget is under way")
            DeviceCustody.State.PRESENT -> Unit
        }
        val delegate = custody()
        if (delegate.getSecret(SyncManagerImpl.Keys.UNLOCK_WRAPPER) != null ||
            delegate.getSecret(SyncManagerImpl.Keys.BIOMETRIC_WRAPPER) != null
        ) {
            return outcome(StandaloneOutcome.Kind.LOCKED_IN_CONTROL, "the realm is locked in Control")
        }
        return withClaim { held ->
            withCustodianGraph(ClaimGatedCustody(delegate, held::stillHeld)) { koin ->
                // The construction-time load from the phrase in custody (SyncManagerImpl's init),
                // which stretches it with Argon2id off the main thread.
                val syncManager = koin.get<SyncManager>()
                var waited = 0L
                while (syncManager.currentRealmContext() == null && waited < unlockWaitMs) {
                    delay(UNLOCK_POLL_MS)
                    waited += UNLOCK_POLL_MS
                }
                if (syncManager.currentRealmContext() == null) return@withCustodianGraph failed("the realm did not unlock from its custody within $unlockWaitMs ms")
                // ⚠ §9.4: Control's forget takes no claim. Re-read right before the publish, after
                // the unlock wait: a forget begun meanwhile must not get its identity back.
                when (deviceCustody()) {
                    DeviceCustody.State.PRESENT -> Unit
                    DeviceCustody.State.FORGETTING -> return@withCustodianGraph outcome(StandaloneOutcome.Kind.BEING_REMOVED, "a forget began during the republish")
                    DeviceCustody.State.ABSENT -> return@withCustodianGraph outcome(StandaloneOutcome.Kind.NO_IDENTITY, "the identity went during the republish")
                }
                if (bridgePresent()) return@withCustodianGraph outcome(StandaloneOutcome.Kind.ALREADY_PROVISIONED, "the bridge came back meanwhile")
                markInstalled()
                if (!publish(syncManager)) return@withCustodianGraph failed("the bridge could not be published")
                outcome(StandaloneOutcome.Kind.REPUBLISHED, "bridge published from this phone's custody")
            }
        }
    }

    private inline fun withClaim(block: (CustodianClaim) -> StandaloneOutcome): StandaloneOutcome {
        val held = claim()
        if (!held.take()) return outcome(StandaloneOutcome.Kind.ANOTHER_APP_IS_MINTING, "another app holds the claim")
        // ⚠⚠ Until the custodian's graph is closed this app reads as unprovisioned
        // (`FirstPartyLocalRuntime.isProvisioned`): the bridge is published before that close, and a
        // host recheck meanwhile (a return from the app switcher) would assemble the app's own graph
        // beside the custodian's, and could purge under it.
        runtime.custodianRunning = true
        try {
            return block(held)
        } finally {
            runtime.custodianRunning = false
            runCatching { held.release() }
        }
    }

    private suspend fun withCustodianGraph(
        delegate: SecureStorageDelegate = custody(),
        block: suspend (org.koin.core.Koin) -> StandaloneOutcome,
    ): StandaloneOutcome {
        val koin = try {
            withContext(mainContext) { runtime.assembleCustodian(delegate, declareSqlite, relayBaseUrl) }
        } catch (t: Throwable) {
            return failed("the custodian's graph could not be assembled: ${t.message}")
        }
        return try {
            block(koin)
        } catch (t: Throwable) {
            failed("${t::class.simpleName}: ${t.message}")
        } finally {
            withContext(mainContext) { runtime.closeCustodian(koin) }
        }
    }

    private fun outcome(kind: StandaloneOutcome.Kind, detail: String) =
        StandaloneOutcome(kind, detail).also { log("[standalone] $it") }

    private fun failed(detail: String) = outcome(StandaloneOutcome.Kind.FAILED, detail)

    private fun log(line: String) = println(line)

    companion object {
        private const val UNLOCK_POLL_MS = 100L

        /** The production custodian for [runtime]'s app. */
        fun production(runtime: FirstPartyLocalRuntime, relayBaseUrl: String? = null): StandaloneCustodian =
            StandaloneCustodian(
                runtime = runtime,
                custody = {
                    val crypto = koinApplication { modules(cryptoBackendsModule()) }.koin
                    ControlCustodyKeychain.sharedGroupDelegate(crypto.get())
                },
                deviceCustody = DeviceCustody::state,
                // The bridge itself: `isProvisioned` reads false while this custodian runs.
                bridgePresent = { RealmKeyMaterialBridge.read() != null },
                claim = { KeychainClaim() },
                declareSqlite = { SharedReplicaChoice.production().declare(SharedReplicaChoice.SQLITE) },
                publish = { RealmKeyMaterialPublisher.publish(it).startsWith("published") },
                markInstalled = { DeviceCustody.markInstallSentinel() },
                newPhrase = { Bip39.generateMnemonic() },
                deviceName = ::getPlatformDeviceName,
                relayBaseUrl = relayBaseUrl,
                unlockWaitMs = 30_000L,
            )
    }
}

/**
 * The custody bucket as the custodian writes it: every write first asks whether the claim is still
 * held, and throws if not (§4.3, "re-read before each custody write"). Reads pass through.
 */
internal class ClaimGatedCustody(
    private val inner: SecureStorageDelegate,
    private val stillHeld: () -> Boolean,
) : SecureStorageDelegate {
    private fun gate(key: String) {
        check(stillHeld()) { "[standalone] the claim on minting was taken over: no custody write ($key)" }
    }
    override fun storeSecret(key: String, value: String) { gate(key); inner.storeSecret(key, value) }
    override fun getSecret(key: String): String? = inner.getSecret(key)
    override fun storeString(key: String, value: String) { gate(key); inner.storeString(key, value) }
    override fun getString(key: String): String? = inner.getString(key)
    override fun remove(key: String) { gate(key); inner.remove(key) }
}

/** [StandaloneClaim], the Keychain's. */
private class KeychainClaim : CustodianClaim {
    private var held: StandaloneClaim.Held? = null
    override fun take(): Boolean = StandaloneClaim.take()?.also { held = it } != null
    override fun stillHeld(): Boolean = held?.let(StandaloneClaim::stillHeld) ?: false
    override fun release() {
        held?.let(StandaloneClaim::release)
        held = null
    }
}
