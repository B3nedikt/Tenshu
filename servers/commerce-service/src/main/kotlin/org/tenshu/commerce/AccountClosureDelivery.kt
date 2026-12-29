package org.tenshu.commerce

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hands freshly-minted closure records to the relay (`retention-quota-model.md` Face A / D4).
 *
 * ⚠⚠ **Delivery is a repeating sweep, not an event.** The obvious design — post once when the
 * account closes — cannot work here: the record is deliberately short-lived (see
 * [AccountClosureMinter]) and the relay stores none of it, so a single delivery would expire long
 * before the grace window it starts. Re-posting *is* the mechanism: while an account stays closed
 * commerce keeps handing over a fresh record, and the moment it reopens the sweep stops finding it
 * and the last record simply expires. Nothing has to be un-said.
 *
 * ⚠ **A failed delivery is not an error worth remembering.** There is no queue, no retry schedule
 * and no dead-letter path: the next sweep re-mints from the store, which is the durable truth. A
 * relay that was down for an hour is caught up by the following tick, and the only cost of a lost
 * post is that reclamation happens one sweep later than it could have.
 *
 * ⚠ The transport is injected as a plain suspending function so this class holds no HTTP client and
 * a test can drive it without a server.
 */
class AccountClosureDelivery(
    private val minter: AccountClosureMinter,
    /**
     * A shared realm the relay reports erased on its owner's closure (`shared-realm-lifecycle.md` §7.2, §8.1): release
     * its allowance for good (`CommerceStore.completeRealmRelease`), so its record stops being minted.
     */
    private val onSharedRealmErased: (realmId: String, nowMs: Long) -> Unit = { _, _ -> },
    /**
     * Asked right before each post (`CommerceStore.isSharedRealmClosureDue` for a shared-realm record). ⚠⚠ The sweep
     * mints every record first: a reclaim that committed since must not be posted, or the relay erases the share the
     * owner just took back and [onSharedRealmErased] releases their fresh reservation.
     */
    private val stillDue: (AccountClosureMinter.MintedClosure) -> Boolean = { true },
    /**
     * Runs a shared-realm record's re-check, post and release while holding that realm's allowance lock
     * (`CommerceStore.holdingRealmAllowance`), handing the block the release to run under it. ⚠⚠ A reservation takes the
     * same lock, so a reclaim either lands before the re-check (and the record is not posted) or waits until the relay
     * has answered and an erased realm is released; it can never slip between. Default: no lock, [onSharedRealmErased].
     */
    private val holdingRealm: suspend (realmId: String, block: suspend (release: (nowMs: Long) -> Unit) -> Reply?) -> Reply? =
        { realmId, block -> block { nowMs -> onSharedRealmErased(realmId, nowMs) } },
    /** Which records a sweep delivers: [AccountClosureMinter.mintAll] for the relay. */
    private val mint: (nowMs: Long) -> List<AccountClosureMinter.MintedClosure> = minter::mintAll,
    /**
     * Post one record; return the relay's reply, or `null` if no response came back (network
     * fault). Must not throw for a network fault — a throw is counted as `null` regardless.
     */
    private val post: suspend (token: String) -> Reply?,
) {
    /** The relay's answer to one post. */
    data class Reply(val status: Int, val body: String = "")

    /**
     * What one sweep did. **Counts only** — a record is a delete capability and is never logged, and
     * neither is the owner it names.
     *
     * [byStatus] keys each outcome by the relay's HTTP status (`null` = no response), so a sweep that
     * fails can say *how*: a run of `401`s is a signature / key / clock problem that will repeat every
     * sweep, which an `n/m delivered` line would hide as an ordinary outage.
     *
     * [held] counts, out of the `202`s, the records the relay keeps for a reason that does not end with the grace
     * ([HELD_STATUSES]). ⚠⚠ Without it a closure held for good reads as one still waiting out its 30 days.
     */
    data class Report(
        val attempted: Int,
        val byStatus: Map<Int?, Int> = emptyMap(),
        val held: Map<String, Int> = emptyMap(),
    ) {
        /** Records the relay accepted (any 2xx): `202` = within grace or [held], `200` = reclaimed. */
        val delivered: Int get() = byStatus.entries.sumOf { (status, n) -> if (status.isSuccess()) n else 0 }

        /** e.g. `2 delivered (1×202 within grace, 1×200 reclaimed), 1 failed (1×401)`. */
        fun summary(): String {
            val ok = byStatus.filterKeys { it.isSuccess() }
            val failed = byStatus.filterKeys { !it.isSuccess() }
            return buildString {
                append("$delivered delivered")
                if (ok.isNotEmpty()) append(" (${ok.render()})")
                val failedCount = attempted - delivered
                if (failedCount > 0) append(", $failedCount failed (${failed.render()})")
            }
        }

        private fun Map<Int?, Int>.render(): String =
            entries.sortedWith(compareBy(nullsLast()) { it.key }).flatMap { (status, n) ->
                when (status) {
                    null -> listOf("$n×no response")
                    202 -> listOfNotNull((n - held.values.sum()).takeIf { it > 0 }?.let { "$it×202 within grace" }) +
                        held.toSortedMap().map { (reason, count) -> "$count×202 $reason" }
                    200 -> listOf("$n×200 reclaimed")
                    else -> listOf("$n×$status")
                }
            }.joinToString(", ")

        private companion object {
            fun Int?.isSuccess(): Boolean = this != null && this in 200..299
        }
    }

    /**
     * Mint and deliver every currently-closed account's record once.
     *
     * ⚠ One failure does not abandon the rest of the sweep: the accounts are independent, and an
     * unreachable relay would otherwise starve whichever owner happened to sort first.
     */
    suspend fun deliverOnce(nowMs: Long): Report {
        val records = mint(nowMs)
        val byStatus = mutableMapOf<Int?, Int>()
        val held = mutableMapOf<String, Int>()
        var skipped = 0
        for (record in records) {
            var notDue = false
            val send: suspend (release: ((Long) -> Unit)?) -> Reply? = send@{ release ->
                if (!runCatching { stillDue(record) }.getOrDefault(false)) {
                    notDue = true
                    return@send null
                }
                // ⚠ Bounded: a shared record's post holds the realm's lock, which a reservation waits on.
                val reply = runCatching { withTimeoutOrNull(POST_TIMEOUT_MS) { post(record.token) } }.getOrNull()
                // ⚠⚠ Only a 200 that says it reclaimed: anything else at that URL (a proxy, a wrong path) frees nothing.
                if (release != null && reply?.status == 200 && reply.body.contains("\"status\":\"reclaimed\"")) {
                    runCatching { release(nowMs) }
                }
                reply
            }
            val reply = if (record.sharedRealm) {
                runCatching { holdingRealm(record.ownerId) { release -> send(release) } }.getOrNull()
            } else {
                send(null)
            }
            if (notDue) {
                skipped++
                continue
            }
            val status = reply?.status
            byStatus[status] = (byStatus[status] ?: 0) + 1
            if (status == 202) {
                HELD_STATUSES.firstOrNull { reply.body.contains("\"status\":\"$it\"") }
                    ?.let { held[it] = (held[it] ?: 0) + 1 }
            }
        }
        return Report(attempted = records.size - skipped, byStatus = byStatus, held = held)
    }

    /**
     * Sweep forever, [intervalMs] apart. Cancellation-cooperative via [delay]; intended to run on a
     * background scope for the lifetime of the process.
     *
     * ⚠ The sweep interval is unrelated to the grace window. It only bounds *how late* a due
     * reclamation starts — the relay measures grace from the recorded closure time, so a slow sweep
     * can never shorten retention, only delay the deletion.
     *
     * ⚠⚠ A sweep that throws (the store unreachable while minting, a malformed row) is reported through [onFailure]
     * and the loop sleeps and sweeps again. Left to escape, one exception ends the daemon thread for good, and with it
     * every later closure, its shared-realm erasures and their releases, while the API stays up and nothing says so.
     */
    suspend fun runForever(
        intervalMs: Long,
        now: () -> Long = System::currentTimeMillis,
        onSweep: (Report) -> Unit = {},
        onFailure: (Exception) -> Unit = { println("Account-closure sweep failed (the next sweep retries): ${it::class.simpleName}") },
    ): Nothing {
        while (true) {
            try {
                onSweep(deliverOnce(now()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // ⚠ The class only: a message could carry a record, which is a delete capability.
                runCatching { onFailure(e) }
            }
            delay(intervalMs)
        }
    }

    companion object {
        /**
         * Closure records to the **mail server**, which tombstones the closed account's address so nobody else
         * ever gets it (`mail-private-email-service.md` §3.10 *M1b-3 as built*): [AccountClosureMinter.mintForMailServer], one
         * per closed account, contested ones included, each scoped to the mail server. ⚠ Never a shared realm's record,
         * and never a release: those are the relay's alone.
         */
        fun toMailServer(
            minter: AccountClosureMinter,
            post: suspend (token: String) -> Reply?,
        ): AccountClosureDelivery = AccountClosureDelivery(
            minter = minter,
            post = post,
            mint = minter::mintForMailServer,
            stillDue = { record -> !record.sharedRealm },
        )

        /** The relay's `202` statuses other than `within_grace`. ⚠ A fixed list: nothing else of a reply is ever logged. */
        private val HELD_STATUSES = listOf("not_witnessed", "contested_held", "no_master_proof")

        /** How long one post may hold a shared realm's lock. */
        private const val POST_TIMEOUT_MS = 30_000L

        /**
         * The production wiring over [store] (`shared-realm-lifecycle.md` §7.5). ⚠⚠ Both defaults of the constructor are
         * wrong for a real store: [stillDue]'s "always due" posts a share the owner took back since the mint, and
         * [holdingRealm]'s "no lock" lets a reclaim slip between the re-check and the erasure and never releases an
         * erased realm. `AccountClosureWiringTest` pins this function, which `main` calls.
         */
        fun overStore(
            minter: AccountClosureMinter,
            store: org.tenshu.commerce.store.CommerceStore,
            post: suspend (token: String) -> Reply?,
        ): AccountClosureDelivery = AccountClosureDelivery(
            minter = minter,
            post = post,
            stillDue = { record -> !record.sharedRealm || store.isSharedRealmClosureDue(record.ownerId) },
            // §7.2: a shared realm erased on its owner's closure releases its allowance under the realm's lock, and can
            // never reserve again.
            holdingRealm = { realmId, block ->
                store.holdingRealmAllowance(realmId) { hold -> block { nowMs -> hold.completeRelease(nowMs) } }
            },
        )
    }
}
