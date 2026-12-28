package org.tenshu.mail

import org.tenshu.core.entity.Entity
import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.CompositeDataIdProvider
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.number.TInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * One of the user's **accounts at another provider** (`docs/proposals/mail-private-email-service.md`
 * §3.11 *Accounts and the one-way mirror*): an IMAP server whose mail Mail mirrors into the realm.
 *
 * Personal-realm `Syncable(Eager)`, so every device shows the account and its mail. Last writer
 * wins: a row changes only when it is added or removed.
 *
 * ⚠⚠ **No password, ever.** The login stays in the secret store of the device [loginDeviceId]
 * names, the device it was given on; that device alone signs in and mirrors (threat model A54).
 */
interface MailAccount : Composite {

    override val schema: CompositeSchema get() = Schema

    /** The row key: random, [isValidAccountId]. */
    val accountId: TString get() = getField(Field.ACCOUNT_ID)

    /** The account's address, as the user gave it: what its mail is shown as sent to and from. */
    val address: TString get() = getField(Field.ADDRESS)

    /** The IMAP server's host name. */
    val host: TString get() = getField(Field.HOST)

    /** The IMAP server's port. */
    val port: TInteger get() = getField(Field.PORT)

    /** One of [Security]. */
    val security: TString get() = getField(Field.SECURITY)

    /** The name the server knows the user by; often the address. */
    val username: TString get() = getField(Field.USERNAME)

    /** The device that holds the login, by its sync device id: the only one that signs in. */
    val loginDeviceId: TString get() = getField(Field.LOGIN_DEVICE_ID)

    /** When the account was added, by that device's clock. */
    val createdAtEpochMs: TInteger get() = getField(Field.CREATED_AT_EPOCH_MS)

    /**
     * The SMTP server mail from this account is sent through, or `null` until sending is set up
     * (`SetMailAccountSending`). ⚠ Absent on every row written before mail service version 6.
     */
    val smtpHost: TString? get() = getOptionalField(Field.SMTP_HOST)

    /** The SMTP server's port; set with [smtpHost]. */
    val smtpPort: TInteger? get() = getOptionalField(Field.SMTP_PORT)

    /** One of [Security], for the SMTP server; set with [smtpHost]. */
    val smtpSecurity: TString? get() = getOptionalField(Field.SMTP_SECURITY)

    /** Whether mail can be sent from this account: its SMTP server is set. */
    val canSend: Boolean get() = !smtpHost?.get().isNullOrEmpty() && smtpPort != null && smtpSecurity?.get() in Security.ALL

    /** The SMTP server of this account, or `null` when it cannot send. */
    val sending: Sending? get() = if (canSend) Sending(smtpHost!!.get(), smtpPort!!.get().toInt(), smtpSecurity!!.get()) else null

    /** An account's SMTP server: what [smtpHost], [smtpPort] and [smtpSecurity] hold. */
    data class Sending(val host: String, val port: Int, val security: String)

    companion object {
        const val ID = "tenshu/mail/account"

        /** Raw length of an account id; hex. */
        const val ACCOUNT_ID_BYTES = 8

        /** The longest host, user name or address a row holds. */
        const val MAX_TEXT_LENGTH = 320

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            traits = listOf(MailAccountDataIdProvider.Schema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Field.ACCOUNT_ID)
                string(Field.ADDRESS)
                string(Field.HOST)
                int(Field.PORT)
                string(Field.SECURITY)
                string(Field.USERNAME)
                string(Field.LOGIN_DEVICE_ID)
                int(Field.CREATED_AT_EPOCH_MS)
                // Version 6: where its mail is sent through. Optional, so a version-5 row reads as
                // an account that cannot send yet.
                string(Field.SMTP_HOST, isOptional = true)
                int(Field.SMTP_PORT, isOptional = true)
                string(Field.SMTP_SECURITY, isOptional = true)
            }
        )

        fun create(
            context: TContext,
            accountId: String,
            address: String,
            host: String,
            port: Int,
            security: String,
            username: String,
            loginDeviceId: String,
            createdAtEpochMs: Long,
            sending: Sending? = null,
        ): MailAccount {
            require(isValidAccountId(accountId)) { "malformed account id" }
            require(security in Security.ALL) { "unknown security" }
            require(sending == null || sending.security in Security.ALL) { "unknown security" }
            return context.create(
                type = ID,
                fields = listOf(
                    accountId, address, host, port.toLong(), security, username, loginDeviceId, createdAtEpochMs,
                    sending?.host, sending?.port?.toLong(), sending?.security,
                ),
            )
        }

        /** [account] as it is, with its SMTP server set to [sending]. */
        fun withSending(context: TContext, account: MailAccount, sending: Sending): MailAccount = create(
            context = context,
            accountId = account.accountId.get(),
            address = account.address.get(),
            host = account.host.get(),
            port = account.port.get().toInt(),
            security = account.security.get(),
            username = account.username.get(),
            loginDeviceId = account.loginDeviceId.get(),
            createdAtEpochMs = account.createdAtEpochMs.get(),
            sending = sending,
        )

        /** 16 lower-case hex characters. */
        fun isValidAccountId(accountId: String): Boolean =
            accountId.length == ACCOUNT_ID_BYTES * 2 && accountId.all { it in '0'..'9' || it in 'a'..'f' }
    }

    /** How the connection is protected; the names of `ImapSecurity`. */
    object Security {
        /** TLS from the first byte (port 993). */
        const val TLS = "TLS"

        /** Plain first, then `STARTTLS` (port 143); never continued without TLS. */
        const val STARTTLS = "STARTTLS"

        /** ⚠ No TLS: allowed only to this machine, where Proton Mail Bridge listens. */
        const val NONE = "NONE"

        val ALL: Set<String> = setOf(TLS, STARTTLS, NONE)
    }

    object Field {
        const val ACCOUNT_ID = "$ID/accountId"
        const val ADDRESS = "$ID/address"
        const val HOST = "$ID/host"
        const val PORT = "$ID/port"
        const val SECURITY = "$ID/security"
        const val USERNAME = "$ID/username"
        const val LOGIN_DEVICE_ID = "$ID/loginDeviceId"
        const val CREATED_AT_EPOCH_MS = "$ID/createdAtEpochMs"
        const val SMTP_HOST = "$ID/smtpHost"
        const val SMTP_PORT = "$ID/smtpPort"
        const val SMTP_SECURITY = "$ID/smtpSecurity"
    }
}

/** Field accessors for a projected [MailAccount] row. */
val Entity<out MailAccount>.accountId: TString get() = getFieldValue(MailAccount.Field.ACCOUNT_ID)

val Entity<out MailAccount>.address: TString get() = getFieldValue(MailAccount.Field.ADDRESS)

val Entity<out MailAccount>.host: TString get() = getFieldValue(MailAccount.Field.HOST)

val Entity<out MailAccount>.port: TInteger get() = getFieldValue(MailAccount.Field.PORT)

val Entity<out MailAccount>.security: TString get() = getFieldValue(MailAccount.Field.SECURITY)

val Entity<out MailAccount>.username: TString get() = getFieldValue(MailAccount.Field.USERNAME)

val Entity<out MailAccount>.smtpHost: TString? get() = getFieldValue(MailAccount.Field.SMTP_HOST)

val Entity<out MailAccount>.smtpPort: TInteger? get() = getFieldValue(MailAccount.Field.SMTP_PORT)

val Entity<out MailAccount>.smtpSecurity: TString? get() = getFieldValue(MailAccount.Field.SMTP_SECURITY)

/** The server a projected account sends through, or `null` while it cannot send. */
val Entity<out MailAccount>.sending: MailAccount.Sending?
    get() {
        val host = smtpHost?.get()?.takeIf { it.isNotEmpty() } ?: return null
        val port = smtpPort?.get()?.toInt() ?: return null
        val security = smtpSecurity?.get()?.takeIf { it.isNotEmpty() } ?: return null
        return MailAccount.Sending(host, port, security)
    }

interface MailAccountDataIdProvider : CompositeDataIdProvider<MailAccount> {

    override val schema: StringDataIdProviderSchema
        get() = Schema

    companion object {
        const val ID = "tenshu/mail/account/dataIdProvider"

        val Schema: StringDataIdProviderSchema = stringDataId(
            id = ID,
            fieldRef = MailAccount.Field.ACCOUNT_ID,
        )
    }
}
