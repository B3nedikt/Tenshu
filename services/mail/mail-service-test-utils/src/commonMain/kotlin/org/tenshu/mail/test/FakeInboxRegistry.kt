package org.tenshu.mail.test

import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.relation.relationReference
import org.tenshu.mail.MailInboxKey
import org.tenshu.mail.MailService
import org.tenshu.mail.common.MailAddressRules
import org.tenshu.mail.common.MailInboxRegistration
import org.tenshu.mail.common.MailInboxRegistry
import org.tenshu.mail.common.MailRelayException
import org.tenshu.mail.common.canonicalMailAddress

/**
 * An in-memory address registry with the mail server's semantics (`:mail-server`'s
 * `AddressRegistry` and `RegistryRouting`, `mail-private-email-service.md` §3.10 *The registry, bound
 * to accounts*): addresses are keyed by `canonicalMailAddress`; a claim must pass
 * `MailAddressRules.claimRefusal` on [domain]; an address belongs to the first account that claims
 * it, which may point it elsewhere; an account holds one address and registers [newPerYear] new ones
 * a year; and a released or closed address is tombstoned, claimable by its former account alone
 * until [RECLAIM_WINDOW_MS] have passed on [nowMs]. [forAccount] is one account's view, as its entitlement
 * token gives it.
 */
class FakeInboxRegistry(
    private val domain: String = "tenshu.example",
    /** The server's limit is one; a test of several addresses per account (aliases, rows from before the limit) raises it. */
    private val addressesPerAccount: Int = 1,
    private val newPerYear: Int = 3,
) {
    private class Row(val account: String, val registration: MailInboxRegistration)

    private val rows = HashMap<String, Row>()
    private class GivenUp(val account: String, val atMs: Long)

    private val tombstones = HashMap<String, GivenUp>()

    /** When each account registered a new address. */
    private val claims = ArrayList<Pair<String, Long>>()

    /** The server's clock. */
    var nowMs: Long = 0L

    /** While set, every registration and release fails this way, as an unreachable or refusing server does. */
    var failWith: MailRelayException.Kind? = null

    /**
     * While set, a registration of an address it answers a kind for fails that way, and the rest
     * succeed: a server that goes away part way through several registrations.
     */
    var failRegistrationOf: ((address: String) -> MailRelayException.Kind?)? = null

    /** Every address registered, in order, successful or not. */
    val registrationAttempts = ArrayList<String>()

    /** What [address] is registered to, as the edge would read it: in any form that folds onto it. */
    fun lookup(address: String): MailInboxRegistration? = canonicalMailAddress(address)?.let { rows[it]?.registration }

    /** Whether [address] was released or closed, and not taken back. */
    fun isTombstoned(address: String): Boolean = canonicalMailAddress(address) in tombstones

    /** Commerce's closure record for [account] arrived: its addresses are taken off. */
    fun closeAccount(account: String) {
        val held = rows.filterValues { it.account == account }.keys.toList()
        held.forEach { rows.remove(it); tombstones[it] = GivenUp(account, nowMs) }
    }

    fun forAccount(account: String): MailInboxRegistry = object : MailInboxRegistry {
        override suspend fun register(address: String, registration: MailInboxRegistration, heldOnly: Boolean) {
            registrationAttempts += address
            failWith?.let { throw MailRelayException(it, "register: $it") }
            failRegistrationOf?.invoke(address)?.let { throw MailRelayException(it, "register $address: $it") }
            val canonical = canonicalMailAddress(address) ?: throw MailRelayException(MailRelayException.Kind.NOT_ALLOWED, "not an address")
            val held = rows[canonical]
            if (heldOnly && held?.account != account) throw MailRelayException(MailRelayException.Kind.TAKEN, "not held")
            // As the server: the rules bind a claim, not the holder re-registering (a key rotation).
            if (held?.account != account) {
                when (MailAddressRules.claimRefusal(address, domain)) {
                    null -> Unit
                    MailAddressRules.Refusal.RESERVED -> throw MailRelayException(MailRelayException.Kind.RESERVED, "reserved")
                    else -> throw MailRelayException(MailRelayException.Kind.NOT_ALLOWED, "not allowed")
                }
                val own = rows.filterValues { it.account == account }.keys
                if (own.size >= addressesPerAccount) throw MailRelayException(MailRelayException.Kind.LIMIT, "limit", heldAddress = own.first())
                tombstones[canonical]?.let {
                    if (it.account != account || nowMs - it.atMs >= RECLAIM_WINDOW_MS) throw MailRelayException(MailRelayException.Kind.TAKEN, "taken")
                }
            }
            if (held != null && held.account != account) throw MailRelayException(MailRelayException.Kind.TAKEN, "taken")
            if (held == null && tombstones.remove(canonical) == null) {
                if (claims.count { it.first == account && nowMs - it.second < YEAR_MS } >= newPerYear) throw MailRelayException(MailRelayException.Kind.YEARLY_LIMIT, "yearly limit")
                claims += account to nowMs
            }
            rows[canonical] = Row(account, registration)
        }

        override suspend fun release(address: String) {
            failWith?.let { throw MailRelayException(it, "release: $it") }
            val canonical = canonicalMailAddress(address) ?: return
            if (rows[canonical]?.account == account) {
                rows.remove(canonical)
                tombstones[canonical] = GivenUp(account, nowMs)
            }
        }
    }

    companion object {
        /** The server's `AddressRegistry.RECLAIM_WINDOW_MS`. */
        const val RECLAIM_WINDOW_MS: Long = 30L * 24 * 60 * 60 * 1_000
        private const val YEAR_MS: Long = 365L * 24 * 60 * 60 * 1_000
    }
}

/** Every inbox key row this proxy holds. */
fun TestProxy.inboxKeys(): List<MailInboxKey> =
    (sessionContext.database.getArrayData(
        sessionContext.relationReference(MailService.Relations.INBOX_KEYS)
    )?.toList() ?: emptyList()).filterIsInstance<MailInboxKey>()
