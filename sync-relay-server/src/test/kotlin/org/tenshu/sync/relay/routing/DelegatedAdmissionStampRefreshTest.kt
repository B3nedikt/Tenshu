package org.tenshu.sync.relay.routing

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.tenshu.core.common.util.HlcStamp
import org.tenshu.core.security.stubEd25519Signature
import org.tenshu.sync.common.AdmissionCapabilityCert
import org.tenshu.sync.common.DeviceAccessRevocation
import org.tenshu.sync.common.DeviceAccessRevocation.Authority
import org.tenshu.sync.common.deviceIdForPublicKey
import org.tenshu.sync.common.encodeAdmissionCertChain
import org.tenshu.sync.relay.RelayConfig
import org.tenshu.sync.relay.auth.KnownDevicesStore
import org.tenshu.sync.relay.auth.MasterDelegationVerifier
import org.tenshu.sync.relay.mailbox.RealmStore
import org.tenshu.sync.relay.testModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A delegated (A33) admission must not be a way to outrun a removal (threat model T-K-02,
 * *Amended 2026-11-25*; T-DA-07).
 *
 * A removal is refused as stale when it was authored before the device's admission stamp — on record
 * (`DeviceRegistry.revokeIfNotStale`) or still queued for delivery (`DeviceRevocation`). Both pairing
 * routes write that stamp, and since delegated admission any member device can post to them. So a
 * device that kept admitting **itself**, or two devices that kept admitting **each other**, moved the
 * stamp past every removal authored before the latest refresh, and the remover's client reads
 * `applied: false` as "superseded" and does not resend.
 *
 * Three guards, each pinned on both routes:
 *  1. an admission whose new device is its own approver is refused;
 *  2. a queued delegated admission's stamp does not order a removal of a device that is **already
 *     registered**;
 *  3. delivering a delegated admission of an already-registered device leaves the stamp on record
 *     where it was.
 *
 * And what must keep working: a delegated admission of an unregistered device still records its
 * stamp and still shields the joiner from an older tombstone; an A1-signed admission still refreshes;
 * a registered device re-paired through another member is still accepted and delivered.
 *
 * Stub Ed25519: a key's public half equals its private half.
 */
class DelegatedAdmissionStampRefreshTest {

    private val ownerId = "owner-stamp-refresh"
    private val masterKey = "master-recovery-key".encodeToByteArray().copyOf(32)
    private val epoch = 0L
    private val publicKeyA = ByteArray(32) { (it + 100).toByte() }
    private val payload = "nonce||aead-ciphertext".encodeToByteArray()

    /** A device: its A4 signing key, the id derived from it, and its A33 admission key. */
    private class Member(seed: Int) {
        val key = ByteArray(32) { (seed + it).toByte() }
        val id: String = deviceIdForPublicKey(key)
        val a33 = ByteArray(32) { (seed + 0x80 + it).toByte() }
    }

    /** The device being removed — an ordinary paired joiner holding an A33 chain, never A1. */
    private val target = Member(0x10)

    /** A second member device in the same hands. */
    private val accomplice = Member(0x30)

    /** A device the relay has never registered. */
    private val stranger = Member(0x50)

    /** When [target] and [accomplice] were really admitted. */
    private val admittedLongAgo = HlcStamp(1_000L, 0L, "owner-device")

    private enum class Flow(val hash: String) { JOIN("e".repeat(64)), OFFER("a".repeat(64)) }

    private fun b64(bytes: ByteArray) = java.util.Base64.getEncoder().encodeToString(bytes)

    /** [member]'s depth-1 chain: its A33 cert, minted by A1. */
    private fun chainOf(member: Member) = listOf(
        AdmissionCapabilityCert(
            ownerId, member.a33, member.id, 0L,
            stubEd25519Signature(masterKey, AdmissionCapabilityCert.message(ownerId, member.a33, member.id, mintedAtEpoch = 0L)),
        ),
    )

    private class Harness(val devices: KnownDevicesStore, val client: HttpClient)

    private fun runCase(block: suspend Harness.() -> Unit) = testApplication {
        val realms = RealmStore().apply {
            createIfAbsent(RealmStore.RealmRecord(ownerId = ownerId, masterPublicKey = masterKey, createdAt = 0L))
        }
        val devices = KnownDevicesStore().apply {
            register(ownerId, target.id, target.key, admittedAt = admittedLongAgo)
            register(ownerId, accomplice.id, accomplice.key, admittedAt = admittedLongAgo)
        }
        application {
            testModule(
                config = RelayConfig(devMode = true, bindHost = "127.0.0.1", port = 8080),
                knownDevices = devices,
                realmStore = realms,
            )
        }
        Harness(devices, client).block()
    }

    /**
     * [approver] admits [admittee] at [stamp] over [flow] — by its own A33 chain, or (with [byMaster])
     * by an A1 signature and no chain, the owner shape.
     */
    private suspend fun Harness.admit(
        flow: Flow,
        approver: Member,
        admittee: Member,
        stamp: HlcStamp,
        byMaster: Boolean = false,
    ): HttpResponse {
        val delegation = stubEd25519Signature(
            if (byMaster) masterKey else approver.a33,
            MasterDelegationVerifier.pairingResponseMessage(admittee.key, admittee.id, epoch),
        )
        val admission = buildList {
            add(""""masterDelegation":"${b64(delegation)}"""")
            add(""""epoch":"$epoch"""")
            add(""""admittedAtHlc":"${stamp.encode()}"""")
            if (!byMaster) add(""""admissionCertChain":"${b64(encodeAdmissionCertChain(chainOf(approver)))}"""")
        }
        return when (flow) {
            Flow.JOIN -> client.post("/sync/pairing/response") {
                contentType(ContentType.Application.Json)
                header("X-Dev-Owner", ownerId)
                header("X-Dev-Device", approver.id)
                setBody(
                    (
                        listOf(
                            """"pairingSecretHash":"${flow.hash}"""",
                            """"encryptedMasterKey":"${b64(byteArrayOf(5, 6, 7))}"""",
                            """"newDevicePublicKey":"${b64(admittee.key)}"""",
                            """"newDeviceId":"${admittee.id}"""",
                        ) + admission
                        ).joinToString(",", "{", "}"),
                )
            }
            Flow.OFFER -> {
                val hostSignature = stubEd25519Signature(
                    approver.key,
                    MasterDelegationVerifier.offerResponseMessage("approved", flow.hash, publicKeyA, payload),
                )
                client.post("/sync/pairing/offer-response") {
                    contentType(ContentType.Application.Json)
                    setBody(
                        (
                            listOf(
                                """"ownerId":"$ownerId"""",
                                """"responderDeviceId":"${approver.id}"""",
                                """"pairingSecretHash":"${flow.hash}"""",
                                """"status":"approved"""",
                                """"publicKeyA":"${b64(publicKeyA)}"""",
                                """"payload":"${b64(payload)}"""",
                                """"hostSignature":"${b64(hostSignature)}"""",
                                """"offererDeviceId":"${admittee.id}"""",
                                """"offererSigningKey":"${b64(admittee.key)}"""",
                            ) + admission
                            ).joinToString(",", "{", "}"),
                    )
                }
            }
        }
    }

    /** The admittee fetches its response — the moment the relay applies a queued registration. */
    private suspend fun Harness.deliver(flow: Flow): HttpStatusCode {
        val response = when (flow) {
            Flow.JOIN -> client.post("/sync/pairing/response/peek") {
                contentType(ContentType.Application.Json)
                setBody("""{"pairingSecretHash":"${flow.hash}"}""")
            }
            Flow.OFFER -> client.get("/sync/pairing/offer-response?hash=${flow.hash}")
        }
        response.bodyAsBytes()
        return response.status
    }

    /** An A1-signed `/sync/device-access/revoke` of [device] authored at [authoredAt]; true when it applied. */
    private suspend fun Harness.removeByMaster(device: Member, authoredAt: HlcStamp): Boolean {
        val message = DeviceAccessRevocation.message(Authority.MASTER, ownerId, device.id, authoredAt)
        val response = client.post("/sync/device-access/revoke") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"ownerId":"$ownerId","deviceId":"${device.id}","authoredAt":"${authoredAt.encode()}",""" +
                    """"authority":"${Authority.MASTER.wire}","signature":"${b64(stubEd25519Signature(masterKey, message))}"}""",
            )
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return when (val body = response.bodyAsText().filterNot { it.isWhitespace() }) {
            """{"applied":true}""" -> true
            """{"applied":false}""" -> false
            else -> error("unexpected revoke reply: $body")
        }
    }

    private fun Harness.assertRemoved(device: Member) {
        assertNull(devices.getPublicKey(ownerId, device.id), "the device's key must be gone")
        assertTrue(devices.wasRemoved(ownerId, device.id), "the device must be in the removal ledger")
    }

    /** A stamp the relay will not clamp, and a removal authored just before it. */
    private fun refreshAt(author: Member) = HlcStamp(System.currentTimeMillis(), 0L, author.id)

    private fun justBefore(stamp: HlcStamp) = HlcStamp(stamp.physicalTime - 1, 0L, "owner-device")

    // ── The reported defect: a device admits itself, and the removal authored before it is stale ──

    private fun aSelfAdmission_cannotOutrunTheDevicesOwnRemoval(flow: Flow) = runCase {
        val refresh = refreshAt(target)
        admit(flow, approver = target, admittee = target, stamp = refresh).bodyAsBytes()

        assertTrue(
            removeByMaster(target, authoredAt = justBefore(refresh)),
            "a removal authored after the device's real admission must apply, whatever the device queued since",
        )
        assertRemoved(target)
    }

    @Test
    fun aSelfAdmission_onTheJoinRoute_cannotOutrunTheDevicesOwnRemoval() =
        aSelfAdmission_cannotOutrunTheDevicesOwnRemoval(Flow.JOIN)

    @Test
    fun aSelfAdmission_onTheOfferRoute_cannotOutrunTheDevicesOwnRemoval() =
        aSelfAdmission_cannotOutrunTheDevicesOwnRemoval(Flow.OFFER)

    // ── Guard 1: an admission whose new device is its own approver is refused ──

    private fun aSelfAdmission_isRefused_andQueuesNothing(flow: Flow) = runCase {
        val response = admit(flow, approver = target, admittee = target, stamp = refreshAt(target))

        assertEquals(HttpStatusCode.Forbidden, response.status, "a device cannot admit itself")
        assertEquals(HttpStatusCode.NotFound, deliver(flow), "a refused admission queues nothing")
        assertEquals(admittedLongAgo, devices.admittedAt(ownerId, target.id))
    }

    @Test
    fun aSelfAdmission_onTheJoinRoute_isRefused_andQueuesNothing() =
        aSelfAdmission_isRefused_andQueuesNothing(Flow.JOIN)

    @Test
    fun aSelfAdmission_onTheOfferRoute_isRefused_andQueuesNothing() =
        aSelfAdmission_isRefused_andQueuesNothing(Flow.OFFER)

    // ── Guard 2: a queued delegated admission does not order a removal of a registered device ──

    private fun anotherMembersQueuedAdmission_doesNotShieldARegisteredDevice(flow: Flow) = runCase {
        val refresh = refreshAt(accomplice)
        assertEquals(
            HttpStatusCode.OK,
            admit(flow, approver = accomplice, admittee = target, stamp = refresh).status,
            "precondition: re-pairing a current member through another member is accepted",
        )

        assertTrue(removeByMaster(target, authoredAt = justBefore(refresh)))
        assertRemoved(target)
    }

    @Test
    fun anotherMembersQueuedAdmission_onTheJoinRoute_doesNotShieldARegisteredDevice() =
        anotherMembersQueuedAdmission_doesNotShieldARegisteredDevice(Flow.JOIN)

    @Test
    fun anotherMembersQueuedAdmission_onTheOfferRoute_doesNotShieldARegisteredDevice() =
        anotherMembersQueuedAdmission_doesNotShieldARegisteredDevice(Flow.OFFER)

    // ── Guard 3: delivering it leaves the stamp on record where it was ──

    private fun anotherMembersDeliveredAdmission_leavesTheStampOnRecord(flow: Flow) = runCase {
        val refresh = refreshAt(accomplice)
        assertEquals(HttpStatusCode.OK, admit(flow, approver = accomplice, admittee = target, stamp = refresh).status)

        assertEquals(HttpStatusCode.OK, deliver(flow), "the re-paired device still receives its response")
        assertEquals(
            admittedLongAgo,
            devices.admittedAt(ownerId, target.id),
            "a delegated admission must not move the stamp of a device that is already registered",
        )
        assertTrue(devices.getPublicKey(ownerId, target.id).contentEquals(target.key), "and it stays registered")

        assertTrue(removeByMaster(target, authoredAt = justBefore(refresh)))
        assertRemoved(target)
    }

    @Test
    fun anotherMembersDeliveredAdmission_onTheJoinRoute_leavesTheStampOnRecord() =
        anotherMembersDeliveredAdmission_leavesTheStampOnRecord(Flow.JOIN)

    @Test
    fun anotherMembersDeliveredAdmission_onTheOfferRoute_leavesTheStampOnRecord() =
        anotherMembersDeliveredAdmission_leavesTheStampOnRecord(Flow.OFFER)

    // ── What must keep working ──

    /**
     * The case the queued stamp exists for: a device the relay does not hold, admitted by a member,
     * with an older removal still in flight. That removal is stale, and the joiner lands with its stamp.
     */
    private fun aDelegatedAdmissionOfAnUnregisteredDevice_stillOutranksAnOlderRemoval(flow: Flow) = runCase {
        val admitted = refreshAt(accomplice)
        assertEquals(HttpStatusCode.OK, admit(flow, approver = accomplice, admittee = stranger, stamp = admitted).status)

        assertFalse(removeByMaster(stranger, authoredAt = justBefore(admitted)), "authored before the queued admission")
        assertFalse(devices.wasRemoved(ownerId, stranger.id), "a stale removal writes no ledger row")

        assertEquals(HttpStatusCode.OK, deliver(flow))
        assertNotNull(devices.getPublicKey(ownerId, stranger.id))
        assertEquals(admitted, devices.admittedAt(ownerId, stranger.id), "a first registration records its stamp")
    }

    @Test
    fun aDelegatedAdmissionOfAnUnregisteredDevice_onTheJoinRoute_stillOutranksAnOlderRemoval() =
        aDelegatedAdmissionOfAnUnregisteredDevice_stillOutranksAnOlderRemoval(Flow.JOIN)

    @Test
    fun aDelegatedAdmissionOfAnUnregisteredDevice_onTheOfferRoute_stillOutranksAnOlderRemoval() =
        aDelegatedAdmissionOfAnUnregisteredDevice_stillOutranksAnOlderRemoval(Flow.OFFER)

    /** A1 is exempt: per-device revocation is already meaningless against its holder (T-K-04). */
    private fun anA1SignedReAdmission_stillRefreshesARegisteredDevicesStamp(flow: Flow) = runCase {
        val readmitted = refreshAt(accomplice)
        assertEquals(
            HttpStatusCode.OK,
            admit(flow, approver = accomplice, admittee = target, stamp = readmitted, byMaster = true).status,
        )

        assertFalse(removeByMaster(target, authoredAt = justBefore(readmitted)), "queued A1 admission outranks it")
        assertEquals(HttpStatusCode.OK, deliver(flow))
        assertEquals(readmitted, devices.admittedAt(ownerId, target.id), "and its delivery moves the stamp")
        assertFalse(removeByMaster(target, authoredAt = justBefore(readmitted)))
        assertNotNull(devices.getPublicKey(ownerId, target.id))
    }

    @Test
    fun anA1SignedReAdmission_onTheJoinRoute_stillRefreshesARegisteredDevicesStamp() =
        anA1SignedReAdmission_stillRefreshesARegisteredDevicesStamp(Flow.JOIN)

    @Test
    fun anA1SignedReAdmission_onTheOfferRoute_stillRefreshesARegisteredDevicesStamp() =
        anA1SignedReAdmission_stillRefreshesARegisteredDevicesStamp(Flow.OFFER)

    // ── A queued admission that can no longer be delivered orders nothing ──

    /**
     * The approver is removed after queuing: the delivery will be refused, so the queued stamp has
     * nothing left to protect and must not turn the joiner's removal into "superseded".
     */
    private fun aQueuedAdmissionWhoseApproverWasRemoved_noLongerOutranksARemoval(flow: Flow) = runCase {
        val admitted = refreshAt(accomplice)
        assertEquals(HttpStatusCode.OK, admit(flow, approver = accomplice, admittee = stranger, stamp = admitted).status)
        assertTrue(removeByMaster(accomplice, authoredAt = admitted), "precondition: the approver is removed")

        assertTrue(removeByMaster(stranger, authoredAt = justBefore(admitted)))
        assertTrue(devices.wasRemoved(ownerId, stranger.id))
        assertEquals(HttpStatusCode.Forbidden, deliver(flow))
        assertNull(devices.getPublicKey(ownerId, stranger.id))
    }

    @Test
    fun aQueuedAdmissionWhoseApproverWasRemoved_onTheJoinRoute_noLongerOutranksARemoval() =
        aQueuedAdmissionWhoseApproverWasRemoved_noLongerOutranksARemoval(Flow.JOIN)

    @Test
    fun aQueuedAdmissionWhoseApproverWasRemoved_onTheOfferRoute_noLongerOutranksARemoval() =
        aQueuedAdmissionWhoseApproverWasRemoved_noLongerOutranksARemoval(Flow.OFFER)

    /**
     * The other delivery-time refusal: the queued device itself is in the removal ledger. An older
     * copy of its removal arriving afterwards (another device's outbox) is then not "superseded".
     */
    private fun aQueuedAdmissionOfARemovedDevice_noLongerOutranksARemoval(flow: Flow) = runCase {
        val admitted = refreshAt(accomplice)
        assertEquals(HttpStatusCode.OK, admit(flow, approver = accomplice, admittee = stranger, stamp = admitted).status)
        assertTrue(removeByMaster(stranger, authoredAt = admitted), "precondition: a removal at the stamp applies")

        assertTrue(removeByMaster(stranger, authoredAt = justBefore(admitted)))
        assertEquals(HttpStatusCode.Forbidden, deliver(flow))
    }

    @Test
    fun aQueuedAdmissionOfARemovedDevice_onTheJoinRoute_noLongerOutranksARemoval() =
        aQueuedAdmissionOfARemovedDevice_noLongerOutranksARemoval(Flow.JOIN)

    @Test
    fun aQueuedAdmissionOfARemovedDevice_onTheOfferRoute_noLongerOutranksARemoval() =
        aQueuedAdmissionOfARemovedDevice_noLongerOutranksARemoval(Flow.OFFER)
}
