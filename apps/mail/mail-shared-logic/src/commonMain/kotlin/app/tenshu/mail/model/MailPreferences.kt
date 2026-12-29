package app.tenshu.mail.model

import org.tenshu.preference.Preference
import org.tenshu.preference.PreferenceScope
import org.tenshu.preference.StringListAdapter

/** Mail's preference declarations (`docs/proposals/mail-private-email-service.md` §3.9). */
object MailPreferences {

    /**
     * The internet addresses the user has said are theirs, lower-cased (§3.9 *The user's own
     * addresses*). ⚠⚠ For filing and naming only, never trust: `From` is the sender's word.
     * `REALM`-scoped and one row, like [ImagesAlwaysFrom].
     */
    val OwnAddresses = Preference(
        id = "mail.addresses.own",
        scope = PreferenceScope.REALM,
        default = emptyList<String>(),
        adapter = StringListAdapter,
    )

    /**
     * The addresses the user registered to receive internet mail at, lower-cased
     * (`docs/proposals/mail-private-email-service.md` §3.10 *The inbox*). For listing only: which
     * address reaches which inbox is the registry's, on the mail server. ⚠ An address stays listed
     * once registered; nothing takes it off the registry yet. `REALM`-scoped and one row.
     */
    val ReceivingAddresses = Preference(
        id = "mail.addresses.receiving",
        scope = PreferenceScope.REALM,
        default = emptyList<String>(),
        adapter = StringListAdapter,
    )

    /**
     * The contacts whose messages load their remote images without asking, by contact key
     * fingerprint (§3.9 *Showing an HTML body*).
     *
     * ⚠⚠ **Fingerprints only, never an address.** A received message's sender fingerprint is the
     * contact whose sealed message it was, so it cannot be claimed by anyone else; an internet
     * `From` address can be written by anyone, and a sender trusted by address would let any
     * stranger who names it learn when the user opens their mail.
     *
     * ⚠ `REALM`-scoped, so the choice follows the user to every device. The whole list is one row:
     * two devices changing it at once keep the later write.
     */
    val ImagesAlwaysFrom = Preference(
        id = "mail.images.alwaysFrom",
        scope = PreferenceScope.REALM,
        default = emptyList<String>(),
        adapter = StringListAdapter,
    )
}
