package org.tenshu.mail

/**
 * The internet addresses the user has said are theirs (`docs/proposals/mail-private-email-service.md`
 * §3.9 *The user's own addresses*): lower-cased, at most [MAX], each at most [MAX_LENGTH]
 * characters, encoded as one space-separated string for the import operation.
 *
 * ⚠⚠ Used only to file and to name, never to trust: a message's `From` is whatever its sender
 * wrote, so mail forging the user's own address must gain nothing by it.
 */
object MailOwnAddresses {
    const val MAX = 100
    const val MAX_LENGTH = 254

    /** [address] as it is kept and compared, or `null` when it is not one address. */
    fun normalize(address: String): String? {
        val a = address.trim().lowercase()
        val at = a.indexOf('@')
        val ok = a.length in 3..MAX_LENGTH && at > 0 && at == a.lastIndexOf('@') && at < a.length - 1 &&
            a.none { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT || it in "<>,;\"" }
        return a.takeIf { ok }
    }

    fun encode(addresses: Collection<String>): String =
        addresses.mapNotNull(::normalize).distinct().sorted().take(MAX).joinToString(" ")

    fun decode(encoded: String): Set<String> =
        encoded.split(' ').asSequence().mapNotNull(::normalize).distinct().take(MAX).toSet()
}
