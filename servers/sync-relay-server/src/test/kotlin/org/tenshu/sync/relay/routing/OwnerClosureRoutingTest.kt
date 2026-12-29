package org.tenshu.sync.relay.routing

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.tenshu.core.common.entitlement.RealmAllowanceProof
import org.tenshu.core.common.entitlement.RealmMasterProof
import org.tenshu.core.common.security.AccountClosureClaims
import org.tenshu.core.common.security.AccountClosureScope
import org.tenshu.core.common.security.AccountOwnerWitness
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.EntitlementTokenClaims
import org.tenshu.core.common.security.encodeAccountClosureToken
import org.tenshu.core.common.security.encodeEntitlementToken
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.core.common.util.sha256
import org.tenshu.identity.EntitlementSignature
import org.tenshu.sync.relay.RelayConfig
import org.tenshu.sync.relay.auth.KnownDevicesStore
import org.tenshu.sync.relay.auth.RelayEntitlementVerifier.Companion.ENTITLEMENT_HEADER
import org.tenshu.sync.relay.auth.RelayEntitlementVerifier.Companion.PROOF_HEADER
import org.tenshu.sync.relay.auth.RelayEntitlementVerifier.Companion.SIGNED_RECORD_PROOF_TYPE
import org.tenshu.sync.relay.mailbox.AccountWitnessStore
import org.tenshu.sync.relay.mailbox.ContentBlobStore
import org.tenshu.sync.relay.mailbox.CredentialIssuanceStore
import org.tenshu.sync.relay.mailbox.MembershipStore
import org.tenshu.sync.relay.mailbox.RealmStore
import org.tenshu.sync.relay.testModule
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SL-7 through the routes (`shared-realm-lifecycle.md` §7.2, §7.4): which presented credentials raise
 * `latest_credential_issued_at`, the contested hold over HTTP, and what `standing` tells a member of a closing share.
 */
@OptIn(ExperimentalEncodingApi::class)
class OwnerClosureRoutingTest {
    private val day = 24L * 60 * 60 * 1000
    private val ed = BouncyCastleEd25519Backend()
    private val issuerSeed = ByteArray(32) { (it + 65).toByte() }

    private val masterSeed = ByteArray(32) { (it + 3).toByte() }
    private val masterPub = ed.derivePublicKey(masterSeed)
    private val realmId = ownerIdForMasterPublicKey(masterPub)
    private val memberAuthority = ByteArray(32) { 5 }

    private val issuance = CredentialIssuanceStore()
    private val membership = MembershipStore()
    private val realms = RealmStore().apply { createIfAbsent(RealmStore.RealmRecord(realmId, masterPub, 0)) }
    private val witnesses = AccountWitnessStore()
    private val devices = KnownDevicesStore().apply {
        register("alice", "alice-phone", ByteArray(32))
        register("alice", "tablet", ByteArray(32))
    }
    private val content = ContentBlobStore().apply {
        put("alice", "blob-0", ByteArray(10), nowMs = 0)
        put(realmId, "blob-0", ByteArray(10), nowMs = 0)
    }

    private fun config() = RelayConfig(
        devMode = true, bindHost = "127.0.0.1", port = 8080,
        entitlementIssuerPublicKeyB64 = Base64.Default.encode(ed.derivePublicKey(issuerSeed)),
        entitlementEnforce = true,
        accountClosureReclaim = true,
        accountClosureGraceMs = 30 * day,
    )

    private fun ApplicationTestBuilder.relay(
        membership: org.tenshu.sync.relay.mailbox.MembershipRegistry = this@OwnerClosureRoutingTest.membership,
    ) = application {
        testModule(
            config(), knownDevices = devices, realmStore = realms, contentBlobStore = content,
            membershipStore = membership, accountWitnessStore = witnesses, credentialIssuanceStore = issuance, ed25519 = ed,
        )
    }

    private val nowSec get() = System.currentTimeMillis() / 1000

    private fun token(ownerId: String?, issuedAtSec: Long = nowSec - 5, witness: String? = null) = encodeEntitlementToken(
        EntitlementTokenClaims(
            ownerId = ownerId, tier = "tenshu.drive.pro", quotaBytes = 1L shl 30,
            issuedAtSec = issuedAtSec, expiresAtSec = nowSec + 3_600, accountWitness = witness,
        ),
    ) { ed.sign(issuerSeed, it) }

    @Serializable
    private data class RecordDto(
        val ownerId: String, val publisherId: String, val productId: String,
        val validFrom: Long, val validUntil: Long, val sig: String,
    )

    private fun recordProof(ownerId: String, validFromMs: Long): String {
        val productId = "tenshu.drive.basic"
        val validUntil = System.currentTimeMillis() + 3_600_000
        val message = EntitlementSignature.message(ownerId, EntitlementSignature.COMMERCE_PUBLISHER_ID, productId, validFromMs, validUntil)
        val dto = RecordDto(
            ownerId, EntitlementSignature.COMMERCE_PUBLISHER_ID, productId, validFromMs, validUntil,
            Base64.Default.encode(ed.sign(issuerSeed, message)),
        )
        return SIGNED_RECORD_PROOF_TYPE + Base64.UrlSafe.encode(Json.encodeToString(RecordDto.serializer(), dto).encodeToByteArray())
    }

    private val ciphertext = ByteArray(64) { it.toByte() }
    private val ref = "blob-" + sha256(ciphertext).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private suspend fun ApplicationTestBuilder.write(owner: String, device: String?, credential: Pair<String, String>) =
        client.put("/sync/content/$ref") {
            header("X-Dev-Owner", owner)
            device?.let { header("X-Dev-Device", it) }
            header(credential.first, credential.second)
            setBody(ciphertext)
        }

    private suspend fun ApplicationTestBuilder.usage(owner: String, device: String?, credential: Pair<String, String>) =
        client.get("/sync/usage") {
            header("X-Dev-Owner", owner)
            device?.let { header("X-Dev-Device", it) }
            header(credential.first, credential.second)
        }

    // --- which credentials raise latest_credential_issued_at ------------------------------------------------------

    @Test
    fun anOwnerDevicesToken_onAWrite_raisesIt_toTheTokensIssueTime() = testApplication {
        relay()
        val issuedAt = nowSec - 7
        assertEquals(HttpStatusCode.NoContent, write("alice", "alice-phone", ENTITLEMENT_HEADER to token("alice", issuedAt)).status)
        assertEquals(issuedAt * 1_000, issuance.latest("alice"))
    }

    /** ⚠⚠ The session-less paired device: it holds the synced record, not a token. */
    @Test
    fun aSessionlessDevicesSyncedRecord_raisesIt_onAWriteAndOnUsage() = testApplication {
        relay()
        val validFrom = System.currentTimeMillis() - 30_000
        assertEquals(HttpStatusCode.NoContent, write("alice", "tablet", PROOF_HEADER to recordProof("alice", validFrom)).status)
        assertEquals(validFrom, issuance.latest("alice"))

        val later = validFrom + 10_000
        assertEquals(HttpStatusCode.OK, usage("alice", "tablet", PROOF_HEADER to recordProof("alice", later)).status)
        assertEquals(later, issuance.latest("alice"))
    }

    @Test
    fun aTokenOnUsage_raisesIt() = testApplication {
        relay()
        val issuedAt = nowSec - 3
        assertEquals(HttpStatusCode.OK, usage("alice", "alice-phone", ENTITLEMENT_HEADER to token("alice", issuedAt)).status)
        assertEquals(issuedAt * 1_000, issuance.latest("alice"))
    }

    /**
     * ⚠⚠ The issue time alone would hold every older closure and leave the newer account's own unwitnessed: a realm whose
     * accounts are all closed would be kept for ever.
     */
    @Test
    fun aTokenOnUsage_namesItsAccountToo() = testApplication {
        relay()
        usage("alice", "alice-phone", ENTITLEMENT_HEADER to token("alice", witness = "alices-second-account"))
        assertEquals(setOf("alice-phone"), witnesses.devices("alice", "alices-second-account"))
    }

    /**
     * ⚠⚠ A member may read, and can bind its own account to the share on its word. That must not mark the share as
     * someone's personal realm, which its owner could then never stop.
     */
    @Test
    fun aMembersTokenOnUsage_neverMarksTheSharePersonal() = testApplication {
        relay()
        membership.recordAdmission(realmId, memberAuthority, "member-phone")
        devices.register(realmId, "member-phone", ByteArray(32))
        val response = usage(realmId, "member-phone", ENTITLEMENT_HEADER to token(realmId, witness = "the-members-account"))
        assertEquals(HttpStatusCode.OK, response.status)
        assertFalse(witnesses.hasAnyWitness(realmId))
    }

    /**
     * ⚠⚠ `/revoke` removes the registration, then the admission row. A request that passed authentication before either
     * asks "is this a member?" after both, and the answer is no.
     */
    @Test
    fun aMemberRemovedWhileItsRequestRuns_neverMarksTheSharePersonal() = testApplication {
        membership.recordAdmission(realmId, memberAuthority, "member-phone")
        devices.register(realmId, "member-phone", ByteArray(32))
        var revocations = 0
        relay(
            object : org.tenshu.sync.relay.mailbox.MembershipRegistry by membership {
                override fun isMemberDevice(realmId: String, deviceId: String): Boolean {
                    revocations++
                    devices.revoke(realmId, deviceId)
                    membership.clearAdmissions(realmId, memberAuthority)
                    return membership.isMemberDevice(realmId, deviceId)
                }
            },
        )

        val response = usage(realmId, "member-phone", ENTITLEMENT_HEADER to token(realmId, witness = "the-members-account"))

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(revocations > 0, "the revocation ran inside the request")
        assertFalse(witnesses.hasAnyWitness(realmId))
        assertNull(issuance.latest(realmId))
    }

    @Test
    fun itIsOnlyEverRaised() = testApplication {
        relay()
        // Read once: the expectation must name the same second the token carries.
        val issuedAt = nowSec - 3
        usage("alice", "alice-phone", ENTITLEMENT_HEADER to token("alice", issuedAt))
        usage("alice", "alice-phone", ENTITLEMENT_HEADER to token("alice", issuedAt - 597))
        assertEquals(issuedAt * 1_000, issuance.latest("alice"))
    }

    /** A credential for someone else's owner says nothing about this realm. */
    @Test
    fun aCredentialNamingAnotherOwner_raisesNothing() = testApplication {
        relay()
        usage("alice", "alice-phone", ENTITLEMENT_HEADER to token("bob"))
        usage("alice", "alice-phone", PROOF_HEADER to recordProof("bob", System.currentTimeMillis()))
        write("alice", "alice-phone", ENTITLEMENT_HEADER to token("bob"))
        assertNull(issuance.latest("alice"))
        assertNull(issuance.latest("bob"), "and nothing for the owner it names either: no device of that realm sent it")
    }

    /** ⚠ A blinded token names no owner, so it says nothing about whose account is used here. */
    @Test
    fun aBlindedToken_raisesNothing() = testApplication {
        relay()
        usage("alice", "alice-phone", ENTITLEMENT_HEADER to token(null))
        assertNull(issuance.latest("alice"))
    }

    /** ⚠⚠ A member authenticates as the shared realm; its credentials must never hold that realm's erasure. */
    @Test
    fun aMemberDevice_raisesNothing() = testApplication {
        relay()
        membership.recordAdmission(realmId, memberAuthority, "member-phone")
        usage(realmId, "member-phone", ENTITLEMENT_HEADER to token(realmId))
        usage(realmId, "member-phone", PROOF_HEADER to recordProof(realmId, System.currentTimeMillis()))
        assertNull(issuance.latest(realmId))
    }

    @Test
    fun aCallWithNoAuthenticatedDevice_raisesNothing() = testApplication {
        relay()
        usage("alice", device = null, ENTITLEMENT_HEADER to token("alice"))
        assertNull(issuance.latest("alice"))
    }

    // --- the contested hold, end to end ------------------------------------------------------------------------------

    private fun closure(claims: AccountClosureClaims) = encodeAccountClosureToken(claims) { ed.sign(issuerSeed, it) }

    private suspend fun ApplicationTestBuilder.postClosure(record: String): Pair<HttpStatusCode, JsonObject> {
        val response = client.post("/sync/account/closure") { setBody(record) }
        return response.status to Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    /** ⚠⚠ The returning owner signs in on a new account; its own phone uses a token issued after the closure. */
    @Test
    fun aReturningOwner_holdsAContestedClosure_pastItsCap() = testApplication {
        relay()
        val witness = AccountOwnerWitness.of("old-account", "alice")
        val closedAtSec = nowSec - 200 * 24 * 3_600
        // The closed account's token was used before it closed; that names the witness.
        write("alice", "alice-phone", ENTITLEMENT_HEADER to token("alice", issuedAtSec = closedAtSec - 10, witness = witness))
        // Then the owner signed in on a new account: its own phone presents that account's token.
        assertEquals(HttpStatusCode.OK, usage("alice", "alice-phone", ENTITLEMENT_HEADER to token("alice")).status)
        val contested = AccountClosureClaims(
            ownerId = "alice", closedAtSec = closedAtSec, issuedAtSec = nowSec - 5, expiresAtSec = nowSec + 3_600,
            accountWitness = witness, heldUntilSec = closedAtSec + 90 * 24 * 3_600,
        )

        val (status, body) = postClosure(closure(contested))
        assertEquals(HttpStatusCode.Accepted, status)
        assertEquals("contested_held", body["status"]?.jsonPrimitive?.content)
        assertEquals(2, content.blobCount("alice"), "nothing was deleted (the seed blob and the write)")
    }

    @Test
    fun aStrangersOpenAccount_holdsAPersonalErasure_onlyUntilTheCap() = testApplication {
        relay()
        val witness = AccountOwnerWitness.of("old-account", "alice")
        val closedAtSec = nowSec - 200 * 24 * 3_600
        // The owner used the app before closing; nothing since. The stranger's account has no device here.
        write("alice", "alice-phone", ENTITLEMENT_HEADER to token("alice", issuedAtSec = closedAtSec - 10, witness = witness))
        val contested = AccountClosureClaims(
            ownerId = "alice", closedAtSec = closedAtSec, issuedAtSec = nowSec - 5, expiresAtSec = nowSec + 3_600,
            accountWitness = witness, heldUntilSec = closedAtSec + 90 * 24 * 3_600,
        )

        val (status, body) = postClosure(closure(contested))
        assertEquals(HttpStatusCode.OK, status, "$body")
        assertEquals(0, content.blobCount("alice"))
    }

    // --- standing, for a member of a closing share ------------------------------------------------------------------

    private fun noticeOf(closedAtSec: Long, scope: String = AccountClosureScope.SHARED_REALM_NOTICE, realm: String = realmId) = closure(
        AccountClosureClaims(
            ownerId = realm, closedAtSec = closedAtSec, issuedAtSec = nowSec - 5, expiresAtSec = nowSec + 3_600, scope = scope,
        ),
    )

    private fun sharedClosure(closedAtSec: Long, notice: String? = noticeOf(closedAtSec)): String {
        val sessionHash = "cd".repeat(32)
        val message = RealmAllowanceProof.messageForSessionHash(realmId, sessionHash, 1L shl 28, 7)
        return closure(
            AccountClosureClaims(
                ownerId = realmId, closedAtSec = closedAtSec, issuedAtSec = nowSec - 5, expiresAtSec = nowSec + 3_600,
                scope = AccountClosureScope.SHARED_REALM,
                masterProof = RealmMasterProof(masterPub, ed.sign(masterSeed, message), sessionHash, 1L shl 28, 7),
                notice = notice,
            ),
        )
    }

    private suspend fun ApplicationTestBuilder.standing(authority: ByteArray? = null, master: ByteArray? = null): JsonObject {
        val fields = buildList {
            add("\"realmId\":\"$realmId\"")
            authority?.let { add("\"memberAuthorityPublicKey\":\"${Base64.Default.encode(it)}\"") }
            master?.let { add("\"masterPublicKey\":\"${Base64.Default.encode(it)}\"") }
        }
        val response = client.post("/sync/realm-member/standing") {
            contentType(ContentType.Application.Json)
            setBody("{${fields.joinToString(",")}}")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    @Test
    fun duringTheGrace_aMemberIsShownTheClosure_andWhenItEnds() = testApplication {
        relay()
        membership.recordAdmission(realmId, memberAuthority, "member-phone")
        val closedAtSec = nowSec - day / 1000
        val notice = noticeOf(closedAtSec)
        val record = sharedClosure(closedAtSec, notice)
        assertEquals(HttpStatusCode.Accepted, postClosure(record).first)

        val answer = standing(authority = memberAuthority)
        assertEquals(notice, answer.str("accountClosure"), "the notice, never the record that erases")
        assertEquals(closedAtSec * 1_000 + 30 * day, answer["closureErasesAt"]?.jsonPrimitive?.longOrNull)
        assertEquals(Base64.Default.encode(masterPub), answer.str("masterPublicKey"), "so it can ask later")
        assertEquals(1, content.blobCount(realmId))
    }

    /**
     * ⚠⚠ What a member is handed erases nothing: had `standing` served the actionable record, a member could post it after
     * the owner reclaimed or reopened (commerce stops minting, the last record still verifies) and erase the share.
     */
    @Test
    fun whatAMemberIsShown_erasesNothing_evenPastTheGrace() = testApplication {
        relay()
        membership.recordAdmission(realmId, memberAuthority, "member-phone")
        assertEquals(HttpStatusCode.Accepted, postClosure(sharedClosure(nowSec - 29 * day / 1000)).first)
        val served = standing(authority = memberAuthority).str("accountClosure")!!

        val (status, body) = postClosure(served)
        assertEquals(HttpStatusCode.Accepted, status)
        assertEquals("no_master_proof", body["status"]?.jsonPrimitive?.content)
        assertEquals(1, content.blobCount(realmId))
    }

    /**
     * ⚠⚠ The contract commerce's delivery matches on (`AccountClosureDelivery`: a `200` whose body contains
     * `"status":"reclaimed"` releases the share's allowance for good). Pinned here, on the relay's real response.
     */
    @Test
    fun aReclaimedAnswer_carriesTheExactStatusCommerceMatches() = testApplication {
        relay()
        val response = client.post("/sync/account/closure") { setBody(sharedClosure(nowSec - 31 * day / 1000)) }
        assertEquals(HttpStatusCode.OK, response.status)
        kotlin.test.assertTrue("\"status\":\"reclaimed\"" in response.bodyAsText(), response.bodyAsText())
        val within = client.post("/sync/account/closure") { setBody(sharedClosure(nowSec - 10)) }
        kotlin.test.assertFalse("\"status\":\"reclaimed\"" in within.bodyAsText())
    }

    /** A notice is kept only if it is one: of this realm, of this closure, with the notice scope. */
    @Test
    fun aNoticeThatIsNotOneOfThisClosure_isNeverShown() = testApplication {
        relay()
        membership.recordAdmission(realmId, memberAuthority, "member-phone")
        val closedAtSec = nowSec - 10
        for (wrong in listOf(
            noticeOf(closedAtSec, scope = AccountClosureScope.SHARED_REALM),
            noticeOf(closedAtSec, realm = "another-realm"),
            noticeOf(closedAtSec - 1),
            "not-a-record",
        )) {
            postClosure(sharedClosure(closedAtSec, wrong))
            assertNull(standing(authority = memberAuthority).str("accountClosure"), wrong)
        }
    }

    /**
     * ⚠⚠ Finding 10 of the share lifecycle's final review, decided: a member the owner removed is not told of the owner's
     * closure. Its access already ended, and the notice would say when the owner's account closed.
     */
    @Test
    fun aRevokedAuthority_isNotShownTheClosure_whileACurrentOneIs() = testApplication {
        relay()
        val removed = ByteArray(32) { 6 }
        membership.recordAdmission(realmId, memberAuthority, "member-phone")
        membership.recordAdmission(realmId, removed, "removed-phone")
        membership.appendRevocation(
            org.tenshu.sync.relay.mailbox.MembershipRegistry.RevocationRecord(realmId, removed, 1L, 9_000L, ByteArray(64)),
        )
        val closedAtSec = nowSec - day / 1000
        assertEquals(HttpStatusCode.Accepted, postClosure(sharedClosure(closedAtSec)).first)

        assertNull(standing(authority = removed).str("accountClosure"), "the removed member")
        assertNull(standing(authority = removed, master = masterPub).str("accountClosure"), "naming the master key beside it")
        assertNotNull(standing(authority = memberAuthority).str("accountClosure"), "a current member")
        assertNotNull(standing(master = masterPub).str("accountClosure"), "the owner")
    }

    /** ⚠ A caller with no tie to the realm learns nothing, not even that it exists. */
    @Test
    fun aStrangerAskingAboutTheRealm_learnsNothing() = testApplication {
        relay()
        postClosure(sharedClosure(nowSec - 10))
        val answer = standing(authority = ByteArray(32) { 77 })
        assertNull(answer.str("accountClosure"))
        assertNull(answer.str("masterPublicKey"))
        assertEquals(false, answer.erased())
    }

    @Test
    fun aClosureTheRelayWouldNotActOn_isNeverShown() = testApplication {
        relay()
        membership.recordAdmission(realmId, memberAuthority, "member-phone")
        val strangerSeed = ByteArray(32) { 44 }
        val message = RealmAllowanceProof.messageForSessionHash(realmId, "ee", 1, 1)
        val forged = closure(
            AccountClosureClaims(
                ownerId = realmId, closedAtSec = nowSec - 10, issuedAtSec = nowSec - 5, expiresAtSec = nowSec + 3_600,
                scope = AccountClosureScope.SHARED_REALM,
                masterProof = RealmMasterProof(ed.derivePublicKey(strangerSeed), ed.sign(strangerSeed, message), "ee", 1, 1),
            ),
        )
        assertEquals("no_master_proof", postClosure(forged).second["status"]?.jsonPrimitive?.content)
        assertNull(standing(authority = memberAuthority).str("accountClosure"))
    }

    /** Past the erasure no member history is left, so only a caller naming the master key learns it is gone. */
    @Test
    fun pastTheErasure_onlyACallerNamingTheMasterKey_learnsTheRealmIsGone() = testApplication {
        relay()
        membership.recordAdmission(realmId, memberAuthority, "member-phone")
        assertEquals(HttpStatusCode.OK, postClosure(sharedClosure(nowSec - 31 * day / 1000)).first)
        assertEquals(0, content.blobCount(realmId))

        assertEquals(true, standing(master = masterPub).erased())
        assertEquals(false, standing(authority = memberAuthority).erased())
        assertEquals(false, standing(master = ByteArray(32) { 1 }).erased())
        assertNull(standing(master = masterPub).str("accountClosure"))
    }

    /** A field's text; `null` when absent or null (the encoder may leave defaults out). */
    private fun JsonObject.str(name: String): String? =
        (this[name] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content

    private fun JsonObject.erased(): Boolean = this["realmErased"]?.jsonPrimitive?.booleanOrNull ?: false
}
