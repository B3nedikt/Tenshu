package org.tenshu.sync.relay.routing

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tenshu.core.common.RELAY_PROTOCOL_VERSION
import org.tenshu.core.common.entitlement.StorageTiers
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.core.security.stubEd25519Signature
import org.tenshu.identity.EntitlementSignature
import org.tenshu.sync.common.MemberDeviceBinding
import org.tenshu.sync.common.MembershipCapability
import org.tenshu.sync.common.MembershipRevocation
import org.tenshu.sync.common.RealmDeletion
import org.tenshu.sync.common.RealmDeletionCancel
import org.tenshu.sync.relay.RealmEnds
import org.tenshu.sync.relay.RelayConfig
import org.tenshu.sync.relay.auth.KnownDevicesStore
import org.tenshu.sync.relay.auth.MasterDelegationVerifier
import org.tenshu.sync.relay.mailbox.ContentBlobRegistry
import org.tenshu.sync.relay.mailbox.ContentBlobStore
import org.tenshu.sync.relay.mailbox.MembershipStore
import org.tenshu.sync.relay.mailbox.RealmEndRegistry
import org.tenshu.sync.relay.mailbox.RealmEndStore
import org.tenshu.sync.relay.mailbox.RealmStore
import org.tenshu.sync.relay.testModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * *Stop sharing* at the relay (`shared-realm-lifecycle.md` §6.2, threat model T-GR-07): `POST /sync/realm/delete`, its
 * cancel, the write and admission refusals of a stopped share, the hold, and what `standing` serves afterwards.
 * Stub crypto as in [MembershipGrantRoutingTest] (pub == priv; `stubEd25519Signature`).
 */
class RealmEndRoutingTest {

    private val masterKey = "stop-realm-master-key".encodeToByteArray().copyOf(32)
    private val firstDevicePublicKey = "stop-owner-device".encodeToByteArray().copyOf(32)
    private val firstDeviceId = org.tenshu.sync.common.deviceIdForPublicKey(firstDevicePublicKey)
    private val realmId = ownerIdForMasterPublicKey(masterKey)
    private val memberAuthority = "stop-member-authority".encodeToByteArray().copyOf(32)
    private val memberDeviceKey = "stop-member-device".encodeToByteArray().copyOf(32)
    private val memberDeviceId = org.tenshu.sync.common.deviceIdForPublicKey(memberDeviceKey)
    private val laterAuthority = "stop-later-authority".encodeToByteArray().copyOf(32)
    private val laterDeviceKey = "stop-later-device".encodeToByteArray().copyOf(32)
    private val laterDeviceId = org.tenshu.sync.common.deviceIdForPublicKey(laterDeviceKey)
    private val issuerKey = "stop-commerce-issuer-key".encodeToByteArray().copyOf(32)
    private val strangerKey = "stop-stranger-key".encodeToByteArray().copyOf(32)

    private var now = 1_000_000L
    private val hold = 60_000L

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private class Relay(val records: RealmEndStore, val devices: KnownDevicesStore, val realms: RealmStore) {
        lateinit var ends: RealmEnds
        val witnesses = org.tenshu.sync.relay.mailbox.AccountWitnessStore()
    }

    private fun ApplicationTestBuilder.relay(
        issuer: Boolean = false,
        membership: org.tenshu.sync.relay.mailbox.MembershipRegistry = MembershipStore(),
        content: ContentBlobRegistry = ContentBlobStore(),
    ): Relay {
        val relay = Relay(RealmEndStore(), KnownDevicesStore(), RealmStore())
        application {
            testModule(
                config = RelayConfig(
                    devMode = true, bindHost = "127.0.0.1", port = 8080, realmStopHoldMs = hold,
                    entitlementIssuerPublicKeyB64 = if (issuer) b64(issuerKey) else null,
                ),
                knownDevices = relay.devices,
                realmStore = relay.realms,
                membershipStore = membership,
                contentBlobStore = content,
                realmEndStore = relay.records,
                realmEndClock = { now },
                realmEndsReady = { relay.ends = it },
                accountWitnessStore = relay.witnesses,
            )
        }
        return relay
    }

    private suspend fun ApplicationTestBuilder.bootstrap() {
        val signature = stubEd25519Signature(
            masterKey,
            MasterDelegationVerifier.realmBootstrapMessage(realmId, masterKey, firstDevicePublicKey, firstDeviceId),
        )
        client.post("/sync/realm") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"relayProtocolVersion":"$RELAY_PROTOCOL_VERSION","ownerId":"$realmId",
                "masterPublicKey":"${b64(masterKey)}","firstDevicePublicKey":"${b64(firstDevicePublicKey)}",
                "firstDeviceId":"$firstDeviceId","masterSelfSignature":"${b64(signature)}"}""",
            )
        }.bodyAsText()
    }

    private suspend fun ApplicationTestBuilder.admit(
        authority: ByteArray = memberAuthority,
        deviceKey: ByteArray = memberDeviceKey,
        issuedAt: Long = 1_000L,
    ): HttpResponse {
        val deviceId = org.tenshu.sync.common.deviceIdForPublicKey(deviceKey)
        val capSig = stubEd25519Signature(masterKey, MembershipCapability.message(realmId, authority, 0L, issuedAt))
        val bindSig = stubEd25519Signature(authority, MemberDeviceBinding.message(realmId, deviceId, deviceKey, 2_000L))
        return client.post("/sync/realm-member/admit") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"realmId":"$realmId","capability":{"memberAuthorityPublicKey":"${b64(authority)}","epoch":0,
                "issuedAt":$issuedAt,"signature":"${b64(capSig)}"},"deviceBinding":{"deviceId":"$deviceId",
                "perRealmDevicePublicKey":"${b64(deviceKey)}","boundAt":2000,"signature":"${b64(bindSig)}"}}""",
            )
        }
    }

    private fun shareRecord(validUntil: Long = 5L, signer: ByteArray = issuerKey, ownerId: String = realmId): String {
        val productId = StorageTiers.sharedRealmAllowance(256L * 1024 * 1024)
        val sig = stubEd25519Signature(signer, EntitlementSignature.message(ownerId, "tenshu.commerce", productId, 1L, validUntil))
        return """{"ownerId":"$ownerId","publisherId":"tenshu.commerce","productId":"$productId","validFrom":1,
            "validUntil":$validUntil,"sig":"${b64(sig)}"}"""
    }

    private suspend fun ApplicationTestBuilder.stop(
        deletedAt: Long = 5_000L,
        signer: ByteArray = masterKey,
        shareRecord: String? = null,
    ): HttpResponse {
        val sig = stubEd25519Signature(signer, RealmDeletion.message(realmId, deletedAt))
        return client.post("/sync/realm/delete") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"realmId":"$realmId","deletedAt":$deletedAt,"signature":"${b64(sig)}"""" +
                    (shareRecord?.let { ""","shareRecord":$it""" } ?: "") + "}",
            )
        }
    }

    private suspend fun ApplicationTestBuilder.cancel(deletedAt: Long = 5_000L, signer: ByteArray = masterKey): HttpResponse {
        val sig = stubEd25519Signature(signer, RealmDeletionCancel.message(realmId, deletedAt))
        return client.post("/sync/realm/delete/cancel") {
            contentType(ContentType.Application.Json)
            setBody("""{"realmId":"$realmId","deletedAt":$deletedAt,"signature":"${b64(sig)}"}""")
        }
    }

    private suspend fun ApplicationTestBuilder.probe(): HttpResponse =
        client.post("/sync/push/probe") {
            header("X-Dev-Owner", realmId)
            header("X-Dev-Device", firstDeviceId)
        }

    private suspend fun ApplicationTestBuilder.standing(body: String): JsonObject {
        val response = client.post("/sync/realm-member/standing") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private fun JsonObject.absent(key: String) = this[key] == null || this[key] is JsonNull

    private suspend fun json(response: HttpResponse) = Json.parseToJsonElement(response.bodyAsText()).jsonObject

    // ---- the stop itself ---------------------------------------------------------------------------------

    @Test
    fun aStopOfAShareWithMembers_holds_andEndsEveryMembersAccessAtOnce() = testApplication {
        val relay = relay()
        bootstrap()
        assertEquals(HttpStatusCode.OK, admit().status)
        assertNotNull(relay.devices.getPublicKey(realmId, memberDeviceId))

        val response = stop()

        assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
        val body = json(response)
        assertEquals("holding", body["state"]!!.jsonPrimitive.content)
        assertEquals(5_000L, body["deletedAt"]!!.jsonPrimitive.long)
        assertEquals(now + hold, body["erasesAt"]!!.jsonPrimitive.long)
        assertNull(relay.devices.getPublicKey(realmId, memberDeviceId), "the member device is purged at once")
        assertNotNull(relay.devices.getPublicKey(realmId, firstDeviceId), "the owner's device stays through the hold")
    }

    /**
     * ⚠⚠ From the Codex review: a member's app ends only on a deletion newer than its own capability, and the signing
     * owner device may have a clock behind, or not yet have synced the grant. The relay saw the capability at admission,
     * so it refuses a stop that is not newer and names the floor to sign past.
     */
    @Test
    fun aStopNoNewerThanAnAdmittedCapability_isStale_andNamesTheFloor() = testApplication {
        val relay = relay()
        bootstrap()
        assertEquals(HttpStatusCode.OK, admit(issuedAt = 7_000L).status)

        val stale = stop(deletedAt = 7_000L)

        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals("stale_stop", json(stale)["error"]!!.jsonPrimitive.content)
        assertEquals(7_000L, json(stale)["floor"]!!.jsonPrimitive.long)
        assertNull(relay.records.get(realmId), "nothing held")
        assertNotNull(relay.devices.getPublicKey(realmId, memberDeviceId), "nobody purged")

        assertEquals(HttpStatusCode.Accepted, stop(deletedAt = 7_001L).status)
    }

    /**
     * ⚠⚠ Codex: an admission an older relay image made (before migration v3, or during a rollback) has no capability on
     * record. It must not mean "no floor": a stop older than that member's capability would hold, and the member would
     * ignore it. It counts as issued at the relay's clock, pinned at the first stop that reads it, so a re-signed stop
     * past it is accepted.
     */
    @Test
    fun anAdmissionWithNoCapabilityOnRecord_floorsAStopAtTheRelaysClock() = testApplication {
        val inner = MembershipStore()
        val olderImage = object : org.tenshu.sync.relay.mailbox.MembershipRegistry by inner {
            override fun recordAdmittedCapability(realmId: String, memberAuthorityPublicKey: ByteArray, issuedAt: Long) = Unit
        }
        val relay = relay(membership = olderImage)
        bootstrap()
        assertEquals(HttpStatusCode.OK, admit(issuedAt = 7_000L).status)

        val stale = stop(deletedAt = 7_001L)

        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals(now, json(stale)["floor"]!!.jsonPrimitive.long, "an unknown capability counts as issued now")
        assertNull(relay.records.get(realmId), "nothing held")
        now += 10_000L
        assertEquals(HttpStatusCode.Accepted, stop(deletedAt = now - 10_000L + 1).status, "the pinned floor did not move")
    }

    /**
     * ⚠⚠ Codex: a stop landing inside `/admit`, after its first check and before the device is registered, purges the
     * devices it can see, not this one. The admission checks again once the device is registered and undoes it.
     */
    @Test
    fun aStopLandingInsideAnAdmission_stillKeepsTheNewDeviceOut() = testApplication {
        var stopInside: () -> Unit = {}
        val inner = MembershipStore()
        val membership = object : org.tenshu.sync.relay.mailbox.MembershipRegistry by inner {
            override fun recordAdmission(realmId: String, memberAuthorityPublicKey: ByteArray, deviceId: String) {
                inner.recordAdmission(realmId, memberAuthorityPublicKey, deviceId)
                stopInside()
            }
        }
        val relay = relay(membership = membership)
        bootstrap()
        stopInside = {
            stopInside = {}
            // Mid-admission the row has no capability on record yet, so its floor is the relay's clock: sign past it.
            val at = now + 1
            val deletion = RealmDeletion(realmId, at, stubEd25519Signature(masterKey, RealmDeletion.message(realmId, at)))
            check(relay.ends.stop(deletion, shareRecord = null) is RealmEnds.StopOutcome.Holding)
        }

        val response = admit()

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertNotNull(relay.records.get(realmId), "the stop held")
        assertNull(relay.devices.getPublicKey(realmId, memberDeviceId), "the device admitted mid-stop is gone")
    }

    /**
     * ⚠⚠ Codex: an admission that records its capability just after a stop read the floor, and passes its hold check just
     * before the stop records the hold, would leave a hold older than a capability in effect, which that member ignores.
     * The two are serialised per realm: the admission waits until the stop is recorded, then sees the hold.
     *
     * The stop is paused right after its floor read until the racing `/admit` either finished or parked on the lock, a
     * happens-before taken from the threads, not from elapsed time.
     */
    @Test
    fun anAdmissionRacingAStop_eitherRaisesItsFloorOrIsRefused() = testApplication {
        val admitResponse = java.util.concurrent.atomic.AtomicReference<HttpStatusCode?>(null)
        var raceOnFloorRead = false
        val inner = MembershipStore()
        val builder = this
        lateinit var relay: Relay
        val membership = object : org.tenshu.sync.relay.mailbox.MembershipRegistry by inner {
            override fun newestAdmittedCapability(realmId: String, unknownAt: Long): Long? {
                val floor = inner.newestAdmittedCapability(realmId, unknownAt)
                if (!raceOnFloorRead) return floor
                raceOnFloorRead = false
                kotlin.concurrent.thread {
                    admitResponse.set(
                        kotlinx.coroutines.runBlocking {
                            builder.admit(authority = laterAuthority, deviceKey = laterDeviceKey, issuedAt = 9_000L).status
                        },
                    )
                }
                // Until the admission finished, or parked on the lock this stop holds.
                while (admitResponse.get() == null && !relay.ends.hasWaiterFor(realmId)) Thread.onSpinWait()
                return floor
            }
        }
        relay = relay(membership = membership)
        bootstrap()
        assertEquals(HttpStatusCode.OK, admit().status)
        raceOnFloorRead = true

        var outcome: RealmEnds.StopOutcome? = null
        val stopper = kotlin.concurrent.thread {
            val deletion = RealmDeletion(realmId, 5_000L, stubEd25519Signature(masterKey, RealmDeletion.message(realmId, 5_000L)))
            outcome = relay.ends.stop(deletion, shareRecord = null)
        }
        // Off the test's own thread: the parked admission finishes on it once the stop lets go.
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            stopper.join()
            while (admitResponse.get() == null) Thread.onSpinWait()
        }

        assertTrue(outcome is RealmEnds.StopOutcome.Holding, "the stop held: $outcome")
        assertEquals(HttpStatusCode.Forbidden, admitResponse.get(), "the admission waited for the stop and saw its hold")
        assertNull(relay.devices.getPublicKey(realmId, laterDeviceId), "and its device is not in")
    }

    /**
     * ⚠⚠ Codex: a relay that crashed after recording the hold and before purging every member device must finish the
     * purge when the stop is posted again (by the owner, or by commerce's release sweep).
     */
    @Test
    fun rePostingAHeldStop_finishesAnInterruptedPurge() = testApplication {
        val relay = relay()
        bootstrap()
        assertEquals(HttpStatusCode.OK, admit().status)
        // The state a crash between recording the hold and purging leaves behind.
        relay.records.put(
            org.tenshu.sync.relay.mailbox.RealmEndRegistry.Record(
                realmId = realmId,
                masterPublicKey = masterKey,
                deletedAt = 5_000L,
                signature = stubEd25519Signature(masterKey, RealmDeletion.message(realmId, 5_000L)),
                erasesAt = now + hold,
                state = org.tenshu.sync.relay.mailbox.RealmEndRegistry.State.HOLDING,
                cancelledThrough = null,
                erasedAt = null,
            ),
        )
        assertNotNull(relay.devices.getPublicKey(realmId, memberDeviceId), "the member device survived the crash")

        assertEquals(HttpStatusCode.Accepted, stop().status)

        assertNull(relay.devices.getPublicKey(realmId, memberDeviceId), "the re-post finished the purge")
    }

    @Test
    fun aForgedDeletion_isRefused_andStopsNothing() = testApplication {
        val relay = relay()
        bootstrap()
        admit()

        val response = stop(signer = strangerKey)

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertNull(relay.records.get(realmId))
        assertNotNull(relay.devices.getPublicKey(realmId, memberDeviceId))
        assertEquals(HttpStatusCode.NoContent, probe().status)
    }

    /** ⚠⚠ The share-evidence rule: a personal realm has a master key too, and must not be erasable by one signature. */
    @Test
    fun aGenuineSignatureOnARealmThatWasNeverShared_isNotAShare() = testApplication {
        val relay = relay(issuer = true)
        bootstrap()

        val response = stop()

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertEquals("not_a_share", json(response)["error"]!!.jsonPrimitive.content)
        assertNull(relay.records.get(realmId))
    }

    /**
     * ⚠⚠ Independent review, 2026-11-25: a phrase thief holds a personal realm's master, so can mint member history (a
     * revocation needs only that signature) and then stop the realm. On a relay that trusts a commerce issuer, member
     * history is no evidence at all.
     */
    @Test
    fun memberHistoryTheMasterMinted_isNoEvidence_onARelayThatTrustsAnIssuer() = testApplication {
        val relay = relay(issuer = true)
        bootstrap()
        val revokeSig = stubEd25519Signature(masterKey, MembershipRevocation.message(realmId, laterAuthority, 0L, 3_000L))
        client.post("/sync/realm-member/revoke") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(laterAuthority)}","epoch":0,
                "revokedAt":3000,"signature":"${b64(revokeSig)}"}""",
            )
        }

        val response = stop()

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertEquals("not_a_share", json(response)["error"]!!.jsonPrimitive.content)
        assertNull(relay.records.get(realmId))
        assertEquals(HttpStatusCode.NoContent, probe().status, "the realm still takes writes")
    }

    /** ⚠⚠ A realm an account's bearer token was presented for is personal: no stop, whatever evidence it carries. */
    @Test
    fun aPersonalRealm_isNeverStopped_evenWithAShareRecord() = testApplication {
        val relay = relay(issuer = true)
        bootstrap()
        relay.witnesses.record(realmId, "witness-of-an-account", firstDeviceId)

        val response = stop(shareRecord = shareRecord(validUntil = 5L))

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertEquals("personal_realm", json(response)["error"]!!.jsonPrimitive.content)
        assertNull(relay.records.get(realmId))
    }

    /**
     * ⚠⚠ The flip side of [aPersonalRealm_isNeverStopped_evenWithAShareRecord]: a genuine share must never carry a
     * witness, or its owner could not stop it. A share owner's device presents its **personal** account token for its
     * personal realm, and may present it on a write into the share too; a token is witnessed only for the realm it
     * names, so the share stays unwitnessed and its stop still works.
     */
    @Test
    fun aShareOwnersPersonalToken_neverWitnessesTheShare_whichStillStops() = testApplication {
        val relay = relay(issuer = true)
        bootstrap()
        val recorder = org.tenshu.sync.relay.auth.AccountWitnessRecorder(relay.witnesses) { _, _ -> true }
        val nowSec = System.currentTimeMillis() / 1000
        val personalToken = org.tenshu.core.common.security.EntitlementTokenClaims(
            ownerId = "personal-realm-of-the-owner",
            tier = "tenshu.drive.free",
            quotaBytes = 1_000,
            issuedAtSec = nowSec - 5,
            expiresAtSec = nowSec + 3_600,
            accountWitness = "witness-of-the-owners-account",
        )
        recorder.observe("personal-realm-of-the-owner", "owner-phone", personalToken)
        recorder.observe(realmId, firstDeviceId, personalToken)

        assertTrue(relay.witnesses.hasAnyWitness("personal-realm-of-the-owner"))
        assertFalse(relay.witnesses.hasAnyWitness(realmId), "the share carries no witness")
        assertEquals(HttpStatusCode.Accepted, stop(shareRecord = shareRecord(validUntil = 5L)).status)
    }

    @Test
    fun aCommerceSharedFolderRecord_isShareEvidence_evenExpired() = testApplication {
        relay(issuer = true)
        bootstrap()

        // validUntil = 5 ms after the epoch: long expired.
        val response = stop(shareRecord = shareRecord(validUntil = 5L))

        assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
    }

    @Test
    fun aShareRecordNotSignedByTheIssuer_orNamingAnotherRealm_isNoEvidence() = testApplication {
        relay(issuer = true)
        bootstrap()

        assertEquals(HttpStatusCode.Forbidden, stop(shareRecord = shareRecord(signer = strangerKey)).status)
        assertEquals(HttpStatusCode.Forbidden, stop(shareRecord = shareRecord(ownerId = "another-realm")).status)
    }

    @Test
    fun withNoIssuerKeyConfigured_aShareRecordCountsForNothing() = testApplication {
        relay(issuer = false)
        bootstrap()

        assertEquals(HttpStatusCode.Forbidden, stop(shareRecord = shareRecord()).status)
    }

    @Test
    fun anUnknownRealm_isNotFound() = testApplication {
        relay()
        assertEquals(HttpStatusCode.NotFound, stop().status)
    }

    @Test
    fun rePostingDuringTheHold_changesNothing() = testApplication {
        val relay = relay()
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)
        val first = relay.records.get(realmId)!!
        now += 10_000L

        val again = stop(deletedAt = 5_000L)
        val newer = stop(deletedAt = 6_000L)

        assertEquals(HttpStatusCode.Accepted, again.status)
        assertEquals(HttpStatusCode.Accepted, newer.status)
        assertEquals(first, relay.records.get(realmId))
        assertEquals(first.erasesAt, json(newer)["erasesAt"]!!.jsonPrimitive.long)
    }

    // ---- refusals during the hold ------------------------------------------------------------------------

    @Test
    fun duringTheHold_anOwnerDevicesWriteIs402RealmStopped() = testApplication {
        relay()
        bootstrap()
        admit()
        assertEquals(HttpStatusCode.NoContent, probe().status)

        stop()
        val refused = probe()

        assertEquals(HttpStatusCode.PaymentRequired, refused.status)
        assertEquals("realm_stopped", json(refused)["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun duringTheHold_aTombstoneIs402RealmStopped() = testApplication {
        relay()
        bootstrap()
        admit()
        stop()

        val refused = client.post("/sync/push-tombstone") { header("X-Dev-Owner", realmId) }

        assertEquals(HttpStatusCode.PaymentRequired, refused.status)
        assertTrue(refused.bodyAsText().contains("realm_stopped"))
    }

    @Test
    fun duringTheHold_noMemberIsAdmitted() = testApplication {
        val relay = relay()
        bootstrap()
        admit()
        stop()

        val readmit = admit()
        val newcomer = admit(authority = laterAuthority, deviceKey = laterDeviceKey, issuedAt = 9_000L)

        assertEquals(HttpStatusCode.Forbidden, readmit.status)
        assertEquals(HttpStatusCode.Forbidden, newcomer.status)
        assertNull(relay.devices.getPublicKey(realmId, memberDeviceId))
        assertNull(relay.devices.getPublicKey(realmId, laterDeviceId))
    }

    // ---- cancel --------------------------------------------------------------------------------------------

    @Test
    fun aCancel_liftsTheHold_andTheShareTakesWritesAgain() = testApplication {
        val relay = relay()
        bootstrap()
        admit()
        stop()

        val response = cancel()

        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertTrue(json(response)["cancelledNow"]!!.jsonPrimitive.boolean, "this request lifted the hold")
        assertEquals(RealmEndRegistry.State.CANCELLED, relay.records.get(realmId)!!.state)
        assertEquals(HttpStatusCode.NoContent, probe().status)
        now += hold * 2
        assertEquals(0, relay.ends.sweep(), "a cancelled stop is never erased")
        assertNotNull(relay.realms.get(realmId))
        val again = cancel()
        assertEquals(HttpStatusCode.OK, again.status, "idempotent")
        // ⚠⚠ Finding 2: only the device whose cancel lifted the hold restores; a repeat, its own or another owner
        // device's, is told an earlier request did.
        assertFalse(json(again)["cancelledNow"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun aForgedCancel_isRefused_andTheHoldStands() = testApplication {
        val relay = relay()
        bootstrap()
        admit()
        stop()

        assertEquals(HttpStatusCode.Unauthorized, cancel(signer = strangerKey).status)
        assertEquals(RealmEndRegistry.State.HOLDING, relay.records.get(realmId)!!.state)
    }

    /** ⚠⚠ The deletion is what `standing` serves; re-posting it must never undo the cancel. */
    @Test
    fun afterACancel_rePostingTheOldDeletion_isRefused() = testApplication {
        val relay = relay()
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)
        cancel(deletedAt = 5_000L)

        val replay = stop(deletedAt = 5_000L)
        val older = stop(deletedAt = 4_000L)

        assertEquals(HttpStatusCode.Conflict, replay.status)
        assertEquals("cancelled", json(replay)["error"]!!.jsonPrimitive.content)
        assertEquals(5_000L, json(replay)["cancelledThrough"]!!.jsonPrimitive.long)
        assertEquals(HttpStatusCode.Conflict, older.status)
        assertEquals(RealmEndRegistry.State.CANCELLED, relay.records.get(realmId)!!.state)
        assertEquals(HttpStatusCode.NoContent, probe().status)
    }

    @Test
    fun aCancelNamingAnotherStop_isRefused() = testApplication {
        relay()
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)

        val response = cancel(deletedAt = 4_000L)

        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals(HttpStatusCode.PaymentRequired, probe().status)
    }

    @Test
    fun aCancelWithNoStop_isNotFound() = testApplication {
        relay()
        bootstrap()
        assertEquals(HttpStatusCode.NotFound, cancel().status)
    }

    @Test
    fun aNewerDeletionAfterACancel_startsANewHold() = testApplication {
        val relay = relay()
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)
        cancel(deletedAt = 5_000L)
        now += 1_000L

        val response = stop(deletedAt = 7_000L)

        assertEquals(HttpStatusCode.Accepted, response.status)
        val record = relay.records.get(realmId)!!
        assertEquals(RealmEndRegistry.State.HOLDING, record.state)
        assertEquals(7_000L, record.deletedAt)
        assertEquals(now + hold, record.erasesAt)
        assertEquals(5_000L, record.cancelledThrough, "the cancelled one stays refused")
    }

    /** §6.2: previous members stay out after a cancel; each must be invited again. */
    @Test
    fun afterACancel_aCapabilityIssuedBeforeTheStopIsRefused_andALaterOneAdmitted() = testApplication {
        val relay = relay()
        bootstrap()
        admit(issuedAt = 1_000L)
        stop(deletedAt = 5_000L)
        cancel(deletedAt = 5_000L)

        val previous = admit(issuedAt = 1_000L)
        val atTheStop = admit(authority = laterAuthority, deviceKey = laterDeviceKey, issuedAt = 5_000L)
        assertEquals(HttpStatusCode.Forbidden, previous.status)
        assertEquals(HttpStatusCode.Forbidden, atTheStop.status)

        val invitedAgain = admit(authority = laterAuthority, deviceKey = laterDeviceKey, issuedAt = 5_001L)
        assertEquals(HttpStatusCode.OK, invitedAgain.status, invitedAgain.bodyAsText())
        assertNotNull(relay.devices.getPublicKey(realmId, laterDeviceId))
    }

    // ---- the hold, and after it -----------------------------------------------------------------------------

    /**
     * ⚠⚠ Deleting a share's bytes takes as long as the blob store does, and a cancel takes the same lock on a thread that
     * answers requests, before it checks any signature. One that arrives meanwhile is told the realm is gone.
     */
    @Test
    fun aCancelWhileTheBytesAreDeleted_isAnsweredAtOnce_thatTheRealmIsErased() = testApplication {
        lateinit var ends: RealmEnds
        var answer: RealmEnds.CancelOutcome? = null
        val answered = java.util.concurrent.CountDownLatch(1)
        var inTime = false
        val content = ContentBlobStore()
        val relay = relay(
            content = object : ContentBlobRegistry by content {
                override fun eraseOwnerBytes(ownerId: String): ContentBlobRegistry.ReclaimResult {
                    val signature = stubEd25519Signature(masterKey, RealmDeletionCancel.message(realmId, 5_000L))
                    kotlin.concurrent.thread {
                        answer = ends.cancel(RealmDeletionCancel(realmId, 5_000L, signature))
                        answered.countDown()
                    }
                    inTime = answered.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    return content.eraseOwnerBytes(ownerId)
                }
            },
        )
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)
        ends = relay.ends
        now += hold

        assertEquals(1, ends.sweep())

        assertTrue(inTime, "the cancel waited for the blob store")
        assertEquals(RealmEnds.CancelOutcome.ERASED, answer)
        assertEquals(RealmEndRegistry.State.ERASED, relay.records.get(realmId)!!.state)
    }

    /** ⚠⚠ Commerce re-posts a stop every pass. Settling the record then would leave the bytes to nobody. */
    @Test
    fun aRePostedStop_doesNotEndTheRetriesOfAnErasureWhoseBytesFailed() = testApplication {
        var attempts = 0
        val content = ContentBlobStore()
        val relay = relay(
            content = object : ContentBlobRegistry by content {
                override fun eraseOwnerBytes(ownerId: String): ContentBlobRegistry.ReclaimResult {
                    if (attempts++ == 0) error("bucket unreachable")
                    return content.eraseOwnerBytes(ownerId)
                }
            },
        )
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)
        now += hold
        assertEquals(0, relay.ends.sweep())

        assertEquals("erased", json(stop(deletedAt = 5_000L))["state"]!!.jsonPrimitive.content, "its rows are gone")
        assertEquals(HttpStatusCode.Gone, cancel(deletedAt = 5_000L).status)

        assertEquals(1, relay.ends.sweep())
        assertEquals(2, attempts)
        assertEquals(RealmEndRegistry.State.ERASED, relay.records.get(realmId)!!.state)
    }

    /**
     * ⚠⚠ Each try against a blob store that is down waits with the database lock held, so a pass gives up after two in a
     * row. ⚠ And the two that failed go last next time, or two realms that can never be erased would keep all others.
     */
    @Test
    fun twoErasuresFailingInARow_endThePass_andGoLastInTheNext() = testApplication {
        val tried = mutableListOf<String>()
        var down = true
        val content = ContentBlobStore()
        val relay = relay(
            content = object : ContentBlobRegistry by content {
                override fun eraseOwnerBytes(ownerId: String): ContentBlobRegistry.ReclaimResult {
                    tried += ownerId
                    if (down || ownerId < "c") error("bucket unreachable")
                    return content.eraseOwnerBytes(ownerId)
                }
            },
        )
        bootstrap()
        val all = listOf("a", "b", "c", "d")
        for (id in all) {
            relay.records.put(
                RealmEndRegistry.Record(
                    realmId = id, masterPublicKey = byteArrayOf(1), deletedAt = 1L, signature = byteArrayOf(1),
                    erasesAt = now, state = RealmEndRegistry.State.HOLDING, erasedAt = null, cancelledThrough = null,
                ),
            )
        }

        assertEquals(0, relay.ends.sweep())
        assertEquals(2, tried.size)
        val failed = tried.toSet()

        down = false
        tried.clear()
        relay.ends.sweep()
        assertEquals(all.toSet() - failed, tried.take(2).toSet(), "the ones that failed go last")
        relay.ends.sweep()
        assertEquals(listOf("c", "d"), all.filter { relay.records.get(it)!!.state == RealmEndRegistry.State.ERASED })
    }

    /** ⚠⚠ One timeout must not put a realm behind two that can never be erased for as long as the relay runs. */
    @Test
    fun aRealmThatFailedOnce_isErased_whileTwoOthersNeverCanBe() = testApplication {
        val failsOnce = mutableSetOf("c")
        val content = ContentBlobStore()
        val relay = relay(
            content = object : ContentBlobRegistry by content {
                override fun eraseOwnerBytes(ownerId: String): ContentBlobRegistry.ReclaimResult {
                    if (ownerId < "c" || failsOnce.remove(ownerId)) error("bucket unreachable")
                    return content.eraseOwnerBytes(ownerId)
                }
            },
        )
        bootstrap()
        for (id in listOf("a", "b", "c")) {
            relay.records.put(
                RealmEndRegistry.Record(
                    realmId = id, masterPublicKey = byteArrayOf(1), deletedAt = 1L, signature = byteArrayOf(1),
                    erasesAt = now, state = RealmEndRegistry.State.HOLDING, erasedAt = null, cancelledThrough = null,
                ),
            )
        }
        repeat(4) { relay.ends.sweep() }
        assertEquals(emptySet(), failsOnce, "it was tried, and failed")
        assertEquals(RealmEndRegistry.State.ERASED, relay.records.get("c")!!.state)
    }

    @Test
    fun theSweepErasesOnlyPastTheHold_andTheRecordSurvivesTheErasure() = testApplication {
        val relay = relay()
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)

        now += hold - 1
        assertEquals(0, relay.ends.sweep())
        assertNotNull(relay.realms.get(realmId), "not a millisecond early")

        now += 1
        assertEquals(1, relay.ends.sweep())
        assertNull(relay.realms.get(realmId))
        assertTrue(relay.realms.isErased(realmId))
        assertNull(relay.devices.getPublicKey(realmId, firstDeviceId))
        val record = relay.records.get(realmId)!!
        assertEquals(RealmEndRegistry.State.ERASED, record.state)
        assertEquals(now, record.erasedAt)

        // Idempotent: commerce re-posts to learn it is erased, and a late cancel can undo nothing.
        val again = stop(deletedAt = 5_000L)
        assertEquals(HttpStatusCode.OK, again.status, again.bodyAsText())
        assertEquals("erased", json(again)["state"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.Gone, cancel(deletedAt = 5_000L).status)

        // A member that reconnects late, naming the master key, still gets the signed record.
        val answer = standing("""{"realmId":"$realmId","masterPublicKey":"${b64(masterKey)}"}""")
        assertTrue(answer["erased"]!!.jsonPrimitive.boolean)
        assertEquals(5_000L, answer["realmDeletion"]!!.jsonObject["deletedAt"]!!.jsonPrimitive.long)
        assertEquals(b64(masterKey), answer["masterPublicKey"]!!.jsonPrimitive.content)
    }

    /**
     * ⚠⚠ Finding 6 of the share lifecycle's final review: a closure erased the realm on its master proof while a stop
     * held. The stop route and the cancel both say `erased`, so no owner device waits out a hold on nothing or restores a
     * realm the relay no longer has. ⚠ The record itself still says HOLDING, or the sweep would not come for bytes the
     * closure could not delete.
     */
    @Test
    fun aRealmAClosureErasedDuringTheHold_isErased_toTheStopAndToTheCancel() = testApplication {
        val relay = relay()
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)
        relay.realms.eraseOwner(realmId)

        val cancelled = cancel(deletedAt = 5_000L)
        assertEquals(HttpStatusCode.Gone, cancelled.status, cancelled.bodyAsText())

        val again = stop(deletedAt = 5_000L)
        assertEquals(HttpStatusCode.OK, again.status, again.bodyAsText())
        assertEquals("erased", json(again)["state"]!!.jsonPrimitive.content)

        now += hold
        assertEquals(1, relay.ends.sweep())
        assertEquals(RealmEndRegistry.State.ERASED, relay.records.get(realmId)!!.state)
        assertEquals(now, relay.records.get(realmId)!!.erasedAt)
    }

    /** The stop route alone, before any cancel: a held stop re-posted after a closure's erasure is `erased`. */
    @Test
    fun aHeldStopRePostedAfterAClosuresErasure_isErased() = testApplication {
        val relay = relay()
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)
        relay.realms.eraseOwner(realmId)

        val again = stop(deletedAt = 5_000L)

        assertEquals(HttpStatusCode.OK, again.status, again.bodyAsText())
        assertEquals("erased", json(again)["state"]!!.jsonPrimitive.content)
        val answer = standing("""{"realmId":"$realmId","masterPublicKey":"${b64(masterKey)}"}""")
        assertTrue(answer["erased"]!!.jsonPrimitive.boolean, "standing now says so with the signed stop")
    }

    /** A cancelled stop whose realm a closure later erased: the cancel is `erased` and the cancelled record stays. */
    @Test
    fun aCancelAfterAClosuresErasure_ofACancelledStop_isErased() = testApplication {
        val relay = relay()
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)
        cancel(deletedAt = 5_000L)
        relay.realms.eraseOwner(realmId)

        assertEquals(HttpStatusCode.Gone, cancel(deletedAt = 5_000L).status)
        assertEquals(RealmEndRegistry.State.CANCELLED, relay.records.get(realmId)!!.state)
        // ⚠⚠ Nor does re-posting the cancelled deletion mark it erased: `standing` would then serve it to members.
        assertEquals(HttpStatusCode.Conflict, stop(deletedAt = 5_000L).status)
        assertEquals(RealmEndRegistry.State.CANCELLED, relay.records.get(realmId)!!.state)
        assertTrue(standing("""{"realmId":"$realmId","masterPublicKey":"${b64(masterKey)}"}""").absent("realmDeletion"))
    }

    // ---- standing --------------------------------------------------------------------------------------------

    @Test
    fun standing_servesTheStopToAnAdmittedMemberAuthority_withTheMasterKey() = testApplication {
        relay()
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)

        val answer = standing("""{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(memberAuthority)}"}""")

        val deletion = answer["realmDeletion"]!!.jsonObject
        assertEquals(5_000L, deletion["deletedAt"]!!.jsonPrimitive.long)
        assertEquals(
            b64(stubEd25519Signature(masterKey, RealmDeletion.message(realmId, 5_000L))),
            deletion["signature"]!!.jsonPrimitive.content,
        )
        assertEquals(b64(masterKey), answer["masterPublicKey"]!!.jsonPrimitive.content)
        assertEquals(now + hold, answer["erasesAt"]!!.jsonPrimitive.long)
        assertFalse(answer["erased"]!!.jsonPrimitive.boolean)
        assertTrue(answer.absent("revocation"))
        assertTrue(answer.absent("cancelledThrough"), "only a caller naming the master key learns of cancels")
    }

    @Test
    fun standing_servesTheStopToARevokedAuthorityToo() = testApplication {
        relay()
        bootstrap()
        val revokeSig = stubEd25519Signature(masterKey, MembershipRevocation.message(realmId, laterAuthority, 0L, 3_000L))
        client.post("/sync/realm-member/revoke") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(laterAuthority)}","epoch":0,
                "revokedAt":3000,"signature":"${b64(revokeSig)}"}""",
            )
        }
        stop(deletedAt = 5_000L)

        val answer = standing("""{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(laterAuthority)}"}""")

        assertNotNull(answer["revocation"]?.takeUnless { it is JsonNull })
        assertEquals(5_000L, answer["realmDeletion"]!!.jsonObject["deletedAt"]!!.jsonPrimitive.long)
    }

    /** ⚠ Standing gating: a stranger holding only a realm id and a made-up key learns nothing. */
    @Test
    fun standing_toAnUnknownAuthorityAndNoMasterKey_saysNothingOfTheStop() = testApplication {
        relay()
        bootstrap()
        admit()
        stop()

        val answer = standing("""{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(strangerKey)}"}""")
        val wrongMaster = standing("""{"realmId":"$realmId","masterPublicKey":"${b64(strangerKey)}"}""")

        for (it in listOf(answer, wrongMaster)) {
            assertTrue(it.absent("realmDeletion"))
            assertTrue(it.absent("masterPublicKey"))
            assertTrue(it.absent("erasesAt"))
            assertFalse(it["erased"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun standing_neverServesACancelledStop_butTellsTheOwnerItWasCancelled() = testApplication {
        relay()
        bootstrap()
        admit()
        stop(deletedAt = 5_000L)
        cancel(deletedAt = 5_000L)

        val member = standing("""{"realmId":"$realmId","memberAuthorityPublicKey":"${b64(memberAuthority)}"}""")
        val owner = standing("""{"realmId":"$realmId","masterPublicKey":"${b64(masterKey)}"}""")

        assertTrue(member.absent("realmDeletion"))
        assertTrue(owner.absent("realmDeletion"))
        assertEquals(5_000L, owner["cancelledThrough"]!!.jsonPrimitive.long)
        assertTrue(member.absent("cancelledThrough"), "only a caller naming the master key learns of cancels")
    }

    @Test
    fun standing_withNeitherKey_isStillABadRequest() = testApplication {
        relay()
        bootstrap()
        val response = client.post("/sync/realm-member/standing") {
            contentType(ContentType.Application.Json)
            setBody("""{"realmId":"$realmId"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }
}
