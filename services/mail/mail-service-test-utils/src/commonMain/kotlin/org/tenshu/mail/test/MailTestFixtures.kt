package org.tenshu.mail.test

import org.tenshu.mail.isAttachment
import org.tenshu.mail.isBody
import org.tenshu.mail.isSource
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.tenshu.contact.TenshuIdentity
import org.tenshu.contact.common.contactServiceCommonModule
import org.tenshu.contact.common.identityFingerprint
import org.tenshu.core.Data
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestDatabaseLock
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.db.DatabaseLock
import org.tenshu.core.common.proxy.db.InMemoryObjectStore
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import org.tenshu.core.collection.list.toList
import org.tenshu.core.entity.DataId
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailService
import org.tenshu.mail.client.mailServiceClientModule
import org.tenshu.mail.common.MailInboxReader
import org.tenshu.mail.common.MailInboxRegistry
import org.tenshu.mail.common.MailRelayClient
import org.tenshu.mail.common.mailServiceCommonModule
import org.tenshu.mail.proxy.MailAccountComponents
import org.tenshu.mail.proxy.MailAttachmentStore
import org.tenshu.mail.proxy.MailAttachmentTransit
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.proxy.MailSyncGate
import org.tenshu.mail.proxy.MailTransport
import org.tenshu.mail.proxy.initMailService
import org.tenshu.mail.mime.MailMime
import org.tenshu.mail.proxy.mailServiceProxyImplementationFactory
import org.tenshu.sync.common.SubtreeReapOrdering
import org.tenshu.sync.common.TombstoneEmitter
import org.tenshu.core.time.HybridLogicalClock

fun createMailTestRegistry(): SchemaRegistry = createCoreTestRegistry().apply {
    registerConfig(mailServiceCommonModule)
    // The client module registers the service RO factory and every operation's `roFactory`.
    registerConfig(mailServiceClientModule)
    // The contact keyring rows: mail is addressed to contacts.
    registerConfig(contactServiceCommonModule)
}

/** A settable clock, so a test decides what "later" means. */
class TestClock(var nowEpochMs: Long = 1_000L)

/** Single-proxy fixture for the mail operations. With no [transport], nothing can be exchanged. */
fun createMailProxy(
    coroutineScope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    clock: TestClock = TestClock(),
    tombstoneEmitter: TombstoneEmitter? = null,
    transport: MailTransport? = null,
    attachments: MailAttachmentStore? = MailAttachmentStore(fileDatabase = InMemoryFileDatabase()),
    syncGate: MailSyncGate? = null,
    blockEmitterHolder: SyncBlockEmitterHolder? = null,
    readerVersion: Int = MailMime.READER_VERSION,
    /** Accounts at other providers (§3.11); `null` = this host cannot reach IMAP servers. */
    accounts: MailAccountComponents? = null,
    /** The store and its lock; a benchmark passes the production pair (`SqliteObjectStore`). */
    objectStore: ObjectStore = InMemoryObjectStore(),
    lock: DatabaseLock = TestDatabaseLock(),
    /**
     * `false` for a store with mail and **no thread index yet**, as after an upgrade: a later
     * `initMailService` installs it and builds it (`mail-mailbox-thread-index.md` §5.3).
     */
    threadIndex: Boolean = true,
    /**
     * Where the thread index's build and label queue run. Inline by default: a test reads the
     * index right after a write. A test of the mailbox **while the index is being built** keeps
     * the work and runs it when it chooses.
     */
    threadIndexWork: (() -> Unit) -> Unit = { work -> work() },
): TestProxy {
    val components = MailProxyComponents(
        accounts = accounts,
        readerVersion = readerVersion,
        nowEpochMs = { clock.nowEpochMs },
        tombstoneEmitter = tombstoneEmitter,
        transport = transport,
        attachments = attachments,
        syncGate = syncGate,
        blockEmitterHolder = blockEmitterHolder,
    )
    return TestProxy(
        schemaRegistry = createMailTestRegistry(),
        coroutineScope = coroutineScope,
        objectStore = objectStore,
        lock = lock,
        implementationFactoryOverride = { id, _ -> mailServiceProxyImplementationFactory(id, components) },
    // ⚠ The thread index's work inline by default: a test reads the index right after a write.
    ).also { it.sessionContext.initMailService(threadIndex = threadIndex, threadIndexWork = threadIndexWork) { attachments?.fileDatabase } }
}

/**
 * One user in a mail test: a proxy of their own, a **real** contact keypair, and a clock.
 * Created with [MailTestWorld.user].
 */
class MailTestUser(
    val name: String,
    val proxy: TestProxy,
    val keyPair: SyncCryptoManager.KeyPair,
    val clock: TestClock,
    /** Where this device keeps attachment bytes. */
    val files: InMemoryFileDatabase,
) {
    /** What other people's contact rows key this user by. */
    val fingerprint: String = identityFingerprint(keyPair.publicKey)

    /** While `true` this user's key is unavailable, as on a locked device. */
    var locked: Boolean = false
}

/**
 * Several users sharing one mail server, with real cryptography between them.
 *
 * @param relayFor the server each user talks to; by default all share one [FakeMailRelay].
 */
class MailTestWorld(
    private val coroutineScope: CoroutineScope,
    val relay: FakeMailRelay = FakeMailRelay(),
    private val relayFor: (name: String) -> MailRelayClient = { relay },
    /** The address registry each user talks to; by default all share [registry]. */
    val registry: FakeInboxRegistry = FakeInboxRegistry(),
    private val registryFor: (name: String) -> MailInboxRegistry? = { registry.forAccount(it) },
    /** The inbox queue every user drains; by default all share [inbox]. */
    val inbox: FakeMailInbox = FakeMailInbox(),
    private val inboxFor: (name: String) -> MailInboxReader? = { inbox },
) {
    val crypto: SyncCryptoManager = createDefaultSyncCryptoManager()

    /**
     * The test edge, delivering to [inbox] whatever [registry] names for an address, stamped with
     * [nowEpochMs] as its arrival time (`mail-private-email-service.md` §3.10, M1a).
     */
    fun edge(nowEpochMs: () -> Long = { EDGE_NOW_MS }): TestEdge = TestEdge(crypto, { registry.lookup(it) }, inbox, nowEpochMs)

    /** The one clock the share plane expires shares by; a test moves it to let a share lapse. */
    var shareRelayNowEpochMs: Long = 0L

    /** The share plane every user's attachments travel over. */
    val shareRelay: FakeShareRelay = FakeShareRelay(createMailTestRegistry().let { TestProxy(schemaRegistry = it).tContext }) { shareRelayNowEpochMs }
    private var secretCounter = 0

    /**
     * @param keyPair pass another user's to model a **second device of the same person**: its own
     *   proxy and store, the same contact key.
     */
    fun user(
        name: String,
        tombstoneEmitter: TombstoneEmitter? = null,
        keyPair: SyncCryptoManager.KeyPair = crypto.generateKeyPair(),
        syncGate: MailSyncGate? = null,
        blockEmitterHolder: SyncBlockEmitterHolder? = null,
        /** `false` for a runtime with no file store for mail, as the web's. */
        fileStore: Boolean = true,
        /** The version of `MailMime` this device stands for: a later one than the build's reads imported mail again. */
        readerVersion: Int = MailMime.READER_VERSION,
        /** Where the thread index's work runs ([createMailProxy]); inline unless a test holds it back. */
        threadIndexWork: (() -> Unit) -> Unit = { work -> work() },
    ): MailTestUser {
        val clock = TestClock()
        val files = InMemoryFileDatabase()
        lateinit var user: MailTestUser
        val proxy = createMailProxy(
            coroutineScope = coroutineScope,
            clock = clock,
            tombstoneEmitter = tombstoneEmitter,
            transport = MailTransport(
                relayClient = relayFor(name),
                cryptoManager = crypto,
                identityKeyPair = { keyPair.takeUnless { user.locked } },
                inboxRegistry = registryFor(name),
                inboxReader = inboxFor(name),
            ),
            attachments = MailAttachmentStore(
                fileDatabase = files,
                transit = MailAttachmentTransit(relay = shareRelay, reader = shareRelay),
            ).takeIf { fileStore },
            syncGate = syncGate,
            blockEmitterHolder = blockEmitterHolder,
            readerVersion = readerVersion,
            threadIndexWork = threadIndexWork,
        )
        user = MailTestUser(name, proxy, keyPair, clock, files)
        return user
    }

    /**
     * Make [a] and [b] contacts of each other, as a completed invitation handshake leaves them:
     * each holds the other's public key and the **same** secret.
     */
    fun introduce(a: MailTestUser, b: MailTestUser): ByteArray {
        val secret = ByteArray(32) { (it + 31 * ++secretCounter).toByte() }
        a.proxy.addContact(b.keyPair.publicKey, secret)
        b.proxy.addContact(a.keyPair.publicKey, secret)
        return secret
    }
}

/**
 * Records what was tombstoned, as `(row key, row type)`. ⚠ No realm: it names rows locally, not as the wire does.
 *
 * @param reapOrdering what sync would answer about deletion points and row versions; `null` for none.
 */
class RecordingTombstoneEmitter(
    override val reapOrdering: SubtreeReapOrdering? = null,
) : TombstoneEmitter {
    val emitted = ArrayList<Pair<String, String>>()

    override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String? =
        error("the mail service must tombstone by id, never by a hash it computed itself")

    /** The stamp each row's tombstone was emitted at, by row key, where one was given. */
    val stampedAt = HashMap<String, HybridLogicalClock>()

    override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? {
        emitted += (targetEntityId as DataId.StringDataId).keyValue.get() to targetEntityType
        return "block-${emitted.size}"
    }

    override fun emitAt(
        targetEntityId: DataId,
        targetEntityType: String,
        revokedDeviceId: String?,
        authoredAt: HybridLogicalClock,
    ): String? {
        stampedAt[(targetEntityId as DataId.StringDataId).keyValue.get()] = authoredAt
        return emit(targetEntityId, targetEntityType, revokedDeviceId)
    }
}

/**
 * A [SubtreeReapOrdering] a test sets by hand: which rows are tombstoned, and at what point, and
 * each row's version, keyed by `(row type, row key)`. A row the test did not set has neither.
 */
class FakeReapOrdering {
    val deletionPoints = HashMap<Pair<String, String>, HybridLogicalClock>()
    val versions = HashMap<Pair<String, String>, HybridLogicalClock>()
    val ordering: SubtreeReapOrdering = object : SubtreeReapOrdering {
        override fun deletionPointOf(dataId: DataId): HybridLogicalClock? = deletionPoints[keyOf(dataId)]
        override fun versionOf(dataId: DataId): HybridLogicalClock? = versions[keyOf(dataId)]
        override fun recordReap(dataId: DataId, point: HybridLogicalClock) {
            deletionPoints[keyOf(dataId)] = point
        }
    }

    private fun keyOf(dataId: DataId): Pair<String, String> =
        dataId.type.get() to (dataId as DataId.StringDataId).keyValue.get()
}

/** Write a contact key into this proxy's keyring. An empty [sharedSecret] makes it un-mailable. */
fun TestProxy.addContact(publicKey: ByteArray, sharedSecret: ByteArray): String {
    val fingerprint = identityFingerprint(publicKey)
    sessionContext.saveData(
        TenshuIdentity.create(
            context = sessionContext.context,
            fingerprint = fingerprint,
            publicKey = publicKey,
            personId = "person-$fingerprint",
            selfAssertedName = "",
            verification = TenshuIdentity.Verification.UNVERIFIED,
            verifiedAt = 0L,
            source = TenshuIdentity.Source.INVITE_LINK,
            grantSeed = sharedSecret,
        )
    )
    return fingerprint
}

/** The `TenshuEnvironment` a test drives the SDK chain through. */
fun environmentFor(proxy: TestProxy): TenshuEnvironment {
    val executor = proxy.localTaskExecutor
    return TenshuEnvironment(
        taskExecutor = executor,
        schemaRegistry = proxy.schemaRegistry,
        requestChainFactory = { ctx -> LocalRequestChain(executor, ctx) },
        tContext = proxy.tContext,
    )
}

/**
 * Reads a row straight out of the store by key. ⚠ Deliberately bypasses the chain DSL: these
 * assertions are about what an operation **wrote**, and a query would let a read-path bug mask a
 * write-path one.
 */
fun TestProxy.mailMessage(messageId: String): MailMessage? =
    sessionContext.database.getData(
        DataId.StringDataId.create(
            context = sessionContext.context,
            type = MailMessage.ID,
            keyValue = messageId,
        )
    ) as? MailMessage

/** Every row the maintained `MailService.messages` relation currently lists. */
fun TestProxy.mailMessagesRelation(): List<Data> =
    sessionContext.database.getArrayData(
        sessionContext.relationReference(MailService.Relations.MESSAGES)
    )?.toList() ?: emptyList()

/** Every message this proxy holds, read through the maintained relation. */
fun TestProxy.mailMessages(): List<MailMessage> = mailMessagesRelation().filterIsInstance<MailMessage>()

/** Every outbox entry this proxy holds. */
fun TestProxy.outbox(): List<MailOutboxEntry> =
    (sessionContext.database.getArrayData(
        sessionContext.relationReference(MailService.Relations.OUTBOX)
    )?.toList() ?: emptyList()).filterIsInstance<MailOutboxEntry>()

/** Every attachment row this proxy holds, of every message and content version. */
fun TestProxy.attachmentRows(): List<MailAttachment> =
    (sessionContext.database.getArrayData(
        sessionContext.relationReference(MailService.Relations.ATTACHMENTS)
    )?.toList() ?: emptyList()).filterIsInstance<MailAttachment>()

/**
 * The attachments of the message [messageId] as it stands: the rows of its current content of
 * kind `MailAttachment.Kind.ATTACHMENT`, without its body piece ([bodyPieceOf]) or its source piece
 * ([sourcePieceOf]).
 */
fun TestProxy.attachmentsOf(messageId: String): List<MailAttachment> {
    val contentId = mailMessage(messageId)?.contentId?.get().orEmpty()
    if (contentId.isEmpty()) return emptyList()
    return attachmentRows()
        .filter { it.messageId.get() == messageId && it.contentId.get() == contentId && it.isAttachment }
        .sortedBy { it.position.get() }
}

/** The body piece of the message [messageId] as it stands, or `null`. */
fun TestProxy.bodyPieceOf(messageId: String): MailAttachment? {
    val contentId = mailMessage(messageId)?.contentId?.get().orEmpty()
    if (contentId.isEmpty()) return null
    return attachmentRows().singleOrNull { it.messageId.get() == messageId && it.contentId.get() == contentId && it.isBody }
}

/** The source piece of the imported message [messageId] as it stands, or `null`. */
fun TestProxy.sourcePieceOf(messageId: String): MailAttachment? {
    val contentId = mailMessage(messageId)?.contentId?.get().orEmpty()
    if (contentId.isEmpty()) return null
    return attachmentRows().singleOrNull { it.messageId.get() == messageId && it.contentId.get() == contentId && it.isSource }
}

/**
 * A content-plane emitter that records what it was asked to publish, and publishes nothing.
 * [published] is `(propertyId, filePath, contentId)` per call; [holders] the key of each row that
 * declared its edge. While [failing], every call throws, as a relay out of reach does. [queued] are
 * the file paths an upload is still owed from. [relay] holds the content ids it can serve; two devices of one user share
 * it. While [waitsForWifi], what is handed over stays on the device, unless it was handed over as small
 * ([sentOnMobileData]). While [sendsNothing], that stays as well: the device has no way out at all.
 */
class RecordingContentEmitter(val relay: MutableSet<String> = mutableSetOf()) : FileContentSyncEmitter {
    var waitsForWifi = false
    var sendsNothing = false

    /** A small piece handed over is neither sent nor kept waiting: its upload failed. */
    var losesSmall = false

    /** The content ids that went out as small. */
    val sentOnMobileData = mutableListOf<String>()

    val published = mutableListOf<Triple<String, String, String>>()
    val holders = mutableListOf<String>()
    var failing = false
    val queued = mutableSetOf<String>()

    /** How often the relay was asked whether it has a piece. */
    var questions = 0

    override suspend fun hasQueuedContentAt(filePath: String): Boolean = filePath in queued

    override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String): Boolean = true

    override suspend fun ensureContentOnRelay(
        targetEntityId: DataId,
        propertyId: String,
        filePath: String,
        contentId: String,
    ): Boolean {
        if (failing) error("the relay is out of reach")
        if (waitsForWifi || sendsNothing) queued += filePath else relay += contentId
        published += Triple(propertyId, filePath, contentId)
        holders += (targetEntityId as DataId.StringDataId).keyValue.get()
        return false
    }

    override suspend fun ensureSmallContentOnRelay(
        targetEntityId: DataId,
        propertyId: String,
        filePath: String,
        contentId: String,
    ): Boolean {
        if (failing) error("the relay is out of reach")
        published += Triple(propertyId, filePath, contentId)
        holders += (targetEntityId as DataId.StringDataId).keyValue.get()
        if (losesSmall) return false
        if (sendsNothing) {
            queued += filePath
            return false
        }
        queued -= filePath
        relay += contentId
        sentOnMobileData += contentId
        return true
    }

    override suspend fun contentResolvability(targetEntityId: DataId, contentId: String): ContentResolvability {
        questions++
        return when {
            failing -> ContentResolvability.UNKNOWN
            contentId in relay -> ContentResolvability.RESOLVABLE
            else -> ContentResolvability.ABSENT
        }
    }

    override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String): Boolean = false
}

/** A [SyncBlockEmitterHolder] whose content emitter is a [RecordingContentEmitter]. */
fun recordingEmitterHolder(relay: MutableSet<String> = mutableSetOf()): Pair<SyncBlockEmitterHolder, RecordingContentEmitter> {
    val emitter = RecordingContentEmitter(relay)
    return SyncBlockEmitterHolder().also { it.fileContentEmitter = emitter } to emitter
}

/** The test edge's default arrival time: a fixed instant, so rows two devices write compare equal. */
const val EDGE_NOW_MS: Long = 1_800_000_000_000L
