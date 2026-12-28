package org.tenshu.systemtest

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tenshu.commerce.AccountClosureMinter
import org.tenshu.commerce.CommerceConfig
import org.tenshu.commerce.EmailSender
import org.tenshu.commerce.EntitlementMinter
import org.tenshu.commerce.EntitlementTokenMinter
import org.tenshu.commerce.IssuerKeypair
import org.tenshu.commerce.module
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.file.system.createFolder
import org.tenshu.file.client.fileService
import org.tenshu.sync.client.syncService
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.relay.RelayConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Closing an account erases a realm on the relay, so the account must really belong to that realm
 * (threat model T-CB-15). Commerce takes the `ownerId` at sign-in on the client's word, which is why
 * these run the real commerce issuer next to the real relay, with no grace window to hide behind.
 */
class AccountClosureOwnershipSystemTest {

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
    private val closureMinter = AccountClosureMinter(commerceConfig, issuerKeypair, commerceStore)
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

    private fun closingRelay(graceMs: Long = 0) = RelayConfig(
        devMode = false,
        bindHost = "127.0.0.1",
        port = 0,
        entitlementIssuerPublicKeyB64 = Base64.Default.encode(issuerKeypair.publicKey),
        entitlementEnforce = true,
        accountClosureReclaim = true,
        accountClosureGraceMs = graceMs,
    )

    @Test
    fun aStrangerCannotErasePersonalRealmByClosingAnAccountNamingIt(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(closingRelay()).build()
        try {
            val victim = system.client("victim", TestClientRole.RealmHost)
            victim.bootstrapAsHost(deviceName = "Victim Phone")
            val realmId = victim.syncManager.currentOwnerId!!
            assertNotNull(system.realmStore.get(realmId), "the realm is on the relay")

            signUp("stranger@example.com", realmId)
            closeAndDeliver("stranger@example.com", realmId, system)

            assertRealmSurvives(system, realmId)
        } finally {
            system.shutdown()
        }
    }

    @Test
    fun aStrangerCannotEraseASharedRealmByClosingAnAccountNamingIt(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(closingRelay()).build()
        try {
            val session = AtomicReference<String?>(null)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { session.get()?.let { fetchToken(it) } },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            session.set(signUp("owner@example.com", owner.syncManager.currentOwnerId!!))
            val realmId = ((owner.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            assertNotNull(system.realmStore.get(realmId), "the shared realm is on the relay")

            signUp("stranger@example.com", realmId)
            closeAndDeliver("stranger@example.com", realmId, system)

            assertRealmSurvives(system, realmId)
        } finally {
            system.shutdown()
        }
    }

    /** The control: the deletion a person asked for still happens. */
    @Test
    fun theOwnerWhoClosesTheirAccountIsErased(): Unit = runBlocking {
        val system = TestSystem.builder().relayConfig(closingRelay()).build()
        try {
            val session = AtomicReference<String?>(null)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { session.get()?.let { fetchToken(it) } },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            val realmId = owner.syncManager.currentOwnerId!!
            session.set(signUp("owner@example.com", realmId))
            val arrivedBefore = system.syncMailbox.lastArrivalSeq
            owner.tenshuClient.fileService.defaultFileSystem.createFolder("/notes")
                .let { assertTrue(it is TResult.Success, "createFolder: $it") }
            system.advanceUntil(timeout = 15.seconds) { system.syncMailbox.lastArrivalSeq > arrivedBefore }

            closeAndDeliver("owner@example.com", realmId, system)

            assertTrue(system.realmStore.isErased(realmId), "the closed account's realm is erased")
        } finally {
            system.shutdown()
        }
    }

    /**
     * ⚠⚠ The person who deleted their account, came back on the same device and kept using the realm. The new account then
     * signs in from a fresh install, so no open account is bound to the first realm any more and commerce mints the old
     * closure again, months past its grace. The relay has seen the new account's credential on that realm and keeps it.
     */
    @Test
    fun anOwnerWhoCameBack_keepsTheirRealm_whenTheNewAccountMovesToAnotherOne(): Unit = runBlocking {
        val day = 24L * 3_600_000
        val system = TestSystem.builder().relayConfig(closingRelay(graceMs = 30 * day)).build()
        try {
            val session = AtomicReference<String?>(null)
            val owner = system.client(
                "owner",
                TestClientRole.RealmHost,
                entitlementTokenProvider = { session.get()?.let { fetchToken(it) } },
            )
            owner.bootstrapAsHost(deviceName = "Owner Laptop")
            val realmId = owner.syncManager.currentOwnerId!!
            suspend fun writeThatArrives(folder: String) {
                val arrivedBefore = system.syncMailbox.lastArrivalSeq
                owner.tenshuClient.fileService.defaultFileSystem.createFolder(folder)
                    .let { assertTrue(it is TResult.Success, "createFolder: $it") }
                system.advanceUntil(timeout = 30.seconds) { system.syncMailbox.lastArrivalSeq > arrivedBefore }
            }
            session.set(signUp("owner@example.com", realmId))
            writeThatArrives("/before")
            val first = commerceStore.findAccountByEmail("owner@example.com")!!.id
            commerceStore.eraseAccount(first, System.currentTimeMillis() - 100 * day)

            session.set(signUp("owner@example.com", realmId))
            assertTrue(commerceStore.findAccountByEmail("owner@example.com")!!.id != first, "a new account")
            writeThatArrives("/after-returning")
            assertTrue(closureMinter.mintAll(System.currentTimeMillis()).none { it.ownerId == realmId }, "bound: nothing minted")

            signUp("owner@example.com", "cd".repeat(32))
            val record = closureMinter.mintAll(System.currentTimeMillis()).single { it.ownerId == realmId }
            system.relayHttpClient.post("/sync/account/closure") { setBody(record.token) }

            assertRealmSurvives(system, realmId)
        } finally {
            system.shutdown()
        }
    }

    private fun assertRealmSurvives(system: TestSystem, realmId: String) {
        assertFalse(system.realmStore.isErased(realmId), "⚠⚠ a stranger's closure erased the realm")
        assertNotNull(system.realmStore.get(realmId), "⚠⚠ a stranger's closure removed the realm")
    }

    private suspend fun closeAndDeliver(email: String, ownerId: String, system: TestSystem) {
        val now = System.currentTimeMillis()
        commerceStore.closeAccount(commerceStore.findAccountByEmail(email)!!.id, now - 1_000)
        val record = closureMinter.mintAll(now).single { it.ownerId == ownerId }
        val response = system.relayHttpClient.post("/sync/account/closure") { setBody(record.token) }
        assertEquals(true, response.status.value in 200..299, "closure delivery: ${response.status}")
    }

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

    private suspend fun fetchToken(session: String): String = json.parseToJsonElement(
        commerce.post("/commerce/entitlement/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"sessionToken":"$session"}""")
        }.bodyAsText(),
    ).jsonObject["token"]!!.jsonPrimitive.content
}
