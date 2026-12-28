package org.tenshu.mail

import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.int
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * Adds an account at another provider (`mail-private-email-service.md` §3.11 *Accounts and the
 * one-way mirror*): signs in to its IMAP server and lists its mailboxes, and only if that worked
 * saves a [MailAccount] row and keeps [password] in **this device's** secret store. This device
 * then mirrors the account's mail.
 *
 * Answers one of [Outcome]. ⚠⚠ [password] goes no further than this device's secret store and the
 * provider's server: never into the realm, never to a Tenshu server.
 *
 * @param security one of [MailAccount.Security].
 */
suspend fun MailService.addMailAccount(
    address: String,
    host: String,
    port: Int,
    security: String,
    username: String,
    password: String,
): TResult<Data?> =
    findOperation<AddMailAccount>(AddMailAccount.ID)
        .addMailAccount(address, host, port, security, username, password)
        .asTaskInteractor<Data?>()
        .execute()

interface AddMailAccount : Operation {

    override val schema: OperationSchema get() = Schema

    fun addMailAccount(
        address: String,
        host: String,
        port: Int,
        security: String,
        username: String,
        password: String,
    ): RequestObject

    companion object {
        const val ID = "${MailService.ID}/addMailAccount"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.ADDRESS)
                string(id = Params.HOST)
                int(id = Params.PORT)
                string(id = Params.SECURITY)
                string(id = Params.USERNAME)
                string(id = Params.PASSWORD)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val ADDRESS = "$ID/address"
        const val HOST = "$ID/host"
        const val PORT = "$ID/port"
        const val SECURITY = "$ID/security"
        const val USERNAME = "$ID/username"
        const val PASSWORD = "$ID/password"
    }

    /** Wire-stable answers; the app writes the sentence. Nothing is saved unless [ADDED]. */
    object Outcome {
        /** Signed in; the account is saved and its mail will be mirrored here. */
        const val ADDED = "added"

        /** The server refused the user name or password. */
        const val AUTH_FAILED = "auth-failed"

        /** No server answered at that host and port. */
        const val UNREACHABLE = "unreachable"

        /** The server's certificate was not valid for the host, or TLS failed. */
        const val TLS = "tls"

        /** The connection could not be protected as asked: no `STARTTLS`, or no TLS to another machine. */
        const val INSECURE = "insecure"

        /** The server did not answer in time. */
        const val TIMEOUT = "timeout"

        /** The server answered, but not as an IMAP server the client can use. */
        const val FAILED = "failed"

        /** This device cannot reach IMAP servers yet; only the desktop can. */
        const val NOT_SUPPORTED = "not-supported"
    }
}

/**
 * Sets the SMTP server mail from the account [accountId] is sent through (§3.11 *Sending from an
 * account*): signs in to it with the account's login, and only if that worked writes it on the
 * account's [MailAccount] row. From then on a draft can be sent from the account.
 *
 * ⚠ Runs on the device holding the account's login, the only one with its password; anywhere else
 * it answers [Outcome.NOT_HERE] and changes nothing. Answers one of [AddMailAccount.Outcome] or
 * [Outcome].
 *
 * @param security one of [MailAccount.Security]: [MailAccount.Security.TLS] on port 465,
 *   [MailAccount.Security.STARTTLS] on port 587.
 */
suspend fun MailService.setMailAccountSending(
    accountId: String,
    host: String,
    port: Int,
    security: String,
): TResult<Data?> =
    findOperation<SetMailAccountSending>(SetMailAccountSending.ID)
        .setMailAccountSending(accountId, host, port, security)
        .asTaskInteractor<Data?>()
        .execute()

interface SetMailAccountSending : Operation {

    override val schema: OperationSchema get() = Schema

    fun setMailAccountSending(accountId: String, host: String, port: Int, security: String): RequestObject

    companion object {
        const val ID = "${MailService.ID}/setMailAccountSending"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.ACCOUNT_ID)
                string(id = Params.HOST)
                int(id = Params.PORT)
                string(id = Params.SECURITY)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val ACCOUNT_ID = "$ID/accountId"
        const val HOST = "$ID/host"
        const val PORT = "$ID/port"
        const val SECURITY = "$ID/security"
    }

    /** Answers beyond [AddMailAccount.Outcome]'s. */
    object Outcome {
        /** No such account. */
        const val NO_ACCOUNT = "no-account"

        /** This device does not hold the account's login; the device that does can set it. */
        const val NOT_HERE = "not-here"
    }
}

/**
 * Removes the account [accountId] (§3.11, D16): its row goes, and the device holding its login
 * forgets the password and moves the account's mail out of the Inbox into Archive. ⚠ The mail
 * itself stays: it is the user's. Nothing for an account that is not there.
 */
suspend fun MailService.removeMailAccount(accountId: String): TResult<Data?> =
    findOperation<RemoveMailAccount>(RemoveMailAccount.ID)
        .removeMailAccount(accountId)
        .asTaskInteractor<Data?>()
        .execute()

interface RemoveMailAccount : Operation {

    override val schema: OperationSchema get() = Schema

    fun removeMailAccount(accountId: String): RequestObject

    companion object {
        const val ID = "${MailService.ID}/removeMailAccount"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = { string(id = Params.ACCOUNT_ID) },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val ACCOUNT_ID = "$ID/accountId"
    }
}

/**
 * Mirrors the mail of every account whose login this device holds, now: what a host's tick runs.
 * ⚠ Does not fail because a server was unreachable or refused the login: that account waits for
 * the next run.
 */
suspend fun MailService.mirrorMailAccounts(): TResult<Data?> =
    findOperation<MirrorMailAccounts>(MirrorMailAccounts.ID)
        .mirrorMailAccounts()
        .asTaskInteractor<Data?>()
        .execute()

interface MirrorMailAccounts : Operation {

    override val schema: OperationSchema get() = Schema

    fun mirrorMailAccounts(): RequestObject

    companion object {
        const val ID = "${MailService.ID}/mirrorMailAccounts"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = { },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}

/**
 * Finds the mail servers for [address]'s domain on this device (`mail-private-email-service.md` §3.11
 * *Adding the accounts people have, free first*, step 2): the domain's MX records name the provider
 * that holds its mail (Google, Microsoft, iCloud, Fastmail), else the domain's own autoconfig file,
 * else its RFC 6186 `SRV` records. Signs in to nothing and sends nothing but the domain.
 *
 * Answers a `TString`: [Answer.NOT_SUPPORTED], an empty string when nothing was found, or one
 * `key=value` per line of [Answer]'s keys.
 */
suspend fun MailService.discoverMailServers(address: String): TResult<Data?> =
    findOperation<DiscoverMailServers>(DiscoverMailServers.ID)
        .discoverMailServers(address)
        .asTaskInteractor<Data?>()
        .execute()

interface DiscoverMailServers : Operation {

    override val schema: OperationSchema get() = Schema

    fun discoverMailServers(address: String): RequestObject

    companion object {
        const val ID = "${MailService.ID}/discoverMailServers"

        val Schema = operation(
            id = ID,
            receiver = MailService.Schema.toType(),
            params = {
                string(id = Params.ADDRESS)
            },
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val ADDRESS = "$ID/address"
    }

    /** The answer's wire form. ⚠ Wire-stable: Mail apps of other versions read it. */
    object Answer {
        /** This device's Control cannot look servers up (only the desktop can yet). */
        const val NOT_SUPPORTED = "not-supported"

        /** The provider the MX records name: one of [Providers]. Absent when none of them holds the mail. */
        const val PROVIDER = "provider"

        /** `host:port:security`, the security one of [MailAccount.Security]. */
        const val IMAP = "imap"

        /** As [IMAP], for sending. */
        const val SMTP = "smtp"

        /** [USER_ADDRESS] or [USER_LOCAL_PART]: what to sign in as. Absent = the address. */
        const val USER = "user"
        const val USER_ADDRESS = "address"
        const val USER_LOCAL_PART = "local-part"

        /** Where it was found: [SOURCE_MX], [SOURCE_AUTOCONFIG] or [SOURCE_SRV]. */
        const val SOURCE = "source"
        const val SOURCE_MX = "mx"
        const val SOURCE_AUTOCONFIG = "autoconfig"
        const val SOURCE_SRV = "srv"

        object Providers {
            const val GOOGLE = "google"
            const val MICROSOFT = "microsoft"
            const val ICLOUD = "icloud"
            const val FASTMAIL = "fastmail"
        }
    }
}
