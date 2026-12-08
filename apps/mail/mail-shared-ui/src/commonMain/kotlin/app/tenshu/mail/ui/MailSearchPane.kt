package app.tenshu.mail.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tenshu.mail.model.MailLabelInfo
import app.tenshu.mail.model.MailSearchResult
import app.tenshu.mail.shared.resources.*
import kotlin.time.Clock
import org.jetbrains.compose.resources.stringResource

/** The search field above the conversation list. */
@Composable
internal fun MailSearchField(query: String, onQueryChange: (String) -> Unit, onClear: () -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        singleLine = true,
        placeholder = { Text(stringResource(Res.string.mail_search_hint)) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = onClear) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.mail_search_clear))
                }
            }
        },
    )
}

/**
 * The results of a search, in place of the folder's rows. Each row says which folder it is in,
 * because a result is opened as that folder shows it.
 */
@Composable
internal fun MailSearchResults(
    state: MailSearchUiState,
    /** The open pane's folder and row key, to highlight the result it was opened from. */
    selected: Pair<String, String>?,
    labels: List<MailLabelInfo>,
    userFolders: List<MailLabelInfo>,
    onOpen: (MailSearchResult) -> Unit,
) {
    when {
        state.results.isEmpty() && state.phase == MailSearchPhase.SEARCHING -> Centered(stringResource(Res.string.mail_search_searching))
        state.results.isEmpty() -> Centered(stringResource(Res.string.mail_search_no_results))
        else -> Column(Modifier.fillMaxSize()) {
            // The rows are an earlier query's until this one is answered: say so without hiding them.
            if (state.phase == MailSearchPhase.SEARCHING) LinearProgressIndicator(Modifier.fillMaxWidth())
            val now = remember(state.results) { Clock.System.now().toEpochMilliseconds() }
            LazyColumn(Modifier.fillMaxSize()) {
                // ⚠ Keyed by folder too: a draft and its thread's row may share a thread id.
                items(state.results, key = { it.folder + "/" + it.conversation.key }) { result ->
                    ConversationRow(
                        row = result.conversation,
                        folder = result.folder,
                        labels = labels,
                        userFolders = userFolders,
                        selected = selected == result.folder to result.conversation.key,
                        now = now,
                        onClick = { onOpen(result) },
                        onToggleStar = null,
                        showFolder = true,
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}
