package org.tenshu.mail.proxy

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.tenshu.mail.proxy.impl.HeldBackoff
import kotlin.random.Random
import org.tenshu.core.Data
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.MirrorMailAccounts
import org.tenshu.mail.SyncMail
import org.tenshu.sync.common.ShareReader
import org.tenshu.sync.common.ShareRelayClient
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.common.TombstoneEmitter

/*
 * What a host needs to run the mail service, in one place, so every platform wires the same
 * thing (`docs/proposals/mail-private-email-service.md` §3.6, *Wired into Control*).
 */

/**
 * The [MailProxyComponents] of a production host.
 *
 * @param mailServerUrl the mail server's origin. ⚠ Blank = **no mail server configured**: every
 *   local operation works and sending queues, but nothing is exchanged and `SyncMail` reports
 *   `not-configured`. That is a build with no server to talk to, not a fault.
 * @param tombstoneEmitter read by the host at each dispatch: it is not available when the host
 *   assembles its graph.
 * @param identityKeyPair this user's contact keypair (A13), or `null` while the device is locked.
 * @param entitlementTokenProvider the commerce entitlement token the mail server takes for
 *   sending — the one the relay's writes carry.
 * @param addressTokenProvider the one it takes for registering and releasing an address, which names
 *   the account. ⚠⚠ Never the one above: the relay must not see it (`MailAccountKey`).
 * @param shareRelayClient, shareReader the relay's share plane, which attachments travel over.
 *   Either `null` = attachments stay on the device: a message with attachments stays in the
 *   outbox, and received ones are not fetched.
 * @param blockEmitterHolder this runtime's sync emitters: how bodies and attachments reach the
 *   realm's content plane.
 * @param syncGate this runtime's one [MailSyncGate]. ⚠⚠ The same instance at every dispatch and
 *   for every session, never one built here: these components are rebuilt per dispatch.
 * @param accounts accounts at other providers (§3.11); `null` on a host with no `ImapConnector`.
 */
fun mailProxyComponents(
    nowEpochMs: () -> Long,
    tombstoneEmitter: TombstoneEmitter?,
    mailServerUrl: String,
    httpClient: HttpClient,
    cryptoManager: SyncCryptoManager,
    identityKeyPair: () -> SyncCryptoManager.KeyPair?,
    entitlementTokenProvider: suspend () -> String?,
    addressTokenProvider: suspend () -> String?,
    fileDatabase: FileDatabase,
    shareRelayClient: ShareRelayClient?,
    shareReader: ShareReader?,
    syncGate: MailSyncGate,
    blockEmitterHolder: SyncBlockEmitterHolder?,
    accounts: MailAccountComponents? = null,
): MailProxyComponents = MailProxyComponents(
    accounts = accounts,
    syncGate = syncGate,
    blockEmitterHolder = blockEmitterHolder,
    nowEpochMs = nowEpochMs,
    tombstoneEmitter = tombstoneEmitter,
    transport = mailServerUrl.takeIf { it.isNotBlank() }?.let { url ->
        val inbox = RestMailInboxClient(url, httpClient, addressTokenProvider)
        MailTransport(
            relayClient = RestMailRelayClient(url, httpClient, entitlementTokenProvider),
            cryptoManager = cryptoManager,
            identityKeyPair = identityKeyPair,
            inboxRegistry = inbox,
            inboxReader = inbox,
        )
    },
    attachments = MailAttachmentStore(
        fileDatabase = fileDatabase,
        transit = if (shareRelayClient != null && shareReader != null) {
            MailAttachmentTransit(relay = shareRelayClient, reader = shareReader)
        } else {
            null
        },
    ),
)

/**
 * What makes the mail exchange **one at a time** in a runtime. One instance per proxy runtime,
 * shared by every client session's components and every session's [MailSyncTick].
 *
 * ⚠⚠ **Why it has to be shared.** A host installs its sync-cycle hooks once per *client session*,
 * and every session gets the same scheduler back. With per-session state, Control with two apps
 * bound would start three `SyncMail` runs on one tick: each posts the same outbox entry, and each
 * uploads the same attachment to a share of its own, of which all but one are never pointed at
 * and hold relay storage until they expire.
 */
class MailSyncGate {
    /**
     * Held for the length of one `SyncMail`, whoever started it: the tick or a mail screen. A
     * second run does not wait for it; it returns `MailSyncResult.Outcome.BUSY`.
     */
    val exchange: Mutex = Mutex()

    /** Held deliveries not to fetch again yet (`MailInboxDrain`). Used under [exchange]. */
    internal val heldDeliveries: HeldBackoff = HeldBackoff()

    /** Messages another device wrote, whose pieces the relay does not have yet: when to ask it again. Used under [exchange]. */
    internal val unconfirmedDeliveries: HeldBackoff = HeldBackoff()

    private var lastRunAtMs: Long? = null
    private var gapMs: Long = 0L
    private var running: Job? = null

    /**
     * Calls [start] if no tick-started run is active and the last one began at least
     * [intervalMs] plus the jitter drawn for it ago. ⚠ Called under the scheduler's tick lock,
     * which every session's hook shares, so the fields need no lock of their own.
     *
     * @param jitterMs drawn once per run: how much longer than [intervalMs] to wait before the next.
     */
    fun runIfDue(nowMs: Long, intervalMs: Long, jitterMs: () -> Long = { 0L }, start: () -> Job) {
        if (running?.isActive == true) return
        val elapsed = lastRunAtMs?.let { nowMs - it }
        if (elapsed != null && elapsed in 0 until gapMs) return
        // ⚠ Before the call, so a run that throws waits out the interval rather than retrying on
        // every tick.
        lastRunAtMs = nowMs
        gapMs = intervalMs + jitterMs().coerceAtLeast(0L)
        running = start()
    }
}

/**
 * Runs `SyncMail` from a host's sync cycle, so mail is delivered and collected with no mail
 * screen open (the `BackgroundGrantPoll` pattern).
 *
 * Call [onSyncCycle] from the sync scheduler's cycle hook. It returns at once: the exchange runs
 * **beside** the tick on [scope], never inside it. Across every session's tick of one runtime
 * ([gate]) it runs at most once per [intervalMs] plus a random [jitterMs] drawn per run (D15), and
 * never two at a time. Each run drains the internet inbox too (§3.10). A failure is logged and
 * waits out the interval; it can never break a sync cycle.
 *
 * ⚠ A session whose [scope] has ended keeps its hook (the scheduler never removes one). Such a
 * tick does nothing, and in particular does not claim the interval from a live session.
 * ⚠ A host with no mail server configured should not install this at all.
 */
class MailSyncTick(
    private val gate: MailSyncGate,
    private val nowMs: () -> Long,
    private val scope: CoroutineScope,
    private val intervalMs: Long = INTERVAL_MS,
    /** Drawn once per run: added to [intervalMs] before the next. Zero by default, for tests. */
    private val jitterMs: () -> Long = { 0L },
    private val exchange: suspend () -> MailSyncResult?,
) {
    constructor(
        sessionContext: SessionContext,
        gate: MailSyncGate,
        nowMs: () -> Long,
        scope: CoroutineScope,
    ) : this(
        gate = gate,
        nowMs = nowMs,
        scope = scope,
        // D15: a jittered timer, so a user's devices, and many users after a server restart,
        // do not poll the mail server in step.
        jitterMs = { Random.nextLong(0L, JITTER_MS) },
        exchange = { sessionContext.executeAsync<Data?>(operationId = SyncMail.ID, caller = null, params = null) as? MailSyncResult },
    )

    fun onSyncCycle() {
        if (!scope.isActive) return
        gate.runIfDue(nowMs(), intervalMs, jitterMs) {
            scope.launch {
                try {
                    val result = exchange()
                    // The one place a background exchange's trouble is visible: nobody reads the
                    // result of a run no screen asked for.
                    val send = result?.sendOutcome?.get()
                    val collect = result?.collectOutcome?.get()
                    if (result != null && (send != MailSyncResult.Outcome.COMPLETE || collect != MailSyncResult.Outcome.COMPLETE || result.failed.get() > 0)) {
                        println("MailSyncTick -> send=$send collect=$collect failed=${result.failed.get()}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    println("MailSyncTick -> SyncMail failed (next interval retries): ${e.message}")
                }
            }
        }
    }

    companion object {
        /** Each run polls one mailbox per contact (§3.7, *Known limits*), so not on every tick. */
        const val INTERVAL_MS: Long = 60_000L

        /** Up to this much is added to each interval at random (D15). */
        const val JITTER_MS: Long = 30_000L
    }
}

/**
 * Runs `MirrorMailAccounts` from a host's sync cycle (`mail-private-email-service.md` §3.11
 * *Accounts and the one-way mirror*), as [MailSyncTick] runs `SyncMail`: beside the tick on
 * [scope], at most once per [intervalMs] plus jitter across every session of a runtime ([gate]).
 *
 * ⚠ Installed whether or not a Tenshu mail server is configured: an account at another provider
 * needs none. ⚠ [gate] is the mirror's own, never the Tenshu exchange's [MailSyncGate].
 */
class MailAccountTick(
    private val gate: MailSyncGate,
    private val nowMs: () -> Long,
    private val scope: CoroutineScope,
    private val intervalMs: Long = INTERVAL_MS,
    private val jitterMs: () -> Long = { 0L },
    private val mirror: suspend () -> Unit,
) {
    constructor(
        sessionContext: SessionContext,
        gate: MailSyncGate,
        nowMs: () -> Long,
        scope: CoroutineScope,
    ) : this(
        gate = gate,
        nowMs = nowMs,
        scope = scope,
        jitterMs = { Random.nextLong(0L, JITTER_MS) },
        mirror = { sessionContext.executeAsync<Data?>(operationId = MirrorMailAccounts.ID, caller = null, params = null) },
    )

    fun onSyncCycle() {
        if (!scope.isActive) return
        gate.runIfDue(nowMs(), intervalMs, jitterMs) {
            scope.launch {
                try {
                    mirror()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    println("MailAccountTick -> MirrorMailAccounts failed (next interval retries): ${e.message}")
                }
            }
        }
    }

    companion object {
        /** Each run signs in to every account's server, so less often than the Tenshu exchange. */
        const val INTERVAL_MS: Long = 120_000L
        const val JITTER_MS: Long = 60_000L
    }
}
