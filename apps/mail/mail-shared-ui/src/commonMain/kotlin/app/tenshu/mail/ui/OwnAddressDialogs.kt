package app.tenshu.mail.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.tenshu.mail.shared.resources.*
import org.jetbrains.compose.resources.stringResource
import app.tenshu.mail.model.AddressRegistration
import org.tenshu.mail.MailOwnAddresses
import org.tenshu.mail.common.MailAddressRules

/*
 * The user's own addresses (`mail-private-email-service.md` §3.9 *The user's own addresses*), and the
 * addresses the user receives internet mail at (§3.10 *The inbox*).
 */

/** The list of the user's own addresses, to add to and take from. */
@Composable
internal fun OwnAddressesDialog(
    addresses: Set<String>,
    refused: Boolean,
    onSet: (address: String, own: Boolean) -> Unit,
    onClose: () -> Unit,
) {
    var typed by remember { mutableStateOf("") }
    val valid = MailOwnAddresses.normalize(typed) != null
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(Res.string.mail_own_addresses_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.mail_own_addresses_explain), style = MaterialTheme.typography.bodyMedium)
                Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                    addresses.sorted().forEach { address ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(address, Modifier.weight(1f))
                            IconButton(onClick = { onSet(address, false) }) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.mail_own_addresses_remove, address), modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(Res.string.mail_own_addresses_hint)) },
                        modifier = Modifier.weight(1f).testTag("mail-own-address-field"),
                    )
                    TextButton(onClick = { onSet(typed, true); typed = "" }, enabled = valid) {
                        Text(stringResource(Res.string.mail_own_addresses_add))
                    }
                }
                if (refused) Text(stringResource(Res.string.mail_own_addresses_refused), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(Res.string.mail_own_addresses_done)) } },
    )
}

/** Before an import: is [address], where the file's mail was delivered, the user's? */
@Composable
internal fun ImportQuestionDialog(address: String, onAnswer: (mine: Boolean) -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(Res.string.mail_import_question_title)) },
        text = { Text(stringResource(Res.string.mail_import_question, address)) },
        confirmButton = { TextButton(onClick = { onAnswer(true) }) { Text(stringResource(Res.string.mail_import_question_yes)) } },
        dismissButton = { TextButton(onClick = { onAnswer(false) }) { Text(stringResource(Res.string.mail_import_question_no)) } },
    )
}

/**
 * The addresses the user receives internet mail at, each with a *Remove* that asks first, a
 * field to register another, and *Rotate key*, which asks first too. A name registers on
 * [domain] alone (D18); the field says what the registry's rules refuse as it is typed
 * (`MailAddressRules.localPartRefusal`), before anything is asked.
 * ⚠⚠ A removed address can be registered again by the user for 30 days, and after that by nobody:
 * the question before *Remove* says so.
 */
@Composable
internal fun ReceivingAddressesDialog(
    domain: String,
    addresses: Set<String>,
    registering: Boolean,
    outcome: AddressRegistration?,
    /** With [AddressRegistration.LIMIT]: the address the account holds. */
    heldAddress: String?,
    /** The address being registered, or last registered: shown again when the dialog reopens mid-way. */
    address: String?,
    /** How many registrations have ended: the field clears after each one that registered. */
    registrations: Int,
    onRegister: (address: String) -> Unit,
    onRelease: (address: String) -> Unit,
    onRotate: () -> Unit,
    onClose: () -> Unit,
) {
    var typed by remember { mutableStateOf(if (registering) address.orEmpty().substringBefore('@') else "") }
    var releasing by remember { mutableStateOf<String?>(null) }
    var rotating by remember { mutableStateOf(false) }
    if (rotating) {
        AlertDialog(
            onDismissRequest = { rotating = false },
            title = { Text(stringResource(Res.string.mail_receiving_rotate_title)) },
            text = { Text(stringResource(Res.string.mail_receiving_rotate_question)) },
            confirmButton = {
                TextButton(
                    onClick = { rotating = false; onRotate() },
                    modifier = Modifier.testTag("mail-receiving-rotate-confirm"),
                ) { Text(stringResource(Res.string.mail_receiving_rotate)) }
            },
            dismissButton = { TextButton(onClick = { rotating = false }) { Text(stringResource(Res.string.mail_cancel)) } },
        )
    }
    releasing?.let { asked ->
        AlertDialog(
            onDismissRequest = { releasing = null },
            text = { Text(stringResource(Res.string.mail_receiving_release_question, asked)) },
            confirmButton = {
                TextButton(
                    onClick = { releasing = null; onRelease(asked) },
                    modifier = Modifier.testTag("mail-receiving-release-confirm"),
                ) { Text(stringResource(Res.string.mail_receiving_release)) }
            },
            dismissButton = { TextButton(onClick = { releasing = null }) { Text(stringResource(Res.string.mail_cancel)) } },
        )
    }
    // A registered address is listed above: the field is free for the next.
    LaunchedEffect(registrations) { if (outcome == AddressRegistration.REGISTERED) typed = "" }
    val name = typed.trim()
    val refusal = MailAddressRules.localPartRefusal(name)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(Res.string.mail_receiving_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.mail_receiving_explain), style = MaterialTheme.typography.bodyMedium)
                Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                    if (addresses.isEmpty()) {
                        Text(stringResource(Res.string.mail_receiving_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    addresses.sorted().forEach { address ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(address, Modifier.weight(1f).testTag("mail-receiving-address"))
                            TextButton(
                                onClick = { releasing = address },
                                enabled = !registering,
                                modifier = Modifier.testTag("mail-receiving-release"),
                            ) { Text(stringResource(Res.string.mail_receiving_release)) }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it },
                        singleLine = true,
                        enabled = !registering,
                        placeholder = { Text(stringResource(Res.string.mail_receiving_name_hint)) },
                        isError = name.isNotEmpty() && refusal != null,
                        modifier = Modifier.weight(1f).testTag("mail-receiving-field"),
                    )
                    // Beside the field, not its suffix: a suffix shows only once the field has focus.
                    Text("@$domain", Modifier.padding(start = 4.dp).testTag("mail-receiving-domain"))
                    TextButton(
                        onClick = { onRegister("${name.lowercase()}@$domain") },
                        enabled = refusal == null && !registering,
                        modifier = Modifier.testTag("mail-receiving-register"),
                    ) {
                        if (registering) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Text(stringResource(Res.string.mail_receiving_register))
                        }
                    }
                }
                // What the rules refuse, as it is typed; nothing for an empty field.
                if (name.isNotEmpty() && refusal != null && !registering) {
                    Text(
                        stringResource(refusal.message()),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("mail-receiving-rule"),
                    )
                }
                TextButton(
                    onClick = { rotating = true },
                    enabled = !registering,
                    modifier = Modifier.testTag("mail-receiving-rotate"),
                ) { Text(stringResource(Res.string.mail_receiving_rotate)) }
                outcome?.let {
                    Text(
                        if (it == AddressRegistration.LIMIT) stringResource(it.message(), heldAddress.orEmpty()) else stringResource(it.message()),
                        color = if (it in DONE) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("mail-receiving-outcome"),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(Res.string.mail_own_addresses_done)) } },
    )
}

private fun MailAddressRules.Refusal.message() = when (this) {
    MailAddressRules.Refusal.TOO_SHORT -> Res.string.mail_receiving_rule_too_short
    MailAddressRules.Refusal.TOO_LONG -> Res.string.mail_receiving_rule_too_long
    // A name has no `@` or domain of its own: either is a character the field does not take.
    MailAddressRules.Refusal.BAD_CHARACTER,
    MailAddressRules.Refusal.NOT_AN_ADDRESS,
    MailAddressRules.Refusal.WRONG_DOMAIN,
    -> Res.string.mail_receiving_rule_characters
    MailAddressRules.Refusal.BAD_ENDS -> Res.string.mail_receiving_rule_ends
    MailAddressRules.Refusal.DOUBLE_SEPARATOR -> Res.string.mail_receiving_rule_double
    MailAddressRules.Refusal.RESERVED -> Res.string.mail_receiving_reserved
}

/** The outcomes that did what was asked. */
private val DONE = setOf(AddressRegistration.REGISTERED, AddressRegistration.RELEASED, AddressRegistration.ROTATED, AddressRegistration.ROTATED_SOME_TAKEN)

private fun AddressRegistration.message() = when (this) {
    AddressRegistration.REGISTERED -> Res.string.mail_receiving_registered
    AddressRegistration.RELEASED -> Res.string.mail_receiving_released
    AddressRegistration.ROTATED -> Res.string.mail_receiving_rotated
    AddressRegistration.ROTATED_SOME_TAKEN -> Res.string.mail_receiving_rotated_some_taken
    AddressRegistration.TAKEN -> Res.string.mail_receiving_taken
    AddressRegistration.LIMIT -> Res.string.mail_receiving_limit
    AddressRegistration.YEARLY_LIMIT -> Res.string.mail_receiving_yearly_limit
    AddressRegistration.RESERVED -> Res.string.mail_receiving_reserved
    AddressRegistration.NOT_ALLOWED -> Res.string.mail_receiving_not_allowed
    AddressRegistration.OFFLINE -> Res.string.mail_receiving_offline
    AddressRegistration.NOT_ENTITLED -> Res.string.mail_receiving_not_entitled
    AddressRegistration.NOT_SIGNED_IN -> Res.string.mail_receiving_not_signed_in
    AddressRegistration.BAD_ADDRESS -> Res.string.mail_receiving_bad_address
    AddressRegistration.NO_MAIL_SERVER -> Res.string.mail_receiving_no_server
    AddressRegistration.FAILED -> Res.string.mail_receiving_failed
}
