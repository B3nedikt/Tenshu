package app.tenshu.mail.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import app.tenshu.mail.model.MailSearchFilter
import app.tenshu.ui.input.AppSearchBar
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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

/**
 * Mail's search bar, which is also the list's top bar (Material's search app bar, as Gmail has).
 *
 * On a phone it is the screen's only bar: [onMenu] opens the drawer from its leading button, and
 * tapping it opens the full-screen search view, which holds the recent searches until something is
 * typed and then the chips and the results. Leaving the view (its back arrow, system Back) empties
 * the search. Submitting only puts the keyboard away: the results are already on screen.
 *
 * From a tablet's width up it is docked over the list ([AppSearchBar]): its panel holds only the
 * recent searches, and the results take the list's place below it, so a result opened beside the
 * list stays marked there.
 */
@Composable
internal fun MailSearchTopBar(
    state: MailSearchUiState,
    /** Opens the drawer; `null` where the folders are already on screen. */
    onMenu: (() -> Unit)?,
    /** Docked over the list, or the phone's full-screen search: the layout's choice, not the width's. */
    docked: Boolean,
    search: MailSearchViewModel,
    expandedContent: @Composable () -> Unit,
) {
    val focus = LocalFocusManager.current
    AppSearchBar(
        query = state.query,
        onQueryChange = search::onQueryChanged,
        // ⚠⚠ Open for as long as the field is in use, docked too: Material's field drops its focus
        // ~100 ms after the bar closes, so a bar closed on the first keystroke would stop the typing.
        active = state.expanded,
        onActiveChange = { expanded ->
            when {
                expanded -> search.setExpanded(true)
                // Docked, closing leaves a typed search standing: its results are in the list.
                docked -> search.collapse()
                else -> search.setExpanded(false)
            }
        },
        onSearch = {
            search.onSearch()
            if (docked) search.collapse()
            focus.clearFocus()
        },
        docked = docked,
        // Docked, the panel is for the recent searches alone: typing shows results in the list.
        panelVisible = state.query.isEmpty() && state.recent.isNotEmpty(),
        modifier = Modifier.testTag("mail-search"),
        placeholder = stringResource(Res.string.mail_search_hint),
        collapseOnSearch = false,
        leadingContent = when {
            !docked && state.expanded -> ({
                IconButton(onClick = { search.setExpanded(false) }, modifier = Modifier.testTag("mail-search-back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(Res.string.mail_search_close))
                }
            })
            onMenu != null && !docked -> ({
                IconButton(onClick = onMenu, modifier = Modifier.testTag("mail-menu")) {
                    Icon(Icons.Default.Menu, contentDescription = stringResource(Res.string.mail_open_menu))
                }
            })
            else -> null
        },
        trailingIcon = if (state.query.isNotEmpty()) ({
            IconButton(onClick = { search.onQueryChanged("") }) {
                Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.mail_search_clear))
            }
        }) else null,
    ) {
        if (docked || state.query.isEmpty()) {
            RecentSearches(state.recent, onPick = search::searchAgain, onForget = search::forgetRecent, onClear = search::clearRecent)
        } else {
            expandedContent()
        }
    }
}

/** The recent searches, offered while the field is empty. Nothing at all when there are none. */
@Composable
private fun RecentSearches(recent: List<String>, onPick: (String) -> Unit, onForget: (String) -> Unit, onClear: () -> Unit) {
    if (recent.isEmpty()) return
    Column(Modifier.fillMaxWidth().testTag("mail-recent-searches")) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(Res.string.mail_search_recent),
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onClear) { Text(stringResource(Res.string.mail_search_recent_clear)) }
        }
        recent.forEach { query ->
            ListItem(
                headlineContent = { Text(query, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingContent = { Icon(Icons.Default.History, contentDescription = null) },
                trailingContent = {
                    IconButton(onClick = { onForget(query) }) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.mail_search_recent_forget, query))
                    }
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.clickable { onPick(query) },
            )
        }
    }
}

/** The chips that narrow a search: Unread, Starred, Has attachment. */
@Composable
internal fun MailSearchFilters(chosen: Set<MailSearchFilter>, onToggle: (MailSearchFilter) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MailSearchFilter.entries.forEach { filter ->
            val selected = filter in chosen
            FilterChip(
                selected = selected,
                onClick = { onToggle(filter) },
                label = { Text(filterLabel(filter)) },
                leadingIcon = if (selected) ({ Icon(Icons.Default.Check, contentDescription = null, Modifier.size(FilterChipDefaults.IconSize)) }) else null,
                modifier = Modifier.testTag("mail-filter-${filter.name.lowercase()}"),
            )
        }
    }
}

@Composable
private fun filterLabel(filter: MailSearchFilter): String = stringResource(
    when (filter) {
        MailSearchFilter.UNREAD -> Res.string.mail_filter_unread
        MailSearchFilter.STARRED -> Res.string.mail_folder_starred
        MailSearchFilter.ATTACHMENT -> Res.string.mail_filter_attachment
    }
)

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
