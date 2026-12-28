package org.tenshu.sync.relay.routing

import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import kotlinx.coroutines.CompletableDeferred
import org.tenshu.core.common.RELAY_PROTOCOL_VERSION
import org.tenshu.core.common.module.coreCommonModule
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.createDefaultSchemaRegistry
import org.tenshu.core.common.security.JwtClaims
import org.tenshu.core.common.security.encodeJwt
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.core.core.DataFactory
import org.tenshu.core.core.SchemaProvider
import org.tenshu.core.core.TComponent
import org.tenshu.core.core.TContext
import org.tenshu.core.security.stubEd25519Signature
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.core.collection.list.toList
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.common.MemberDeviceBinding
import org.tenshu.sync.common.MembershipCapability
import org.tenshu.sync.common.MembershipRevocation
import org.tenshu.sync.common.RealmDeletion
import org.tenshu.sync.common.deviceIdForPublicKey
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.relay.RelayConfig
import org.tenshu.sync.relay.SyncMailbox
import org.tenshu.sync.relay.auth.DeviceRegistry
import org.tenshu.sync.relay.auth.KnownDevicesStore
import org.tenshu.sync.relay.auth.MasterDelegationVerifier
import org.tenshu.sync.relay.cascadedTombstone
import org.tenshu.sync.relay.edgedPush
import org.tenshu.sync.relay.mailbox.ContentBlobStore
import org.tenshu.sync.relay.mailbox.ContentEdgeRegistry
import org.tenshu.sync.relay.mailbox.ContentEdgeStore
import org.tenshu.sync.relay.mailbox.MembershipRegistry
import org.tenshu.sync.relay.mailbox.MembershipStore
import org.tenshu.sync.relay.mailbox.RealmStore
import org.tenshu.sync.relay.seedEdge
import org.tenshu.sync.relay.storage.RelayDatabase
import org.tenshu.sync.relay.storage.SqliteContentEdgeStore
import org.tenshu.sync.relay.storage.SqliteDeviceRegistry
import org.tenshu.sync.relay.storage.SqliteMembershipStore
import org.tenshu.sync.relay.testModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A shared-realm **member** device writes nothing into the realm (threat model T-GR-10), and the one
 * tombstone it may push retires itself (T-GR-08). Owner and member devices share one registry under the
 * realm's ownerId, the relay cannot verify a tombstone's tag, and the HLC is the sender's choice.
 *
 * The realm is built through the real routes: `POST /sync/realm` for the owner's device and
 * `POST /sync/realm-member/admit` for the member's, as in [MembershipGrantRoutingTest].
 */
class MemberDeviceTombstoneGuardTest {

    private val masterKey = "shared-realm-master-key".encodeToByteArray().copyOf(32)
    private val ownerDeviceKey = "owner-device-pubkey".encodeToByteArray().copyOf(32)
    private val ownerDeviceId = deviceIdForPublicKey(ownerDeviceKey)
    private val realmId = ownerIdForMasterPublicKey(masterKey)

    private val memberAuthority = "bob-member-authority".encodeToByteArray().copyOf(32)
    private val memberDeviceKey = "bob-realm-device-pubkey".encodeToByteArray().copyOf(32)
    private val memberDeviceId = deviceIdForPublicKey(memberDeviceKey)

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private val ctx = object : TContext {
        override var components: Map<String, TComponent> = emptyMap()
    }
    private val serializer: BinarySerializer = run {
        val registry = createDefaultSchemaRegistry(
            tContextProvider = { ctx },
            extraConfigs = listOf(coreCommonModule, syncServiceCommonModule, identityServiceCommonModule),
        )
        ctx.components = mapOf(SchemaProvider.COMPONENT_ID to registry, DataFactory.COMPONENT_ID to registry)
        BinarySerializer(registry)
    }

    private suspend fun ApplicationTestBuilder.bootstrapAndAdmitMember() {
        val bootSig = stubEd25519Signature(
            masterKey,
            MasterDelegationVerifier.realmBootstrapMessage(realmId, masterKey, ownerDeviceKey, ownerDeviceId),
        )
        val boot = client.post("/sync/realm") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"relayProtocolVersion":"$RELAY_PROTOCOL_VERSION","ownerId":"$realmId",""" +
                    """"masterPublicKey":"${b64(masterKey)}","firstDevicePublicKey":"${b64(ownerDeviceKey)}",""" +
                    """"firstDeviceId":"$ownerDeviceId","masterSelfSignature":"${b64(bootSig)}"}"""
            )
        }
        assertEquals(HttpStatusCode.Created, boot.status, boot.bodyAsText())

        val capSig = stubEd25519Signature(
            masterKey,
            MembershipCapability.message(realmId, memberAuthority, 0L, issuedAt = 1_000L),
        )
        val admit = admitUnderMemberAuthority(memberDeviceId, memberDeviceKey, boundAt = 2_000L)
        assertEquals(HttpStatusCode.OK, admit, "the member's own device is admitted")
    }

    /** `POST /sync/realm-member/admit` binding [deviceId] under [memberAuthority]'s capability. */
    private suspend fun ApplicationTestBuilder.admitUnderMemberAuthority(
        deviceId: String,
        deviceKey: ByteArray,
        boundAt: Long,
    ): HttpStatusCode {
        val capSig = stubEd25519Signature(
            masterKey,
            MembershipCapability.message(realmId, memberAuthority, 0L, issuedAt = 1_000L),
        )
        val bindSig = stubEd25519Signature(
            memberAuthority,
            MemberDeviceBinding.message(realmId, deviceId, deviceKey, boundAt = boundAt),
        )
        return client.post("/sync/realm-member/admit") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"realmId":"$realmId","capability":{"memberAuthorityPublicKey":"${b64(memberAuthority)}",""" +
                    """"epoch":0,"issuedAt":1000,"signature":"${b64(capSig)}"},"deviceBinding":{""" +
                    """"deviceId":"$deviceId","perRealmDevicePublicKey":"${b64(deviceKey)}",""" +
                    """"boundAt":$boundAt,"signature":"${b64(bindSig)}"}}"""
            )
        }.also { it.bodyAsText() }.status
    }

    @Test
    fun aMemberCannotBindAnOwnerDeviceIdUnderItsOwnAuthority() = testApplication {
        val knownDevices = KnownDevicesStore()
        val membershipStore = MembershipStore()
        mountRelay(knownDevices, membershipStore)
        bootstrapAndAdmitMember()

        assertEquals(
            HttpStatusCode.Conflict,
            admitUnderMemberAuthority(ownerDeviceId, ownerDeviceKey, boundAt = 3_000L),
        )
        assertFalse(membershipStore.isMemberDevice(realmId, ownerDeviceId), "the owner's device stays an owner device")
        // The owner's device keeps its power to revoke the member.
        assertEquals(HttpStatusCode.OK, pushDeviceTombstone(ownerDeviceId, ownerDeviceKey, memberDeviceId))
        assertNull(knownDevices.getPublicKey(realmId, memberDeviceId))
    }

    /** `POST /sync/admit-device` for [deviceId], master-delegated (the owner admitting its own device). */
    private suspend fun ApplicationTestBuilder.ownerAdmitsDevice(deviceId: String, deviceKey: ByteArray): HttpStatusCode {
        val delegation = stubEd25519Signature(
            masterKey,
            MasterDelegationVerifier.pairingResponseMessage(newDevicePublicKey = deviceKey, newDeviceId = deviceId, epoch = 0L),
        )
        return client.post("/sync/admit-device") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"ownerId":"$realmId","newDeviceId":"$deviceId","newDevicePublicKey":"${b64(deviceKey)}",""" +
                    """"masterDelegation":"${b64(delegation)}","epoch":"0"}"""
            )
        }.also { it.bodyAsText() }.status
    }

    /**
     * ⚠⚠ The `/admit-device` side of the same attack: a member pre-binds a not-yet-admitted owner
     * device's id under its own authority, then the owner admits that device. Refused, so the property
     * does not rest on owner device keys staying unknown to members.
     */
    @Test
    fun anOwnerCannotAdmitADeviceIdAMemberAlreadyBound() = testApplication {
        val knownDevices = KnownDevicesStore()
        val membershipStore = MembershipStore()
        mountRelay(knownDevices, membershipStore)
        bootstrapAndAdmitMember()
        val laterOwnerKey = "owner-second-device-key".encodeToByteArray().copyOf(32)
        val laterOwnerId = deviceIdForPublicKey(laterOwnerKey)
        assertEquals(HttpStatusCode.OK, admitUnderMemberAuthority(laterOwnerId, laterOwnerKey, boundAt = 3_000L), "the pre-bind")

        assertEquals(HttpStatusCode.Conflict, ownerAdmitsDevice(laterOwnerId, laterOwnerKey))
        assertTrue(membershipStore.isMemberDevice(realmId, laterOwnerId), "still the member's binding, never re-classified")
    }

    @Test
    fun anOwnerStillAdmitsAnUnboundDevice() = testApplication {
        val knownDevices = KnownDevicesStore()
        mountRelay(knownDevices)
        bootstrapAndAdmitMember()
        val laterOwnerKey = "owner-second-device-key".encodeToByteArray().copyOf(32)
        val laterOwnerId = deviceIdForPublicKey(laterOwnerKey)

        assertEquals(HttpStatusCode.OK, ownerAdmitsDevice(laterOwnerId, laterOwnerKey))
        assertNotNull(knownDevices.getPublicKey(realmId, laterOwnerId))
    }

    @Test
    fun aMemberDeviceMayBeReAdmitted() = testApplication {
        mountRelay(KnownDevicesStore())
        bootstrapAndAdmitMember()

        assertEquals(HttpStatusCode.OK, admitUnderMemberAuthority(memberDeviceId, memberDeviceKey, boundAt = 2_000L))
    }

    /** Push a `Device` tombstone naming [revokedDeviceId], as [pusherDeviceId], at a far-future HLC. */
    private suspend fun ApplicationTestBuilder.pushDeviceTombstone(
        pusherDeviceId: String,
        pusherKey: ByteArray,
        revokedDeviceId: String?,
        targetEntityIdHash: String = "device-row-hash",
        targetEntityType: String = "tenshu/identity/device",
        cascade: List<String> = emptyList(),
        // ⚠ Protocol 1: only a legacy push still revokes through a tombstone (§5b R2b); the guard
        // under test exists for exactly those clients until R5 deletes the side effect.
        relayProtocolVersion: Int = org.tenshu.sync.relay.TOMBSTONE_REVOKES_PROTOCOL,
    ): HttpStatusCode {
        val block = DeleteBlock.create(
            context = ctx,
            blockId = "tombstone-$pusherDeviceId-$revokedDeviceId-$targetEntityIdHash-${cascade.size}",
            ownerId = realmId,
            hlc = HybridLogicalClock.create(ctx, Long.MAX_VALUE / 2, 0, pusherDeviceId),
            targetEntityIdHash = targetEntityIdHash,
            targetEntityType = targetEntityType,
            revokedDeviceId = revokedDeviceId,
            authTag = ByteArray(32) { 1 },
        )
        return client.post("/sync/push-tombstone") {
            contentType(ContentType.Application.OctetStream)
            header("Authorization", "Bearer ${jwtFor(pusherDeviceId, pusherKey)}")
            setBody(serializer.serialize(cascadedTombstone(ctx, block, cascade, relayProtocolVersion = relayProtocolVersion)))
        }.also { it.bodyAsText() }.status
    }

    private fun jwtFor(deviceId: String, key: ByteArray): String {
        val now = System.currentTimeMillis() / 1000
        return encodeJwt(JwtClaims(realmId, deviceId, now - 5, now + 60)) { m -> stubEd25519Signature(key, m) }
    }

    private fun ApplicationTestBuilder.mountRelay(
        knownDevices: DeviceRegistry,
        membershipStore: MembershipRegistry = MembershipStore(),
        contentEdges: ContentEdgeRegistry = ContentEdgeStore(),
        contentBlobs: ContentBlobStore = ContentBlobStore(),
        syncMailbox: SyncMailbox = SyncMailbox(),
    ) = application {
        testModule(
            config = RelayConfig(devMode = false, bindHost = "127.0.0.1", port = 8080),
            knownDevices = knownDevices,
            realmStore = RealmStore(),
            syncMailbox = syncMailbox,
            membershipStore = membershipStore,
            contentEdgeStore = contentEdges,
            contentBlobStore = contentBlobs,
        )
    }

    /** One request to every route that writes into a realm, as [deviceId]. The guard runs before any body is read. */
    private suspend fun ApplicationTestBuilder.everyWriteRoute(
        deviceId: String,
        key: ByteArray,
    ): Map<String, HttpResponse> {
        val auth = "Bearer ${jwtFor(deviceId, key)}"
        val blob = ByteArray(64) { 7 }
        val ref = "blob-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(blob))
        return mapOf(
            "push" to client.post("/sync/push") { header("Authorization", auth) },
            "probe" to client.post("/sync/push/probe") { header("Authorization", auth) },
            "content put" to client.put("/sync/content/$ref") {
                header("Authorization", auth)
                contentType(ContentType.Application.OctetStream)
                setBody(blob)
            },
            "declare" to client.post("/sync/content/declare") {
                header("Authorization", auth)
                contentType(ContentType.Application.Json)
                setBody("""{"contents":[{"contentId":"content-a","refs":["$ref"]}]}""")
            },
            "reap" to client.post("/sync/content/reap") {
                header("Authorization", auth)
                contentType(ContentType.Application.Json)
                setBody("""{"removals":[]}""")
            },
            "grant drop" to client.post("/sync/grant/${"a".repeat(32)}") { header("Authorization", auth) },
            "share create" to client.post("/share") { header("Authorization", auth) },
            "share chunk" to client.put("/share/some-share/chunk/0") { header("Authorization", auth) },
            "share revoke" to client.delete("/share/some-share") { header("Authorization", auth) },
        )
    }

    @Test
    fun aMemberDevice_isRefusedOnEveryRouteThatWritesIntoTheRealm() = testApplication {
        val blobs = ContentBlobStore()
        mountRelay(KnownDevicesStore(), contentBlobs = blobs)
        bootstrapAndAdmitMember()

        everyWriteRoute(memberDeviceId, memberDeviceKey).forEach { (route, response) ->
            // ⚠⚠ 402 is what stops an installed client's realm drain; a 403 would retry every block each tick.
            assertEquals(HttpStatusCode.PaymentRequired, response.status, route)
            assertTrue(response.bodyAsText().contains(MEMBER_WRITE_REFUSED), "$route: ${response.bodyAsText()}")
        }
        assertEquals(0L, blobs.bytesUsed(realmId), "a refused chunk stores nothing")
    }

    @Test
    fun theOwnersDevice_isNotRefusedByTheMemberGuard() = testApplication {
        val blobs = ContentBlobStore()
        mountRelay(KnownDevicesStore(), contentBlobs = blobs)
        bootstrapAndAdmitMember()

        val responses = everyWriteRoute(ownerDeviceId, ownerDeviceKey)
        responses.forEach { (route, response) ->
            assertNotEquals(HttpStatusCode.PaymentRequired, response.status, route)
            assertFalse(response.bodyAsText().contains(MEMBER_WRITE_REFUSED), route)
        }
        assertEquals(HttpStatusCode.NoContent, responses.getValue("probe").status)
        assertEquals(HttpStatusCode.NoContent, responses.getValue("content put").status)
        assertEquals(64L, blobs.bytesUsed(realmId), "the owner's chunk landed")
    }

    @Test
    fun aMemberCannotClearAContentEdge_throughAnyTombstone() = testApplication {
        val known = KnownDevicesStore()
        val edges = ContentEdgeStore()
        val mailbox = SyncMailbox()
        mountRelay(known, contentEdges = edges, syncMailbox = mailbox)
        bootstrapAndAdmitMember()
        edges.seedEdge(realmId, "shared-file-holder", "data", "content-1")
        fun edge() = edges.register(realmId, "shared-file-holder", "data")?.contentId

        assertEquals(
            HttpStatusCode.PaymentRequired,
            pushDeviceTombstone(
                memberDeviceId, memberDeviceKey, revokedDeviceId = null,
                targetEntityIdHash = "shared-file-holder", targetEntityType = "tenshu/file/sharedFile",
            ),
            "a tombstone for a shared file",
        )
        assertEquals(
            HttpStatusCode.PaymentRequired,
            pushDeviceTombstone(
                memberDeviceId, memberDeviceKey, revokedDeviceId = memberDeviceId,
                targetEntityIdHash = "shared-file-holder", targetEntityType = "tenshu/file/sharedFile",
            ),
            "a shared file's tombstone dressed up as a self-removal",
        )
        assertEquals(
            HttpStatusCode.PaymentRequired,
            pushDeviceTombstone(memberDeviceId, memberDeviceKey, memberDeviceId, cascade = listOf("shared-file-holder")),
            "its own Device tombstone carrying a cascade",
        )
        assertEquals(
            HttpStatusCode.PaymentRequired,
            pushDeviceTombstone(
                memberDeviceId, memberDeviceKey, memberDeviceId,
                targetEntityIdHash = "shared-file-holder",
                relayProtocolVersion = RELAY_PROTOCOL_VERSION,
            ),
            "at protocol 2 a Device tombstone retires nothing, so there is nothing for a member to send",
        )
        assertEquals("content-1", edge())
        assertNotNull(known.getPublicKey(realmId, memberDeviceId))

        // ⚠⚠ Accepted, because it retires the member's own device. Its target hash is the sender's choice.
        assertEquals(
            HttpStatusCode.OK,
            pushDeviceTombstone(memberDeviceId, memberDeviceKey, memberDeviceId, targetEntityIdHash = "shared-file-holder"),
        )
        assertEquals("content-1", edge(), "a member's self-removal touches no edge")
        assertNull(known.getPublicKey(realmId, memberDeviceId), "and it did retire the device")
        // ⚠⚠ A stored tombstone would let the GC sweep drop the body of the row it targets.
        assertTrue(mailbox.getTombstones(realmId, 0L).tombstones.toList().isEmpty(), "and nothing was stored")
    }

    /**
     * ⚠⚠ `/revoke` appends, then an admission's re-check sees the revocation, then `/revoke` snapshots.
     * If the re-check cleared the authority's rows without purging its devices, the snapshot would be
     * empty and the member's **other** device would stay registered, reading as an owner device.
     */
    @Test
    fun anAdmissionThatSeesARevocation_purgesTheMembersOtherDevicesToo() = testApplication {
        val known = KnownDevicesStore()
        val real = MembershipStore()
        var appendDuringNextAdmission = false
        val racing = object : MembershipRegistry by real {
            override fun recordAdmission(realmId: String, memberAuthorityPublicKey: ByteArray, deviceId: String) {
                real.recordAdmission(realmId, memberAuthorityPublicKey, deviceId)
                if (!appendDuringNextAdmission) return
                appendDuringNextAdmission = false
                val revokedAt = 5_000L
                real.appendRevocation(
                    MembershipRegistry.RevocationRecord(
                        realmId, memberAuthorityPublicKey, 0L, revokedAt,
                        stubEd25519Signature(masterKey, MembershipRevocation.message(realmId, memberAuthorityPublicKey, 0L, revokedAt)),
                    ),
                )
            }
        }
        mountRelay(known, membershipStore = racing)
        bootstrapAndAdmitMember()
        val secondKey = "bob-second-device-key".encodeToByteArray().copyOf(32)
        val secondId = deviceIdForPublicKey(secondKey)

        appendDuringNextAdmission = true
        assertEquals(HttpStatusCode.Forbidden, admitUnderMemberAuthority(secondId, secondKey, boundAt = 3_000L))
        // The rest of `/revoke`, which now finds whatever the re-check left.
        real.admittedDevices(realmId, memberAuthority).forEach { known.revoke(realmId, it) }
        real.clearAdmissions(realmId, memberAuthority)

        assertNull(known.getPublicKey(realmId, memberDeviceId), "the member's first device is gone")
        assertNull(known.getPublicKey(realmId, secondId), "and so is the one being admitted")
    }

    /**
     * ⚠⚠ `/revoke` running between an admission's two writes: it snapshots the admission, finds no key
     * to purge, and clears the row. The key then lands with no admission row, so the device would read
     * as an OWNER device and pass every member guard.
     */
    @Test
    fun aRevocationRacingAnAdmission_leavesNoDeviceThatReadsAsAnOwner() = testApplication {
        val known = KnownDevicesStore()
        val real = MembershipStore()
        var revokeDuringNextAdmission = false
        val racing = object : MembershipRegistry by real {
            override fun recordAdmission(realmId: String, memberAuthorityPublicKey: ByteArray, deviceId: String) {
                real.recordAdmission(realmId, memberAuthorityPublicKey, deviceId)
                if (!revokeDuringNextAdmission) return
                revokeDuringNextAdmission = false
                val revokedAt = 5_000L
                real.appendRevocation(
                    MembershipRegistry.RevocationRecord(
                        realmId, memberAuthorityPublicKey, 0L, revokedAt,
                        stubEd25519Signature(masterKey, MembershipRevocation.message(realmId, memberAuthorityPublicKey, 0L, revokedAt)),
                    ),
                )
                real.admittedDevices(realmId, memberAuthorityPublicKey).forEach { known.revoke(realmId, it) }
                real.clearAdmissions(realmId, memberAuthorityPublicKey)
            }
        }
        mountRelay(known, membershipStore = racing)
        bootstrapAndAdmitMember()
        val secondKey = "bob-second-device-key".encodeToByteArray().copyOf(32)
        val secondId = deviceIdForPublicKey(secondKey)

        revokeDuringNextAdmission = true
        assertEquals(HttpStatusCode.Forbidden, admitUnderMemberAuthority(secondId, secondKey, boundAt = 3_000L))

        assertNull(known.getPublicKey(realmId, secondId), "a device admitted across a revocation is not left registered")
    }

    @Test
    fun aMemberDeviceCannotEvictTheOwnersDevice() = testApplication {
        val knownDevices = KnownDevicesStore()
        mountRelay(knownDevices)
        bootstrapAndAdmitMember()

        assertEquals(HttpStatusCode.PaymentRequired, pushDeviceTombstone(memberDeviceId, memberDeviceKey, ownerDeviceId))
        assertNotNull(knownDevices.getPublicKey(realmId, ownerDeviceId), "the owner's device stays registered")
        assertFalse(knownDevices.wasRemoved(realmId, ownerDeviceId), "and is not written to the removal ledger")
    }

    @Test
    fun aMemberDeviceCanStillRevokeItself() = testApplication {
        val knownDevices = KnownDevicesStore()
        mountRelay(knownDevices)
        bootstrapAndAdmitMember()

        assertEquals(HttpStatusCode.OK, pushDeviceTombstone(memberDeviceId, memberDeviceKey, memberDeviceId))
        assertNull(knownDevices.getPublicKey(realmId, memberDeviceId), "a member leaving retires its own device")
    }

    @Test
    fun theOwnersDeviceCanStillRevokeAMemberDevice() = testApplication {
        val knownDevices = KnownDevicesStore()
        mountRelay(knownDevices)
        bootstrapAndAdmitMember()

        assertEquals(HttpStatusCode.OK, pushDeviceTombstone(ownerDeviceId, ownerDeviceKey, memberDeviceId))
        assertNull(knownDevices.getPublicKey(realmId, memberDeviceId), "the guard applies to member pushers only")
    }

    // --- a device that loses its standing while its body is still arriving -------------------------------------------

    /** A registry that reports when [deviceId]'s key has been read, i.e. when its JWT has been checked. */
    private class SignallingDevices(private val real: KnownDevicesStore, private val deviceId: String) : DeviceRegistry by real {
        val authenticated = CompletableDeferred<Unit>()

        override fun getPublicKey(ownerId: String, deviceId: String): ByteArray? =
            real.getPublicKey(ownerId, deviceId).also { if (deviceId == this.deviceId && armed) authenticated.complete(Unit) }

        @Volatile
        var armed = false
    }

    /** Posts [body] to [path], sending its first bytes, running [midBody] once the sender is authenticated, then the rest. */
    private suspend fun ApplicationTestBuilder.postHoldingTheBody(
        path: String,
        devices: SignallingDevices,
        token: String,
        body: ByteArray,
        midBody: suspend () -> Unit,
    ): HttpResponse {
        devices.armed = true
        return client.post(path) {
            header("Authorization", "Bearer $token")
            setBody(object : OutgoingContent.WriteChannelContent() {
                override val contentType = ContentType.Application.OctetStream
                override suspend fun writeTo(channel: ByteWriteChannel) {
                    channel.writeFully(body, 0, 10)
                    channel.flush()
                    devices.authenticated.await()
                    midBody()
                    channel.writeFully(body, 10, body.size)
                    channel.flush()
                }
            })
        }
    }

    /** A protocol-1 `Device` tombstone revoking the owner's device, aimed at [holder]: both of its effects in one. */
    private fun evictingTombstone(pusherDeviceId: String, holder: String): ByteArray = serializer.serialize(
        cascadedTombstone(
            ctx,
            DeleteBlock.create(
                context = ctx,
                blockId = "held-tombstone",
                ownerId = realmId,
                hlc = HybridLogicalClock.create(ctx, Long.MAX_VALUE / 2, 0, pusherDeviceId),
                targetEntityIdHash = holder,
                targetEntityType = "tenshu/identity/device",
                revokedDeviceId = ownerDeviceId,
                authTag = ByteArray(32) { 1 },
            ),
            emptyList(),
            relayProtocolVersion = org.tenshu.sync.relay.TOMBSTONE_REVOKES_PROTOCOL,
        ),
    )

    /**
     * ⚠⚠ `/revoke` ends by clearing the member's admission rows, so a member whose tombstone is still arriving would no
     * longer read as a member, and its tombstone would commit as an owner device's.
     */
    @Test
    fun aMemberRemovedWhileItsTombstoneArrives_isNotTakenForAnOwnerDevice() = testApplication {
        val real = KnownDevicesStore()
        val devices = SignallingDevices(real, memberDeviceId)
        val edges = ContentEdgeStore()
        val mailbox = SyncMailbox()
        mountRelay(devices, contentEdges = edges, syncMailbox = mailbox)
        bootstrapAndAdmitMember()
        edges.seedEdge(realmId, "shared-file-holder", "data", "content-1")

        val response = postHoldingTheBody(
            "/sync/push-tombstone", devices, jwtFor(memberDeviceId, memberDeviceKey),
            evictingTombstone(memberDeviceId, "shared-file-holder"),
        ) {
            val signature = stubEd25519Signature(masterKey, MembershipRevocation.message(realmId, memberAuthority, 0L, 5_000L))
            val revoked = client.post("/sync/realm-member/revoke") {
                contentType(ContentType.Application.Json)
                setBody(
                    """{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(memberAuthority)}","epoch":0,""" +
                        """"revokedAt":5000,"signature":"${b64(signature)}"}"""
                )
            }
            assertEquals(HttpStatusCode.NoContent, revoked.status)
        }

        assertTrue(
            response.status == HttpStatusCode.PaymentRequired || response.status == HttpStatusCode.Unauthorized,
            "refused as a member, or as a device no longer registered: ${response.status}",
        )
        assertNotNull(real.getPublicKey(realmId, ownerDeviceId), "the owner's device is still registered")
        assertEquals("content-1", edges.register(realmId, "shared-file-holder", "data")?.contentId, "the edge stands")
        assertTrue(mailbox.getTombstones(realmId, 0L).tombstones.toList().isEmpty(), "nothing was stored")
    }

    /** The same for a device that was never a member: only the check inside the commit can see this one. */
    @Test
    fun aDeviceRevokedWhileItsTombstoneArrives_commitsNothing() = testApplication {
        val real = KnownDevicesStore()
        val devices = SignallingDevices(real, ownerDeviceId)
        val edges = ContentEdgeStore()
        val mailbox = SyncMailbox()
        mountRelay(devices, contentEdges = edges, syncMailbox = mailbox)
        bootstrapAndAdmitMember()
        edges.seedEdge(realmId, "shared-file-holder", "data", "content-1")

        val response = postHoldingTheBody(
            "/sync/push-tombstone", devices, jwtFor(ownerDeviceId, ownerDeviceKey),
            evictingTombstone(ownerDeviceId, "shared-file-holder"),
        ) { real.revoke(realmId, ownerDeviceId) }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals("content-1", edges.register(realmId, "shared-file-holder", "data")?.contentId)
        assertTrue(mailbox.getTombstones(realmId, 0L).tombstones.toList().isEmpty())
    }

    @Test
    fun aDeviceRevokedWhileItsPushArrives_commitsNothing() = testApplication {
        val real = KnownDevicesStore()
        val devices = SignallingDevices(real, ownerDeviceId)
        val mailbox = SyncMailbox()
        mountRelay(devices, syncMailbox = mailbox)
        bootstrapAndAdmitMember()

        val response = postHoldingTheBody(
            "/sync/push", devices, jwtFor(ownerDeviceId, ownerDeviceKey), heldPush(),
        ) { real.revoke(realmId, ownerDeviceId) }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(0L, mailbox.lastArrivalSeq, "nothing was stored")
    }

    private fun heldPush(): ByteArray = serializer.serialize(
        edgedPush(
            ctx,
            SyncBlock.create(
                context = ctx,
                blockId = "held-block",
                ownerId = realmId,
                hlc = HybridLogicalClock.create(ctx, 1_000L, 0, ownerDeviceId),
                encryptedPayload = byteArrayOf(1, 2, 3),
                targetEntityIdHash = "some-row",
            ),
        ),
    )

    @Test
    fun aShareStoppedWhileAPushArrives_takesNothingMore() = testApplication {
        val devices = SignallingDevices(KnownDevicesStore(), ownerDeviceId)
        val mailbox = SyncMailbox()
        mountRelay(devices, syncMailbox = mailbox)
        bootstrapAndAdmitMember()

        val response = postHoldingTheBody("/sync/push", devices, jwtFor(ownerDeviceId, ownerDeviceKey), heldPush()) {
            val signature = stubEd25519Signature(masterKey, RealmDeletion.message(realmId, 5_000L))
            val stopped = client.post("/sync/realm/delete") {
                contentType(ContentType.Application.Json)
                setBody("""{"realmId":"$realmId","deletedAt":5000,"signature":"${b64(signature)}"}""")
            }
            assertEquals(HttpStatusCode.Accepted, stopped.status, stopped.bodyAsText())
        }

        assertEquals(HttpStatusCode.PaymentRequired, response.status)
        assertTrue(response.bodyAsText().contains(REALM_STOPPED), response.bodyAsText())
        assertEquals(0L, mailbox.lastArrivalSeq, "nothing was stored")
    }

    /**
     * ⚠⚠ The check belongs INSIDE the transaction, not just before it. Here the loss lands at the last possible moment:
     * the transaction has begun and nothing of it has run yet.
     */
    @Test
    fun standingLostAsTheCommitBegins_isStillSeen_onEveryEdgeRoute() = testApplication {
        val devices = KnownDevicesStore()
        val inner = ContentEdgeStore()
        val edges = object : ContentEdgeRegistry by inner {
            var atCommit: () -> Unit = {}
            override fun <T> atomically(block: () -> T): T = inner.atomically { atCommit(); block() }
        }
        val mailbox = SyncMailbox()
        mountRelay(devices, contentEdges = edges, syncMailbox = mailbox)
        bootstrapAndAdmitMember()
        val token = jwtFor(ownerDeviceId, ownerDeviceKey)
        inner.seedEdge(realmId, "shared-file-holder", "data", "content-1")
        edges.atCommit = { devices.revoke(realmId, ownerDeviceId) }
        val reap = """{"relayProtocolVersion":$RELAY_PROTOCOL_VERSION,"removals":[{"holder":"shared-file-holder",""" +
            """"hlc":"9000:0:$ownerDeviceId"}]}"""

        for ((path, body) in listOf(
            "/sync/push" to heldPush(),
            "/sync/push-tombstone" to evictingTombstone(ownerDeviceId, "shared-file-holder"),
            "/sync/content/reap" to reap.encodeToByteArray(),
        )) {
            devices.register(realmId, ownerDeviceId, ownerDeviceKey)
            val response = client.post(path) {
                contentType(if (path.endsWith("reap")) ContentType.Application.Json else ContentType.Application.OctetStream)
                header("Authorization", "Bearer $token")
                setBody(body)
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status, path)
        }
        assertEquals(0L, mailbox.lastArrivalSeq, "nothing was stored")
        assertEquals("content-1", inner.register(realmId, "shared-file-holder", "data")?.contentId, "the edge stands")
    }

    /** Devices, members and edges over one database, as in production: the check inside the commit neither deadlocks nor misses. */
    @Test
    fun overOneDatabase_aPushCommits_andARevokedDevicesDoesNot() = testApplication {
        val file = File.createTempFile("relay-standing", ".db")
        val db = RelayDatabase("jdbc:sqlite:${file.absolutePath}")
        try {
            val devices = SqliteDeviceRegistry(db)
            var revokeAtCommit = false
            val sqliteEdges = SqliteContentEdgeStore(db)
            val edges = object : ContentEdgeRegistry by sqliteEdges {
                override fun <T> atomically(block: () -> T): T = sqliteEdges.atomically {
                    if (revokeAtCommit) devices.revoke(realmId, ownerDeviceId)
                    block()
                }
            }
            val mailbox = SyncMailbox()
            mountRelay(devices, membershipStore = SqliteMembershipStore(db), contentEdges = edges, syncMailbox = mailbox)
            bootstrapAndAdmitMember()
            suspend fun push() = client.post("/sync/push") {
                contentType(ContentType.Application.OctetStream)
                header("Authorization", "Bearer ${jwtFor(ownerDeviceId, ownerDeviceKey)}")
                setBody(heldPush())
            }.status

            assertTrue(push().value in 200..299, "an admitted device's push commits")
            val stored = mailbox.lastArrivalSeq
            revokeAtCommit = true
            assertEquals(HttpStatusCode.Unauthorized, push())
            assertEquals(stored, mailbox.lastArrivalSeq, "nothing more was stored")
        } finally {
            db.close()
            listOf("", "-wal", "-shm").forEach { File(file.absolutePath + it).delete() }
        }
    }

    /** Both backends answer [MembershipRegistry.isMemberDevice] the same way. */
    @Test
    fun isMemberDevice_agreesAcrossBothBackends() {
        val dbFile = File.createTempFile("relay-member-device-test", ".db")
        val db = RelayDatabase("jdbc:sqlite:${dbFile.absolutePath}")
        try {
            for (store in listOf<MembershipRegistry>(MembershipStore(), SqliteMembershipStore(db))) {
                store.recordAdmission("realm-a", memberAuthority, "member-device")
                assertTrue(store.isMemberDevice("realm-a", "member-device"))
                assertFalse(store.isMemberDevice("realm-a", "owner-device"))
                assertFalse(store.isMemberDevice("realm-b", "member-device"), "scoped to the realm")
                store.clearAdmissions("realm-a", memberAuthority)
                assertFalse(store.isMemberDevice("realm-a", "member-device"), "a revoked member is no longer one")
            }
        } finally {
            db.close()
            dbFile.delete()
            File("${dbFile.absolutePath}-wal").delete()
            File("${dbFile.absolutePath}-shm").delete()
        }
    }
}
