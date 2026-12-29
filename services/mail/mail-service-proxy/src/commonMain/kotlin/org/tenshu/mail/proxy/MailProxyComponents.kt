package org.tenshu.mail.proxy

import org.tenshu.mail.mime.MailMime
import org.tenshu.core.common.delegate.SecureStorageDelegate
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.util.generateId
import org.tenshu.core.common.util.nextSecureRandomBytes
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.mail.common.MailInboxReader
import org.tenshu.mail.common.MailInboxRegistry
import org.tenshu.mail.common.MailRelayClient
import org.tenshu.mail.proxy.imap.ImapConnector
import org.tenshu.mail.proxy.imap.ImapLimits
import org.tenshu.sync.common.ShareReader
import org.tenshu.sync.common.ShareRelayClient
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.common.TombstoneEmitter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock

/**
 * What the mail operations need from their host.
 *
 * @param nowEpochMs the clock that stamps content and state changes. ⚠⚠ **Required, with no
 *   default.** `MailMessageMerger` orders two devices' changes by these stamps, so a host that
 *   forgot to pass a clock would stamp everything `0` and lose every change to any other device.
 * @param tombstoneEmitter what makes a delete reach every device. ⚠⚠ `null` makes it device-local,
 *   and the row returns with the next write from elsewhere. Acceptable in a sync-less test proxy;
 *   never in production.
 * @param transport how mail reaches the mail server. `null` on a host with none configured: every
 *   local operation still works, sending still queues, and `SyncMail` reports `not-configured`
 *   instead of pretending it exchanged anything.
 * @param attachments where attachment bytes are kept and how they travel. `null` on a host with
 *   no file store: attaching a file is refused (`NOT_READY`), and mail without attachments is
 *   unaffected.
 * @param syncGate what keeps `SyncMail` to one run at a time in this runtime. `null` in a
 *   single-proxy test, where nothing else can start one.
 * @param blockEmitterHolder the runtime's sync emitters, read at each use. What publishes the
 *   bytes of bodies and attachments to the realm's content plane, so every device of the user can
 *   pull them. `null` (or a holder with no content emitter) = they stay on the devices that have
 *   them, and reach another device only through the transit share.
 * @param readerVersion the version of this build's `MailMime` ([MailMime.READER_VERSION]). Only a
 *   test passes another, to stand for a later reader.
 */
class MailProxyComponents(
    val nowEpochMs: () -> Long,
    val tombstoneEmitter: TombstoneEmitter? = null,
    val transport: MailTransport? = null,
    val attachments: MailAttachmentStore? = null,
    val syncGate: MailSyncGate? = null,
    val blockEmitterHolder: SyncBlockEmitterHolder? = null,
    val readerVersion: Int = MailMime.READER_VERSION,
    /** Accounts at other providers (§3.11). `null` = this host cannot reach IMAP servers. */
    val accounts: MailAccountComponents? = null,
)

/**
 * What mirroring accounts at other providers needs (`mail-private-email-service.md` §3.11
 * *Accounts and the one-way mirror*).
 *
 * @param secrets this device's secret store, where an account's password is kept. ⚠⚠ The only place.
 * @param deviceId this device's sync device id, or `null` while there is none: what a
 *   `MailAccount` row names as the device holding its login.
 * @param gate this runtime's one gate for the mirror, apart from the Tenshu exchange's, so a slow
 *   provider never holds up Tenshu mail. ⚠⚠ The same instance at every dispatch.
 */
class MailAccountComponents(
    val connector: ImapConnector,
    val secrets: SecureStorageDelegate,
    val deviceId: () -> String?,
    val gate: MailSyncGate,
    val limits: Limits = Limits(),
    val imapLimits: ImapLimits = ImapLimits(),
    val newAccountId: () -> String = { nextSecureRandomBytes(8).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') } },
    /** DNS and HTTPS for finding an address's servers (`DiscoverMailServers`); `null` = this host cannot. */
    val lookup: MailServerLookup? = null,
) {
    /**
     * How many adds and removals wait for [gate]: a mirror run stops after its current mailbox when
     * any do, so the user's own change does not wait out a whole run.
     */
    internal val waiting = MutableStateFlow(0)

    /** How often each queued change broke an IMAP session, by its id; only read under [gate]. */
    internal val writeFailures: MutableMap<String, Int> = mutableMapOf()

    /** Runs [block] under [gate], asking a running mirror to stop early. */
    internal suspend fun <T> exclusive(block: suspend () -> T): T {
        waiting.update { it + 1 }
        try {
            return gate.exchange.withLock { block() }
        } finally {
            waiting.update { it - 1 }
        }
    }

    /**
     * How much one run takes from one account: at most [messagesPerRun] messages or [bytesPerRun]
     * bytes fetched, older mail [backfillWindow] UIDs at a time (at most [backfillWindowsPerRun]
     * windows per mailbox), and the read and starred state of the [refreshNewest] newest mirrored
     * messages of each mailbox. At most [deletionsPerRun] messages gone from the server are taken
     * out of Mail per run, and at most [writesPerRun] messages changed in Mail are changed on the
     * server, the rest on the next.
     */
    data class Limits(
        val messagesPerRun: Int = 200,
        val bytesPerRun: Long = 256L * 1024 * 1024,
        val backfillWindow: Long = 500,
        val backfillWindowsPerRun: Int = 50,
        val refreshNewest: Int = 1000,
        val deletionsPerRun: Int = 500,
        val writesPerRun: Int = 1000,
    )
}

/**
 * @param fileDatabase the device's file store; attachment bytes live under
 *   `MailAttachment.localPathOf`.
 * @param transit the share plane attachments travel over. `null` = none configured: a message
 *   with attachments stays in the outbox, and received attachments are not fetched.
 * @param newId mints a `contentId` or `blobId`. ⚠ Must never repeat and never contain `|` or `/`.
 * @param newSecret the CSPRNG behind share ids and share keys.
 */
class MailAttachmentStore(
    val fileDatabase: FileDatabase,
    val transit: MailAttachmentTransit? = null,
    val newId: () -> String = ::generateId,
    val newSecret: (size: Int) -> ByteArray = ::nextSecureRandomBytes,
)

/**
 * The two halves of the relay's share plane (`mail-private-email-service.md` §3.8): [relay]
 * uploads with this device's credential, [reader] fetches anonymously.
 */
class MailAttachmentTransit(
    val relay: ShareRelayClient,
    val reader: ShareReader,
)

/**
 * @param inboxRegistry the edge's address registry (`mail-private-email-service.md` §3.10).
 * @param identityKeyPair this user's own contact keypair (A13) — the key contacts seal mail to.
 *   `null` while the device is locked. ⚠ A supplier, read at each run: the key is not available
 *   when the host assembles its components.
 */
class MailTransport(
    val relayClient: MailRelayClient,
    val cryptoManager: SyncCryptoManager,
    val identityKeyPair: () -> SyncCryptoManager.KeyPair?,
    /** Where the user's addresses are registered to their inbox (§3.10). `null` = none: registering is refused. */
    val inboxRegistry: MailInboxRegistry? = null,
    /** The user's internet inbox on the mail server (§3.10 *Draining*). `null` = none: nothing is drained. */
    val inboxReader: MailInboxReader? = null,
)
