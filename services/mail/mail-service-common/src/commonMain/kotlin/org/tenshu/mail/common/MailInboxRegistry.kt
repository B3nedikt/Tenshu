package org.tenshu.mail.common

/**
 * The edge's **address registry**, as a device uses it (`docs/proposals/mail-private-email-service.md`
 * §3.10 *The inbox*): `address → (inbox public key, key id, inbox id)`. The edge looks an address
 * up when mail arrives for it, and seals to the key it finds.
 *
 * ⚠ Kept this small so the real edge (M1b) can replace M1a's stand-in, the mail server's
 * `/registry` routes, without the device side changing. Throws [MailRelayException], and only
 * that: [MailRelayException.Kind.TAKEN] when another account holds the address.
 */
interface MailInboxRegistry {

    /**
     * Points [address] (lower-cased, one address) at [registration]. Needs the token that names the
     * account to the registry (`MailAccountKey`), not the one a post carries. Registering what is
     * already registered is not an error.
     *
     * @param heldOnly only if this account holds [address] now; [MailRelayException.Kind.TAKEN]
     *   otherwise. ⚠ Without it the registry gives back an address the account gave up in the last 30 days.
     */
    suspend fun register(address: String, registration: MailInboxRegistration, heldOnly: Boolean = false)

    /**
     * Takes [address] off the registry if this account holds it; nothing otherwise, and the same
     * answer either way. Needs the same credential as [register].
     */
    suspend fun release(address: String)
}

/**
 * What the registry names for one address.
 *
 * @param inboxId the inbox's random capability, hex ([org.tenshu.mail.MailInboxKey.isValidInboxId]).
 *   ⚠⚠ Never the `ownerId`.
 * @param keyId the key id the edge writes into every header it seals to [publicKey].
 * @param publicKey the X25519 public half of the inbox key, 32 bytes.
 */
class MailInboxRegistration(
    val inboxId: String,
    val keyId: String,
    val publicKey: ByteArray,
)
