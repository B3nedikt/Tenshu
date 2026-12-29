package org.tenshu.commerce

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.commerce.store.CommerceStore
import org.tenshu.commerce.store.InMemoryCommerceStore
import org.tenshu.commerce.store.Rail
import org.tenshu.core.common.entitlement.RealmMasterProof
import org.tenshu.core.common.security.AccountClosureScope
import org.tenshu.core.common.security.MailAccountKey
import org.tenshu.core.common.security.BouncyCastleEd25519Backend
import org.tenshu.core.common.security.decodeAccountClosureToken
import org.tenshu.identity.EntitlementSignature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The closure sweep as `main` builds it ([AccountClosureDelivery.overStore], `shared-realm-lifecycle.md` §7.5), and the
 * loop it runs in. ⚠⚠ The constructor's defaults ("always due", "no lock") are wrong for a real store, so these pin the
 * production wiring rather than a test's own lambdas.
 */
class AccountClosureWiringTest {
    private val day = 24L * 60 * 60 * 1000
    private val config = CommerceConfig.fromEnv { null }
    private val ed = BouncyCastleEd25519Backend()
    private val proof = RealmMasterProof(ByteArray(32) { 1 }, ByteArray(64) { 2 }, "ab".repeat(32), 100, 7)
    private val reclaimed = AccountClosureDelivery.Reply(200, """{"status":"reclaimed"}""")

    private fun minter(store: CommerceStore) = AccountClosureMinter(config, IssuerKeypair(config.issuerSeed, ed), store)

    private fun scopeOf(token: String, nowMs: Long) = decodeAccountClosureToken(token, nowMs / 1000) { _, message, signature ->
        ed.verify(EntitlementSignature.COMMERCE_PUBLIC_KEY, message, signature)
    }.scope

    /** One deleted account whose share `realm-1` is due for erasure. */
    private fun dueShare(): InMemoryCommerceStore {
        val store = InMemoryCommerceStore()
        val account = store.createAccount("owner@example.com", Rail.Free, createdAt = 0).id
        store.bindOwner(account, "personal-1", boundAt = 0)
        store.reserveRealmAllowance(account, "realm-1", 100, 1_000, 1, proof)
        store.eraseAccount(account, erasedAt = 3 * day)
        return store
    }

    /** ⚠⚠ `stillDue`: a reclaim that commits after the mint and before the post must not be posted. */
    @Test
    fun aShareReclaimedAfterTheMint_isNotPosted() = runTest {
        val store = dueShare()
        val posted = mutableListOf<String>()
        // The owner takes the share back between the mint and the post: the post re-checks the store.
        val racing = object : CommerceStore by store {
            override fun sharedRealmClosures() = store.sharedRealmClosures().also {
                store.reserveRealmAllowance(store.createAccount("back@example.com", Rail.Free, 0).id, "realm-1", 100, 1_000, 5, proof)
            }
        }
        AccountClosureDelivery.overStore(minter(racing), store) { token -> posted += token; reclaimed }.deliverOnce(nowMs = 40 * day)

        assertTrue(posted.none { scopeOf(it, 40 * day) == AccountClosureScope.SHARED_REALM }, "the reclaimed share")
        assertTrue(!store.isRealmReleased("realm-1"), "and nothing released")
    }

    /** ⚠⚠ `holdingRealm`: the relay's `reclaimed` releases the allowance for good, so the realm is no longer minted. */
    @Test
    fun anErasedShare_isReleased_andNoLongerMinted() = runTest {
        val store = dueShare()
        val delivery = AccountClosureDelivery.overStore(minter(store), store) { reclaimed }

        delivery.deliverOnce(nowMs = 40 * day)

        assertTrue(store.isRealmReleased("realm-1"))
        assertTrue(store.sharedRealmClosures().isEmpty())
    }

    /**
     * ⚠⚠ One throwing sweep must not end the loop, and with it every later one. The minting guards each kind and row
     * itself, so this throws from the one place nothing else catches: the sweep's own report.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aSweepThatThrows_isReported_andTheNextSweepRuns() = runTest {
        val store = dueShare()
        var failing = true
        val reports = mutableListOf<AccountClosureDelivery.Report>()
        val failures = mutableListOf<Exception>()
        val loop = launch {
            AccountClosureDelivery.overStore(minter(store), store) { reclaimed }.runForever(
                intervalMs = 60_000, now = { 40 * day },
                onSweep = { if (failing) error("the report failed") else reports += it },
                onFailure = { failures += it },
            )
        }
        runCurrent()
        assertEquals(1, failures.size, "the first sweep threw")
        failing = false
        advanceTimeBy(60_001)
        runCurrent()
        loop.cancel()

        assertEquals(1, reports.size, "the loop swept again")
    }

    /**
     * ⚠⚠ The review of finding 4: a failure that repeats every sweep (one kind's query, or one malformed row) must not stop
     * every other closure from being delivered.
     */
    @Test
    fun oneKindThatFailsForGood_doesNotStopTheOthers() = runTest {
        val store = dueShare()
        val personal = store.createAccount("personal@example.com", Rail.Free, createdAt = 0).id
        store.bindOwner(personal, "owner-p", boundAt = 0)
        store.closeAccount(personal, closedAt = 1_000)
        val broken = object : CommerceStore by store {
            override fun sharedRealmClosures() = error("a malformed due row")
        }

        val minted = minter(broken).mintAll(nowMs = 40 * day)

        assertEquals(listOf("owner-p"), minted.map { it.ownerId }.filter { it == "owner-p" })
        assertTrue(minted.none { it.sharedRealm })
    }

    /**
     * The mail server's sweep (`mail-private-email-service.md` §3.10 *M1b-3 as built*): one record per closed account,
     * naming the account as the registry knows it, ⚠⚠ contested closures included (another account
     * bound to the same owner must not keep a closed account's address alive), each scoped to the mail server so the
     * relay erases nothing on it. Never a shared realm's record, and never a release.
     */
    @Test
    fun theMailServerGetsEveryClosedAccount_mailScoped_andReleasesNothing() = runTest {
        val store = dueShare()
        val closed = store.createAccount("mail@example.com", Rail.Free, createdAt = 0).id
        store.bindOwner(closed, "owner-m", boundAt = 0)
        store.closeAccount(closed, closedAt = 1_000)
        // Contested: closed, while another, open account is bound to the same owner.
        val contested = store.createAccount("first@example.com", Rail.Free, createdAt = 0).id
        store.bindOwner(contested, "owner-c", boundAt = 0)
        store.closeAccount(contested, closedAt = 1_000)
        store.bindOwner(store.createAccount("second@example.com", Rail.Free, createdAt = 2_000).id, "owner-c", boundAt = 2_000)
        assertTrue(!config.accountClosureContestedMint, "whatever the relay's flag says")
        val posted = mutableListOf<String>()

        AccountClosureDelivery.toMailServer(minter(store)) { token -> posted += token; reclaimed }.deliverOnce(nowMs = 40 * day)

        val claims = posted.map { token ->
            decodeAccountClosureToken(token, 40 * day / 1000) { _, message, signature ->
                ed.verify(EntitlementSignature.COMMERCE_PUBLIC_KEY, message, signature)
            }
        }
        assertTrue(claims.all { it.scope == AccountClosureScope.MAIL_ADDRESS }, "mail-scoped, never a relay or shared realm's record")
        assertEquals(MailAccountKey.of(closed), claims.single { it.ownerId == "owner-m" }.accountWitness)
        assertEquals(MailAccountKey.of(contested), claims.single { it.ownerId == "owner-c" }.accountWitness)
        assertTrue(!store.isRealmReleased("realm-1"), "and nothing released, whatever the mail server answers")
    }
}
