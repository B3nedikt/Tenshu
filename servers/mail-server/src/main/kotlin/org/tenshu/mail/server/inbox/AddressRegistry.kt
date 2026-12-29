package org.tenshu.mail.server.inbox

/**
 * The **address registry** (`docs/proposals/mail-private-email-service.md` §3.10 *The inbox* and
 * *The registry, bound to accounts*): `address → (inbox id, key id, inbox public key)`, written by a
 * device under the account's entitlement token and read by the edge.
 *
 * Every address here is in its canonical form (`canonicalMailAddress`); the routes canonicalise
 * before they call. Which addresses may be claimed at all (the domain, the local-part rules, the
 * reserved names) is checked by the route, before [register].
 *
 * The rules this interface keeps, atomically:
 *  - An address belongs to the account that registered it ([accountKey], the
 *    `SenderAuth.requireAccount` value), which may point it at a new key or inbox: key rotation needs
 *    that, and it is not a second claim.
 *  - ⚠ **One address per account**: an account holding one address cannot claim another
 *    ([RegisterResult.Limit]) until aliases come (D20). That answer comes before any about the asked address, so such
 *    an account learns nothing about which are held.
 *  - ⚠⚠ **An address is never handed to another account.** Releasing it ([release]) or closing the account
 *    ([closeAccount]) leaves a permanent tombstone of its canonical form, and the edge finds nothing for it. For
 *    [RECLAIM_WINDOW_MS] the same account may register it again; every other claim, and its own after that, is
 *    [RegisterResult.Taken]. An address handed to someone else would receive the previous owner's password resets.
 *  - **A yearly number of new addresses** per account ([RegisterResult.YearlyLimit]), because each uses up a name for
 *    good. Registering a held one again, or taking one back, is not a new one.
 *
 * A tombstone says whose address it was only while that account may take it back ([sweep]); a new address is counted by
 * account and time, never by its name.
 *
 * ⚠⚠ The inbox id is a random capability, never an `ownerId` (§3.2), so this table links a real
 * address to an inbox and an account key, never to a sync identity.
 */
interface AddressRegistry {

    class Entry(val inboxId: String, val keyId: String, val publicKey: ByteArray)

    sealed interface RegisterResult {
        data object Registered : RegisterResult

        /** Another account holds the address, or it was given up and is not this account's to take back: 409. */
        data object Taken : RegisterResult

        /** This account already holds another address, [held]: 409 with `address_limit` and that address. */
        data class Limit(val held: String) : RegisterResult

        /** This account has registered its number of new addresses in the last [YEAR_MS]: 409 with `address_yearly_limit`. */
        data object YearlyLimit : RegisterResult
    }

    /**
     * @param heldOnly only point an address [accountKey] holds at [entry]; [RegisterResult.Taken] for any other, one it
     *   could take back included.
     */
    fun register(address: String, accountKey: String, entry: Entry, nowMs: Long, heldOnly: Boolean = false): RegisterResult

    /** What [address] is registered to, or `null` (never registered, or tombstoned). */
    fun lookup(address: String): Entry?

    /** Takes [address] off and tombstones it if [accountKey] holds it; nothing otherwise. */
    fun release(address: String, accountKey: String, nowMs: Long)

    /**
     * The account closed: takes every address [accountKey] holds off and tombstones each. Answers how
     * many; closing an account that holds none, or closing it again, changes nothing, the time an address was
     * given up included.
     */
    fun closeAccount(accountKey: String, nowMs: Long): Int

    /** Whether [address] was released or closed, and not taken back. */
    fun isTombstoned(address: String): Boolean

    /**
     * Whether [accountKey] holds [address]. ⚠ The claim rules gate new claims only: a holder
     * re-registers its address under a new key even after the rules or the reserved list changed.
     */
    fun holds(address: String, accountKey: String): Boolean

    /**
     * Forgets what no rule needs any more: whose a tombstoned address was once it cannot be taken back, and claims older
     * than [YEAR_MS]. ⚠ The rules read the times themselves, so a late sweep changes no answer.
     */
    fun sweep(nowMs: Long)

    companion object {
        /** How long the account that gave an address up may register it again. */
        const val RECLAIM_WINDOW_MS: Long = 30L * 24 * 60 * 60 * 1_000
        const val YEAR_MS: Long = 365L * 24 * 60 * 60 * 1_000

        /** New addresses one account may register in [YEAR_MS]; `0` is no limit. */
        const val DEFAULT_MAX_NEW_PER_YEAR: Int = 3
    }
}

/** In-memory [AddressRegistry]; tests and dev mode without a database. */
class MemoryAddressRegistry(private val maxNewPerYear: Int = AddressRegistry.DEFAULT_MAX_NEW_PER_YEAR) : AddressRegistry {
    private class Row(val accountKey: String, val entry: AddressRegistry.Entry)
    private class GivenUp(val accountKey: String, val atMs: Long)

    private val lock = Any()
    private val rows = HashMap<String, Row>()

    /** `null`: nobody may take it back. */
    private val tombstones = HashMap<String, GivenUp?>()

    /** When each account registered a new address. */
    private val claims = ArrayList<Pair<String, Long>>()

    override fun register(address: String, accountKey: String, entry: AddressRegistry.Entry, nowMs: Long, heldOnly: Boolean): AddressRegistry.RegisterResult =
        synchronized(lock) {
            val held = rows[address]
            if (held?.accountKey != accountKey) {
                if (heldOnly) return AddressRegistry.RegisterResult.Taken
                rows.entries.firstOrNull { it.value.accountKey == accountKey }?.let { return AddressRegistry.RegisterResult.Limit(it.key) }
                if (held != null) return AddressRegistry.RegisterResult.Taken
                val givenUp = tombstones[address]
                val takesBack = givenUp != null && givenUp.accountKey == accountKey && nowMs - givenUp.atMs < AddressRegistry.RECLAIM_WINDOW_MS
                if (address in tombstones && !takesBack) return AddressRegistry.RegisterResult.Taken
                if (!takesBack) {
                    val thisYear = claims.count { (key, at) -> key == accountKey && nowMs - at < AddressRegistry.YEAR_MS }
                    if (maxNewPerYear in 1..thisYear) return AddressRegistry.RegisterResult.YearlyLimit
                    claims += accountKey to nowMs
                }
                tombstones.remove(address)
            }
            rows[address] = Row(accountKey, entry)
            AddressRegistry.RegisterResult.Registered
        }

    override fun lookup(address: String): AddressRegistry.Entry? = synchronized(lock) { rows[address]?.entry }

    override fun release(address: String, accountKey: String, nowMs: Long) {
        synchronized(lock) {
            if (rows[address]?.accountKey == accountKey) {
                rows.remove(address)
                tombstones[address] = GivenUp(accountKey, nowMs)
            }
        }
    }

    override fun closeAccount(accountKey: String, nowMs: Long): Int = synchronized(lock) {
        val held = rows.filterValues { it.accountKey == accountKey }.keys.toList()
        held.forEach { release(it, accountKey, nowMs) }
        held.size
    }

    override fun isTombstoned(address: String): Boolean = synchronized(lock) { address in tombstones }

    override fun holds(address: String, accountKey: String): Boolean = synchronized(lock) { rows[address]?.accountKey == accountKey }

    override fun sweep(nowMs: Long) {
        synchronized(lock) {
            tombstones.replaceAll { _, givenUp -> givenUp?.takeIf { nowMs - it.atMs < AddressRegistry.RECLAIM_WINDOW_MS } }
            claims.removeAll { (_, at) -> nowMs - at >= AddressRegistry.YEAR_MS }
        }
    }
}

/** 32 lower-case hex characters: an inbox id, as the device mints it. */
fun isValidInboxId(value: String?): Boolean =
    value != null && value.length == 32 && value.all { it in '0'..'9' || it in 'a'..'f' }

/** 16 lower-case hex characters: an inbox key id. */
fun isValidInboxKeyId(value: String?): Boolean =
    value != null && value.length == 16 && value.all { it in '0'..'9' || it in 'a'..'f' }
