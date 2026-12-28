package org.tenshu.systemtest

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.TestApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tenshu.commerce.CommerceConfig
import org.tenshu.commerce.EmailSender
import org.tenshu.commerce.EntitlementMinter
import org.tenshu.commerce.EntitlementTokenMinter
import org.tenshu.commerce.IssuerKeypair
import org.tenshu.commerce.module
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.core.common.entitlement.StorageTiers
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.sync.proxy.CommerceRealmEntitlementIssuer
import org.tenshu.sync.proxy.RealmEntitlementIssuer
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncService
import org.tenshu.sync.proxy.RealmRegistry
import org.tenshu.sync.proxy.RealmRegistryHolder
import org.tenshu.sync.proxy.RestSyncRelay
import org.tenshu.sync.proxy.SharedRealmEntitlements
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.tenshu.contact.CompleteContactHandshake
import org.tenshu.contact.ContactInvite
import org.tenshu.contact.ContactService
import org.tenshu.contact.TenshuIdentity
import org.tenshu.contact.awaitInviteAck
import org.tenshu.contact.client.contactService
import org.tenshu.contact.completeContactHandshake
import org.tenshu.contact.createContactInvite
import org.tenshu.contact.redeemContactInvite
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.security.jwtTokenProvider
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.util.InviteLinkPayload
import org.tenshu.core.common.util.sha256
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileRow
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.readSharedFile
import org.tenshu.core.file.system.readSharedThumbnail
import org.tenshu.core.file.GetStoredThumbnail
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import org.tenshu.identity.Entitlement
import org.tenshu.identity.Member
import org.tenshu.sync.acceptSharedRealmGrant
import org.tenshu.sync.approvePairingRequest
import org.tenshu.sync.getPairingStatus
import org.tenshu.sync.getPendingPairingRequests
import org.tenshu.sync.initiatePairing
import org.tenshu.sync.startPairing
import org.tenshu.sync.client.syncService
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.grantSharedRealmMembership
import org.tenshu.sync.pollPendingGrants
import org.tenshu.sync.relay.RelayConfig
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A folder shared with **another person** must deliver its bytes on a relay that enforces
 * entitlements, paid for by the owner (`commerce-billing-plane.md` §10). The enforcing tests run the
 * real commerce issuer next to the real relay, so the credential is the one production would mint.
 */
@OptIn(ExperimentalStdlibApi::class)
class SharedFolderMemberContentSystemTest {

    private class CapturingEmailSender : EmailSender {
        private val codes = ConcurrentHashMap<String, String>()
        override fun sendOtp(email: String, code: String) {
            codes[email.trim().lowercase()] = code
        }

        override fun sendAccountDeletionCode(email: String, code: String) = Unit

        override fun sendSignupsPausedNotice(email: String) = Unit

        fun code(email: String): String = codes.getValue(email.trim().lowercase())
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val commerceConfig = CommerceConfig.fromEnv { null }
    private val issuerKeypair = IssuerKeypair(commerceConfig.issuerSeed, BouncyCastleEd25519Backend())
    private val commerceStore = InMemoryCommerceStore()
    private val emailSender = CapturingEmailSender()
    private val commerceApp = TestApplication {
        application {
            module(
                minter = EntitlementMinter(commerceConfig, issuerKeypair),
                tokenMinter = EntitlementTokenMinter(commerceConfig, issuerKeypair),
                store = commerceStore,
                emailSender = emailSender,
            )
        }
    }
    private val commerce: HttpClient by lazy { commerceApp.createClient { } }

    @AfterTest
    fun tearDown() = runBlocking { commerceApp.stop() }

    private fun enforcingRelay() = RelayConfig(
        devMode = false,
        bindHost = "127.0.0.1",
        port = 0,
        entitlementIssuerPublicKeyB64 = Base64.Default.encode(issuerKeypair.publicKey),
        entitlementEnforce = true,
    )

    @Test
    fun control_withoutEnforcement_aMemberReadsTheSharedFilesBytes(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val member = system.client("member", TestClientRole.RealmHost)
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            member.bootstrapAsHost(deviceName = "Member Phone")
            val share = shareAFolder(system, owner, member)
            assertMemberReads(system, member, share)
        } finally {
            system.shutdown()
        }
    }

    /**
     * ⭐ `file-large-file-segments.md` S3's gate: a file stored as segments is shared and a member reads its bytes whole.
     * The cut is lowered to two chunks, so the file is three segments: uploaded segment by segment, copied into the
     * realm with a rebuilt index, named by the row's size, and read back through the member's realm.
     */
    @Test
    fun control_withoutEnforcement_aMemberReadsASegmentedSharedFile(): Unit = runBlocking {
        val cut = 2L * 2 * 1024 * 1024
        val system = TestSystem.builder().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost, contentSegmentBytes = cut)
            val member = system.client("member", TestClientRole.RealmHost, contentSegmentBytes = cut)
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            member.bootstrapAsHost(deviceName = "Member Phone")
            val payload = ByteArray((2 * cut + 777).toInt()) { (it * 31 + it / 4096).toByte() }
            val share = shareAFolder(system, owner, member, payload = payload, name = "film.bin")
            assertMemberReads(system, member, share)

            // And it is segmented in the realm, not one object: the file's own description is its index alone, and
            // each of the three segments is content the relay holds a description of.
            val memberFs = member.tenshuClient.fileService.defaultFileSystem
            suspend fun rows(parent: String) =
                (memberFs.listSharedFolder(share.realmId, parent) as TResult.Success).value!!.toList().mapNotNull(SharedFileRow::of)
            val contentId = rows(rows(SharedFile.ROOT_PARENT).single().fileId).single().contentId
            assertEquals(1, system.contentRefs.refsOf(share.realmId, contentId).size, "the index is the file's only ref")
            (0 until 3).forEach { k ->
                val segment = org.tenshu.core.common.content.segmentContentId(contentId, k)
                assertTrue(system.contentRefs.refsOf(share.realmId, segment).size >= 2, "segment $k is described in the realm")
            }
            assertTrue(
                system.contentRefs.refsOf(share.realmId, org.tenshu.core.common.content.segmentContentId(contentId, 3)).isEmpty(),
                "and there is no fourth",
            )

            // ⚠⚠ And each is named by an edge, which is what keeps it from the relay's sweep: the shared row's in the
            // realm, the owner's own row's in the personal realm. A fourth segment has none.
            val named = listOf(contentId) + (0 until 3).map { org.tenshu.core.common.content.segmentContentId(contentId, it) }
            val fourth = org.tenshu.core.common.content.segmentContentId(contentId, 3)
            val personal = owner.syncManager.currentOwnerId!!
            awaitStage(system, "an edge is missing for the index or a segment, in the realm or the owner's personal realm") {
                named.all { id ->
                    system.contentEdges.holdersOf(share.realmId, id).size == 1 && system.contentEdges.holdersOf(personal, id).size == 1
                }
            }
            assertTrue(system.contentEdges.holdersOf(share.realmId, fourth).isEmpty() && system.contentEdges.holdersOf(personal, fourth).isEmpty())
        } finally {
            system.shutdown()
        }
    }

    /**
     * ⭐ PL1c's gate (`drive-shared-placements.md` §11.6), short of a device: a photo in a share has its thumbnails on the
     * member with no download of the photo. The share copies them into the realm under their own properties and lists
     * them on the row; the member fetches each on demand through `readSharedThumbnail`.
     */
    @Test
    fun control_withoutEnforcement_aMemberReadsAPhotosThumbnails_withoutItsBytes(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val owner = system.client("owner", TestClientRole.RealmHost)
            val member = system.client("member", TestClientRole.RealmHost)
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            member.bootstrapAsHost(deviceName = "Member Phone")
            val share = shareAFolder(system, owner, member, payload = pngBytes(1600, 1200), name = "photo.png")
            val memberFs = member.tenshuClient.fileService.defaultFileSystem
            suspend fun children(parent: String): List<SharedFileRow> =
                (memberFs.listSharedFolder(share.realmId, parent) as? TResult.Success)?.value?.toList().orEmpty()
                    .mapNotNull(SharedFileRow::of)

            var row: SharedFileRow? = null
            awaitStage(system, "the member never saw the photo's thumbnails listed") {
                val wrapper = children(SharedFile.ROOT_PARENT).firstOrNull() ?: return@awaitStage false
                row = children(wrapper.fileId).firstOrNull()
                row?.thumbnails?.containsAll(listOf(GetStoredThumbnail.CLASS_LIST, GetStoredThumbnail.CLASS_LARGE)) == true
            }
            val fileId = row!!.fileId
            for (thumbnailClass in row!!.thumbnails) {
                var bytes: ByteArray? = null
                awaitStage(system, "the member could not read the $thumbnailClass thumbnail") {
                    val read = memberFs.readSharedThumbnail(share.realmId, fileId, thumbnailClass)
                    bytes = ((read as? TResult.Success)?.value as? TByteArray)?.get()
                    bytes != null
                }
                val image = assertNotNull(ImageIO.read(ByteArrayInputStream(bytes)), "$thumbnailClass decodes")
                assertTrue(maxOf(image.width, image.height) < 1600, "⚠⚠ a thumbnail, never the photo: ${image.width}")
            }
            assertNull(
                (memberFs.readSharedThumbnail(share.realmId, fileId, "xxlarge") as? TResult.Success)?.value,
                "a class shares do not carry answers null",
            )
            assertNull(
                runCatching { member.fileDatabase.readBytes("/.shared/${share.realmId}/$fileId") }.getOrNull(),
                "⚠⚠ the photo itself was never downloaded",
            )
        } finally {
            system.shutdown()
        }
    }

    @Test
    fun withEnforcement_aMemberReadsTheSharedFilesBytes_paidForByTheOwner(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(enforcingRelay()).build()
        try {
            val ownerSession = AtomicReference<String?>(null)
            val memberSession = AtomicReference<String?>(null)
            val memberAsked = AtomicInteger(0)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { ownerSession.get()?.let { fetchToken(it) } },
                realmEntitlementIssuer = { crypto -> commerceIssuer(crypto, ownerSession) },
            )
            val member = system.client(
                "member",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { memberSession.get()?.let { fetchToken(it) } },
                realmEntitlementIssuer = { crypto ->
                    val real = commerceIssuer(crypto, memberSession)
                    RealmEntitlementIssuer { realmId, master, bytes ->
                        memberAsked.incrementAndGet()
                        real.issue(realmId, master, bytes)
                    }
                },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            member.bootstrapAsHost(deviceName = "Member Phone")
            ownerSession.set(signUp("owner@example.com", owner.syncManager.currentOwnerId!!))
            memberSession.set(signUp("member@example.com", member.syncManager.currentOwnerId!!))

            val share = shareAFolder(system, owner, member)
            assertMemberReads(system, member, share)

            assertNotNull(owner.realmRecord(share.realmId), "the owner holds the realm's record")
            assertNull(member.realmRecord(share.realmId), "⚠⚠ a member holding it could spend the owner's plan")
            assertEquals(0, memberAsked.get(), "a member never asks commerce for a realm it does not own")
            assertEquals(
                StorageTiers.FREE_BYTES,
                fetchQuota(ownerSession.get()!!),
                "a share does not count against the owner's plan",
            )
            assertEquals(StorageTiers.FREE_BYTES, fetchQuota(memberSession.get()!!), "the member pays nothing")
        } finally {
            system.shutdown()
        }
    }

    /** The store and website promise: several people, one folder, and only the owner pays. */
    @Test
    fun withEnforcement_twoInvitedPeopleBothReadTheSharedFile(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(enforcingRelay()).build()
        try {
            val ownerSession = AtomicReference<String?>(null)
            val firstSession = AtomicReference<String?>(null)
            val secondSession = AtomicReference<String?>(null)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { ownerSession.get()?.let { fetchToken(it) } },
                realmEntitlementIssuer = { crypto -> commerceIssuer(crypto, ownerSession) },
            )
            val first = system.client(
                "first",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { firstSession.get()?.let { fetchToken(it) } },
            )
            val second = system.client(
                "second",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { secondSession.get()?.let { fetchToken(it) } },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            first.bootstrapAsHost(deviceName = "First Phone")
            second.bootstrapAsHost(deviceName = "Second Phone")
            ownerSession.set(signUp("owner@example.com", owner.syncManager.currentOwnerId!!))
            firstSession.set(signUp("first@example.com", first.syncManager.currentOwnerId!!))
            secondSession.set(signUp("second@example.com", second.syncManager.currentOwnerId!!))

            completeHandshake(system, owner, first)
            val firstFingerprint = owner.identityRows().single()
            completeHandshake(system, owner, second)
            val secondFingerprint = owner.identityRows().single { it != firstFingerprint }
            val realmId = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            invite(system, owner, first, firstFingerprint, realmId)
            invite(system, owner, second, secondFingerprint, realmId)

            val payload = byteArrayOf(0x21, 0x22, 0x23, 0x24)
            val ownerFs = owner.tenshuClient.fileService.defaultFileSystem
            ownerFs.createFolder("/trip").let { assertTrue(it is TResult.Success, "createFolder: $it") }
            ownerFs.uploadFile("/trip", "doc.bin", payload).let { assertTrue(it is TResult.Success, "upload: $it") }
            ownerFs.shareFolderIntoRealm("/trip", realmId).let { assertTrue(it is TResult.Success, "share: $it") }

            assertMemberReads(system, first, Share(realmId, payload))
            assertMemberReads(system, second, Share(realmId, payload))
            assertEquals(StorageTiers.FREE_BYTES, fetchQuota(firstSession.get()!!))
            assertEquals(StorageTiers.FREE_BYTES, fetchQuota(secondSession.get()!!))
        } finally {
            system.shutdown()
        }
    }

    /** A share larger than its first allowance draws more of the limit instead of stalling on `507`. */
    @Test
    fun withEnforcement_aShareOutgrowingItsAllowanceDrawsMoreOfTheLimit(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(enforcingRelay()).build()
        try {
            val ownerSession = AtomicReference<String?>(null)
            val memberSession = AtomicReference<String?>(null)
            val requests = CopyOnWriteArrayList<Long>()
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { ownerSession.get()?.let { fetchToken(it) } },
                realmEntitlementIssuer = { crypto ->
                    val real = commerceIssuer(crypto, ownerSession)
                    RealmEntitlementIssuer { realmId, master, bytes ->
                        // The first allowance is far below the file, so its upload must hit `507`.
                        val asked = if (requests.isEmpty()) 128L else bytes
                        requests += asked
                        real.issue(realmId, master, asked)
                    }
                },
            )
            val member = system.client(
                "member",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { memberSession.get()?.let { fetchToken(it) } },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            member.bootstrapAsHost(deviceName = "Member Phone")
            ownerSession.set(signUp("owner@example.com", owner.syncManager.currentOwnerId!!))
            memberSession.set(signUp("member@example.com", member.syncManager.currentOwnerId!!))

            val share = shareAFolder(system, owner, member, payload = ByteArray(64 * 1024) { it.toByte() })
            assertMemberReads(system, member, share)

            assertTrue(requests.size >= 2 && requests.last() > 128L, "the allowance grew: $requests")
        } finally {
            system.shutdown()
        }
    }

    /**
     * ⚠⚠ Chunks upload concurrently, so several reach a full allowance together. One draws more while the
     * others must wait for it: a sibling that fails at once aborts the whole file's share.
     */
    @Test
    fun withEnforcement_concurrentChunksAtTheAllowanceBoundaryAllLand(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(enforcingRelay()).build()
        try {
            val ownerSession = AtomicReference<String?>(null)
            val memberSession = AtomicReference<String?>(null)
            val firstIssued = AtomicInteger(0)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { ownerSession.get()?.let { fetchToken(it) } },
                realmEntitlementIssuer = { crypto ->
                    val real = commerceIssuer(crypto, ownerSession)
                    RealmEntitlementIssuer { realmId, master, bytes ->
                        if (firstIssued.getAndIncrement() == 0) {
                            real.issue(realmId, master, 128L)
                        } else {
                            // Long enough that every sibling chunk is refused while this is in flight.
                            delay(400)
                            real.issue(realmId, master, bytes)
                        }
                    }
                },
            )
            val member = system.client(
                "member",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { memberSession.get()?.let { fetchToken(it) } },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            member.bootstrapAsHost(deviceName = "Member Phone")
            ownerSession.set(signUp("owner@example.com", owner.syncManager.currentOwnerId!!))
            memberSession.set(signUp("member@example.com", member.syncManager.currentOwnerId!!))

            val share = shareAFolder(
                system,
                owner,
                member,
                payload = ByteArray(16 * 1024 * 1024) { (it * 31).toByte() },
            )

            assertMemberReads(system, member, share)
        } finally {
            system.shutdown()
        }
    }

    /** A paired device has no commerce session: the owner's record must reach it by personal sync. */
    @Test
    fun withEnforcement_theOwnersPairedDeviceHoldsTheRealmCredential(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(enforcingRelay()).build()
        try {
            val ownerSession = AtomicReference<String?>(null)
            val memberSession = AtomicReference<String?>(null)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { ownerSession.get()?.let { fetchToken(it) } },
                realmEntitlementIssuer = { crypto -> commerceIssuer(crypto, ownerSession) },
            )
            val paired = system.client("paired", TestClientRole.JoiningDevice)
            val member = system.client(
                "member",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { memberSession.get()?.let { fetchToken(it) } },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            member.bootstrapAsHost(deviceName = "Member Phone")
            ownerSession.set(signUp("owner@example.com", owner.syncManager.currentOwnerId!!))
            memberSession.set(signUp("member@example.com", member.syncManager.currentOwnerId!!))
            pair(system, owner, paired)

            val share = shareAFolder(system, owner, member)
            assertMemberReads(system, member, share)

            system.advanceUntil(timeout = 25.seconds) { paired.realmRecord(share.realmId) != null }
            val realm = assertNotNull(
                paired.koinApp.koin.get<RealmRegistryHolder>().realmRegistry?.runtimeFor(share.realmId)?.context,
                "the paired device joined its owner's realm",
            )
            assertNotNull(
                paired.koinApp.koin.get<SharedRealmEntitlements>().proofHeader(realm),
                "and can present the realm's credential with no commerce session of its own",
            )
        } finally {
            system.shutdown()
        }
    }

    /** A share nobody is writing to has no write to renew it, and a lapsed realm record is refused. */
    @Test
    fun withEnforcement_anIdleShareIsRenewedByTheSyncCycle(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(enforcingRelay()).build()
        try {
            val ownerSession = AtomicReference<String?>(null)
            val memberSession = AtomicReference<String?>(null)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { ownerSession.get()?.let { fetchToken(it) } },
                realmEntitlementIssuer = { crypto -> commerceIssuer(crypto, ownerSession) },
            )
            val member = system.client(
                "member",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { memberSession.get()?.let { fetchToken(it) } },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            member.bootstrapAsHost(deviceName = "Member Phone")
            ownerSession.set(signUp("owner@example.com", owner.syncManager.currentOwnerId!!))
            memberSession.set(signUp("member@example.com", member.syncManager.currentOwnerId!!))
            val share = shareAFolder(system, owner, member)
            assertMemberReads(system, member, share)

            val now = System.currentTimeMillis()
            val nearlyLapsed = now + 60_000
            val product = StorageTiers.sharedRealmAllowance(1024)
            val signature = issuerKeypair.sign(
                org.tenshu.identity.EntitlementSignature.message(
                    share.realmId, commerceConfig.issuerId, product, now - 3_600_000, nearlyLapsed,
                ),
            )
            owner.sessionContext.saveData(
                Entitlement.create(
                    context = owner.sessionContext.context,
                    ownerId = share.realmId,
                    publisherId = commerceConfig.issuerId,
                    productId = product,
                    validFrom = now - 3_600_000,
                    validUntil = nearlyLapsed,
                    publisherSignature = signature,
                ),
            )

            system.advanceUntil(timeout = 15.seconds) {
                val record = owner.realmRecord(share.realmId)?.let(org.tenshu.identity.EntitlementSignature::fieldsOf)
                record != null && record.validUntil > nearlyLapsed
            }
        } finally {
            system.shutdown()
        }
    }

    /** One share past the limit must not stop another from getting its credential. */
    @Test
    fun withEnforcement_aRefusedShareDoesNotStarveAnother(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(enforcingRelay()).build()
        try {
            val session = AtomicReference<String?>(null)
            val refused = AtomicReference<String?>(null)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { session.get()?.let { fetchToken(it) } },
                realmEntitlementIssuer = { crypto ->
                    val real = commerceIssuer(crypto, session)
                    RealmEntitlementIssuer { realmId, master, bytes ->
                        refused.compareAndSet(null, realmId)
                        if (realmId == refused.get()) null else real.issue(realmId, master, bytes)
                    }
                },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            session.set(signUp("owner@example.com", owner.syncManager.currentOwnerId!!))

            val first = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            system.advanceUntil(timeout = 10.seconds) { refused.get() == first }
            val second = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()

            system.advanceUntil(timeout = 15.seconds) { owner.realmRecord(second) != null }
            assertNull(owner.realmRecord(first))
        } finally {
            system.shutdown()
        }
    }

    private suspend fun pair(system: TestSystem, host: TestClient, joiner: TestClient) {
        host.tenshuClient.syncService.startPairing().let { assertTrue(it is TResult.Success, "startPairing: $it") }
        val parsed = PairingUri.parse(host.syncManager.getPairingString()!!)
        joiner.tenshuClient.syncService.initiatePairing(
            ownerId = parsed.ownerId,
            pairingSecret = parsed.secret,
            deviceName = "Paired Tablet",
            otherDevicePublicKey = parsed.hostPairingPublicKey,
        ).let { assertTrue(it is TResult.Success, "initiatePairing: $it") }
        val request = (host.tenshuClient.syncService.getPendingPairingRequests() as TResult.Success)
            .value!!.toList().single()
        host.tenshuClient.syncService.approvePairingRequest(request.deviceId.get())
            .let { assertTrue(it is TResult.Success, "approve: $it") }
        system.advanceUntil(timeout = 15.seconds) {
            val status = joiner.tenshuClient.syncService.getPairingStatus(
                pairingSecret = parsed.secret,
                otherDevicePublicKey = parsed.hostPairingPublicKey,
            )
            status is TResult.Success && status.value?.get() == true
        }
    }

    private suspend fun invite(
        system: TestSystem,
        owner: TestClient,
        member: TestClient,
        memberFingerprint: String,
        realmId: String,
    ) {
        val personId = owner.identityRow(memberFingerprint)!!.stringField(TenshuIdentity.Field.PERSON_ID)!!
        val authorityHex = ((owner.tenshuClient.syncService
            .grantSharedRealmMembership(realmId, personId, label = "Trip") as TResult.Success).value!!).get()
        val memberId = sha256(authorityHex.hexToByteArray()).toHexString()
        member.tenshuClient.syncService.pollPendingGrants()
        member.tenshuClient.syncService.acceptSharedRealmGrant(member.identityRows().single())
            .let { assertTrue(it is TResult.Success, "accept: $it") }
        system.advanceUntil(timeout = 25.seconds) {
            owner.tenshuClient.syncService.pollPendingGrants()
            owner.memberRow(realmId, memberId) != null
        }
    }

    /** The negative control: with no allowance the gate must still refuse the realm's writes. */
    @Test
    fun withEnforcement_anOwnerWithNoAllowance_getsNothingIntoTheRealm(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(enforcingRelay()).build()
        try {
            val ownerSession = AtomicReference<String?>(null)
            val memberSession = AtomicReference<String?>(null)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { ownerSession.get()?.let { fetchToken(it) } },
                realmEntitlementIssuer = { RealmEntitlementIssuer { _, _, _ -> null } },
            )
            val member = system.client(
                "member",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { memberSession.get()?.let { fetchToken(it) } },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            member.bootstrapAsHost(deviceName = "Member Phone")
            ownerSession.set(signUp("owner@example.com", owner.syncManager.currentOwnerId!!))
            memberSession.set(signUp("member@example.com", member.syncManager.currentOwnerId!!))

            val share = shareAFolder(
                system,
                owner,
                member,
                expectShare = { assertTrue(it is TResult.Failure<*>, "a refused copy must fail the share: $it") },
            )
            delay(2_000)

            assertEquals(0, system.syncMailbox.getChanges(share.realmId, 0L).blocks.size)
        } finally {
            system.shutdown()
        }
    }

    /**
     * ⚠⚠ Threat model T-GR-10. Commerce takes `ownerId` from the client, and a member's device authenticates
     * as the realm, so a modified member can sign up naming the realm and hold a token that passes the
     * entitlement gate. The relay must refuse the write because of **which device** is writing.
     */
    @Test
    fun withEnforcement_aMemberHoldingATokenNamingTheRealm_cannotWriteIntoIt(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(enforcingRelay()).build()
        try {
            val ownerSession = AtomicReference<String?>(null)
            val memberSession = AtomicReference<String?>(null)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { ownerSession.get()?.let { fetchToken(it) } },
                realmEntitlementIssuer = { crypto -> commerceIssuer(crypto, ownerSession) },
            )
            val member = system.client(
                "member",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { memberSession.get()?.let { fetchToken(it) } },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            member.bootstrapAsHost(deviceName = "Member Phone")
            ownerSession.set(signUp("owner@example.com", owner.syncManager.currentOwnerId!!))
            memberSession.set(signUp("member@example.com", member.syncManager.currentOwnerId!!))
            val share = shareAFolder(system, owner, member)
            assertMemberReads(system, member, share)

            // The block a modified client would push: the member's own write, queued for the realm.
            member.sessionContext.saveData(
                Entity.create<SharedFile>(
                    context = member.sessionContext.context,
                    composite = SharedFile.create(
                        member.sessionContext.context,
                        share.realmId,
                        "planted",
                        SharedFile.ROOT_PARENT,
                        "planted.bin",
                        false,
                        "",
                    ),
                ),
            )
            val queue = ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = member.sessionContext.context,
                    type = SyncBlock.ID,
                    relationId = RealmRegistry.pendingBlocksRelationId(SyncService.Collections.PENDING_BLOCKS, share.realmId),
                ),
                isEntity = false,
                elementSchemaId = SyncBlock.ID,
            )
            var block: SyncBlock? = null
            awaitStage(system, "the member's write was never queued") {
                block = member.sessionContext.database.getArrayData(queue)?.toList()?.lastOrNull() as? SyncBlock
                block != null
            }

            val realm = member.koinApp.koin.get<RealmRegistryHolder>().realmRegistry!!.runtimeFor(share.realmId)!!.context
            val crypto = member.koinApp.koin.get<SyncCryptoManager>()
            val realmBoundToken = fetchToken(signUp("attacker@example.com", share.realmId))
            val forged = RestSyncRelay(
                baseUrl = "",
                httpClient = system.relayHttpClient,
                context = member.sessionContext.context,
                authTokenProvider = jwtTokenProvider(
                    ownerIdProvider = { realm.ownerId },
                    deviceIdProvider = { realm.deviceId },
                    signer = { m -> crypto.signEd25519(privateKey = realm.deviceSigningKeyPair.privateKey, message = m) },
                    nowEpochSec = { System.currentTimeMillis() / 1000 },
                ),
                ownerIdProvider = { share.realmId },
                entitlementTokenProvider = { realmBoundToken },
            )
            val before = system.syncMailbox.getChanges(share.realmId, 0L).blocks.size

            val pushed = forged.pushBlock(block!!)

            assertTrue(pushed is TResult.Failure<*>, "the relay accepted a member's write: $pushed")
            assertTrue(
                pushed.error.toString().contains("402"),
                "⚠ must read as a 402, the refusal an installed client's realm drain stops on: ${pushed.error}",
            )
            assertEquals(before, system.syncMailbox.getChanges(share.realmId, 0L).blocks.size)
        } finally {
            system.shutdown()
        }
    }

    private class Share(val realmId: String, val payload: ByteArray)

    private fun commerceIssuer(crypto: SyncCryptoManager, session: AtomicReference<String?>) =
        CommerceRealmEntitlementIssuer(
            baseUrl = "",
            httpClient = commerce,
            cryptoManager = crypto,
            sessionTokenProvider = { session.get() },
            nowMs = { System.currentTimeMillis() },
            onSessionRefused = {},
        )

    private suspend fun signUp(email: String, ownerId: String): String {
        commerce.post("/commerce/account/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"$email","tosVersion":"v1","privacyVersion":"v1"}""")
        }
        val verify = commerce.post("/commerce/account/verify") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"$email","code":"${emailSender.code(email)}","ownerId":"$ownerId"}""")
        }
        return json.parseToJsonElement(verify.bodyAsText()).jsonObject["sessionToken"]!!.jsonPrimitive.content
    }

    private suspend fun tokenResponse(session: String) = json.parseToJsonElement(
        commerce.post("/commerce/entitlement/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"sessionToken":"$session"}""")
        }.bodyAsText(),
    ).jsonObject

    private suspend fun fetchToken(session: String): String = tokenResponse(session)["token"]!!.jsonPrimitive.content

    private suspend fun fetchQuota(session: String): Long = tokenResponse(session)["quotaBytes"]!!.jsonPrimitive.long

    private fun TestClient.realmRecord(realmId: String): Data? = sessionContext.database.getData(
        DataId.StringDataId.create(context = sessionContext.context, type = Entitlement.ID, keyValue = realmId),
    )

    private suspend fun shareAFolder(
        system: TestSystem,
        owner: TestClient,
        member: TestClient,
        payload: ByteArray = byteArrayOf(0x0B, 0x0A, 0x0D, 0x55, 0x66),
        expectShare: (TResult<*>) -> Unit ={ assertTrue(it is TResult.Success, "share: $it") },
        name: String = "doc.bin",
    ): Share {
        completeHandshake(system, owner, member)
        val memberFingerprint = owner.identityRows().single()
        val ownerFingerprint = member.identityRows().single()
        val memberPersonId = owner.identityRow(memberFingerprint)!!.stringField(TenshuIdentity.Field.PERSON_ID)!!
        val realmId = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
        val authorityHex = ((owner.tenshuClient.syncService
            .grantSharedRealmMembership(realmId, memberPersonId, label = "Trip") as TResult.Success).value!!).get()
        val memberId = sha256(authorityHex.hexToByteArray()).toHexString()

        member.tenshuClient.syncService.pollPendingGrants()
        member.tenshuClient.syncService.acceptSharedRealmGrant(ownerFingerprint)
            .let { assertTrue(it is TResult.Success, "accept: $it") }
        system.advanceUntil(timeout = 25.seconds) {
            owner.tenshuClient.syncService.pollPendingGrants()
            owner.memberRow(realmId, memberId) != null
        }

        val ownerFs = owner.tenshuClient.fileService.defaultFileSystem
        ownerFs.createFolder("/trip").let { assertTrue(it is TResult.Success, "createFolder: $it") }
        ownerFs.uploadFile("/trip", name, payload).let { assertTrue(it is TResult.Success, "upload: $it") }
        expectShare(ownerFs.shareFolderIntoRealm("/trip", realmId))

        return Share(realmId, payload)
    }

    private suspend fun assertMemberReads(system: TestSystem, member: TestClient, share: Share) {
        val memberFs = member.tenshuClient.fileService.defaultFileSystem
        suspend fun children(parent: String): List<Data> =
            (memberFs.listSharedFolder(share.realmId, parent) as? TResult.Success)?.value?.toList().orEmpty()

        var fileId: String? = null
        awaitStage(system, "the member never saw the shared file's row") {
            val wrapper = children(SharedFile.ROOT_PARENT).firstOrNull() ?: return@awaitStage false
            fileId = children(wrapper.stringField(SharedFile.Field.FILE_ID)!!)
                .firstOrNull()?.stringField(SharedFile.Field.FILE_ID)
            fileId != null
        }
        awaitStage(system, "the member saw the file but could not read its bytes") {
            val read = memberFs.readSharedFile(share.realmId, fileId!!)
            read is TResult.Success && (read.value as? TByteArray)?.get()?.contentEquals(share.payload) == true
        }
        // ⚠⚠ PL1b's gate (`drive-shared-placements.md` §4.3): the member lists the file's size and date with no
        // download, carried on the synced row from the owner's file.
        val wrapper = children(SharedFile.ROOT_PARENT).mapNotNull(SharedFileRow::of).single()
        val row = children(wrapper.fileId).mapNotNull(SharedFileRow::of).single { it.fileId == fileId }
        assertEquals(share.payload.size.toLong(), row.metadata.size, "the member lists the file's size")
        assertNotNull(row.metadata.modifiedAt, "and its date")
    }

    /** A gradient PNG: real content, so the upload mints its thumbnails. */
    private fun pngBytes(width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until width) for (y in 0 until height) {
            image.setRGB(x, y, (x * 255 / width shl 16) or (y * 255 / height shl 8) or 0x40)
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private suspend fun awaitStage(system: TestSystem, failure: String, predicate: suspend () -> Boolean) {
        try {
            system.advanceUntil(timeout = 25.seconds, predicate = predicate)
        } catch (_: TimeoutCancellationException) {
            fail(failure)
        }
    }

    private suspend fun completeHandshake(system: TestSystem, owner: TestClient, member: TestClient) {
        val link = ((owner.tenshuClient.contactService.createContactInvite() as TResult.Success).value as TString).get()
        val inviteId = InviteLinkPayload.parse(link).inviteIdHex
        member.tenshuClient.contactService.redeemContactInvite(link, selfAssertedName = "Member")
        system.advanceUntil(timeout = 20.seconds) {
            owner.invite(inviteId)?.stringField(ContactInvite.Field.STATUS) == ContactInvite.Status.REDEEMED
        }
        owner.tenshuClient.contactService.completeContactHandshake(
            inviteId = inviteId,
            decision = CompleteContactHandshake.Decision.ACCEPT,
            shownFingerprint = owner.invite(inviteId)?.stringField(ContactInvite.Field.CLAIMED_FINGERPRINT).orEmpty(),
            newPersonName = "Member",
            selfAssertedName = "Owner",
        )
        member.tenshuClient.contactService.awaitInviteAck(inviteId).await()
        system.advanceUntil(timeout = 10.seconds) { member.identityRows().isNotEmpty() }
    }

    private fun TestClient.memberRow(realmId: String, memberId: String): Data? =
        sessionContext.database.getData(
            DataId.StringDataId.create(
                context = sessionContext.context,
                type = Member.ID,
                keyValue = Member.compositeKey(realmId, memberId),
            ),
        )

    private fun TestClient.invite(inviteId: String): Data? =
        readRelation(ContactService.Relations.CONTACT_INVITES, ContactInvite.ID)
            .firstOrNull { it.stringField(ContactInvite.Field.INVITE_ID) == inviteId }

    private fun TestClient.identityRow(fingerprint: String): Data? =
        readRelation(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID)
            .firstOrNull { it.stringField(TenshuIdentity.Field.FINGERPRINT) == fingerprint }

    private fun TestClient.identityRows(): List<String> =
        readRelation(ContactService.Relations.TENSHU_IDENTITIES, TenshuIdentity.ID)
            .mapNotNull { it.stringField(TenshuIdentity.Field.FINGERPRINT) }

    private fun TestClient.readRelation(relationId: String, schemaId: String): List<Data> {
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = sessionContext.context,
                type = TList.ID,
                relationId = relationId,
            ),
            isEntity = false,
            elementSchemaId = schemaId,
        )
        return sessionContext.database.getArrayData(ref)?.toList() ?: emptyList()
    }

    private fun Data.stringField(fieldId: String): String? = when (this) {
        is Entity<*> -> runCatching { getFieldValue<TString>(fieldId).get() }.getOrNull()
        is Composite -> runCatching { getField<TString>(fieldId).get() }.getOrNull()
        else -> null
    }
}
