package org.tenshu.core.common.epc

/**
 * Control's commerce session token, published into the shared `app.tenshu.shared` Keychain group so a co-resident
 * first-party app (Drive) can reserve a **shared realm's storage allowance** while Control is suspended.
 *
 * ## Why it exists
 *
 * On iOS route 1 Drive runs its own sync engine in-process. Sharing a folder creates a shared realm whose writes need
 * a realm allowance from commerce (`commerce-billing-plane.md` §10, `RealmAllowanceProof`), and commerce grants one
 * only to a signed-in session. Control keeps that session in its **app-private** Keychain bucket
 * (`IosSecureStorageDelegate` sets no access group, so items land in each app's first, private group), so Drive's
 * runtime had none: the share realm's first write got `402` and the share sheet spun for ever.
 *
 * ## What crosses, and what does not
 *
 * Only the token string. Drive's runtime reads it **solely** as the fallback session for
 * `CommerceRealmEntitlementIssuer` (the realm-allowance request); Drive's own `PublisherClient` stays signed out, so
 * no account, billing or deletion surface in Drive uses it. Under the route-1 custody decision (threat model A4,
 * Decision C) Drive already holds the realm's keys; the token is a bearer credential for the account and is recorded
 * there as part of the same first-party custody boundary.
 *
 * ## Lifecycle
 *
 * Written only by Control: on every session change, and reconciled at Control's start (published for a device already
 * signed in, cleared when Control has no session). Cleared on sign-out, account deletion, an unreadable stored session,
 * and with the route-1 key material on every identity-destroying event (`ControlSurface.clearDriveSession`; "Forget
 * this device" also drops Control's own session, so the next start does not republish it). Items are `AfterFirstUnlockThisDeviceOnly`,
 * device-bound, not synced to iCloud, exactly like [RealmKeyMaterialBridge].
 */
class CommerceSessionBridge internal constructor(
    private val writer: SharedKeychainWriter,
    private val reader: SharedKeychainReader,
) {
    constructor() : this(SecuritySharedKeychainWriter(), SecuritySharedKeychainReader())

    /**
     * Publish [token], or clear the item when it is null or blank. Returns true when the item now holds that value.
     *
     * ⚠ An unchanged value is not rewritten: a write is a delete then an add, and a sibling reading in between would
     * see no session and fail its allowance request, so Control's start (which reconciles every time) must not churn.
     */
    fun publish(token: String?): Boolean {
        val value = token?.takeIf { it.isNotBlank() }
        val current = read()
        if (value == current) return true
        if (value == null) {
            clear()
            return read() == null
        }
        return writer.write(SERVICE, ACCOUNT, ACCESS_GROUP, value.encodeToByteArray())
    }

    /** The published token, or null when none is published (or it is blank). */
    fun read(): String? = reader.read(SERVICE, ACCOUNT, ACCESS_GROUP)?.decodeToString()?.takeIf { it.isNotBlank() }

    /** Remove the item; idempotent. */
    fun clear() = writer.delete(SERVICE, ACCOUNT, ACCESS_GROUP)

    companion object {
        /** `kSecAttrService`, distinct from the realm-key items and the retired `epc-session` item. */
        const val SERVICE = "app.tenshu.commerce.session"

        /** `kSecAttrAccount`. */
        const val ACCOUNT = "session-token"

        /** The shared access group both apps' entitlements declare. */
        val ACCESS_GROUP: String get() = ControlSessionProvisioner.ACCESS_GROUP

        /** The process-wide instance the DI graph and `ControlSurface` use. */
        val shared: CommerceSessionBridge by lazy { CommerceSessionBridge() }
    }
}
