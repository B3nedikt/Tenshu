package org.tenshu.mail

/**
 * One party to a message: its sender, a recipient, or a reply-to
 * (`docs/proposals/mail-private-email-service.md` §3.6, *Toward parity*).
 *
 * Exactly one of [fingerprint] and [address] is set: a contact from the invitation handshake is
 * named by its contact key fingerprint, anyone else (mail from or to the internet, M1 on) by an
 * internet address.
 *
 * ## Why a codec and not a list field
 *
 * [MailMessage.parties] stores the parties as one canonically encoded string ([encode]/[decode]),
 * the module's `Event.exceptionDates` precedent, not as a `list(of = …)` field. A composite list
 * field needs its own row key and per-entry keys before the database can address it, and a merger
 * must read it with `resolveListField` (ADR 0024). The parties of one version of a message's
 * content are fixed with it and never merged entry by entry, so one string the content comparison
 * can order is enough.
 *
 * ⚠⚠ **The encoding is stored, so it is part of the row's shape.** Changing [encode] is a reshape.
 */
data class MailParty(
    /** One of [Role]. */
    val role: String,
    /** The contact key fingerprint, or `""` for an internet party. */
    override val fingerprint: String = "",
    /** The internet address, or `""` for a contact. */
    override val address: String = "",
    /** The name to show; may be `""`. */
    val displayName: String = "",
) : MailRowParty {
    object Role {
        const val FROM = "FROM"
        const val TO = "TO"
        const val CC = "CC"
        const val BCC = "BCC"
        const val REPLY_TO = "REPLY_TO"

        val ALL: Set<String> = setOf(FROM, TO, CC, BCC, REPLY_TO)
    }

    /**
     * Whether this party can be stored: a role of the right **form**, exactly one of fingerprint
     * or address, no whitespace in either, and no separator or control character anywhere.
     *
     * ⚠⚠ **Form only, not a known [Role].** A newer client may add a role without a version bump;
     * judged by [Role.ALL], every device one version behind would drop that party on its next
     * write of the row and sync the loss to every device — the unknown-folder bug again
     * ([MailFolder.isWellFormed]). What this version may *write* is [isKnownRole], checked where a
     * party is written (`SaveMailDraft`).
     */
    val isWellFormed: Boolean
        get() = role.isNotEmpty() && role.length <= MAX_ROLE_LENGTH && role.all { it in 'A'..'Z' || it == '_' } &&
            (fingerprint.isEmpty() != address.isEmpty()) &&
            fingerprint.none(Char::isWhitespace) &&
            address.none(Char::isWhitespace) &&
            listOf(role, fingerprint, address, displayName).all { value -> value.none(Char::isISOControl) }

    /** Whether this version knows the role, and so may write a party with it. */
    val isKnownRole: Boolean get() = role in Role.ALL

    companion object {
        private const val MAX_ROLE_LENGTH = 32
        private const val FIELD_SEPARATOR = '\u001F'
        private const val PARTY_SEPARATOR = '\u001E'

        /**
         * The canonical stored form: each party's four fields joined by U+001F, parties joined by
         * U+001E, in the order given, exact duplicates dropped. `""` for no parties.
         *
         * ⚠ Throws on a party that is not [isWellFormed]: it would not survive [decode].
         */
        fun encode(parties: Iterable<MailParty>): String =
            parties
                .onEach { require(it.isWellFormed) { "A mail party is not well formed." } }
                .distinct()
                .joinToString(PARTY_SEPARATOR.toString()) {
                    listOf(it.role, it.fingerprint, it.address, it.displayName)
                        .joinToString(FIELD_SEPARATOR.toString())
                }

        /**
         * The parties in a stored string. ⚠ Never throws: an entry that is not four fields, or not
         * well formed, is dropped rather than shown as someone it is not.
         */
        fun decode(encoded: String): List<MailParty> =
            if (encoded.isEmpty()) {
                emptyList()
            } else {
                encoded.split(PARTY_SEPARATOR).mapNotNull { entry ->
                    val fields = entry.split(FIELD_SEPARATOR)
                    if (fields.size != 4) return@mapNotNull null
                    MailParty(fields[0], fields[1], fields[2], fields[3]).takeIf { it.isWellFormed }
                }
            }

        /** A contact recipient: the only kind M0 can deliver to. */
        fun to(fingerprint: String): MailParty = MailParty(role = Role.TO, fingerprint = fingerprint)

        /** The contact a received message came from. */
        fun from(fingerprint: String): MailParty = MailParty(role = Role.FROM, fingerprint = fingerprint)
    }
}
