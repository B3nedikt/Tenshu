package app.tenshu.mail.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.tenshu.mail.model.AccountAnswer
import app.tenshu.mail.model.MailAccountInfo
import app.tenshu.mail.model.MailAccountSetup
import app.tenshu.mail.model.MailAccountSetups
import app.tenshu.mail.model.MailDiscovery
import app.tenshu.mail.model.MailProvider
import app.tenshu.mail.model.MailSendingSetup
import app.tenshu.mail.shared.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.tenshu.mail.MailAccount

/*
 * Accounts at other providers (`mail-private-email-service.md` §3.11 *Accounts and the one-way
 * mirror*): the accounts whose mail Mail mirrors, each with a *Remove* that asks first, and a way
 * to add one: the provider first, as Gmail's app has it, then what that provider wants the user to
 * do before signing in, then the form (*Adding the accounts people have, free first*). ⚠⚠ The password lives in this composable's own state and goes to [onAdd]; it is
 * never in the view model's state, and it is forgotten when the dialog closes.
 */

/**
 * @param adds how many adds have ended: the form clears after each one that added.
 */
@Composable
internal fun AccountsDialog(
    /** `null` until they have been read: neither "none" nor a list yet. */
    accounts: List<MailAccountInfo>?,
    adding: Boolean,
    answer: AccountAnswer?,
    adds: Int,
    removeFailed: Boolean,
    onAdd: (setup: MailAccountSetup, password: String) -> Unit,
    onRemove: (accountId: String) -> Unit,
    /** An account's sending is being signed in to, and how the last such sign-in ended. */
    settingSending: Boolean = false,
    sendingAnswer: AccountAnswer? = null,
    onOpenSending: () -> Unit = {},
    onSetSending: (accountId: String, sending: MailSendingSetup) -> Unit = { _, _ -> },
    /** What Control found for a domain; used only while the address is at that domain. */
    discovery: MailDiscovery? = null,
    /** The address as typed, for Control to look its domain up once the typing stops. */
    onDiscover: (address: String) -> Unit = {},
    onClose: () -> Unit,
) {
    var settingUp by remember { mutableStateOf<MailAccountInfo?>(null) }
    // The provider row chosen; `null` while the list shows.
    var picked by remember { mutableStateOf<MailProvider?>(null) }
    // Whether the last refusal belongs to what is on screen: a provider chosen since then has not been tried.
    var tried by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    // ⚠ Only the fields the user changed: the rest follows the address, so fixing a typo in it, or
    // typing another provider's, changes the server and user name with it.
    var overrides by remember { mutableStateOf(Overrides()) }
    var showServer by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<MailAccountInfo?>(null) }

    LaunchedEffect(adds) {
        if (answer == AccountAnswer.ADDED || answer == AccountAnswer.ADDED_NOT_SENDING) {
            address = ""
            overrides = Overrides()
            password = ""
            showServer = false
            picked = null
        }
    }
    val domain = address.trim().substringAfterLast('@', "").lowercase()
    val found = discovery?.takeIf { it.domain == domain && !MailAccountSetups.isKnownDomain(address) }
    val setup = overrides.applyTo(MailAccountSetups.guess(address, picked, found))
    // ⚠ The address decides over the row, and what its domain's MX names over both: an Outlook
    // address typed under Other, or a company's address on Microsoft 365, is still Microsoft's.
    val provider = MailProvider.of(address) ?: found?.provider ?: picked
    fun edit(change: MailAccountSetup.() -> MailAccountSetup) { overrides = overrides.after(setup, setup.change()) }

    // The account row says when it can send: then the form has done its job. Gone, it has none left.
    val settingUpNow = settingUp?.let { asked -> accounts.orEmpty().firstOrNull { it.accountId == asked.accountId } }
    val sendingDone = settingUp != null && (settingUpNow == null || settingUpNow.sending != null)
    LaunchedEffect(sendingDone) { if (sendingDone) settingUp = null }
    if (settingUpNow != null && !sendingDone) {
        SendingDialog(
            account = settingUpNow,
            busy = settingSending,
            answer = sendingAnswer,
            onSet = { onSetSending(settingUpNow.accountId, it) },
            onClose = { settingUp = null },
        )
    }

    removing?.let { asked ->
        AlertDialog(
            onDismissRequest = { removing = null },
            text = { Text(stringResource(Res.string.mail_accounts_remove_question, asked.address)) },
            confirmButton = {
                TextButton(
                    onClick = { removing = null; onRemove(asked.accountId) },
                    modifier = Modifier.testTag("mail-account-remove-confirm"),
                ) { Text(stringResource(Res.string.mail_accounts_remove)) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(Res.string.mail_cancel)) } },
        )
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(Res.string.mail_accounts_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.mail_accounts_explain), style = MaterialTheme.typography.bodyMedium)
                Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                    when {
                        accounts == null -> CircularProgressIndicator(Modifier.size(20.dp).testTag("mail-accounts-loading"), strokeWidth = 2.dp)
                        accounts.isEmpty() -> Text(stringResource(Res.string.mail_accounts_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    accounts.orEmpty().forEach { account ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(account.address, Modifier.testTag("mail-account"))
                                Text(
                                    account.sending?.let { stringResource(Res.string.mail_accounts_sends_through, account.host, it.host) } ?: account.host,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (account.sending == null) {
                                TextButton(
                                    onClick = { onOpenSending(); settingUp = account },
                                    modifier = Modifier.testTag("mail-account-set-up-sending"),
                                ) { Text(stringResource(Res.string.mail_accounts_set_up_sending)) }
                            }
                            TextButton(
                                onClick = { removing = account },
                                modifier = Modifier.testTag("mail-account-remove"),
                            ) { Text(stringResource(Res.string.mail_accounts_remove)) }
                        }
                    }
                }
                if (removeFailed) Text(stringResource(Res.string.mail_accounts_remove_failed), color = MaterialTheme.colorScheme.error)
                HorizontalDivider()
                Text(stringResource(Res.string.mail_accounts_add_title), style = MaterialTheme.typography.titleSmall)
                val chosen = picked
                if (chosen == null) {
                    Text(stringResource(Res.string.mail_accounts_pick), style = MaterialTheme.typography.bodyMedium)
                    MailProvider.listed.forEach { row -> ProviderRow(row, enabled = !adding) { picked = row; tried = false } }
                } else {
                    TextButton(
                        // ⚠ Everything typed goes with it: nothing waits unseen behind the list, a password least of all.
                        onClick = {
                            picked = null
                            tried = false
                            address = ""
                            password = ""
                            overrides = Overrides()
                            showServer = false
                        },
                        enabled = !adding,
                        modifier = Modifier.testTag("mail-provider-back"),
                    ) { Text(stringResource(Res.string.mail_accounts_back)) }
                    provider?.let { Guide(it) }
                    OutlinedTextField(
                        value = address,
                        onValueChange = { address = it; onDiscover(it) },
                        singleLine = true,
                        enabled = !adding,
                        label = { Text(stringResource(Res.string.mail_accounts_address)) },
                        placeholder = if (chosen.domains.isEmpty()) null else ({ Text("name@${chosen.domains.first()}") }),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth().testTag("mail-account-address"),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        singleLine = true,
                        enabled = !adding,
                        label = {
                            Text(
                                stringResource(
                                    if (provider?.way == MailProvider.Way.APP_PASSWORD) Res.string.mail_accounts_app_password else Res.string.mail_accounts_password,
                                ),
                            )
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().testTag("mail-account-password"),
                    )
                    when {
                        provider == MailProvider.MICROSOFT -> Text(
                            stringResource(if (MailAccountSetups.isMicrosoft(address)) Res.string.mail_accounts_microsoft else Res.string.mail_accounts_microsoft_hosted),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("mail-account-microsoft"),
                        )
                        MailAccountSetups.isProton(address) -> Hint(Res.string.mail_accounts_hint_bridge)
                    }
                    if (found != null && found.provider != MailProvider.MICROSOFT) {
                        Text(
                            stringResource(Res.string.mail_accounts_found, domain),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("mail-account-found"),
                        )
                    }
                    TextButton(
                        onClick = { showServer = !showServer },
                        modifier = Modifier.testTag("mail-account-server-toggle"),
                    ) {
                        Text(
                            if (showServer) {
                                stringResource(Res.string.mail_accounts_server_hide)
                            } else {
                                stringResource(Res.string.mail_accounts_server_show, setup.host.ifBlank { "?" })
                            },
                        )
                    }
                    if (showServer) {
                        ServerFields(setup, enabled = !adding, onChange = ::edit)
                        Text(stringResource(Res.string.mail_accounts_outgoing), style = MaterialTheme.typography.titleSmall)
                        setup.sending?.let { sending ->
                            SendingFields(sending, enabled = !adding) { change -> edit { copy(sending = sending.change()) } }
                        }
                    }
                }
                Hint(Res.string.mail_accounts_not_private)
                answer?.takeIf { tried || it == AccountAnswer.ADDED || it == AccountAnswer.ADDED_NOT_SENDING }?.let {
                    Text(
                        provider.refusal(it) ?: stringResource(it.message()),
                        color = if (it == AccountAnswer.ADDED || it == AccountAnswer.ADDED_NOT_SENDING) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.testTag("mail-account-outcome"),
                    )
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onClose) { Text(stringResource(Res.string.mail_own_addresses_done)) }
                TextButton(
                    onClick = { tried = true; onAdd(setup, password) },
                    enabled = picked != null && provider != MailProvider.MICROSOFT && setup.complete && password.isNotEmpty() && !adding,
                    modifier = Modifier.testTag("mail-account-add"),
                ) {
                    if (adding) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text(stringResource(Res.string.mail_accounts_add))
                    }
                }
            }
        },
    )
}

/** The server fields the user changed; each `null` follows what the address suggests. */
private data class Overrides(
    val host: String? = null,
    val port: Int? = null,
    val security: String? = null,
    val username: String? = null,
    val sending: MailSendingSetup? = null,
) {
    fun applyTo(guess: MailAccountSetup) = guess.copy(
        host = host ?: guess.host,
        port = port ?: guess.port,
        security = security ?: guess.security,
        username = username ?: guess.username,
        sending = sending ?: guess.sending,
    )

    /** These overrides once [before] became [after] by one edit. */
    fun after(before: MailAccountSetup, after: MailAccountSetup) = copy(
        host = if (after.host != before.host) after.host else host,
        port = if (after.port != before.port) after.port else port,
        security = if (after.security != before.security) after.security else security,
        username = if (after.username != before.username) after.username else username,
        sending = if (after.sending != before.sending) after.sending else sending,
    )
}

/**
 * Sets up sending for an account added before it could send: its outgoing server, signed in to
 * with the login this device already holds. ⚠ No password field: the password never leaves Control.
 */
@Composable
private fun SendingDialog(
    account: MailAccountInfo,
    busy: Boolean,
    answer: AccountAnswer?,
    onSet: (MailSendingSetup) -> Unit,
    onClose: () -> Unit,
) {
    var sending by remember(account.accountId) { mutableStateOf(MailAccountSetups.guessSending(account.address)) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(Res.string.mail_accounts_set_up_sending)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.mail_accounts_sending_explain, account.address), style = MaterialTheme.typography.bodyMedium)
                SendingFields(sending, enabled = !busy) { change -> sending = sending.change() }
                answer?.let {
                    Text(stringResource(it.message()), color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("mail-account-sending-outcome"))
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onClose) { Text(stringResource(Res.string.mail_cancel)) }
                TextButton(
                    onClick = { onSet(sending) },
                    enabled = sending.complete && !busy,
                    modifier = Modifier.testTag("mail-account-sending-set"),
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Text(stringResource(Res.string.mail_accounts_sending_set))
                }
            }
        },
    )
}

@Composable
private fun SendingFields(sending: MailSendingSetup, enabled: Boolean, onChange: (MailSendingSetup.() -> MailSendingSetup) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = sending.host,
                onValueChange = { value -> onChange { copy(host = value.trim()) } },
                singleLine = true,
                enabled = enabled,
                label = { Text(stringResource(Res.string.mail_accounts_host)) },
                modifier = Modifier.weight(1f).testTag("mail-account-smtp-host"),
            )
            OutlinedTextField(
                value = if (sending.port == 0) "" else sending.port.toString(),
                onValueChange = { value -> onChange { copy(port = value.filter(Char::isDigit).take(5).toIntOrNull() ?: 0) } },
                singleLine = true,
                enabled = enabled,
                label = { Text(stringResource(Res.string.mail_accounts_port)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(96.dp).testTag("mail-account-smtp-port"),
            )
        }
        SecurityChoice(sending.security, MailAccountSetups.isThisComputer(sending.host), enabled, "mail-account-smtp-security") { onChange { copy(security = it) } }
    }
}

/** TLS from the start, STARTTLS, or (to this computer only) none. */
@Composable
private fun SecurityChoice(selected: String, local: Boolean, enabled: Boolean, tag: String, onPick: (String) -> Unit) {
    listOf(
        MailAccount.Security.TLS to Res.string.mail_accounts_security_tls,
        MailAccount.Security.STARTTLS to Res.string.mail_accounts_security_starttls,
        MailAccount.Security.NONE to Res.string.mail_accounts_security_none,
    ).forEach { (security, label) ->
        // ⚠ No TLS only to this computer (Proton Mail Bridge): the client refuses it elsewhere.
        val allowed = security != MailAccount.Security.NONE || local
        Row(
            Modifier.fillMaxWidth().selectable(
                selected = selected == security,
                enabled = enabled && allowed,
                role = Role.RadioButton,
                onClick = { onPick(security) },
            ).testTag("$tag-$security"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected == security, onClick = null, enabled = enabled && allowed)
            Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ServerFields(setup: MailAccountSetup, enabled: Boolean, onChange: (MailAccountSetup.() -> MailAccountSetup) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = setup.host,
                onValueChange = { value -> onChange { copy(host = value.trim()) } },
                singleLine = true,
                enabled = enabled,
                label = { Text(stringResource(Res.string.mail_accounts_host)) },
                modifier = Modifier.weight(1f).testTag("mail-account-host"),
            )
            OutlinedTextField(
                // Empty while the user retypes it: 0, which is no port, so Add waits.
                value = if (setup.port == 0) "" else setup.port.toString(),
                onValueChange = { value -> onChange { copy(port = value.filter(Char::isDigit).take(5).toIntOrNull() ?: 0) } },
                singleLine = true,
                enabled = enabled,
                label = { Text(stringResource(Res.string.mail_accounts_port)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(96.dp).testTag("mail-account-port"),
            )
        }
        OutlinedTextField(
            value = setup.username,
            onValueChange = { value -> onChange { copy(username = value) } },
            singleLine = true,
            enabled = enabled,
            label = { Text(stringResource(Res.string.mail_accounts_username)) },
            modifier = Modifier.fillMaxWidth().testTag("mail-account-username"),
        )
        SecurityChoice(setup.security, MailAccountSetups.isThisComputer(setup.host), enabled, "mail-account-security") { picked ->
            onChange { copy(security = picked) }
        }
    }
}

/** One row of the provider list. Microsoft's says why it cannot be chosen yet. */
@Composable
private fun ProviderRow(provider: MailProvider, enabled: Boolean, onPick: () -> Unit) {
    val open = enabled && provider.way != MailProvider.Way.NOT_YET
    Column(
        Modifier.fillMaxWidth()
            .clickable(enabled = open, role = Role.Button, onClick = onPick)
            .padding(vertical = 10.dp)
            .testTag("mail-provider-${provider.name}"),
    ) {
        Text(
            stringResource(provider.label()),
            style = MaterialTheme.typography.bodyLarge,
            color = if (open) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (provider) {
            MailProvider.MICROSOFT -> Hint(Res.string.mail_provider_microsoft_later)
            MailProvider.OTHER -> Hint(Res.string.mail_provider_other_hint)
            else -> Unit
        }
    }
}

/** What [provider] wants done before Mail can sign in, with a button to that provider's own page. */
@Composable
private fun Guide(provider: MailProvider) {
    val name = stringResource(provider.label())
    val text = when (provider) {
        MailProvider.GOOGLE -> stringResource(Res.string.mail_guide_google)
        MailProvider.ICLOUD -> stringResource(Res.string.mail_guide_icloud)
        MailProvider.MICROSOFT -> return
        else -> when (provider.way) {
            MailProvider.Way.APP_PASSWORD -> stringResource(Res.string.mail_guide_app_password, name)
            MailProvider.Way.TURN_ON_IMAP -> stringResource(Res.string.mail_guide_imap, name)
            else -> return
        }
    }
    val uris = LocalUriHandler.current
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium, modifier = Modifier.testTag("mail-provider-guide")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.testTag("mail-provider-guide-text"))
            provider.helpUrl?.let { url ->
                TextButton(
                    onClick = { runCatching { uris.openUri(url) } },
                    modifier = Modifier.testTag("mail-provider-guide-open"),
                ) { Text(stringResource(Res.string.mail_guide_open, name)) }
            }
        }
    }
}

private fun MailProvider.label(): StringResource = when (this) {
    MailProvider.GOOGLE -> Res.string.mail_provider_google
    MailProvider.MICROSOFT -> Res.string.mail_provider_microsoft
    MailProvider.YAHOO -> Res.string.mail_provider_yahoo
    MailProvider.AOL -> Res.string.mail_provider_aol
    MailProvider.ICLOUD -> Res.string.mail_provider_icloud
    MailProvider.GMX -> Res.string.mail_provider_gmx
    MailProvider.WEB_DE -> Res.string.mail_provider_web_de
    MailProvider.PROTON -> Res.string.mail_provider_proton
    MailProvider.OTHER -> Res.string.mail_provider_other
}

/**
 * A refused sign-in worded for the provider: its usual cause is the step the guide named, not a
 * mistyped password. `null` where the plain sentence fits.
 */
@Composable
private fun MailProvider?.refusal(answer: AccountAnswer): String? {
    if (this == null || answer != AccountAnswer.AUTH_FAILED) return null
    return when (way) {
        MailProvider.Way.APP_PASSWORD -> stringResource(Res.string.mail_accounts_auth_failed_app_password, stringResource(label()))
        MailProvider.Way.TURN_ON_IMAP -> stringResource(Res.string.mail_accounts_auth_failed_imap, stringResource(label()))
        else -> null
    }
}

@Composable
private fun Hint(text: StringResource) {
    Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun AccountAnswer.message(): StringResource = when (this) {
    AccountAnswer.ADDED -> Res.string.mail_accounts_added
    AccountAnswer.AUTH_FAILED -> Res.string.mail_accounts_auth_failed
    AccountAnswer.UNREACHABLE -> Res.string.mail_accounts_unreachable
    AccountAnswer.TLS -> Res.string.mail_accounts_tls
    AccountAnswer.INSECURE -> Res.string.mail_accounts_insecure
    AccountAnswer.TIMEOUT -> Res.string.mail_accounts_timeout
    AccountAnswer.NOT_SUPPORTED -> Res.string.mail_accounts_not_supported
    AccountAnswer.BAD_INPUT -> Res.string.mail_accounts_bad_input
    AccountAnswer.FAILED -> Res.string.mail_accounts_failed
    AccountAnswer.ADDED_NOT_SENDING -> Res.string.mail_accounts_added_not_sending
    AccountAnswer.NOT_HERE -> Res.string.mail_accounts_not_here
}
