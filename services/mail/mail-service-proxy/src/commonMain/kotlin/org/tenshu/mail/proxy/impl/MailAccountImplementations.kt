package org.tenshu.mail.proxy.impl

import kotlinx.coroutines.CancellationException
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TString
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.common.relation.relationReference
import org.tenshu.core.entity.DataId
import org.tenshu.core.number.TInteger
import org.tenshu.core.toTString
import org.tenshu.mail.AddMailAccount
import org.tenshu.mail.proxy.smtp.SmtpException
import org.tenshu.mail.proxy.smtp.SmtpClient
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.SetMailAccountSending
import org.tenshu.mail.DiscoverMailServers
import org.tenshu.mail.proxy.MailServerDiscovery
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.MailService
import org.tenshu.mail.RemoveMailAccount
import org.tenshu.mail.proxy.MailAccountComponents
import org.tenshu.mail.proxy.MailProxyComponents
import org.tenshu.mail.proxy.imap.ImapClient
import org.tenshu.mail.proxy.imap.ImapException
import org.tenshu.mail.proxy.imap.ImapSecurity

/** Every account row this device holds. */
internal fun SessionContext.mailAccounts(): List<MailAccount> =
    (database.getArrayData(relationReference(MailService.Relations.ACCOUNTS))?.toList() ?: emptyList())
        .filterIsInstance<MailAccount>()

internal fun SessionContext.mailAccountDataId(accountId: String): DataId =
    DataId.StringDataId.create(context = context, type = MailAccount.ID, keyValue = accountId)

/**
 * Signs in to the account's server, and only if that worked keeps the password in this device's
 * secret store and saves the [MailAccount] row (`mail-private-email-service.md` §3.11 *Accounts and
 * the one-way mirror*).
 *
 * ⚠ The same server and user name again is the same account: its row and password are replaced,
 * which is how a new password (after the old was changed or revoked) is given.
 */
internal class AddMailAccountImplementation(
    private val components: MailProxyComponents,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val address = params.read<TString>(AddMailAccount.Params.ADDRESS).get().trim()
        val host = params.read<TString>(AddMailAccount.Params.HOST).get().trim().lowercase()
        val port = params.read<TInteger>(AddMailAccount.Params.PORT).get()
        val security = params.read<TString>(AddMailAccount.Params.SECURITY).get()
        val username = params.read<TString>(AddMailAccount.Params.USERNAME).get()
        val password = params.read<TString>(AddMailAccount.Params.PASSWORD).get()
        if (!isAddress(address)) throw sessionContext.invalid(AddMailAccount.Params.ADDRESS, InvalidParameter.Reasons.BAD_FORMAT)
        if (!isHost(host)) throw sessionContext.invalid(AddMailAccount.Params.HOST, InvalidParameter.Reasons.BAD_FORMAT)
        if (port !in 1L..65_535L) throw sessionContext.invalid(AddMailAccount.Params.PORT, InvalidParameter.Reasons.OUT_OF_RANGE)
        if (security !in MailAccount.Security.ALL) throw sessionContext.invalid(AddMailAccount.Params.SECURITY, InvalidParameter.Reasons.BAD_FORMAT)
        if (username.isEmpty() || username.length > MailAccount.MAX_TEXT_LENGTH) {
            throw sessionContext.invalid(AddMailAccount.Params.USERNAME, InvalidParameter.Reasons.BAD_FORMAT)
        }

        fun answer(outcome: String): T = outcome.toTString(sessionContext.context) as T
        val accounts = components.accounts ?: return answer(AddMailAccount.Outcome.NOT_SUPPORTED)
        val files = components.attachments?.fileDatabase ?: return answer(AddMailAccount.Outcome.NOT_SUPPORTED)
        val deviceId = accounts.deviceId() ?: return answer(AddMailAccount.Outcome.NOT_SUPPORTED)

        val outcome = signIn(accounts, host, port.toInt(), ImapSecurity.valueOf(security), username, password)
        if (outcome != AddMailAccount.Outcome.ADDED) return answer(outcome)

        // ⚠ Under the mirror's gate: a run between the password and the row would find a login with no
        // row and forget it.
        accounts.exclusive {
            val existing = sessionContext.mailAccounts().firstOrNull {
                it.host.get() == host && it.port.get() == port && it.username.get() == username
            }
            val accountId = existing?.accountId?.get() ?: accounts.newAccountId()
            // ⚠ The password before the row: a row whose login is missing would never mirror.
            MailAccountLogins(accounts.secrets, files).keep(accountId, password)
            sessionContext.saveData(
                MailAccount.create(
                    context = sessionContext.context,
                    accountId = accountId,
                    address = address,
                    host = host,
                    port = port.toInt(),
                    security = security,
                    username = username,
                    loginDeviceId = deviceId,
                    createdAtEpochMs = existing?.createdAtEpochMs?.get() ?: components.nowEpochMs(),
                    // A new password keeps the SMTP server the account was sending through.
                    sending = existing?.sending,
                )
            )
        }
        return answer(AddMailAccount.Outcome.ADDED)
    }

    /** Connects, logs in and lists the mailboxes: everything a mirror run starts with. */
    private suspend fun signIn(
        accounts: MailAccountComponents,
        host: String,
        port: Int,
        security: ImapSecurity,
        username: String,
        password: String,
    ): String {
        var client: ImapClient? = null
        return try {
            client = ImapClient.connect(accounts.connector, host, port, security, accounts.imapLimits)
            client.login(username, password)
            client.listMailboxes()
            client.logout()
            AddMailAccount.Outcome.ADDED
        } catch (e: CancellationException) {
            throw e
        } catch (e: ImapException) {
            client?.close()
            when (e.reason) {
                ImapException.Reason.AUTH_FAILED -> AddMailAccount.Outcome.AUTH_FAILED
                ImapException.Reason.UNREACHABLE -> AddMailAccount.Outcome.UNREACHABLE
                ImapException.Reason.TLS -> AddMailAccount.Outcome.TLS
                ImapException.Reason.INSECURE -> AddMailAccount.Outcome.INSECURE
                ImapException.Reason.TIMEOUT -> AddMailAccount.Outcome.TIMEOUT
                else -> AddMailAccount.Outcome.FAILED
            }
        }
    }

    private fun isAddress(value: String): Boolean =
        value.length in 3..MailAccount.MAX_TEXT_LENGTH && value.count { it == '@' } == 1 &&
            !value.startsWith('@') && !value.endsWith('@') && value.none { it.isWhitespace() || it.isISOControl() }

    private fun isHost(value: String): Boolean = isMailHost(value)
}

/**
 * Finds an address's mail servers (§3.11 *Adding the accounts people have, free first*, step 2):
 * only its domain leaves this device, to the DNS and to that domain's own web server.
 */
internal class DiscoverMailServersImplementation(
    private val components: MailProxyComponents,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val address = params.read<TString>(DiscoverMailServers.Params.ADDRESS).get().trim()
        val domain = address.substringAfterLast('@', "").lowercase()
        if (address.length > MailAccount.MAX_TEXT_LENGTH || domain.isEmpty() || !isMailHost(domain)) {
            throw sessionContext.invalid(DiscoverMailServers.Params.ADDRESS, InvalidParameter.Reasons.BAD_FORMAT)
        }
        fun answer(text: String): T = text.toTString(sessionContext.context) as T
        val lookup = components.accounts?.lookup ?: return answer(DiscoverMailServers.Answer.NOT_SUPPORTED)
        return answer(MailServerDiscovery(lookup).find(domain)?.encode().orEmpty())
    }
}

/** A host name, or an IPv4 or IPv6 address, as a server is reached by. */
internal fun isMailHost(value: String): Boolean =
    value.isNotEmpty() && value.length <= 253 && value.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' }

/**
 * Signs in to the account's SMTP server with its login, and only if that worked writes the server on
 * the account's row (§3.11 *Sending from an account*). Only on the device holding the login.
 */
internal class SetMailAccountSendingImplementation(
    private val components: MailProxyComponents,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val accountId = params.read<TString>(SetMailAccountSending.Params.ACCOUNT_ID).get()
        val host = params.read<TString>(SetMailAccountSending.Params.HOST).get().trim().lowercase()
        val port = params.read<TInteger>(SetMailAccountSending.Params.PORT).get()
        val security = params.read<TString>(SetMailAccountSending.Params.SECURITY).get()
        if (!MailAccount.isValidAccountId(accountId)) {
            throw sessionContext.invalid(SetMailAccountSending.Params.ACCOUNT_ID, InvalidParameter.Reasons.BAD_FORMAT)
        }
        if (!isMailHost(host)) throw sessionContext.invalid(SetMailAccountSending.Params.HOST, InvalidParameter.Reasons.BAD_FORMAT)
        if (port !in 1L..65_535L) throw sessionContext.invalid(SetMailAccountSending.Params.PORT, InvalidParameter.Reasons.OUT_OF_RANGE)
        if (security !in MailAccount.Security.ALL) {
            throw sessionContext.invalid(SetMailAccountSending.Params.SECURITY, InvalidParameter.Reasons.BAD_FORMAT)
        }

        fun answer(outcome: String): T = outcome.toTString(sessionContext.context) as T
        val accounts = components.accounts ?: return answer(AddMailAccount.Outcome.NOT_SUPPORTED)
        val files = components.attachments?.fileDatabase ?: return answer(AddMailAccount.Outcome.NOT_SUPPORTED)
        val account = sessionContext.mailAccounts().firstOrNull { it.accountId.get() == accountId }
            ?: return answer(SetMailAccountSending.Outcome.NO_ACCOUNT)
        val password = MailAccountLogins(accounts.secrets, files).password(accountId)
        if (password == null || account.loginDeviceId.get() != accounts.deviceId()) return answer(SetMailAccountSending.Outcome.NOT_HERE)

        val sending = MailAccount.Sending(host, port.toInt(), security)
        val outcome = signInToSmtp(accounts, sending, account.username.get(), password)
        if (outcome != AddMailAccount.Outcome.ADDED) return answer(outcome)
        accounts.exclusive {
            // Read again under the gate: the row may have been removed or replaced meanwhile.
            val current = sessionContext.mailAccounts().firstOrNull { it.accountId.get() == accountId }
                ?: return@exclusive
            sessionContext.saveData(MailAccount.withSending(sessionContext.context, current, sending))
        }
        return answer(AddMailAccount.Outcome.ADDED)
    }

    /** Connects, says `EHLO` and signs in: everything a send starts with. */
    private suspend fun signInToSmtp(accounts: MailAccountComponents, sending: MailAccount.Sending, username: String, password: String): String {
        var client: SmtpClient? = null
        return try {
            client = SmtpClient.connect(accounts.connector, sending.host, sending.port, ImapSecurity.valueOf(sending.security))
            client.login(username, password)
            client.quit()
            AddMailAccount.Outcome.ADDED
        } catch (e: CancellationException) {
            throw e
        } catch (e: ImapException) {
            client?.close()
            when (e.reason) {
                ImapException.Reason.UNREACHABLE -> AddMailAccount.Outcome.UNREACHABLE
                ImapException.Reason.TLS -> AddMailAccount.Outcome.TLS
                ImapException.Reason.INSECURE -> AddMailAccount.Outcome.INSECURE
                ImapException.Reason.TIMEOUT -> AddMailAccount.Outcome.TIMEOUT
                else -> AddMailAccount.Outcome.FAILED
            }
        } catch (e: SmtpException) {
            client?.close()
            when (e.reason) {
                SmtpException.Reason.AUTH_FAILED -> AddMailAccount.Outcome.AUTH_FAILED
                SmtpException.Reason.INSECURE -> AddMailAccount.Outcome.INSECURE
                else -> AddMailAccount.Outcome.FAILED
            }
        }
    }
}

/** Marks every send still owed from [accountId] as failed: the account is gone. */
internal fun SessionContext.failAccountSends(accountId: String) {
    val recipient = MailOutboxEntry.forAccount(accountId)
    for (entry in outboxEntries()) {
        if (entry.recipientFingerprint.get() != recipient || entry.state.get() != MailOutboxEntry.State.PENDING) continue
        saveData(
            MailOutboxEntry.create(
                context = context,
                messageId = entry.messageId.get(),
                recipientFingerprint = recipient,
                queuedAtEpochMs = entry.queuedAtEpochMs.get(),
                state = MailOutboxEntry.State.FAILED,
                failure = MailOutboxEntry.Failure.NO_ACCOUNT,
            )
        )
    }
}

/**
 * Removes the account's row (and its tombstone), moves its mail out of the Inbox into Archive (D16:
 * the mail stays), and forgets the login if this device holds it. A device that holds the login of
 * an account removed elsewhere forgets it on its next mirror run.
 */
internal class RemoveMailAccountImplementation(
    private val components: MailProxyComponents,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val accountId = params.read<TString>(RemoveMailAccount.Params.ACCOUNT_ID).get()
        if (!MailAccount.isValidAccountId(accountId)) {
            throw sessionContext.invalid(RemoveMailAccount.Params.ACCOUNT_ID, InvalidParameter.Reasons.BAD_FORMAT)
        }
        val remove = suspend {
            val dataId = sessionContext.mailAccountDataId(accountId)
            sessionContext.deleteData(dataId)
            components.tombstoneEmitter?.emit(targetEntityId = dataId, targetEntityType = MailAccount.ID)
            val files = components.attachments?.fileDatabase
            if (components.accounts != null && files != null) MailAccountLogins(components.accounts.secrets, files).forget(accountId)
            sessionContext.archiveAccountInbox(accountId, components.nowEpochMs())
            // Its changes waiting for the server go too: no device will sign in to make them.
            sessionContext.deleteAccountChanges(sessionContext.mailAccountChanges().filter { it.accountId.get() == accountId }, components)
            // And mail still to be sent from it is said not sent, never left waiting for ever.
            sessionContext.failAccountSends(accountId)
        }
        // ⚠ Under the mirror's gate: a run going on would write the account's mail into the Inbox
        // after the archive, and save the state of an account whose login is forgotten.
        components.accounts?.exclusive { remove() } ?: remove()
        return null as T
    }
}

/** Moves every message of [accountId] that is in the Inbox to Archive. */
internal fun SessionContext.archiveAccountInbox(accountId: String, nowEpochMs: Long) {
    val rows = (database.getArrayData(relationReference(MailService.Relations.MESSAGES))?.toList() ?: emptyList())
        .filterIsInstance<MailMessage>()
        .filter { it.folder.get() == MailFolder.INBOX && MailSecurity.accountIdOf(it.security.get()) == accountId }
    for (row in rows) saveData(withFolder(row, MailFolder.ARCHIVE, nowEpochMs))
}

/**
 * Mirrors every account whose login this device holds, one at a time, and forgets the login of any
 * account whose row is gone. ⚠ Returns at once when a run is already going.
 */
internal class MirrorMailAccountsImplementation(
    private val components: MailProxyComponents,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val accounts = components.accounts ?: return null as T
        val store = components.attachments ?: return null as T
        val deviceId = accounts.deviceId() ?: return null as T
        if (!accounts.gate.exchange.tryLock()) return null as T
        try {
            val logins = MailAccountLogins(accounts.secrets, store.fileDatabase)
            val rows = sessionContext.mailAccounts()
            val mine = rows.filter { it.loginDeviceId.get() == deviceId }.map { it.accountId.get() }.toSet()
            for (gone in logins.held() - mine) {
                // Removed on another device: its mail written here since is archived here too. Moved to
                // another device (added there again): the login leaves this one (threat model A54).
                if (rows.none { it.accountId.get() == gone }) {
                    sessionContext.archiveAccountInbox(gone, components.nowEpochMs())
                    sessionContext.deleteAccountChanges(sessionContext.mailAccountChanges().filter { it.accountId.get() == gone }, components)
                }
                // ⚠ Moved to another device, its changes stay: that device makes them.
                logins.forget(gone)
            }
            val mirror = MailAccountMirror(sessionContext, components, accounts, store, logins)
            for (account in rows.filter { it.loginDeviceId.get() == deviceId }) {
                val report = mirror.run(account)
                if (report.failure != null || report.skipped > 0 || report.dropped > 0 || report.sendFailed > 0) {
                    println("MirrorMailAccounts -> ${account.accountId.get()}: $report")
                }
            }
            sessionContext.publishMailContent(components)
        } finally {
            accounts.gate.exchange.unlock()
        }
        return null as T
    }
}
