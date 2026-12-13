package org.tenshu.mail.proxy

import org.tenshu.mail.mime.MailMime
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.util.generateId
import org.tenshu.core.common.util.nextSecureRandomBytes
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.mail.common.MailRelayClient
import org.tenshu.sync.common.ShareReader
import org.tenshu.sync.common.ShareRelayClient
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.common.TombstoneEmitter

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
)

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
 * @param identityKeyPair this user's own contact keypair (A13) — the key contacts seal mail to.
 *   `null` while the device is locked. ⚠ A supplier, read at each run: the key is not available
 *   when the host assembles its components.
 */
class MailTransport(
    val relayClient: MailRelayClient,
    val cryptoManager: SyncCryptoManager,
    val identityKeyPair: () -> SyncCryptoManager.KeyPair?,
)
