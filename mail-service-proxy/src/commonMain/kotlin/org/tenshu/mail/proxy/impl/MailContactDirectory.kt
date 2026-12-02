package org.tenshu.mail.proxy.impl

import org.tenshu.contact.ContactService
import org.tenshu.contact.TenshuIdentity
import org.tenshu.core.Composite
import org.tenshu.core.TByteArray
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.relation.relationReference

/** A contact key that mail can be sealed to and collected from. */
internal class MailContact(
    val fingerprint: String,
    val publicKey: ByteArray,
    /** The pair's handshake secret (`TenshuIdentity.grantSeed`). Never empty here. */
    val sharedSecret: ByteArray,
)

/**
 * The contact keys this user can exchange mail with, read from the local contact keyring
 * (`ContactService.tenshuIdentities`) — the same cross-service read `GrantContactDirectory` makes
 * for folder sharing.
 *
 * ⚠ **A key is mailable only with a handshake secret.** One acquired by a path that left none
 * (or before the field existed) has no mailbox address either side could derive privately, so it
 * is left out, and sending to it is refused until the two contacts handshake again.
 */
internal class MailContactDirectory(private val executionContext: ExecutionContext) {

    fun mailable(): List<MailContact> =
        (executionContext.database.getArrayData(
            executionContext.relationReference(ContactService.Relations.TENSHU_IDENTITIES)
        )?.toList() ?: emptyList()).mapNotNull { it.toMailContact() }

    fun byFingerprint(fingerprint: String): MailContact? = mailable().firstOrNull { it.fingerprint == fingerprint }

    private fun Any?.toMailContact(): MailContact? {
        val identity = this as? TenshuIdentity ?: return null
        // Optional, so read through the optional accessor: the mandatory one throws on older rows.
        val seed = (identity as? Composite)
            ?.getOptionalField<TByteArray>(TenshuIdentity.Field.GRANT_SEED)?.get()
            ?: return null
        val publicKey = identity.publicKey.get()
        if (seed.isEmpty() || publicKey.size != X25519_KEY_LENGTH) return null
        return MailContact(identity.fingerprint.get(), publicKey, seed)
    }

    private companion object {
        const val X25519_KEY_LENGTH = 32
    }
}
