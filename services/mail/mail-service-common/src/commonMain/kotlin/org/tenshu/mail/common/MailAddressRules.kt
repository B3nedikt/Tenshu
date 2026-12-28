package org.tenshu.mail.common

import org.tenshu.mail.MailOwnAddresses

/**
 * The one form the address registry keys an address by (`docs/proposals/mail-private-email-service.md`
 * §3.10 *The registry, bound to accounts*). The registry, the edge and the device all call this, so
 * `Ana.B+news@tenshu.me`, `ana_b@tenshu.me` and `anab@tenshu.me` reach one row wherever they are
 * looked up.
 *
 * It takes [MailOwnAddresses.normalize]'s form (one address, trimmed, lower-cased) and folds the
 * local part: a `+tag` is dropped, and `.`, `_` and `-` are removed, so a lookalike of a held
 * address cannot be claimed. `null` when it is not one address, or the local part folds to nothing.
 *
 * ⚠ The registry's form, never a way to compare foreign addresses: at another provider `ana.b` and
 * `anab` can be two people, so the user's own addresses (§3.9) stay compared as written.
 */
fun canonicalMailAddress(address: String): String? {
    val normal = MailOwnAddresses.normalize(address) ?: return null
    val at = normal.indexOf('@')
    val local = normal.substring(0, at).substringBefore('+').filterNot { it in MailAddressRules.SEPARATORS }
    if (local.isEmpty()) return null
    return local + normal.substring(at)
}

/**
 * Which addresses an account may claim (§3.10 *The registry, bound to accounts*, D20 step one).
 * The mail server enforces these; the app checks the same rules first, so it can say what is wrong
 * before asking.
 */
object MailAddressRules {

    /** The domain user addresses are on (D18). The mail server's is configuration; this is the default. */
    const val DEFAULT_DOMAIN = "tenshu.me"

    const val MIN_LOCAL_LENGTH = 3
    const val MAX_LOCAL_LENGTH = 40

    /** The separators a local part may hold, and the canonical form removes. */
    const val SEPARATORS = "._-"

    /**
     * Refused for everyone, as canonical local parts: `ad.min` and `mailer-daemon` fold onto them.
     * The mail server adds its own list on top, which grows without a code change.
     */
    val RESERVED: Set<String> = setOf(
        "abuse", "postmaster", "hostmaster", "webmaster", "admin", "administrator", "root", "security",
        "support", "help", "billing", "noreply", "mailerdaemon", "info", "privacy", "legal", "tenshu",
    )

    /** Why a claim is refused. The app words each one. */
    enum class Refusal {
        /** Not one address at all. */
        NOT_AN_ADDRESS,

        /** On a domain this registry does not hand out. */
        WRONG_DOMAIN,

        /** Fewer than [MIN_LOCAL_LENGTH] characters, written or once folded (`a.b` would hold `ab`). */
        TOO_SHORT,

        /** More than [MAX_LOCAL_LENGTH] characters. */
        TOO_LONG,

        /** A character other than `a-z`, `0-9` and [SEPARATORS]; a `+tag` included. */
        BAD_CHARACTER,

        /** Starts or ends with a separator. */
        BAD_ENDS,

        /** Two separators in a row. */
        DOUBLE_SEPARATOR,

        /** A reserved name ([RESERVED], or the server's own list). */
        RESERVED,
    }

    /**
     * Why [address] may not be claimed on [domain], or `null` when it may. [extraReserved] holds
     * further canonical local parts to refuse. Case does not matter: the address is lower-cased first.
     */
    fun claimRefusal(address: String, domain: String, extraReserved: Set<String> = emptySet()): Refusal? {
        val normal = MailOwnAddresses.normalize(address) ?: return Refusal.NOT_AN_ADDRESS
        val at = normal.indexOf('@')
        if (normal.substring(at + 1) != domain.trim().lowercase()) return Refusal.WRONG_DOMAIN
        return localPartRefusal(normal.substring(0, at), extraReserved)
    }

    /** [claimRefusal] for a local part alone, as the app's field takes it. */
    fun localPartRefusal(localPart: String, extraReserved: Set<String> = emptySet()): Refusal? {
        val local = localPart.lowercase()
        if (local.length > MAX_LOCAL_LENGTH) return Refusal.TOO_LONG
        if (local.any { !(it in 'a'..'z' || it in '0'..'9' || it in SEPARATORS) }) return Refusal.BAD_CHARACTER
        val folded = local.filterNot { it in SEPARATORS }
        if (local.length < MIN_LOCAL_LENGTH || folded.length < MIN_LOCAL_LENGTH) return Refusal.TOO_SHORT
        if (local.first() in SEPARATORS || local.last() in SEPARATORS) return Refusal.BAD_ENDS
        if (local.zipWithNext().any { (a, b) -> a in SEPARATORS && b in SEPARATORS }) return Refusal.DOUBLE_SEPARATOR
        if (folded in RESERVED || folded in extraReserved) return Refusal.RESERVED
        return null
    }
}
