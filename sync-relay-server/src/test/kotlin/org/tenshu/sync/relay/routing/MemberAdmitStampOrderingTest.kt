package org.tenshu.sync.relay.routing

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.Base64
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.core.common.util.HlcStamp
import org.tenshu.core.security.stubEd25519Signature
import org.tenshu.sync.common.DeviceAccessRevocation
import org.tenshu.sync.common.DeviceAccessRevocation.Authority
import org.tenshu.sync.common.MemberDeviceBinding
import org.tenshu.sync.common.MembershipCapability
import org.tenshu.sync.common.MembershipRevocation
import org.tenshu.sync.common.deviceIdForPublicKey
import org.tenshu.sync.relay.auth.KnownDevicesStore
import org.tenshu.sync.relay.mailbox.MembershipStore
import org.tenshu.sync.relay.mailbox.RealmStore
import org.tenshu.sync.relay.testModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What removes a shared-realm member, and what a member's admission stamp can and cannot do about it
 * (threat model T-K-02 *Amended 2026-11-25*; `sync-entity-identity.md` §5b R1/R3).
 *
 * The pairing routes freeze a registered device's stamp against delegated admissions, because there a
 * removal is final and the stamp was a way to outrun it (`DelegatedAdmissionStampRefreshTest`).
 * ⚠⚠ `POST /sync/realm-member/admit` deliberately does **not**, and these three tests are the reason:
 *  1. a member's re-admission does refresh its stamp, so an older removal of that one device is stale;
 *  2. but an **applied** removal of that device does not keep it out either — the member re-posts the
 *     same capability and binding and is registered again. A per-device removal is not a boundary on
 *     this route, so there is nothing for a frozen stamp to protect;
 *  3. the boundary is the master-signed `/sync/realm-member/revoke`, which compares no stamp.
 *
 * ⚠ If a per-device removal of a member device is ever meant to hold (the removal ledger fencing this
 * route), tests 1 and 2 must change together — fencing without freezing the stamp would reopen the
 * pairing routes' defect here.
 *
 * Stub Ed25519: a key's public half equals its private half.
 */
class MemberAdmitStampOrderingTest {

    private val masterKey = "shared-realm-master-key".encodeToByteArray().copyOf(32)
    private val realmId = ownerIdForMasterPublicKey(masterKey)
    private val memberAuthority = "bob-member-authority".encodeToByteArray().copyOf(32)
    private val perRealmDeviceKey = "bob-realm-device-pubkey".encodeToByteArray().copyOf(32)
    private val memberDeviceId = deviceIdForPublicKey(perRealmDeviceKey)

    private val admittedLongAgo = HlcStamp(1_000L, 0L, memberDeviceId)

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private class Harness(val devices: KnownDevicesStore, val client: HttpClient)

    private fun runCase(block: suspend Harness.() -> Unit) = testApplication {
        val devices = KnownDevicesStore()
        val realms = RealmStore().apply {
            createIfAbsent(RealmStore.RealmRecord(ownerId = realmId, masterPublicKey = masterKey, createdAt = 0L))
        }
        application { testModule(knownDevices = devices, realmStore = realms, membershipStore = MembershipStore()) }
        Harness(devices, client).block()
    }

    /** The member's one capability + binding, posted with [stamp] — the body a re-admit repeats. */
    private suspend fun Harness.admit(stamp: HlcStamp): HttpStatusCode {
        val capability = stubEd25519Signature(
            masterKey,
            MembershipCapability.message(realmId, memberAuthority, epoch = 0L, issuedAt = 1_000L),
        )
        val binding = stubEd25519Signature(
            memberAuthority,
            MemberDeviceBinding.message(realmId, memberDeviceId, perRealmDeviceKey, boundAt = 2_000L),
        )
        val response = client.post("/sync/realm-member/admit") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"realmId":"$realmId",""" +
                    """"capability":{"memberAuthorityPublicKey":"${b64(memberAuthority)}","epoch":0,"issuedAt":1000,"signature":"${b64(capability)}"},""" +
                    """"deviceBinding":{"deviceId":"$memberDeviceId","perRealmDevicePublicKey":"${b64(perRealmDeviceKey)}","boundAt":2000,"signature":"${b64(binding)}"},""" +
                    """"admittedAtHlc":"${stamp.encode()}"}""",
            )
        }
        response.bodyAsText()
        return response.status
    }

    /** The owner's A1-signed removal of the member's one device; true when it applied. */
    private suspend fun Harness.removeDeviceByMaster(authoredAt: HlcStamp): Boolean {
        val message = DeviceAccessRevocation.message(Authority.MASTER, realmId, memberDeviceId, authoredAt)
        val response = client.post("/sync/device-access/revoke") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"ownerId":"$realmId","deviceId":"$memberDeviceId","authoredAt":"${authoredAt.encode()}",""" +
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

    /** The owner's revocation of the member **authority** — what member removal actually is. */
    private suspend fun Harness.revokeMember(): HttpStatusCode {
        val signature = stubEd25519Signature(
            masterKey,
            MembershipRevocation.message(realmId, memberAuthority, epoch = 1L, revokedAt = 3_000L),
        )
        val response = client.post("/sync/realm-member/revoke") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(memberAuthority)}",""" +
                    """"epoch":1,"revokedAt":3000,"signature":"${b64(signature)}"}""",
            )
        }
        response.bodyAsText()
        return response.status
    }

    private fun refreshNow() = HlcStamp(System.currentTimeMillis(), 0L, memberDeviceId)

    private fun justBefore(stamp: HlcStamp) = HlcStamp(stamp.physicalTime - 1, 0L, "owner-device")

    /** §5b R3 on a re-admission: it is ordered like a first one, so a removal authored before it is stale. */
    @Test
    fun aMembersReAdmission_refreshesItsStamp_soAnOlderRemovalOfThatDeviceIsStale() = runCase {
        assertEquals(HttpStatusCode.OK, admit(admittedLongAgo))
        val readmitted = refreshNow()
        assertEquals(HttpStatusCode.OK, admit(readmitted))
        assertEquals(readmitted, devices.admittedAt(realmId, memberDeviceId))

        assertFalse(removeDeviceByMaster(justBefore(readmitted)))
        assertNotNull(devices.getPublicKey(realmId, memberDeviceId))
        assertFalse(devices.wasRemoved(realmId, memberDeviceId), "a stale removal writes no ledger row")
    }

    /**
     * Why test 1 is not an evasion: the removal applies here, ledger row and all, and the device is
     * back with one more post. The admit body is a pair of signed documents the device already holds.
     */
    @Test
    fun anAppliedRemovalOfAMemberDevice_doesNotFenceItsReAdmission() = runCase {
        assertEquals(HttpStatusCode.OK, admit(admittedLongAgo))
        assertTrue(removeDeviceByMaster(refreshNow()))
        assertNull(devices.getPublicKey(realmId, memberDeviceId))
        assertTrue(devices.wasRemoved(realmId, memberDeviceId))

        assertEquals(HttpStatusCode.OK, admit(refreshNow()), "a member's admission must stay re-mintable")
        assertNotNull(devices.getPublicKey(realmId, memberDeviceId))
    }

    /** The boundary. Authored long before the stamp it meets (`revokedAt` 3000), and it still evicts. */
    @Test
    fun aFreshStamp_doesNotShieldAMemberFromRevocation() = runCase {
        assertEquals(HttpStatusCode.OK, admit(admittedLongAgo))
        assertEquals(HttpStatusCode.OK, admit(refreshNow()))

        assertEquals(HttpStatusCode.NoContent, revokeMember())
        assertNull(devices.getPublicKey(realmId, memberDeviceId), "a member revocation compares no stamp")
        assertEquals(HttpStatusCode.Forbidden, admit(refreshNow()), "and the revoked authority cannot re-admit")
        assertNull(devices.getPublicKey(realmId, memberDeviceId))
    }
}
