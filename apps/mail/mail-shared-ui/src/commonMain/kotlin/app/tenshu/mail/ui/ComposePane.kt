package app.tenshu.mail.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tenshu.mail.model.MailContactOption
import app.tenshu.mail.model.MailPerson
import app.tenshu.mail.shared.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.tenshu.mail.MailAttachment

/**
 * Writing a message.
 *
 * @param closeRequested the screen wants this pane for something else. The composer saves and
 *   reports [onDone]; if the save fails it stays and reports [onCloseRefused].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ComposePane(
    viewModel: ComposeViewModel,
    closeRequested: Boolean,
    onDone: (ComposeDone) -> Unit,
    onCloseRefused: () -> Unit,
    files: MailFiles = koinInject(),
) {
    val state by viewModel.uiState.collectAsState()
    val scope = rememberCoroutineScope()
    var tooLarge by remember { mutableStateOf(false) }

    LaunchedEffect(state.done) { state.done?.let(onDone) }
    // ⚠ Keyed on `loading` too: a close asked for while a draft is still being read is ignored by
    // the view model, and would otherwise never be asked for again.
    LaunchedEffect(closeRequested, state.loading) { if (closeRequested && !state.loading) viewModel.close() }
    LaunchedEffect(state.problem, closeRequested) { if (closeRequested && state.problem != null) onCloseRefused() }

    if (state.loading) {
        Centered(stringResource(Res.string.mail_loading))
        return
    }
    val editable = !state.busy

    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when {
            tooLarge -> ProblemLine(stringResource(Res.string.mail_problem_attach_too_large, MAX_ATTACHMENT_MB), { tooLarge = false })
            state.problem != null -> ProblemLine(state.problem!!.text(), viewModel::dismissProblem)
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.Center) {
            Text(stringResource(Res.string.mail_to), Modifier.align(Alignment.CenterVertically), color = MaterialTheme.colorScheme.onSurfaceVariant)
            state.recipients.forEach { fingerprint ->
                val contact = state.contacts.firstOrNull { it.fingerprint == fingerprint }
                InputChip(
                    selected = false,
                    enabled = editable,
                    onClick = { viewModel.removeRecipient(fingerprint) },
                    label = { Text(MailPerson(fingerprint, "", contact?.name.orEmpty()).label()) },
                    trailingIcon = { Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.mail_remove), modifier = Modifier.size(16.dp)) },
                )
            }
            RecipientPicker(
                choices = state.contacts.filter { it.fingerprint !in state.recipients },
                enabled = editable,
                onPick = viewModel::addRecipient,
            )
        }
        if (state.contacts.isEmpty()) {
            Text(stringResource(Res.string.mail_no_contacts), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        OutlinedTextField(
            value = state.subject,
            onValueChange = viewModel::setSubject,
            enabled = editable,
            singleLine = true,
            label = { Text(stringResource(Res.string.mail_subject)) },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = state.body,
            onValueChange = viewModel::setBody,
            enabled = editable,
            placeholder = { Text(stringResource(Res.string.mail_body_hint)) },
            modifier = Modifier.fillMaxWidth().weight(1f),
        )

        state.attachments.forEach { attachment ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.AttachFile, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(attachment.fileName, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.width(8.dp))
                Text(mailSizeLabel(attachment.sizeBytes), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { viewModel.removeAttachment(attachment.attachmentId) }, enabled = editable) {
                    Text(stringResource(Res.string.mail_remove))
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = viewModel::send, enabled = editable) { Text(stringResource(Res.string.mail_send)) }
            OutlinedButton(
                enabled = editable,
                onClick = {
                    scope.launch {
                        // The dialog refuses a file no message could carry before reading it; the
                        // service still decides what the *message* can carry with this one added.
                        val picked = try {
                            files.pick(MailAttachment.MAX_BYTES_PER_MESSAGE) ?: return@launch
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // An unreadable file is a sentence on screen, never a thrown composition.
                            viewModel.onAttachFileFailed()
                            return@launch
                        }
                        if (picked.tooLarge) tooLarge = true else viewModel.attach(picked.name, picked.mimeType, picked.bytes)
                    }
                },
            ) {
                Icon(Icons.Default.AttachFile, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(Res.string.mail_attach))
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = viewModel::discard, enabled = editable) { Text(stringResource(Res.string.mail_discard)) }
            TextButton(onClick = viewModel::close, enabled = editable) { Text(stringResource(Res.string.mail_save_close)) }
        }
    }
}

/** ⚠ A picker, not a text field: mail goes to contacts, and a typed address could not be delivered. */
@Composable
private fun RecipientPicker(choices: List<MailContactOption>, enabled: Boolean, onPick: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, enabled = enabled && choices.isNotEmpty()) {
            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(Res.string.mail_add_recipient))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { contact ->
                DropdownMenuItem(
                    text = { Text(MailPerson(contact.fingerprint, "", contact.name).label()) },
                    onClick = {
                        expanded = false
                        onPick(contact.fingerprint)
                    },
                )
            }
        }
    }
}
