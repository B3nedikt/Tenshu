package app.tenshu.mail.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import org.tenshu.mail.MailOwnAddresses

/* The user's own addresses (`mail-private-email-service.md` §3.9 *The user's own addresses*). */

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
                            IconButton(onClick = { onSet(address, false) }, modifier = Modifier.size(32.dp)) {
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
