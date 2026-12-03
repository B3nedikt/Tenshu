package app.tenshu.drive.ui.common.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.focus.FocusRequester
import app.tenshu.drive.shared.resources.Res
import app.tenshu.drive.shared.resources.file_search_close
import app.tenshu.drive.shared.resources.file_search_placeholder
import app.tenshu.drive.shared.resources.file_search_settings
import app.tenshu.drive.shared.resources.search_both_off
import app.tenshu.drive.shared.resources.search_documents_failed
import app.tenshu.drive.shared.resources.search_documents_header
import app.tenshu.drive.shared.resources.search_documents_not_indexed
import app.tenshu.drive.shared.resources.search_documents_off
import app.tenshu.drive.shared.resources.search_documents_unavailable
import app.tenshu.drive.shared.resources.search_pictures_failed
import app.tenshu.drive.shared.resources.search_pictures_header
import app.tenshu.drive.shared.resources.search_pictures_no_model
import app.tenshu.drive.shared.resources.search_pictures_no_text_search
import app.tenshu.drive.shared.resources.search_pictures_not_indexed
import app.tenshu.drive.shared.resources.search_pictures_off
import app.tenshu.drive.shared.resources.search_pictures_unavailable
import app.tenshu.drive.shared.resources.search_results_error_body
import app.tenshu.drive.shared.resources.search_results_error_title
import app.tenshu.liststate.ListLoadPhase
import org.tenshu.core.file.sync.SyncRuleSet
import app.tenshu.drive.ui.common.HorizontalFileItem
import app.tenshu.drive.ui.model.FileUiModel
import app.tenshu.ui.input.AppSearchBar
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.SemanticSearchUnavailable
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun FilesSearchBar(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSettingsClicked: () -> Unit = {},
    inputFocusRequester: FocusRequester? = null,
    /** Open / navigate to a tapped result. Hoisted to the host screen — the
     *  search VM has no navigator of its own; the host reuses the same
     *  folder-vs-file handler as its main listing. */
    onResultClicked: (FileUiModel) -> Unit = {},
    /** Overflow ("more") action on a result row — the host shows its
     *  file-actions sheet, exactly like a listing row's overflow. */
    onResultMoreClicked: (FileUiModel) -> Unit = {},
    /** This device's effective sync-rule set + per-row presence probe, both
     *  supplied by the *host screen's* VM. The search VM sources the result
     *  rows themselves (`FilesRepository.searchFiles`), but the offline-glyph
     *  inputs stay hoisted — they're device/screen state, not file data — and
     *  drive each row's glyph exactly like the main listings
     *  (`docs/proposals/drive-offline-online.md` §3–§4). */
    syncRules: SyncRuleSet = SyncRuleSet.Default,
    localDataLoader: (suspend (path: String) -> Boolean)? = null,
    viewModel: FilesSearchBarViewModel = koinViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()

    FilesSearchBarContent(
        modifier = modifier,
        enabled = enabled,
        uiState = uiState,
        onQueryChanged = viewModel::onQueryChanged,
        onActiveChanged = viewModel::onActiveChanged,
        onSearchClicked = viewModel::onSearchClicked,
        // Collapse the search overlay as we hand off to the host (navigation or
        // the actions sheet) so the full-screen results don't stay on top.
        onResultClicked = { file ->
            viewModel.onActiveChanged(false)
            onResultClicked(file)
        },
        onResultMoreClicked = { file ->
            viewModel.onActiveChanged(false)
            onResultMoreClicked(file)
        },
        onSettingsClicked = onSettingsClicked,
        inputFocusRequester = inputFocusRequester,
        syncRules = syncRules,
        localDataLoader = localDataLoader,
    )
}

@Composable
fun FilesSearchBarContent(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    uiState: FileSearchBarUiState,
    onQueryChanged: (String) -> Unit,
    onActiveChanged: (Boolean) -> Unit,
    onSearchClicked: (String) -> Unit,
    onResultClicked: (FileUiModel) -> Unit = {},
    onResultMoreClicked: (FileUiModel) -> Unit = {},
    onSettingsClicked: () -> Unit = {},
    inputFocusRequester: FocusRequester? = null,
    /** Effective sync-rule set + per-row presence probe for result rows; see the
     *  [FilesSearchBar] overload. Default rule set / null loader keeps `@Preview`s buildable. */
    syncRules: SyncRuleSet = SyncRuleSet.Default,
    localDataLoader: (suspend (path: String) -> Boolean)? = null,
) {
    AppSearchBar(
        modifier = modifier,
        query = uiState.query,
        onQueryChange = onQueryChanged,
        active = uiState.isActive,
        onActiveChange = onActiveChanged,
        onSearch = onSearchClicked,
        enabled = enabled,
        placeholder = stringResource(Res.string.file_search_placeholder),
        inputFocusRequester = inputFocusRequester,
        trailingIcon = {
            if (uiState.isActive) {
                Icon(
                    modifier = Modifier.clickable {
                        if (uiState.query.isNotEmpty()) {
                            onQueryChanged("")
                        } else {
                            onActiveChanged(false)
                        }
                    },
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(Res.string.file_search_close)
                )
            } else {
                IconButton(onClick = onSettingsClicked) {
                    Icon(
                        Icons.Default.Settings,
                        contentDescription = stringResource(Res.string.file_search_settings)
                    )
                }
            }
        }
    ) {
        // ⚠ A failed search used to arrive as zero results, i.e. as "nothing matches" — which is
        // the one thing a search must be able to say truthfully. Only the failure gets a message:
        // a genuine no-match still renders as an empty list, which is the existing product
        // choice and not this change's business.
        //
        // ⚠ A list item, not an early return: the picture search is a separate answer, and a
        // failed name search must not throw away pictures it found or the reason it could not run.
        val nameSearchFailed = uiState.filesLoad == ListLoadPhase.FAILED && uiState.files.isEmpty()
        LazyColumn(
            Modifier.fillMaxWidth()
        ) {
            if (nameSearchFailed) {
                item(key = NAME_SEARCH_FAILED_KEY) {
                    Column(Modifier.fillMaxWidth().padding(24.dp)) {
                        Text(
                            text = stringResource(Res.string.search_results_error_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(Res.string.search_results_error_body),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            itemsIndexed(uiState.files) { _, item ->
                HorizontalFileItem(
                    item = item,
                    effectivePolicy = syncRules.effectivePolicy(item.path),
                    localDataLoader = localDataLoader,
                    containerColor = Color.Transparent,
                    onItemClicked = { onResultClicked(item) },
                    onItemLongClicked = {},
                    onToggleSelection = {},
                    onMoreIconClicked = { onResultMoreClicked(item) }
                )
            }
            // Pictures that look like the query, under the name matches. A picture the name
            // section already shows is not repeated (`FileSearchBarUiState.pictureHits`).
            val pictureHits = uiState.pictureHits
            if (pictureHits.isNotEmpty()) {
                item(key = PICTURES_HEADER_KEY) {
                    Text(
                        modifier = Modifier.fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                            .semantics { heading() },
                        text = stringResource(Res.string.search_pictures_header),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(pictureHits, key = { "picture:" + it.path }) { item ->
                    HorizontalFileItem(
                        item = item,
                        effectivePolicy = syncRules.effectivePolicy(item.path),
                        localDataLoader = localDataLoader,
                        containerColor = Color.Transparent,
                        onItemClicked = { onResultClicked(item) },
                        onItemLongClicked = {},
                        onToggleSelection = {},
                        onMoreIconClicked = { onResultMoreClicked(item) }
                    )
                }
            }
            // Documents whose text contains the query, each with the passage that does.
            val documentHits = uiState.documentHits
            if (documentHits.isNotEmpty()) {
                item(key = DOCUMENTS_HEADER_KEY) {
                    Text(
                        modifier = Modifier.fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                            .semantics { heading() },
                        text = stringResource(Res.string.search_documents_header),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                items(documentHits, key = { "document:" + it.path }) { item ->
                    HorizontalFileItem(
                        item = item,
                        effectivePolicy = syncRules.effectivePolicy(item.path),
                        localDataLoader = localDataLoader,
                        containerColor = Color.Transparent,
                        onItemClicked = { onResultClicked(item) },
                        onItemLongClicked = {},
                        onToggleSelection = {},
                        onMoreIconClicked = { onResultMoreClicked(item) }
                    )
                }
            }
            // ⚠⚠ A search that could not run says so, in one quiet line each. Rendering it as
            // nothing would make a switched-off feature look like a working one with no results.
            searchNotes(uiState.pictureSearch, uiState.documentSearch).forEach { (key, note) ->
                item(key = key) {
                    Text(
                        // Polite: the line arrives after the results, and a screen reader should
                        // hear that a search did not run without being interrupted.
                        modifier = Modifier.fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        text = stringResource(note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private const val NAME_SEARCH_FAILED_KEY = "name-search-failed"
private const val PICTURES_HEADER_KEY = "pictures-header"
private const val PICTURES_NOTE_KEY = "pictures-note"
private const val DOCUMENTS_HEADER_KEY = "documents-header"
private const val DOCUMENTS_NOTE_KEY = "documents-note"
private const val BOTH_OFF_NOTE_KEY = "both-off-note"

/**
 * The lines under the results. ⚠ Both features start off, so on a device that has turned on
 * neither, every search would end in two "switched off" lines; that one fact is said once.
 */
internal fun searchNotes(pictures: PictureSearchPhase, documents: PictureSearchPhase): List<Pair<String, StringResource>> {
    val bothOff = (pictures as? PictureSearchPhase.Unavailable)?.reason == SemanticSearchUnavailable.Reasons.NO_CONSENT &&
        (documents as? PictureSearchPhase.Unavailable)?.reason == ContentSearchUnavailable.Reasons.NO_CONSENT
    if (bothOff) return listOf(BOTH_OFF_NOTE_KEY to Res.string.search_both_off)
    return listOfNotNull(
        pictureSearchNote(pictures)?.let { PICTURES_NOTE_KEY to it },
        documentSearchNote(documents)?.let { DOCUMENTS_NOTE_KEY to it },
    )
}

/**
 * The line under the results when the document search did not run — [pictureSearchNote]'s rule.
 *
 * ⚠ `noIndex` and `queryTooShort` say nothing: the first is a platform with no index (iOS, which
 * the shell never asks), the second a query the view model does not send. An unknown reason gets
 * the generic line, never silence.
 */
internal fun documentSearchNote(phase: PictureSearchPhase): StringResource? = when (phase) {
    PictureSearchPhase.Idle,
    PictureSearchPhase.Searching,
    PictureSearchPhase.Found,
    PictureSearchPhase.NotBuiltHere -> null
    PictureSearchPhase.Failed -> Res.string.search_documents_failed
    is PictureSearchPhase.Unavailable -> when (phase.reason) {
        ContentSearchUnavailable.Reasons.NO_CONSENT -> Res.string.search_documents_off
        ContentSearchUnavailable.Reasons.NOT_INDEXED -> Res.string.search_documents_not_indexed
        ContentSearchUnavailable.Reasons.NO_INDEX,
        ContentSearchUnavailable.Reasons.QUERY_TOO_SHORT -> null
        else -> Res.string.search_documents_unavailable
    }
}

/**
 * The line under the results when the picture search did not run, or `null` when it did, is still
 * running, or does not exist in this shell.
 *
 * ⚠ Only the consent refusal names an action: it is the only reason with a switch to point at.
 * ⚠ A reason this build has not heard of gets the generic line, never silence.
 */
internal fun pictureSearchNote(phase: PictureSearchPhase): StringResource? = when (phase) {
    PictureSearchPhase.Idle,
    PictureSearchPhase.Searching,
    PictureSearchPhase.Found,
    PictureSearchPhase.NotBuiltHere -> null
    PictureSearchPhase.Failed -> Res.string.search_pictures_failed
    is PictureSearchPhase.Unavailable -> when (phase.reason) {
        SemanticSearchUnavailable.Reasons.NO_CONSENT -> Res.string.search_pictures_off
        SemanticSearchUnavailable.Reasons.NO_BACKEND -> Res.string.search_pictures_no_model
        SemanticSearchUnavailable.Reasons.NOT_INDEXED -> Res.string.search_pictures_not_indexed
        SemanticSearchUnavailable.Reasons.NO_TEXT_EMBEDDING -> Res.string.search_pictures_no_text_search
        else -> Res.string.search_pictures_unavailable
    }
}
