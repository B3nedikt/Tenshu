package app.tenshu.mail.ui

import androidx.compose.foundation.background
import androidx.compose.material.icons.filled.AlternateEmail
import androidx.compose.material.icons.filled.MoveToInbox
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.text.style.TextAlign
import app.tenshu.mail.model.MailIndexReadiness
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.DrawerValue
import app.tenshu.ui.chrome.AppExtendedFab
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import app.tenshu.ui.layout.LocalWindowWidthSizeClass
import app.tenshu.ui.layout.WindowWidthSizeClass
import app.tenshu.ui.layout.LocalWindowHeightSizeClass
import app.tenshu.ui.layout.WindowHeightSizeClass
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Drafts
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Report
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import app.tenshu.mail.model.MailLabelInfo
import org.tenshu.mail.MailLabel
import app.tenshu.mail.model.MailConversation
import app.tenshu.mail.model.MailboxFolder
import app.tenshu.mail.shared.resources.*
import kotlin.time.Clock
import org.jetbrains.compose.resources.stringResource
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.tenshu.mail.MailFolder

/** What the right-hand pane shows. */
private sealed interface Open {
    data class Thread(val threadId: String, val folder: String, val label: String? = null) : Open

    /** [key] tells two composers apart, so a second "New message" is a fresh one. */
    data class Composer(val key: Int, val draftId: String? = null, val reply: MailReply? = null) : Open
}

/** The mailbox: folders, the conversations of one, and the open conversation or composer. */
@Composable
fun MailScreen(
    viewModel: MailboxViewModel = koinViewModel(),
    search: MailSearchViewModel = koinViewModel(),
    files: MailFiles = koinInject(),
    /** The window is closing: save an open composer first, then [onExit]; [onExitRefused] if it cannot. */
    exitRequested: Boolean = false,
    onExit: () -> Unit = {},
    onExitRefused: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsState()
    // ⚠ Collected here, outside the movable list, and behind the view model's `cachedIn`: a pane
    // opening or closing keeps the loaded pages (`core-paging-scroll-restoration.md`).
    val rows = viewModel.conversations.collectAsLazyPagingItems()
    val searchState by search.uiState.collectAsState()
    var open by remember { mutableStateOf<Open?>(null) }
    var composers by remember { mutableStateOf(0) }
    // Where to go once the open composer has saved what was written. ⚠ A composer is never just
    // replaced: every route away from it goes through its own close, or the text would be lost.
    var afterComposer by remember { mutableStateOf<(() -> Unit)?>(null) }
    // The label editor: a new label or folder of a kind, or an existing one.
    var editing by remember { mutableStateOf<LabelEditing?>(null) }
    var editingAddresses by remember { mutableStateOf(false) }
    var editingReceiving by remember { mutableStateOf(false) }
    var editingAccounts by remember { mutableStateOf(false) }

    fun go(next: () -> Unit) {
        if (open is Open.Composer) afterComposer = next else next()
    }

    LaunchedEffect(exitRequested) { if (exitRequested) go(onExit) }
    val scope = rememberCoroutineScope()
    val layout = mailLayoutFor(
        LocalWindowWidthSizeClass.current,
        LocalWindowHeightSizeClass.current,
        LocalDensity.current.fontScale,
    )
    // The drawer holds the sidebar wherever there is no room to show it beside the list.
    val drawer = rememberDrawerState(DrawerValue.Closed)

    fun openComposer() = go { open = Open.Composer(++composers) }

    val navigation: @Composable (inDrawer: Boolean) -> Unit = { inDrawer ->
        fun closeDrawer() {
            if (inDrawer) scope.launch { drawer.close() }
        }
        MailNavigation(
            state = state,
            modifier = if (inDrawer) Modifier.fillMaxWidth() else Modifier.width(240.dp),
            showAppName = inDrawer,
            onFolder = {
                // Choosing a folder leaves the search: the folder is what the user asked to see.
                search.clear()
                viewModel.selectFolder(it)
                if (open is Open.Thread) open = null
                closeDrawer()
            },
            onLabel = {
                // As a folder does: the label is what the user asked to see.
                search.clear()
                viewModel.selectLabel(it)
                if (open is Open.Thread) open = null
                closeDrawer()
            },
            onNewLabel = { kind -> editing = LabelEditing(kind, null) },
            onEditLabel = { label -> editing = LabelEditing(label.kind, label) },
            // In the drawer, the list's floating button is the one that writes a message.
            onCompose = if (inDrawer) null else ::openComposer,
            onImport = {
                closeDrawer()
                scope.launch { files.pickImport()?.let(viewModel::importMail) }
            },
            onOwnAddresses = {
                closeDrawer()
                viewModel.openOwnAddresses()
                editingAddresses = true
            },
            onReceiving = {
                closeDrawer()
                viewModel.openReceivingAddresses()
                editingReceiving = true
            },
            onAccounts = {
                closeDrawer()
                viewModel.openAccounts()
                editingAccounts = true
            },
        )
    }

    // ⚠⚠ Movable: a rotation or a resized window can change the layout under an open pane, and
    // the list and the open pane sit at a different place in each one. Plain content would be torn
    // down and rebuilt there: the list's scroll lost, the open pane's view models cleared with
    // what the composer held. Movable content keeps its state where it is moved to.
    val currentExitRequested by rememberUpdatedState(exitRequested)
    val currentOnExitRefused by rememberUpdatedState(onExitRefused)
    val list: @Composable (MailLayout) -> Unit = remember(viewModel, search) { movableContentOf { layout: MailLayout ->
        Column(Modifier.fillMaxSize()) {
            val selectedKey = when (val pane = open) {
                is Open.Thread -> pane.threadId
                is Open.Composer -> pane.draftId
                null -> null
            }
            fun openRow(row: MailConversation, folder: String, label: String?) = go {
                // A draft opens in the composer: it is the one kind of message still being written.
                open = if (row.latest.draft && folder == MailFolder.DRAFTS && label == null) {
                    Open.Composer(++composers, draftId = row.latest.messageId)
                } else {
                    Open.Thread(row.threadId, folder, label)
                }
            }
            // The chips and the results: in the phone's search view, or in the list's place.
            val results: @Composable () -> Unit = {
                Column(Modifier.fillMaxSize()) {
                    MailSearchFilters(searchState.filters, search::toggleFilter)
                    // A result opens as its own folder shows it, whichever folder the menu is on.
                    val selected = when (val pane = open) {
                        is Open.Thread -> pane.folder to pane.threadId
                        is Open.Composer -> pane.draftId?.let { MailFolder.DRAFTS to it }
                        null -> null
                    }.takeIf { layout != MailLayout.PHONE }
                    MailSearchResults(
                        searchState,
                        selected,
                        labels = state.labels,
                        userFolders = state.userFolders,
                        onOpen = {
                            search.onResultOpened()
                            openRow(it.conversation, it.folder, label = null)
                        },
                    )
                }
            }
            val title = viewTitle(state)
            MailSearchTopBar(
                state = searchState,
                onMenu = if (layout == MailLayout.PHONE) ({ scope.launch { drawer.open() } }) else null,
                docked = layout != MailLayout.PHONE,
                search = search,
                expandedContent = results,
            )
            // On a phone the open search view covers everything below.
            if (layout == MailLayout.PHONE && searchState.expanded) return@Column
            MailNotices(state, viewModel)
            if (searchState.active) {
                results()
            } else {
                ListHeader(
                    title = title,
                    unread = state.unreadInView,
                    syncing = state.syncing,
                    // Touch screens pull the list down instead.
                    onRefresh = viewModel::refresh.takeIf { layout != MailLayout.PHONE },
                    onMarkAllRead = viewModel::markAllRead,
                    viewKey = state.view,
                )
                if (state.mailIncomplete) InfoLine(stringResource(Res.string.mail_index_incomplete))
                @OptIn(ExperimentalMaterial3Api::class)
                PullToRefreshBox(isRefreshing = state.syncing, onRefresh = viewModel::refresh, modifier = Modifier.fillMaxSize()) {
                    ConversationList(
                        state = state,
                        rows = rows,
                        // ⚠ On a phone the list is never beside what is open, so no row is marked as it.
                        selectedKey = selectedKey.takeIf { layout != MailLayout.PHONE },
                        onOpen = { openRow(it, state.folder, state.label) },
                        onToggleStar = { row -> viewModel.toggleStar(row.key, row.threadId) },
                        onShowMailSoFar = viewModel::showMailSoFar,
                    )
                }
            }
        }
    } }

    val detail: @Composable (MailLayout) -> Unit = remember(viewModel) { movableContentOf { layout: MailLayout ->
        when (val pane = open) {
            null -> Centered(stringResource(Res.string.mail_no_selection))
            is Open.Thread -> OwnedPane(pane) {
                ConversationPane(
                    viewModel = koinViewModel<ConversationViewModel>(parameters = { parametersOf(pane.threadId, pane.folder, pane.label) }),
                    onClose = { if (open == pane) open = null },
                    onReply = { open = Open.Composer(++composers, reply = it) },
                    onEditDraft = { open = Open.Composer(++composers, draftId = it) },
                    compact = layout != MailLayout.THREE_PANE,
                )
            }
            is Open.Composer -> OwnedPane(pane) {
                val composer = koinViewModel<ComposeViewModel>(parameters = { parametersOf(pane.draftId, pane.reply) })
                ComposePane(
                    viewModel = composer,
                    closeRequested = afterComposer != null,
                    onDone = { done ->
                        val next = afterComposer
                        afterComposer = null
                        if (open == pane) open = null
                        viewModel.composerClosed(done, composer.messageId)
                        next?.invoke()
                        // Sending queued the message; this delivers it, and outlives the composer.
                        if (done == ComposeDone.SENT) viewModel.refresh()
                    },
                    // The save failed: stay, with the text and the reason on screen.
                    onCloseRefused = {
                        afterComposer = null
                        if (currentExitRequested) currentOnExitRefused()
                    },
                    compact = layout == MailLayout.PHONE,
                )
            }
        }
    } }

    // What a check for mail found: a snackbar, as Material has a passing report, then gone.
    val snackbars = remember { SnackbarHostState() }
    // ⚠ Keyed by the report's number, not its text: two equal reports are two checks. The last
    // one shown is saved, so a rotation does not show it again.
    val syncText = state.lastSync?.text()
    val currentSyncText by rememberUpdatedState(syncText)
    var shownReport by rememberSaveable { mutableStateOf(0L) }
    LaunchedEffect(state.syncReport) {
        val report = state.syncReport
        val text = currentSyncText ?: return@LaunchedEffect
        if (report <= shownReport) return@LaunchedEffect
        shownReport = report
        snackbars.showSnackbar(text, withDismissAction = true, duration = SnackbarDuration.Long)
        viewModel.dismissSync(report)
    }

    Box(Modifier.fillMaxSize()) {
    when (layout) {
        // ⚠ The desktop layout: every pane side by side, the menu always open.
        MailLayout.THREE_PANE -> Row(Modifier.fillMaxSize()) {
            navigation(false)
            VerticalDivider()
            Box(Modifier.width(360.dp).fillMaxHeight()) { list(layout) }
            VerticalDivider()
            Box(Modifier.weight(1f).fillMaxHeight()) { detail(layout) }
        }
        MailLayout.TWO_PANE, MailLayout.PHONE -> {
            // Back closes what is on top: the drawer, the search view, then an open conversation
            // (on a phone) or composer (in either layout). A composer is never just dropped: `go`
            // has it save what was written first, where leaving the app would end it mid-autosave.
            MailBackHandler(enabled = drawer.isOpen) { scope.launch { drawer.close() } }
            val closesOnBack = open is Open.Composer || (layout == MailLayout.PHONE && open != null)
            MailBackHandler(enabled = !drawer.isOpen && closesOnBack) {
                go { open = null }
            }
            ModalNavigationDrawer(
                drawerState = drawer,
                // ⚠ Not over the search view: its own back arrow is the way out of it.
                gesturesEnabled = drawer.isOpen || !(layout == MailLayout.PHONE && searchState.expanded),
                drawerContent = {
                    ModalDrawerSheet(Modifier.testTag("mail-drawer")) { navigation(true) }
                },
            ) {
                val pane = open
                if (layout == MailLayout.PHONE && pane != null) {
                    // The open conversation or composer, full screen, with its way back.
                    Column(Modifier.fillMaxSize()) {
                        MailTopBar(
                            title = if (pane is Open.Composer) stringResource(Res.string.mail_compose) else viewTitle(state),
                            navigation = {
                                IconButton(onClick = { go { open = null } }, modifier = Modifier.testTag("mail-back")) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(Res.string.mail_back))
                                }
                            },
                        )
                        Box(Modifier.weight(1f).fillMaxWidth()) { detail(layout) }
                    }
                } else if (layout == MailLayout.PHONE) {
                    Box(Modifier.fillMaxSize()) {
                        list(layout)
                        if (!searchState.expanded) {
                            AppExtendedFab(
                                onClick = ::openComposer,
                                icon = Icons.Default.Edit,
                                label = stringResource(Res.string.mail_compose),
                                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).testTag("mail-compose-fab"),
                            )
                        }
                    }
                } else {
                    // A tablet: the rail, the list and what is open; the whole menu behind the rail's button.
                    Row(Modifier.fillMaxSize()) {
                        MailRail(
                            state = state,
                            onMenu = { scope.launch { drawer.open() } },
                            onCompose = ::openComposer,
                            onFolder = { folder ->
                                search.clear()
                                if (folder == MailLabel.STARRED) viewModel.selectLabel(folder) else viewModel.selectFolder(folder)
                                if (open is Open.Thread) open = null
                            },
                        )
                        VerticalDivider()
                        Box(Modifier.width(320.dp).fillMaxHeight()) { list(layout) }
                        VerticalDivider()
                        Box(Modifier.weight(1f).fillMaxHeight()) { detail(layout) }
                    }
                }
            }
        }
    }
        // ⚠ Above the phone's floating button, which it would otherwise cover.
        SnackbarHost(
            snackbars,
            Modifier.align(Alignment.BottomCenter).padding(bottom = if (layout == MailLayout.PHONE) 80.dp else 0.dp),
        )
    }

    editing?.let { LabelEditor(it, state, viewModel) { editing = null } }
    if (editingAddresses) {
        OwnAddressesDialog(state.ownAddresses, state.ownAddressRefused, viewModel::setOwnAddress) { editingAddresses = false }
    }
    if (editingReceiving) {
        ReceivingAddressesDialog(
            viewModel.receivingDomain,
            state.receivingAddresses,
            state.registering,
            state.registration,
            state.heldAddress,
            state.registrationAddress,
            state.registrations,
            viewModel::registerAddress,
            viewModel::releaseAddress,
            viewModel::rotateInboxKey,
        ) { editingReceiving = false }
    }
    if (editingAccounts) {
        AccountsDialog(
            accounts = state.accounts,
            adding = state.addingAccount,
            answer = state.accountAnswer,
            adds = state.accountAdds,
            removeFailed = state.accountRemoveFailed,
            settingSending = state.settingSending,
            sendingAnswer = state.sendingAnswer,
            onAdd = viewModel::addAccount,
            onRemove = viewModel::removeAccount,
            onOpenSending = viewModel::openSending,
            onSetSending = viewModel::setAccountSending,
            discovery = state.accountDiscovery,
            onDiscover = viewModel::discoverAccount,
        ) { editingAccounts = false }
    }
    state.importQuestion?.let { ImportQuestionDialog(it, viewModel::answerImportQuestion, viewModel::cancelImport) }
}

/** How the mailbox is laid out at a window width. */
internal enum class MailLayout {
    /** One screen at a time: the list, or the open conversation or composer; the sidebar in a drawer. */
    PHONE,

    /** The list and what is open side by side; the sidebar in a drawer. */
    TWO_PANE,

    /** Sidebar, list and what is open side by side: the desktop window. */
    THREE_PANE,
}

/**
 * ⚠ Expanded and above (`>=`, see `WindowWidthSizeClass`) keeps the three panes: the fixed sidebar
 * and list take 600 dp, so below 840 dp the conversation would be narrower than the list. Medium (a
 * tablet in portrait, a narrow window) keeps list and conversation; Compact (a phone) shows one.
 *
 * Width alone over-counts the room. A short window ([WindowHeightSizeClass.Compact], a phone on its
 * side) never gets the three panes, whose fixed columns would leave the open pane a sliver, and large
 * text ([fontScale] at [MAIL_LARGE_TEXT_SCALE] or above) takes one pane away, since every line in
 * each column is twice as wide.
 */
internal fun mailLayoutFor(
    sizeClass: WindowWidthSizeClass,
    heightClass: WindowHeightSizeClass = WindowHeightSizeClass.Medium,
    fontScale: Float = 1f,
): MailLayout {
    val byWidth = when {
        sizeClass >= WindowWidthSizeClass.Expanded -> MailLayout.THREE_PANE
        sizeClass >= WindowWidthSizeClass.Medium -> MailLayout.TWO_PANE
        else -> MailLayout.PHONE
    }
    val byHeight = if (heightClass == WindowHeightSizeClass.Compact && byWidth == MailLayout.THREE_PANE) {
        MailLayout.TWO_PANE
    } else {
        byWidth
    }
    return if (fontScale >= MAIL_LARGE_TEXT_SCALE) {
        when (byHeight) {
            MailLayout.THREE_PANE -> MailLayout.TWO_PANE
            else -> MailLayout.PHONE
        }
    } else {
        byHeight
    }
}

/** The font scale from which Mail shows one pane fewer. */
internal const val MAIL_LARGE_TEXT_SCALE = 1.5f

/** What the top bar names: the folder or label being viewed. */
@Composable
private fun viewTitle(state: MailboxUiState): String = when (val label = state.label) {
    null -> folderLabel(state.folder, state.userFolders)
    MailLabel.STARRED -> folderLabel(MailLabel.STARRED)
    else -> state.labels.firstOrNull { it.labelId == label }?.name ?: folderLabel(label)
}

/** The bar over a phone or tablet screen: a way to the drawer or back, and what is shown. */
@Composable
private fun MailTopBar(title: String, navigation: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            navigation()
            Spacer(Modifier.width(8.dp))
            Text(
                title,
                Modifier.weight(1f).testTag("mail-title"),
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    HorizontalDivider()
}

/** The label editor's subject: a new label or folder of [kind], or [existing]. */
private data class LabelEditing(val kind: String, val existing: MailLabelInfo?)

/** The label editor over [viewModel]. */
@Composable
private fun LabelEditor(editing: LabelEditing, state: MailboxUiState, viewModel: MailboxViewModel, onDone: () -> Unit) {
    val siblings = if (editing.kind == MailLabel.Kind.FOLDER) state.userFolders else state.labels
    LabelEditorDialog(
        kind = editing.kind,
        existing = editing.existing,
        // Deep enough already: a new one inside would pass the limit, and the service would refuse it.
        parents = siblings.filter { it.depth < MailLabel.MAX_DEPTH - 1 },
        onSave = { name, color, parentId, notify ->
            val existing = editing.existing
            if (existing == null) viewModel.createLabel(editing.kind, name, color, parentId) else viewModel.updateLabel(existing.labelId, name, color, notify)
            onDone()
        },
        onDelete = {
            editing.existing?.let { viewModel.deleteLabel(it.labelId) }
            onDone()
        },
        onMove = { by -> editing.existing?.let { viewModel.moveLabel(it.labelId, by) } },
        onDismiss = onDone,
    )
}

/**
 * Gives [content] a view-model store of its own, cleared when [key] changes or the pane leaves: a
 * conversation's view model must not outlive the conversation being on screen.
 */
@Composable
private fun OwnedPane(key: Any, content: @Composable () -> Unit) {
    key(key) {
        val owner = remember {
            object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore()
            }
        }
        DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner, content = content)
    }
}

/**
 * The menu: every folder and label, and the mailbox's settings (Material's navigation drawer). In
 * the phone's and the tablet's drawer, and beside the list on the desktop.
 *
 * Gmail's and Proton's order: the system folders first, Starred second; the user's folders, then
 * labels, each ending in a row that creates one; then what sets the mailbox up. Only the folder or
 * label being viewed is highlighted, and an unread count stands at the end of its row.
 */
@Composable
private fun MailNavigation(
    state: MailboxUiState,
    modifier: Modifier,
    /** The app's name at the top: in a drawer, which covers the window's own title. */
    showAppName: Boolean,
    onFolder: (String) -> Unit,
    onLabel: (String) -> Unit,
    onNewLabel: (kind: String) -> Unit,
    onEditLabel: (MailLabelInfo) -> Unit,
    /** `null` where another control writes a message (the list's floating button). */
    onCompose: (() -> Unit)?,
    onImport: () -> Unit,
    onOwnAddresses: () -> Unit,
    onReceiving: () -> Unit,
    onAccounts: () -> Unit,
) {
    Column(modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp)) {
        if (showAppName) {
            Text(
                stringResource(Res.string.mail_app_name),
                Modifier.padding(start = 16.dp, top = 12.dp, bottom = 16.dp),
                style = MaterialTheme.typography.titleLarge,
            )
        }
        if (onCompose != null) {
            AppExtendedFab(
                onClick = onCompose,
                icon = Icons.Default.Edit,
                label = stringResource(Res.string.mail_compose),
                modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 16.dp),
            )
        }
        // ⚠ The counts are withheld, not zero, while the index is being built (§10.3): say so.
        if (!state.mailShown) {
            Text(
                stringResource(Res.string.mail_index_counting),
                Modifier.padding(start = 16.dp, bottom = 4.dp).testTag("mail-counting"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val viewingFolder = state.label == null
        systemFolders(state).forEach { folder ->
            val starred = folder.id == MailLabel.STARRED
            FolderItem(
                folder,
                selected = if (starred) state.label == MailLabel.STARRED else viewingFolder && folder.id == state.folder,
                onClick = { if (starred) onLabel(MailLabel.STARRED) else onFolder(folder.id) },
            )
        }
        NavSection(stringResource(Res.string.mail_folders))
        state.folders.filter { it.name.isNotEmpty() }.forEach { folder ->
            val info = state.userFolders.firstOrNull { it.labelId == folder.id }
            FolderItem(
                folder,
                selected = viewingFolder && folder.id == state.folder,
                onClick = { onFolder(folder.id) },
                onEdit = info?.let { { onEditLabel(it) } },
            )
        }
        ActionItem(stringResource(Res.string.mail_create_folder), Icons.Default.Add, tag = "mail-create-folder") { onNewLabel(MailLabel.Kind.FOLDER) }
        NavSection(stringResource(Res.string.mail_labels))
        state.labels.forEach { label ->
            LabelItem(label, selected = state.label == label.labelId, onClick = { onLabel(label.labelId) }, onEdit = { onEditLabel(label) })
        }
        ActionItem(stringResource(Res.string.mail_create_label), Icons.Default.Add, tag = "mail-create-label") { onNewLabel(MailLabel.Kind.LABEL) }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        if (addsMailAccounts) {
            ActionItem(stringResource(Res.string.mail_accounts), Icons.Default.AlternateEmail, tag = "mail-accounts", onClick = onAccounts)
        }
        ActionItem(stringResource(Res.string.mail_own_addresses), Icons.Default.Person, tag = "mail-own-addresses", onClick = onOwnAddresses)
        ActionItem(stringResource(Res.string.mail_receiving), Icons.Default.MoveToInbox, tag = "mail-receiving", onClick = onReceiving)
        val importing = state.importing
        ActionItem(
            if (importing != null) stringResource(Res.string.mail_import_running, importing.imported) else stringResource(Res.string.mail_import),
            Icons.Default.Upload,
            tag = "mail-import",
            busy = importing != null,
            onClick = { if (importing == null) onImport() },
        )
    }
}

/** The system folders in the menu's order: Inbox, Starred, then the others as the mailbox lists them. */
private fun systemFolders(state: MailboxUiState): List<MailboxFolder> {
    val system = state.folders.filter { it.name.isEmpty() }
    val starred = MailboxFolder(MailLabel.STARRED, unread = 0)
    val inbox = system.filter { it.id == MailFolder.INBOX }
    return inbox + starred + (system - inbox.toSet())
}

/** A heading over a group of the menu's rows. */
@Composable
private fun NavSection(title: String) {
    HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
    Text(
        title,
        Modifier.padding(start = 16.dp, top = 4.dp, bottom = 8.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun FolderItem(folder: MailboxFolder, selected: Boolean, onClick: () -> Unit, onEdit: (() -> Unit)? = null) {
    NavigationDrawerItem(
        label = { Text(folder.name.ifEmpty { folderLabel(folder.id) }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        icon = { Icon(folderIcon(folder.id), contentDescription = null) },
        badge = if (folder.unread > 0 || onEdit != null) ({
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (folder.unread > 0) Text(stringResource(Res.string.mail_count, folder.unread), style = MaterialTheme.typography.labelLarge)
                if (onEdit != null) EditButton(folder.name, onEdit)
            }
        }) else null,
        selected = selected,
        onClick = onClick,
        modifier = Modifier.padding(start = (16 * folder.depth).dp).height(NAV_ROW_HEIGHT),
    )
}

@Composable
private fun LabelItem(label: MailLabelInfo, selected: Boolean, onClick: () -> Unit, onEdit: () -> Unit) {
    NavigationDrawerItem(
        label = { Text(label.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        icon = { Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) { LabelDot(label.color) } },
        badge = { EditButton(label.name, onEdit) },
        selected = selected,
        onClick = onClick,
        modifier = Modifier.padding(start = (16 * label.depth).dp).height(NAV_ROW_HEIGHT).testTag("label-row-${label.labelId}"),
    )
}

/** A menu row that does something rather than show a view: never highlighted. */
@Composable
private fun ActionItem(text: String, icon: ImageVector, tag: String, busy: Boolean = false, onClick: () -> Unit) {
    NavigationDrawerItem(
        label = { Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        icon = {
            if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Icon(icon, contentDescription = null)
        },
        selected = false,
        onClick = onClick,
        modifier = Modifier.height(NAV_ROW_HEIGHT).testTag(tag),
    )
}

/** Material's drawer row height. */
private val NAV_ROW_HEIGHT = 56.dp

@Composable
private fun EditButton(name: String, onEdit: () -> Unit) {
    IconButton(onClick = onEdit) {
        Icon(Icons.Default.MoreVert, contentDescription = stringResource(Res.string.mail_edit_label, name), modifier = Modifier.size(18.dp))
    }
}

/**
 * The tablet's navigation rail: the drawer's button and the button that writes a message at its
 * top, then the four views used most. The rest of the menu is in the drawer.
 */
@Composable
private fun MailRail(state: MailboxUiState, onMenu: () -> Unit, onCompose: () -> Unit, onFolder: (String) -> Unit) {
    NavigationRail(
        header = {
            IconButton(onClick = onMenu, modifier = Modifier.testTag("mail-menu")) {
                Icon(Icons.Default.Menu, contentDescription = stringResource(Res.string.mail_open_menu))
            }
            FloatingActionButton(onClick = onCompose, modifier = Modifier.testTag("mail-compose-fab")) {
                Icon(Icons.Default.Edit, contentDescription = stringResource(Res.string.mail_compose))
            }
        },
    ) {
        Spacer(Modifier.height(8.dp))
        listOf(MailFolder.INBOX, MailLabel.STARRED, MailFolder.DRAFTS, MailFolder.SENT).forEach { id ->
            val selected = if (id == MailLabel.STARRED) state.label == id else state.label == null && state.folder == id
            val unread = state.folders.firstOrNull { it.id == id }?.unread ?: 0
            NavigationRailItem(
                selected = selected,
                onClick = { onFolder(id) },
                icon = {
                    BadgedBox(badge = { if (unread > 0) Badge { Text(stringResource(Res.string.mail_count, unread)) } }) {
                        Icon(folderIcon(id), contentDescription = null)
                    }
                },
                label = { Text(folderLabel(id), maxLines = 1) },
                modifier = Modifier.testTag("mail-rail-$id"),
            )
        }
    }
}

/**
 * The name of the view over its rows, with what acts on the whole view: checking for mail (where
 * the list cannot be pulled down) and marking it all read.
 */
@Composable
private fun ListHeader(
    title: String,
    unread: Int,
    syncing: Boolean,
    onRefresh: (() -> Unit)?,
    onMarkAllRead: () -> Unit,
    viewKey: Any,
) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            Modifier.weight(1f).testTag("mail-title"),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // Keyed by the view, so a dialog never outlives the folder it was opened on.
        if (unread > 0) key(viewKey) { MarkAllReadButton(unread, onMarkAllRead) }
        if (onRefresh != null) {
            if (syncing) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
            } else {
                IconButton(onClick = onRefresh, modifier = Modifier.testTag("mail-refresh")) {
                    Icon(Icons.Default.Refresh, contentDescription = stringResource(Res.string.mail_refresh))
                }
            }
        }
    }
}

/** What went wrong and what the last import has to say, over the list, each dismissable. */
@Composable
private fun MailNotices(state: MailboxUiState, viewModel: MailboxViewModel) {
    val problem = state.problem
    val importNote = state.importNote
    val lastImport = state.lastImport
    if (problem == null && importNote == null && lastImport == null) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        problem?.let { ProblemLine(it.text(), viewModel::dismissProblem) }
        importNote?.let { note ->
            val text = when (note) {
                ImportNote.ADDRESSES_UNREADABLE -> stringResource(Res.string.mail_import_addresses_unreadable)
                ImportNote.ADDRESS_NOT_SAVED -> stringResource(Res.string.mail_import_address_not_saved)
                ImportNote.LABELS_NOT_IMPORTED -> stringResource(Res.string.mail_import_labels_not_imported)
            }
            ProblemLine(text, viewModel::dismissImport)
        }
        lastImport?.let { ProblemLine(it.text(), viewModel::dismissImport, error = it.failed + it.tooLarge > 0) }
    }
}

internal fun folderIcon(folder: String): ImageVector = when (folder) {
    MailFolder.INBOX -> Icons.Default.Inbox
    MailFolder.DRAFTS -> Icons.Default.Drafts
    MailFolder.SENT -> Icons.AutoMirrored.Filled.Send
    MailFolder.ARCHIVE -> Icons.Default.Archive
    MailFolder.SPAM -> Icons.Default.Report
    MailFolder.TRASH -> Icons.Default.Delete
    MailLabel.STARRED -> Icons.Default.Star
    else -> Icons.Default.Folder
}

@Composable
private fun ConversationList(
    state: MailboxUiState,
    rows: LazyPagingItems<MailConversation>,
    selectedKey: String?,
    onOpen: (MailConversation) -> Unit,
    onToggleStar: (MailConversation) -> Unit,
    onShowMailSoFar: () -> Unit,
) {
    val refresh = rows.loadState.refresh
    when {
        // ⚠ Four outcomes, never collapsed: a folder that could not be read is not an empty one.
        // ⚠⚠ First of all: "getting your mail ready" over a read that cannot succeed spins for ever.
        rows.itemCount == 0 && refresh is LoadState.Error -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(Res.string.mail_list_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = rows::retry) { Text(stringResource(Res.string.mail_retry)) }
            }
        }
        // ⚠⚠ Then, before the rows' other outcomes: until Control's index is built, rows or no rows are only
        // what the build has reached, so neither "Nothing here" nor a partial list is the folder
        // (`mail-mailbox-thread-index.md` §10.3).
        !state.mailShown && state.index == MailIndexReadiness.STALLED ->
            Box(Modifier.fillMaxSize().padding(24.dp).testTag("mail-index-not-ready"), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(Res.string.mail_index_not_ready), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(Res.string.mail_index_not_ready_detail),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    TextButton(onClick = onShowMailSoFar) { Text(stringResource(Res.string.mail_index_show_so_far)) }
                }
            }
        !state.mailShown ->
            Box(Modifier.fillMaxSize().padding(24.dp).testTag("mail-index-preparing"), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Text(stringResource(Res.string.mail_index_preparing), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(Res.string.mail_index_preparing_detail),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        // Empty once a load has answered with nothing. ⚠ `LazyPagingItems` starts with the refresh
        // `Loading`, so a list that has not been answered yet never reads as empty.
        rows.itemCount == 0 && refresh is LoadState.NotLoading ->
            Centered(stringResource(Res.string.mail_empty_folder))
        rows.itemCount == 0 -> Centered(stringResource(Res.string.mail_loading))
        else -> {
            val now = remember(rows.itemSnapshotList.items) { Clock.System.now().toEpochMilliseconds() }
            LazyColumn(Modifier.fillMaxSize()) {
                items(count = rows.itemCount, key = rows.itemKey { it.key }) { index ->
                    val row = rows[index] ?: return@items
                    ConversationRow(
                        row,
                        folder = if (state.label == null) state.folder else null,
                        labels = state.labels,
                        userFolders = state.userFolders,
                        selected = row.key == selectedKey,
                        now = now,
                        onClick = { onOpen(row) },
                        onToggleStar = { onToggleStar(row) },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

/** One conversation row. [showFolder] names the row's folder, for a list that mixes folders. */
@Composable
internal fun ConversationRow(
    row: MailConversation,
    /** The folder being viewed, or `null` in a label view, where the row shows where its mail lives. */
    folder: String?,
    labels: List<MailLabelInfo>,
    userFolders: List<MailLabelInfo>,
    selected: Boolean,
    now: Long,
    onClick: () -> Unit,
    /**
     * Stars the messages the row stands for in the view being shown, or `null` for no star toggle:
     * search results come from other folders than the one the mailbox is showing.
     */
    onToggleStar: (() -> Unit)?,
    showFolder: Boolean = false,
) {
    val weight = if (row.unread) FontWeight.Bold else FontWeight.Normal
    Column(
        Modifier.fillMaxWidth()
            // Unselected rows take what they are drawn on: the list, or the search view's container.
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(onClick = onClick)
            // The star's button brings its own space above the first line.
            .padding(start = 16.dp, end = 16.dp, top = if (onToggleStar != null) 4.dp else 10.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Who a row is "from": in Sent and Drafts the people written to, elsewhere everyone in it.
            val names = peopleNames(row.participants)
            val who = when {
                names.isEmpty() -> stringResource(Res.string.mail_you)
                folder == MailFolder.SENT || folder == MailFolder.DRAFTS -> stringResource(Res.string.mail_to_prefix, names)
                else -> names
            }
            Text(who, Modifier.weight(1f), fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (row.count > 1) {
                Text(
                    stringResource(Res.string.mail_count, row.count),
                    Modifier.padding(horizontal = 6.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (row.hasAttachments) Icon(Icons.Default.AttachFile, contentDescription = null, modifier = Modifier.size(14.dp))
            if (showFolder && folder != null) {
                Text(
                    folderLabel(folder, userFolders),
                    Modifier.padding(start = 6.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(6.dp))
            Text(mailTimeLabel(row.latest.atEpochMs, now), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (onToggleStar != null) {
                IconButton(onClick = onToggleStar, modifier = Modifier.size(width = 48.dp, height = 40.dp).testTag("star-${row.key}")) {
                    Icon(
                        if (row.starred) Icons.Default.Star else Icons.Default.StarBorder,
                        contentDescription = stringResource(if (row.starred) Res.string.mail_action_unstar else Res.string.mail_action_star),
                        modifier = Modifier.size(18.dp),
                        tint = if (row.starred) Color(0xFFF9A825) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Text(
            row.latest.subject.ifBlank { stringResource(Res.string.mail_no_subject) },
            fontWeight = weight,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            row.latest.preview,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val chips = labels.filter { it.labelId in row.labels }
        if (chips.isNotEmpty() || folder == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                // In a label view, where the mail actually lives: Proton's small folder icon.
                if (folder == null) {
                    row.folders.forEach { where ->
                        Icon(
                            folderIcon(where),
                            contentDescription = folderLabel(where, userFolders),
                            modifier = Modifier.size(14.dp).testTag("row-folder-$where"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                chips.take(4).forEach { LabelChip(it) }
            }
        }
    }
}

/**
 * "Mark all as read" over the list, shown while the view has unread mail. Asks first, naming
 * [unread]: which messages were unread cannot be brought back. Keyed by the view, so a dialog
 * never outlives the folder it was opened on.
 */
@Composable
private fun MarkAllReadButton(unread: Int, onMarkAllRead: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    TextButton(onClick = { asking = true }, modifier = Modifier.testTag("mark-all-read")) {
        Text(stringResource(Res.string.mail_mark_all_read))
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(Res.string.mail_mark_all_read_title)) },
            text = {
                Text(if (unread == 1) stringResource(Res.string.mail_mark_all_read_one) else stringResource(Res.string.mail_mark_all_read_other, unread))
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = false
                    onMarkAllRead()
                }) { Text(stringResource(Res.string.mail_mark_all_read_confirm)) }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text(stringResource(Res.string.mail_cancel)) } },
        )
    }
}

/** A dismissable line: a problem ([error]) or a notice. */
@Composable
internal fun ProblemLine(text: String, onDismiss: () -> Unit, error: Boolean = true) {
    Surface(
        color = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
            IconButton(onClick = onDismiss) {
                Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.mail_dismiss), modifier = Modifier.size(16.dp))
            }
        }
    }
}

/** A standing note over the list, with nothing to dismiss: it goes when what it says stops being true. */
@Composable
private fun InfoLine(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth().testTag("mail-index-incomplete"),
    ) {
        Text(text, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun Centered(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
