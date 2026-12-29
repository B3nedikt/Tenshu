package org.tenshu.mail.server.routing

import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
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
import org.tenshu.mail.server.EdgeAuth
import org.tenshu.mail.server.SenderAuth
import org.tenshu.mail.server.TestIssuer
import org.tenshu.mail.server.MailServerConfig
import org.tenshu.mail.server.devConfig
import org.tenshu.mail.server.inbox.AddressRegistry
import org.tenshu.mail.server.inbox.AddressRegistry.Companion.RECLAIM_WINDOW_MS
import org.tenshu.mail.server.inbox.AddressRegistry.Companion.YEAR_MS
import org.tenshu.mail.server.inbox.AddressRegistry.RegisterResult.Limit
import org.tenshu.mail.server.inbox.AddressRegistry.RegisterResult.Registered
import org.tenshu.mail.server.inbox.AddressRegistry.RegisterResult.Taken
import org.tenshu.mail.server.inbox.AddressRegistry.RegisterResult.YearlyLimit
import org.tenshu.mail.server.inbox.MemoryAddressRegistry
import org.tenshu.mail.server.module
import org.tenshu.mail.server.storage.MailDatabase
import org.tenshu.mail.server.storage.SqliteAddressRegistry
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The address registry (`mail-private-email-service.md` §3.10 *The inbox*, and M1b-3's *The registry,
 * bound to accounts*): one test per rule.
 */
class RegistryRoutingTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val inboxA = "00112233445566778899aabbccddeeff"
    private val inboxB = "ffeeddccbbaa99887766554433221100"
    private val key = ByteArray(32) { it.toByte() }
    private val edgeSecret = "edge-secret-for-tests"
    private val edgeHash = EdgeAuth.sha256(edgeSecret.encodeToByteArray()).joinToString("") { "%02x".format(it) }

    private fun config(dev: Boolean = true) =
        if (dev) devConfig().copy(edgeCredentialSha256Hex = edgeHash) else MailServerConfig(devMode = false, entitlementIssuerPublicKeyB64 = "AAAA", edgeCredentialSha256Hex = edgeHash)

    private suspend fun ApplicationTestBuilder.register(address: String, inbox: String, account: String?, keyId: String = "0011223344556677", heldOnly: Boolean = false, key: ByteArray = this@RegistryRoutingTest.key): HttpResponse =
        client.post("/registry") {
            account?.let { header("X-Dev-Sender", it) }
            contentType(ContentType.Application.Json)
            setBody("""{"address":"$address","inboxId":"$inbox","keyId":"$keyId","publicKey":"${Base64.getEncoder().encodeToString(key)}"${if (heldOnly) ""","heldOnly":true""" else ""}}""")
        }

    private suspend fun ApplicationTestBuilder.lookup(address: String, credential: String? = edgeSecret): HttpResponse =
        client.post("/registry/lookup") {
            credential?.let { header(EdgeAuth.EDGE_HEADER, it) }
            contentType(ContentType.Application.Json)
            setBody("""{"address":"$address"}""")
        }

    private suspend fun ApplicationTestBuilder.release(address: String, account: String?): HttpResponse =
        client.post("/registry/release") {
            account?.let { header("X-Dev-Sender", it) }
            contentType(ContentType.Application.Json)
            setBody("""{"address":"$address"}""")
        }

    /**
     * ⚠ Only the holder's release removes an address, and every release answers alike, so another
     * account learns nothing from one about who holds it.
     */
    @Test
    fun onlyTheHolderReleasesAnAddress_andTheAnswerSaysNothingAboutWho() = testApplication {
        application { module(config()) }
        register("ana@tenshu.example", inboxA, "ana")
        assertEquals(HttpStatusCode.NoContent, release("Ana@Tenshu.Example", "eve").status)
        assertEquals(HttpStatusCode.OK, lookup("ana@tenshu.example").status, "another account's release removes nothing")
        assertEquals(HttpStatusCode.NoContent, release("nobody@tenshu.example", "eve").status, "the same answer for an address nobody holds")

        assertEquals(HttpStatusCode.NoContent, release("Ana@Tenshu.Example", "ana").status)
        assertEquals(HttpStatusCode.NotFound, lookup("ana@tenshu.example").status)
    }

    /**
     * ⚠⚠ Without a budget one account asks for name after name and learns which exist. The yearly limit, off here,
     * does not stop that: a refused name is not a new address. The holder pointing its address at a new key spends nothing: that is how a leaked key is replaced.
     */
    @Test
    fun anAccountTriesOnlySoManyNamesADay_andRotatingItsKeyIsNoTry() = testApplication {
        var now = 1_800_000_000_000L
        application { module(config().copy(maxNewAddressesPerYear = 0), nowEpochMillis = { now }) }
        register("bob@tenshu.example", inboxB, "bob")
        repeat(CLAIMS_PER_ACCOUNT_PER_DAY - 1) {
            assertEquals(HttpStatusCode.NoContent, register("name$it@tenshu.example", inboxA, "eve").status)
            release("name$it@tenshu.example", "eve")
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, register("admin@tenshu.example", inboxA, "eve").status, "not a claim, so no try")
        assertEquals(HttpStatusCode.Conflict, register("bob@tenshu.example", inboxA, "eve").status, "a taken name is one")
        val refused = register("name@tenshu.example", inboxA, "eve")
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertTrue(refused.headers["Retry-After"]!!.toLong() in 1..86_400)
        assertNull(lookupOrNull("name@tenshu.example"))

        repeat(CLAIMS_PER_ACCOUNT_PER_DAY + 1) {
            assertEquals(HttpStatusCode.NoContent, register("bob@tenshu.example", inboxB, "bob", keyId = "00112233445566%02x".format(it)).status)
        }
        now += 48L * 60 * 1_000
        assertEquals(HttpStatusCode.Conflict, register("bob@tenshu.example", inboxA, "eve").status, "one more after 48 minutes")
        assertEquals(HttpStatusCode.TooManyRequests, register("name@tenshu.example", inboxA, "eve").status, "and only one")
        now += 24L * 60 * 60 * 1_000
        assertEquals(HttpStatusCode.NoContent, register("name@tenshu.example", inboxA, "eve").status)
    }

    private suspend fun ApplicationTestBuilder.lookupOrNull(address: String): HttpResponse? =
        lookup(address).takeIf { it.status == HttpStatusCode.OK }

    /**
     * ⚠⚠ A released address is never another account's: its canonical form is tombstoned, and a claim of it, in any
     * form, answers `taken`. The account that released it has 30 days to take it back, and is then refused as well.
     */
    @Test
    fun aReleasedAddressGoesBackToItsAccountFor30Days_andNeverToAnother() = testApplication {
        var now = 1_800_000_000_000L
        application { module(config(), nowEpochMillis = { now }) }
        register("ana.b@tenshu.example", inboxA, "ana")
        release("ana.b@tenshu.example", "ana")
        assertEquals(HttpStatusCode.NotFound, lookup("ana.b+news@tenshu.example").status, "the edge refuses it as unknown")

        for (form in listOf("ana.b@tenshu.example", "anab@tenshu.example")) {
            val refused = register(form, inboxB, "eve")
            assertEquals(HttpStatusCode.Conflict, refused.status, form)
            assertEquals(ADDRESS_TAKEN, errorOf(refused), "nothing more specific than taken")
        }
        now += AddressRegistry.RECLAIM_WINDOW_MS - 1
        assertEquals(HttpStatusCode.NoContent, register("ana-b@tenshu.example", inboxB, "ana").status, "its own, in any form")
        assertEquals(HttpStatusCode.OK, lookup("ana.b@tenshu.example").status)

        release("ana.b@tenshu.example", "ana")
        now += AddressRegistry.RECLAIM_WINDOW_MS
        assertEquals(ADDRESS_TAKEN, errorOf(register("ana.b@tenshu.example", inboxA, "ana")), "30 days on, nobody's")
        // The account holds nothing now, so it may claim another.
        assertEquals(HttpStatusCode.NoContent, register("ana.c@tenshu.example", inboxA, "ana").status)
    }

    /** ⚠⚠ Every new address uses up a name for good, so an account has only so many a year. */
    @Test
    fun anAccountGetsOnlySoManyNewAddressesAYear() = testApplication {
        var now = 1_800_000_000_000L
        application { module(config().copy(maxNewAddressesPerYear = 2), nowEpochMillis = { now }) }
        for (name in listOf("first", "second")) {
            assertEquals(HttpStatusCode.NoContent, register("$name@tenshu.example", inboxA, "eve").status)
            release("$name@tenshu.example", "eve")
        }
        val refused = register("third@tenshu.example", inboxA, "eve")
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals(ADDRESS_YEARLY_LIMIT, errorOf(refused))
        assertEquals(HttpStatusCode.NoContent, register("third@tenshu.example", inboxA, "ben").status, "another account's number is its own")

        assertEquals(HttpStatusCode.NoContent, register("first@tenshu.example", inboxA, "eve").status, "its own back is not a new one")
        release("first@tenshu.example", "eve")
        now += AddressRegistry.YEAR_MS
        assertEquals(HttpStatusCode.NoContent, register("fourth@tenshu.example", inboxA, "eve").status)
    }

    /**
     * ⚠⚠ A key rotation points only what the account holds at the new key: one device's *Remove* is not undone by
     * another that has not synced it. It is no claim, so it neither spends the budget nor says why it was refused.
     */
    @Test
    fun aHeldOnlyRequestClaimsNothing_andSpendsNoTry() = testApplication {
        application { module(config()) }
        register("ana@tenshu.example", inboxA, "ana")
        assertEquals(HttpStatusCode.NoContent, register("ana@tenshu.example", inboxB, "ana", heldOnly = true).status)
        assertEquals(inboxB, json.decodeFromString<LookupAddressResponse>(lookup("ana@tenshu.example").bodyAsText()).inboxId)
        release("ana@tenshu.example", "ana")
        repeat(CLAIMS_PER_ACCOUNT_PER_DAY + 1) {
            for (name in listOf("ana", "postmaster", "free")) {
                assertEquals(ADDRESS_TAKEN, errorOf(register("$name@tenshu.example", inboxA, "ana", heldOnly = true)), name)
            }
        }
        assertEquals(HttpStatusCode.NotFound, lookup("ana@tenshu.example").status)
        assertEquals(HttpStatusCode.NoContent, register("ana@tenshu.example", inboxA, "ana").status, "still the account's to take back")
    }

    private suspend fun errorOf(response: HttpResponse): String? =
        runCatching { json.decodeFromString<Map<String, String>>(response.bodyAsText())["error"] }.getOrNull()

    /** One canonical form: a claim, a lookup and a release in any lookalike reach the same row. */
    @Test
    fun lookalikesAndTagsAreOneAddress() = testApplication {
        application { module(config()) }
        assertEquals(HttpStatusCode.NoContent, register("Ana.B@Tenshu.Example", inboxA, "ana").status)
        for (form in listOf("anab@tenshu.example", "ana_b@tenshu.example", "a-n-a-b@tenshu.example", "ana.b+news@tenshu.example")) {
            assertEquals(HttpStatusCode.OK, lookup(form).status, form)
        }
        val lookalike = register("ana_b@tenshu.example", inboxB, "eve")
        assertEquals(HttpStatusCode.Conflict, lookalike.status)
        assertEquals(ADDRESS_TAKEN, errorOf(lookalike))
        // The holder's release in another form releases it.
        release("a-n-a-b@tenshu.example", "ana")
        assertEquals(HttpStatusCode.NotFound, lookup("ana.b@tenshu.example").status)
    }

    @Test
    fun onlyTheConfiguredDomainIsClaimable() = testApplication {
        application { module(config().copy(mailDomain = "tenshu.me")) }
        val elsewhere = register("ana@tenshu.example", inboxA, "ana")
        assertEquals(HttpStatusCode.BadRequest, elsewhere.status)
        assertEquals(ADDRESS_NOT_ALLOWED, errorOf(elsewhere))
        assertEquals(HttpStatusCode.BadRequest, register("ana@gmail.com", inboxA, "ana").status)
        assertEquals(HttpStatusCode.NoContent, register("ana@tenshu.me", inboxA, "ana").status)
    }

    @Test
    fun theDomainIsTenshuMe_andTheTestDomainOnlyInDevMode() {
        assertEquals("tenshu.me", MailServerConfig(devMode = false).claimableDomain)
        assertEquals("tenshu.example", MailServerConfig(devMode = true).claimableDomain)
        assertEquals("tenshu.me", MailServerConfig.fromEnv { if (it == "DEV_MODE") "true" else if (it == "MAIL_DOMAIN") " Tenshu.ME " else null }.claimableDomain)
    }

    @Test
    fun theLocalPartRulesAreKept() = testApplication {
        application { module(config()) }
        for (refused in listOf("an", "a.b", "a".repeat(41), "ana+news", ".ana", "ana-", "ana..b", "ana_-b", "anä")) {
            val response = register("$refused@tenshu.example", inboxA, "ana")
            assertEquals(HttpStatusCode.BadRequest, response.status, refused)
            assertEquals(ADDRESS_NOT_ALLOWED, errorOf(response), refused)
        }
        assertEquals(HttpStatusCode.NotFound, lookup("ana@tenshu.example").status, "nothing registered")
        assertEquals(HttpStatusCode.NoContent, register("a".repeat(40) + "@tenshu.example", inboxA, "ana").status)
    }

    @Test
    fun reservedNamesAreRefused_inAnyForm_andTheListGrowsByConfiguration() = testApplication {
        application { module(config().copy(reservedAddressNames = MailServerConfig.reservedNamesOf(" Sta.tus, ops@x "))) }
        for (name in listOf("admin", "ad.min", "a-buse", "postmaster", "Mailer-Daemon", "no_reply", "tenshu", "status", "s-t-a-t-u-s", "ops")) {
            val response = register("$name@tenshu.example", inboxA, "ana")
            assertEquals(HttpStatusCode.UnprocessableEntity, response.status, name)
            assertEquals(ADDRESS_RESERVED, errorOf(response), name)
        }
        assertEquals(HttpStatusCode.NoContent, register("adminton@tenshu.example", inboxA, "ana").status)
    }

    /** ⚠ One address per account; moving it to a new key is not a second claim (key rotation needs that). */
    @Test
    fun anAccountHoldsOneAddress() = testApplication {
        application { module(config()) }
        assertEquals(HttpStatusCode.NoContent, register("ana@tenshu.example", inboxA, "ana").status)
        val second = register("ana.second@tenshu.example", inboxA, "ana")
        assertEquals(HttpStatusCode.Conflict, second.status)
        assertEquals(ADDRESS_LIMIT, errorOf(second))
        // ⚠ By name: an account on a new realm has no other way to learn what it holds.
        assertEquals("ana@tenshu.example", json.parseToJsonElement(second.bodyAsText()).jsonObject["address"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.NotFound, lookup("anasecond@tenshu.example").status)

        assertEquals(HttpStatusCode.NoContent, register("ana@tenshu.example", inboxB, "ana", keyId = "8899aabbccddeeff").status)
        assertEquals(inboxB, json.decodeFromString<LookupAddressResponse>(lookup("ana@tenshu.example").bodyAsText()).inboxId)
        // ⚠ The same answer for a name another account holds or gave up: an account with an address learns nothing of others.
        register("ben@tenshu.example", inboxB, "ben")
        assertEquals(ADDRESS_LIMIT, errorOf(register("ben@tenshu.example", inboxA, "ana")))
        release("ben@tenshu.example", "ben")
        assertEquals(ADDRESS_LIMIT, errorOf(register("ben@tenshu.example", inboxA, "ana")))
    }

    private val issuer = TestIssuer()

    private fun closureConfig() = devConfig().copy(edgeCredentialSha256Hex = edgeHash, entitlementIssuerPublicKeyB64 = issuer.publicKeyB64)

    private suspend fun ApplicationTestBuilder.registerWithToken(address: String, token: String): HttpResponse =
        client.post("/registry") {
            header(SenderAuth.ENTITLEMENT_HEADER, token)
            contentType(ContentType.Application.Json)
            setBody("""{"address":"$address","inboxId":"$inboxA","keyId":"0011223344556677","publicKey":"${Base64.getEncoder().encodeToString(key)}"}""")
        }

    private suspend fun ApplicationTestBuilder.close(record: String): HttpResponse =
        client.post("/registry/closure") { setBody(record) }

    /**
     * ⚠⚠ Closing the account tombstones its address. Commerce posts the closure record it posts to the
     * relay, which names the key the account registered under.
     */
    @Test
    fun aClosedAccountsAddressIsTombstoned_byCommercesClosureRecord() = testApplication {
        application { module(closureConfig(), nowEpochMillis = { TestIssuer.NOW_MS }) }
        assertEquals(HttpStatusCode.NoContent, registerWithToken("alice@tenshu.example", issuer.registryToken("alice")).status)
        assertEquals(HttpStatusCode.NoContent, registerWithToken("bob@tenshu.example", issuer.registryToken("bob")).status)

        assertEquals(HttpStatusCode.NoContent, close(issuer.closure(accountWitness = "account-alice")).status)
        assertEquals(HttpStatusCode.NotFound, lookup("alice@tenshu.example").status)
        assertEquals(HttpStatusCode.OK, lookup("bob@tenshu.example").status, "only the closed account's")
        // Re-posted every sweep: idempotent.
        assertEquals(HttpStatusCode.NoContent, close(issuer.closure(accountWitness = "account-alice")).status)

        val again = registerWithToken("alice@tenshu.example", issuer.registryToken("new", ownerId = "owner-alice"))
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals(ADDRESS_TAKEN, errorOf(again))
    }

    /**
     * ⚠⚠ The registry knows the account, not its sync identity: one that starts fresh on a new owner still holds its one
     * address, and may point it at its new inbox. A token that names only the owner is refused, never counted as another account.
     */
    @Test
    fun anAccountThatStartsFreshIsStillTheSameAccount() = testApplication {
        application { module(closureConfig(), nowEpochMillis = { TestIssuer.NOW_MS }) }
        assertEquals(HttpStatusCode.NoContent, registerWithToken("alice@tenshu.example", issuer.registryToken("alice", ownerId = "owner-1")).status)

        val fresh = issuer.registryToken("alice", ownerId = "owner-2")
        assertEquals(ADDRESS_LIMIT, errorOf(registerWithToken("second@tenshu.example", fresh)))
        assertEquals(HttpStatusCode.NoContent, registerWithToken("alice@tenshu.example", fresh).status)

        for (answer in listOf(registerWithToken("third@tenshu.example", issuer.token()), releaseWithToken("alice@tenshu.example", issuer.token()))) {
            assertEquals(HttpStatusCode.Forbidden, answer.status)
            assertEquals("entitlement_names_no_account", errorOf(answer))
        }
        assertEquals(HttpStatusCode.OK, lookup("alice@tenshu.example").status)
    }

    private suspend fun ApplicationTestBuilder.releaseWithToken(address: String, token: String): HttpResponse =
        client.post("/registry/release") {
            header(SenderAuth.ENTITLEMENT_HEADER, token)
            contentType(ContentType.Application.Json)
            setBody("""{"address":"$address"}""")
        }

    @Test
    fun aClosureRecordMustBeCommercesAndCurrent() = testApplication {
        application { module(closureConfig(), nowEpochMillis = { TestIssuer.NOW_MS }) }
        registerWithToken("alice@tenshu.example", issuer.registryToken())

        val stranger = TestIssuer("someone-else")
        assertEquals(HttpStatusCode.Unauthorized, close(stranger.closure()).status)
        assertEquals(HttpStatusCode.Unauthorized, close(issuer.closure(issuedAtSec = TestIssuer.NOW_SEC - 7_200, expiresAtSec = TestIssuer.NOW_SEC - 1)).status)
        assertEquals(HttpStatusCode.Unauthorized, close("not.a.record").status)
        // An entitlement token is not a closure record.
        assertEquals(HttpStatusCode.Unauthorized, close(issuer.token()).status)
        // The relay's records (personal or a shared realm's), or one with no witness, act on nothing here.
        assertEquals(HttpStatusCode.UnprocessableEntity, close(issuer.closure(scope = null)).status)
        assertEquals(HttpStatusCode.UnprocessableEntity, close(issuer.closure(scope = "shared_realm")).status)
        assertEquals(HttpStatusCode.UnprocessableEntity, close(issuer.closure(accountWitness = null)).status)
        assertEquals(HttpStatusCode.OK, lookup("alice@tenshu.example").status, "none of them closed anything")
    }

    /**
     * ⚠ The rules gate new claims only: the holder re-registers its address under a new key (key
     * rotation) after the reserved list grew, and nobody else may claim the name.
     */
    @Test
    fun theHolderKeepsItsAddress_whenTheReservedListGrows() {
        val shared = MemoryAddressRegistry()
        testApplication { application { module(config(), addressRegistry = shared) }
            assertEquals(HttpStatusCode.NoContent, register("sta.tus@tenshu.example", inboxA, "ana").status)
        }
        testApplication {
            application { module(config().copy(reservedAddressNames = setOf("status")), addressRegistry = shared) }
            assertEquals(HttpStatusCode.NoContent, register("sta.tus@tenshu.example", inboxB, "ana", keyId = "8899aabbccddeeff").status)
            assertEquals(inboxB, json.decodeFromString<LookupAddressResponse>(lookup("status@tenshu.example").bodyAsText()).inboxId)
            release("status@tenshu.example", "ana")
            assertEquals(HttpStatusCode.UnprocessableEntity, register("status@tenshu.example", inboxA, "ben").status)
        }
    }

    /** ⚠⚠ Durable: what an account gave up, and how many it has had, outlive the database being reopened. */
    @Test
    fun theRulesSurviveAReopen() {
        val file = java.io.File.createTempFile("mail-registry", ".db").also { it.deleteOnExit() }
        val url = "jdbc:sqlite:${file.absolutePath}"
        SqliteAddressRegistry(MailDatabase(url), maxNewPerYear = 1).apply {
            assertEquals(Registered, register("ana@x.example", "a:ana", entry, 1))
            release("ana@x.example", "a:ana", 2)
        }
        val reopened = SqliteAddressRegistry(MailDatabase(url), maxNewPerYear = 1)
        assertTrue(reopened.isTombstoned("ana@x.example"))
        assertEquals(Taken, reopened.register("ana@x.example", "a:eve", entry, 3))
        assertEquals(YearlyLimit, reopened.register("anab@x.example", "a:ana", entry, 3))
        assertEquals(Registered, reopened.register("ana@x.example", "a:ana", entry, 3))
    }

    /**
     * ⚠⚠ The registry keeps no history it does not need: once an address cannot be taken back nothing says whose it was,
     * and a new one is counted without its name.
     */
    @Test
    fun theSweepForgetsWhoseAnAddressWas_andChangesNoAnswer() {
        val db = MailDatabase("jdbc:sqlite::memory:")
        val registry = SqliteAddressRegistry(db, maxNewPerYear = 1)
        registry.register("ana@x.example", "a:ana", entry, 0)
        registry.release("ana@x.example", "a:ana", 10)
        fun count(sql: String) = db.withConnection { c -> c.createStatement().use { st -> st.executeQuery(sql).use { it.next(); it.getInt(1) } } }

        registry.sweep(10 + RECLAIM_WINDOW_MS - 1)
        assertEquals(1, count("SELECT COUNT(*) FROM inbox_address_tombstone WHERE account_key = 'a:ana' AND released_at = 10"))
        registry.sweep(10 + RECLAIM_WINDOW_MS)
        assertEquals(1, count("SELECT COUNT(*) FROM inbox_address_tombstone WHERE account_key IS NULL AND released_at IS NULL"))
        assertEquals(Taken, registry.register("ana@x.example", "a:ana", entry, 10 + RECLAIM_WINDOW_MS))
        registry.sweep(YEAR_MS - 1)
        assertEquals(YearlyLimit, registry.register("anab@x.example", "a:ana", entry, YEAR_MS - 1))
        registry.sweep(YEAR_MS)
        assertEquals(0, count("SELECT COUNT(*) FROM address_claim"))
        assertEquals(Registered, registry.register("anab@x.example", "a:ana", entry, YEAR_MS))
    }

    @Test
    fun withNoIssuerKey_noClosureRecordIsAccepted() = testApplication {
        application { module(config(), nowEpochMillis = { TestIssuer.NOW_MS }) }
        assertEquals(HttpStatusCode.Unauthorized, close(issuer.closure()).status)
    }

    @Test
    fun releasingNeedsACredentialAndAnAddress() = testApplication {
        application { module(config()) }
        register("ana@tenshu.example", inboxA, "ana")
        assertEquals(HttpStatusCode.Unauthorized, release("ana@tenshu.example", account = null).status)
        assertEquals(HttpStatusCode.BadRequest, release("not-an-address", "ana").status)
        assertEquals(HttpStatusCode.OK, lookup("ana@tenshu.example").status)
    }

    @Test
    fun aRegisteredAddressIsFoundByTheEdge_lowerCased() = testApplication {
        application { module(config()) }
        assertEquals(HttpStatusCode.NoContent, register("Ana@Tenshu.Example", inboxA, "ana").status)
        val found = lookup("ana@tenshu.example")
        assertEquals(HttpStatusCode.OK, found.status)
        val body = json.decodeFromString<LookupAddressResponse>(found.bodyAsText())
        assertEquals(inboxA, body.inboxId)
        assertContentEquals(key, Base64.getDecoder().decode(body.publicKey))
    }

    /** Nothing can be sealed to a low-order point, and the mail of everyone named beside its address would wait. */
    @Test
    fun aKeyNothingCanBeSealedTo_isRefused() = testApplication {
        application { module(config()) }
        val one = ByteArray(32).also { it[0] = 1 }
        for (bad in listOf(ByteArray(32), one, ByteArray(31) { 5 })) {
            assertEquals(HttpStatusCode.BadRequest, register("ana@tenshu.example", inboxA, "ana", key = bad).status)
        }
        assertEquals(HttpStatusCode.NotFound, lookup("ana@tenshu.example").status)
        assertEquals(HttpStatusCode.NoContent, register("ana@tenshu.example", inboxA, "ana").status)
    }

    @Test
    fun onlyTheEdgeMayLookAnAddressUp() = testApplication {
        application { module(config()) }
        register("ana@tenshu.example", inboxA, "ana")
        assertEquals(HttpStatusCode.Unauthorized, lookup("ana@tenshu.example", credential = null).status)
        assertEquals(HttpStatusCode.Unauthorized, lookup("ana@tenshu.example", credential = "guess").status)
        // A device's own credential opens nothing here either.
        val withToken = client.post("/registry/lookup") {
            header("X-Dev-Sender", "ana")
            contentType(ContentType.Application.Json)
            setBody("""{"address":"ana@tenshu.example"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, withToken.status)
    }

    @Test
    fun registeringNeedsACredential() = testApplication {
        application { module(config()) }
        assertEquals(HttpStatusCode.Unauthorized, register("ana@tenshu.example", inboxA, account = null).status)
        assertEquals(HttpStatusCode.NotFound, lookup("ana@tenshu.example").status)
    }

    @Test
    fun anAddressBelongsToTheFirstAccount_whichMayMoveIt() = testApplication {
        application { module(config()) }
        register("ana@tenshu.example", inboxA, "ana")
        assertEquals(HttpStatusCode.Conflict, register("ana@tenshu.example", inboxB, "eve").status)
        assertEquals(inboxA, json.decodeFromString<LookupAddressResponse>(lookup("ana@tenshu.example").bodyAsText()).inboxId)

        assertEquals(HttpStatusCode.NoContent, register("ana@tenshu.example", inboxB, "ana", keyId = "8899aabbccddeeff").status)
        val moved = json.decodeFromString<LookupAddressResponse>(lookup("ana@tenshu.example").bodyAsText())
        assertEquals(inboxB, moved.inboxId)
        assertEquals("8899aabbccddeeff", moved.keyId)
    }

    @Test
    fun malformedRegistrationsAreRefused() = testApplication {
        application { module(config()) }
        assertEquals(HttpStatusCode.BadRequest, register("not-an-address", inboxA, "ana").status)
        assertEquals(HttpStatusCode.BadRequest, register("ana@tenshu.example", "short", "ana").status)
        assertEquals(HttpStatusCode.BadRequest, register("ana@tenshu.example", inboxA, "ana", keyId = "XYZ").status)
    }

    @Test
    fun withNoEdgeCredentialConfigured_outsideDevMode_nobodyIsTheEdge() = testApplication {
        application { module(MailServerConfig(devMode = false, entitlementIssuerPublicKeyB64 = "AAAA")) }
        assertEquals(HttpStatusCode.Unauthorized, lookup("ana@tenshu.example").status)
        assertEquals(HttpStatusCode.Unauthorized, lookup("ana@tenshu.example", credential = EdgeAuth.DEV_EDGE_CREDENTIAL).status)
    }

    private val entry = AddressRegistry.Entry(inboxA, "0011223344556677", key)

    @Test
    fun theSqliteRegistryKeepsTheRules() = keepsTheRules { SqliteAddressRegistry(MailDatabase("jdbc:sqlite::memory:"), it) }

    /** The in-memory registry keeps the same rules: dev mode without a database must not differ. */
    @Test
    fun theMemoryRegistryKeepsTheRules() = keepsTheRules { MemoryAddressRegistry(it) }

    private fun keepsTheRules(open: (maxNewPerYear: Int) -> AddressRegistry) {
        val registry = open(3)
        assertEquals(Registered, registry.register("ana@x.example", "a:ana", entry, 1))
        assertEquals(Taken, registry.register("ana@x.example", "a:eve", entry, 2))
        assertEquals(Registered, registry.register("ana@x.example", "a:ana", AddressRegistry.Entry(inboxB, "0011223344556677", key), 3))
        assertEquals(inboxB, registry.lookup("ana@x.example")!!.inboxId)
        assertNull(registry.lookup("ben@x.example"))

        registry.release("ana@x.example", "a:eve", 4)
        assertEquals(inboxB, registry.lookup("ana@x.example")!!.inboxId, "only the holder releases")
        registry.release("ana@x.example", "a:ana", 4)
        assertNull(registry.lookup("ana@x.example"))

        // Nobody else's; its own again, which takes the tombstone away.
        assertTrue(registry.isTombstoned("ana@x.example"))
        assertEquals(Taken, registry.register("ana@x.example", "a:eve", entry, 5))
        assertEquals(Registered, registry.register("ana@x.example", "a:ana", entry, 5))
        assertTrue(!registry.isTombstoned("ana@x.example"))
        registry.release("ana@x.example", "a:ana", 6)
        // Held only: no claim and no taking back, whoever asks; for the address it holds, as ever.
        assertEquals(Taken, registry.register("ana@x.example", "a:ana", entry, 6, heldOnly = true))
        assertEquals(Taken, registry.register("anab@x.example", "a:ana", entry, 6, heldOnly = true))
        assertTrue(registry.isTombstoned("ana@x.example"))
        assertEquals(Registered, registry.register("anab@x.example", "a:ana", entry, 6))
        assertEquals(Taken, registry.register("anab@x.example", "a:eve", entry, 6, heldOnly = true))
        assertEquals(Registered, registry.register("anab@x.example", "a:ana", AddressRegistry.Entry(inboxB, "0011223344556677", key), 6, heldOnly = true))
        assertEquals(inboxB, registry.lookup("anab@x.example")!!.inboxId)

        // One address per account, one to take back included.
        assertEquals(Limit("anab@x.example"), registry.register("anac@x.example", "a:ana", entry, 7))
        assertEquals(Limit("anab@x.example"), registry.register("ana@x.example", "a:ana", entry, 7))
        assertEquals(Registered, registry.register("eve@x.example", "a:eve", entry, 7))
        assertEquals(Limit("anab@x.example"), registry.register("eve@x.example", "a:ana", entry, 7))
        registry.release("eve@x.example", "a:eve", 7)
        assertEquals(Limit("anab@x.example"), registry.register("eve@x.example", "a:ana", entry, 7))

        // Closing the account tombstones what it holds, and nobody else's. Closed again, the 30 days do not start over.
        assertEquals(Registered, registry.register("ben@x.example", "a:ben", entry, 8))
        assertEquals(1, registry.closeAccount("a:ana", 9))
        assertEquals(0, registry.closeAccount("a:ana", 1_000))
        assertNull(registry.lookup("anab@x.example"))
        assertTrue(registry.isTombstoned("anab@x.example"))
        assertEquals(Taken, registry.register("anab@x.example", "a:new", entry, 10))
        assertEquals(inboxA, registry.lookup("ben@x.example")!!.inboxId)
        assertTrue(!registry.isTombstoned("ben@x.example"))
        registry.sweep(9 + RECLAIM_WINDOW_MS - 1)
        assertEquals(Taken, registry.register("anab@x.example", "a:ana", entry, 9 + RECLAIM_WINDOW_MS))
        assertEquals(Registered, registry.register("anab@x.example", "a:ana", entry, 9 + RECLAIM_WINDOW_MS - 1))
        registry.release("anab@x.example", "a:ana", 11)

        // Two new ones so far: one more this year, and the number comes back one by one.
        assertEquals(Registered, registry.register("anad@x.example", "a:ana", entry, 12))
        registry.release("anad@x.example", "a:ana", 13)
        assertEquals(YearlyLimit, registry.register("anae@x.example", "a:ana", entry, YEAR_MS))
        assertEquals(Registered, registry.register("anae@x.example", "a:ana", entry, 1 + YEAR_MS))

        val unlimited = open(0)
        repeat(10) {
            assertEquals(Registered, unlimited.register("ana$it@x.example", "a:ana", entry, 1))
            unlimited.release("ana$it@x.example", "a:ana", 1)
        }
    }
}
