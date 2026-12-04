package org.tenshu.commerce

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.core.common.entitlement.RealmAllowanceProof
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.ownerIdForMasterPublicKey
import org.tenshu.sync.common.RealmDeletion
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `POST /commerce/entitlement/realm/release` and its sweep (`shared-realm-lifecycle.md` §8.2): a stopped share's
 * allowance is released **only** once the relay says the realm is erased, and a released realm can never reserve
 * again.
 */
class RealmReleaseRoutingTest {

    private val ed = BouncyCastleEd25519Backend()
    private val json = Json { ignoreUnknownKeys = true }
    private val store = InMemoryCommerceStore()
    private val sender = RecordingEmailSender()
    private val config = CommerceConfig.fromEnv { null }
    private val gib = 1024L * 1024 * 1024

    /** What the fake relay answers, and every body it was posted. */
    private var relayReply: RealmRelease.RelayReply? = RealmRelease.RelayReply(202, """{"state":"holding","deletedAt":5,"erasesAt":777}""")
    private val posted = mutableListOf<String>()
    private val relay: suspend (String) -> RealmRelease.RelayReply? = { body -> posted += body; relayReply }

    private class Realm(val seed: ByteArray, val publicKey: ByteArray, val id: String)

    private fun newRealm(): Realm {
        val seed = Random.nextBytes(32)
        val publicKey = ed.derivePublicKey(seed)
        return Realm(seed, publicKey, ownerIdForMasterPublicKey(publicKey))
    }

    private fun appTest(block: suspend (HttpClient) -> Unit) = testApplication {
        application {
            module(
                minter = EntitlementMinter(config, IssuerKeypair(config.issuerSeed, ed)),
                tokenMinter = EntitlementTokenMinter(config, IssuerKeypair(config.issuerSeed, ed)),
                store = store,
                emailSender = sender,
                realmReleasePost = relay,
            )
        }
        block(client)
    }

    private suspend fun HttpClient.reserve(session: String, realm: Realm, bytes: Long): HttpResponse {
        val issuedAtMs = System.currentTimeMillis()
        val signature = ed.sign(realm.seed, RealmAllowanceProof.message(realm.id, session, bytes, issuedAtMs))
        val encoder = Base64.getEncoder()
        return post("/commerce/entitlement/realm") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"sessionToken":"$session","realmId":"${realm.id}",""" +
                    """"masterPublicKey":"${encoder.encodeToString(realm.publicKey)}",""" +
                    """"signature":"${encoder.encodeToString(signature)}",""" +
                    """"requestedBytes":$bytes,"issuedAtMs":$issuedAtMs}""",
            )
        }
    }

    private suspend fun HttpClient.release(realm: Realm, deletedAt: Long = 5L, signer: ByteArray = realm.seed): HttpResponse {
        val signature = ed.sign(signer, RealmDeletion.message(realm.id, deletedAt))
        val encoder = Base64.getEncoder()
        return post("/commerce/entitlement/realm/release") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"realmId":"${realm.id}","masterPublicKey":"${encoder.encodeToString(realm.publicKey)}",""" +
                    """"deletedAt":$deletedAt,"signature":"${encoder.encodeToString(signature)}"}""",
            )
        }
    }

    private suspend fun HttpClient.ownerWithShare(email: String, realm: Realm, bytes: Long): String {
        val session = registerAndVerify(sender, email, ownerId = "personal-$email")
        assertEquals(HttpStatusCode.OK, reserve(session, realm, bytes).status)
        return session
    }

    private fun accountIdOf(email: String) = store.findAccountByEmail(email)!!.id

    @Test
    fun aDeletionNotSignedByTheRealmsMaster_isRefused_andNothingIsAsked() = appTest { client ->
        val realm = newRealm()
        client.ownerWithShare("forge@example.com", realm, gib)

        val response = client.release(realm, signer = Random.nextBytes(32))

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertTrue(posted.isEmpty())
        assertTrue(store.pendingRealmReleases().isEmpty())
        assertEquals(gib, store.totalRealmAllowanceBytes(accountIdOf("forge@example.com")))
    }

    @Test
    fun duringTheHold_theAllowanceStands_andTheReleaseStaysMarked() = appTest { client ->
        val realm = newRealm()
        client.ownerWithShare("hold@example.com", realm, gib)

        val response = client.release(realm)

        assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("holding", body["state"]!!.jsonPrimitive.content)
        assertEquals(777L, body["erasesAt"]!!.jsonPrimitive.long)
        assertEquals(gib, store.totalRealmAllowanceBytes(accountIdOf("hold@example.com")))
        assertEquals(listOf(realm.id), store.pendingRealmReleases().map { it.realmId })
        // The relay was posted the owner's deletion, verbatim.
        val sent = json.parseToJsonElement(posted.single()).jsonObject
        assertEquals(realm.id, sent["realmId"]!!.jsonPrimitive.content)
        assertEquals(5L, sent["deletedAt"]!!.jsonPrimitive.long)
    }

    @Test
    fun onceTheRelayErasedTheRealm_theAllowanceIsReleased_andNoRenewalReservesItAgain() = appTest { client ->
        val realm = newRealm()
        val session = client.ownerWithShare("done@example.com", realm, 2 * gib)
        relayReply = RealmRelease.RelayReply(200, """{"state":"erased","deletedAt":5}""")

        val response = client.release(realm)

        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertEquals(0L, store.totalRealmAllowanceBytes(accountIdOf("done@example.com")))
        assertTrue(store.isRealmReleased(realm.id))
        assertTrue(store.pendingRealmReleases().isEmpty())

        // A stale owner device's renewal.
        val renewal = client.reserve(session, realm, gib)
        assertEquals(HttpStatusCode.Gone, renewal.status)
        assertTrue(renewal.bodyAsText().contains("realm_released"))
        assertEquals(0L, store.totalRealmAllowanceBytes(accountIdOf("done@example.com")))

        // And a second release answers at once, without asking the relay.
        posted.clear()
        assertEquals(HttpStatusCode.OK, client.release(realm).status)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun aCancelledStop_clearsTheMark_andKeepsTheAllowance() = appTest { client ->
        val realm = newRealm()
        client.ownerWithShare("undo@example.com", realm, gib)
        relayReply = RealmRelease.RelayReply(409, """{"error":"cancelled","cancelledThrough":5}""")

        val response = client.release(realm)

        assertEquals(HttpStatusCode.Conflict, response.status)
        assertTrue(store.pendingRealmReleases().isEmpty())
        assertFalse(store.isRealmReleased(realm.id))
        assertEquals(gib, store.totalRealmAllowanceBytes(accountIdOf("undo@example.com")))
    }

    @Test
    fun anUnreachableRelay_freesNothing_andKeepsTheMark() = appTest { client ->
        val realm = newRealm()
        client.ownerWithShare("down@example.com", realm, gib)
        relayReply = null

        assertEquals(HttpStatusCode.BadGateway, client.release(realm).status)
        relayReply = RealmRelease.RelayReply(500, "")
        assertEquals(HttpStatusCode.BadGateway, client.release(realm).status)

        assertEquals(listOf(realm.id), store.pendingRealmReleases().map { it.realmId })
        assertEquals(gib, store.totalRealmAllowanceBytes(accountIdOf("down@example.com")))
    }

    @Test
    fun theSweepKeepsAsking_andReleasesOnceTheRelayHasErased() = appTest { client ->
        val realm = newRealm()
        client.ownerWithShare("sweep@example.com", realm, gib)
        client.release(realm)
        val sweeper = RealmRelease(store, relay)

        runBlocking { sweeper.sweep() }
        assertEquals(gib, store.totalRealmAllowanceBytes(accountIdOf("sweep@example.com")))
        assertEquals(2, posted.size, "the route's post and the sweep's")

        relayReply = RealmRelease.RelayReply(200, """{"state":"erased","deletedAt":5}""")
        runBlocking { sweeper.sweep() }
        assertEquals(0L, store.totalRealmAllowanceBytes(accountIdOf("sweep@example.com")))
        assertTrue(store.isRealmReleased(realm.id))

        posted.clear()
        runBlocking { sweeper.sweep() }
        assertTrue(posted.isEmpty(), "nothing left to ask")
    }

    /**
     * ⚠⚠ The route needs no session, and any fresh keypair signs a valid deletion of its own made-up realm. Nothing is
     * stored before the relay has judged it, and a refusal stores nothing.
     */
    @Test
    fun aSelfSignedDeletionTheRelayRefuses_storesNothing() = appTest { client ->
        relayReply = RealmRelease.RelayReply(403, """{"error":"not_a_share"}""")
        assertEquals(HttpStatusCode.Forbidden, client.release(newRealm()).status)
        // ⚠⚠ A 404 is no refusal: the client must ask again, never take it as final. It is not stored either.
        relayReply = RealmRelease.RelayReply(404, """{"error":"realm_not_found"}""")
        assertEquals(HttpStatusCode.BadGateway, client.release(newRealm()).status)

        assertTrue(store.pendingRealmReleases().isEmpty(), "nothing kept to retry for ever")
    }

    /** A mark kept through an outage is dropped once the relay answers that it will never erase. */
    @Test
    fun theSweepDropsAMarkTheRelayRefuses() = appTest { client ->
        val realm = newRealm()
        relayReply = null
        assertEquals(HttpStatusCode.BadGateway, client.release(realm).status)
        assertEquals(listOf(realm.id), store.pendingRealmReleases().map { it.realmId })

        relayReply = RealmRelease.RelayReply(403, """{"error":"not_a_share"}""")
        runBlocking { RealmRelease(store, relay).sweep() }

        assertTrue(store.pendingRealmReleases().isEmpty())
        assertFalse(store.isRealmReleased(realm.id))
    }

    /** ⚠ A rolled-back relay, or a wrong `REALM_RELEASE_RELAY_URL`, answers `404` for everything: the marks stay. */
    @Test
    fun aSweepAnswered404_keepsTheMark() = appTest { client ->
        val realm = newRealm()
        client.ownerWithShare("rollback@example.com", realm, gib)
        client.release(realm)
        relayReply = RealmRelease.RelayReply(404, "Not Found")

        runBlocking { RealmRelease(store, relay).sweep() }

        assertEquals(listOf(realm.id), store.pendingRealmReleases().map { it.realmId })
    }

    /** ⚠⚠ A `200` frees an allowance only when its body says this very stop was erased. */
    @Test
    fun a200ThatDoesNotSayErased_freesNothing() = appTest { client ->
        val realm = newRealm()
        client.ownerWithShare("proxy@example.com", realm, gib)
        client.release(realm)
        val sweeper = RealmRelease(store, relay)

        listOf("", "<html>ok</html>", """{"state":"holding","deletedAt":5}""", """{"state":"erased","deletedAt":4}""").forEach {
            relayReply = RealmRelease.RelayReply(200, it)
            runBlocking { sweeper.sweep() }
        }

        assertFalse(store.isRealmReleased(realm.id))
        assertEquals(gib, store.totalRealmAllowanceBytes(accountIdOf("proxy@example.com")))
    }

    /**
     * ⚠⚠ Independent review, 2026-11-25: the route needs no session, so anyone can post an old, cancelled deletion. Its
     * `409` must not drop a newer stop's mark, and an older deletion must never replace it.
     */
    @Test
    fun anOldCancelledDeletion_cannotDropANewerStopsMark() = appTest { client ->
        val realm = newRealm()
        client.ownerWithShare("newer@example.com", realm, gib)
        relayReply = RealmRelease.RelayReply(202, """{"state":"holding","deletedAt":9,"erasesAt":777}""")
        assertEquals(HttpStatusCode.Accepted, client.release(realm, deletedAt = 9L).status)

        relayReply = RealmRelease.RelayReply(409, """{"error":"cancelled","cancelledThrough":5}""")
        assertEquals(HttpStatusCode.Conflict, client.release(realm, deletedAt = 5L).status)
        relayReply = RealmRelease.RelayReply(202, """{"state":"holding","deletedAt":9,"erasesAt":777}""")
        client.release(realm, deletedAt = 5L)

        assertEquals(listOf(9L), store.pendingRealmReleases().map { it.deletedAt })
    }

    /** ⚠ No session, one relay request per call: a caller is held to a few an hour. */
    @Test
    fun theSessionlessRoute_isRateLimitedPerCaller() = appTest { client ->
        relayReply = RealmRelease.RelayReply(403, """{"error":"not_a_share"}""")
        val statuses = (1..31).map { client.release(newRealm()).status }

        assertTrue(statuses.take(30).all { it == HttpStatusCode.Forbidden })
        assertEquals(HttpStatusCode.TooManyRequests, statuses.last())
        assertEquals(30, posted.size, "the refused call never reached the relay")
    }

    @Test
    fun aMalformedBody_isABadRequest() = appTest { client ->
        val response = client.post("/commerce/entitlement/realm/release") {
            contentType(ContentType.Application.Json)
            setBody("""{"realmId":"x"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }
}
