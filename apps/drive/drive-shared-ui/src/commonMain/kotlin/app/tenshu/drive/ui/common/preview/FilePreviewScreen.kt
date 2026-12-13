package app.tenshu.drive.ui.common.preview

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tenshu.drive.data.formatByteSize
import app.tenshu.drive.data.DriveErrorKeys
import app.tenshu.drive.data.SharedFileKind
import app.tenshu.drive.data.toFileIcon
import app.tenshu.drive.shared.resources.Res
import app.tenshu.drive.shared.resources.image_preview_more_actions
import app.tenshu.drive.shared.resources.pdf_preview_page_indicator
import app.tenshu.drive.shared.resources.preview_open_externally
import app.tenshu.drive.shared.resources.preview_open_externally_failed
import app.tenshu.drive.shared.resources.preview_fetch_progress
import app.tenshu.drive.shared.resources.preview_still_downloading
import app.tenshu.drive.shared.resources.preview_text_truncated
import app.tenshu.drive.shared.resources.preview_unavailable
import app.tenshu.drive.shared.resources.shared_file_no_preview
import app.tenshu.drive.shared.resources.shared_file_no_preview_save_only
import app.tenshu.drive.shared.resources.shared_file_save
import app.tenshu.drive.shared.resources.shared_file_save_failed
import app.tenshu.drive.shared.resources.shared_file_saved
import app.tenshu.drive.shared.resources.shared_file_text_truncated
import app.tenshu.drive.shared.resources.shared_file_too_large
import app.tenshu.drive.shared.resources.shared_file_unavailable
import app.tenshu.drive.shared.resources.video_preview_unsupported
import app.tenshu.drive.ui.common.PdfDocument
import app.tenshu.drive.ui.common.VideoPlaybackState
import app.tenshu.drive.ui.common.VideoPlayer
import app.tenshu.drive.ui.common.VideoSource
import app.tenshu.drive.ui.common.asImageVector
import app.tenshu.drive.ui.common.openPdfDocumentFile
import app.tenshu.drive.ui.common.readPreviewFile
import app.tenshu.drive.ui.common.rememberFileSaver
import app.tenshu.drive.ui.common.rememberOpenFileLauncher
import app.tenshu.drive.ui.error.driveLabel
import app.tenshu.drive.ui.screens.preview.FilePreviewAction
import app.tenshu.drive.ui.screens.preview.FilePreviewPhase
import app.tenshu.drive.ui.screens.preview.FilePreviewResult
import app.tenshu.drive.ui.screens.preview.FilePreviewUiState
import app.tenshu.drive.ui.screens.preview.FilePreviewViewModel
import app.tenshu.drive.ui.screens.preview.FileRole
import app.tenshu.drive.ui.screens.preview.FileSource
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import app.tenshu.ui.chrome.AppTopAppBar
import app.tenshu.ui.image.ImageCodecAdvice
import app.tenshu.ui.image.AppImageCodecAdviceNote
import app.tenshu.ui.image.decodeToImageBitmap
import app.tenshu.ui.image.imageCodecAdvice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.engawapg.lib.zoomable.rememberZoomState
import net.engawapg.lib.zoomable.zoomable
import org.jetbrains.compose.resources.stringResource
import org.tenshu.core.file.FileCategory
import org.tenshu.core.file.fileCategoryForName

/**
 * The viewer's model for [source], one per file: keyed by the source, or `koinViewModel` would hand a second file
 * the first one's model (and its bytes) from the entry's `ViewModelStore`.
 */
@Composable
fun filePreviewViewModel(source: FileSource): FilePreviewViewModel =
    koinViewModel(key = "file_preview_$source", parameters = { parametersOf(source) })

/** PDF pages kept rendered. A page is a full-width bitmap, so this bounds the viewer's memory. */
private const val MAX_RENDERED_PDF_PAGES = 6

/**
 * The one file viewer (`drive-content-preview.md` §2.1), for a personal file and a shared one alike. Image, PDF,
 * video and text render in-app where the platform can; every other kind offers the file's actions.
 *
 * Which actions show is [FilePreviewUiState.role]'s:
 * - [FileRole.OWNER]: the "more actions" sheet the host shows through [showFileActions], and *Open in another
 *   app* for a kind with no viewer.
 * - [FileRole.MEMBER]: *Save a copy*, and *Open in another app* for passive types. Nothing that writes.
 *
 * ⚠ A member's viewer leaves through [onBack] when access to the folder ends.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilePreviewScreen(
    viewModel: FilePreviewViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    showFileActions: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsState()
    val openLauncher = rememberOpenFileLauncher()
    val saveLabel = stringResource(Res.string.shared_file_save)
    val saver = rememberFileSaver(dialogTitle = saveLabel, onFinished = viewModel::onSaveFinished)
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(state.accessEnded) {
        if (state.accessEnded) onBack()
    }
    LaunchedEffect(state.saveRequestPath) {
        val path = state.saveRequestPath ?: return@LaunchedEffect
        viewModel.onSaveLaunched()
        saver.save(path, state.name)
    }
    LaunchedEffect(state.openRequestPath) {
        val path = state.openRequestPath ?: return@LaunchedEffect
        viewModel.onOpenLaunched()
        if (!openLauncher.open(path, state.name)) viewModel.onOpenFailed()
    }

    val resultText = when (state.result) {
        FilePreviewResult.SAVED -> stringResource(Res.string.shared_file_saved)
        FilePreviewResult.SAVE_FAILED -> stringResource(Res.string.shared_file_save_failed)
        FilePreviewResult.OPEN_FAILED -> stringResource(Res.string.preview_open_externally_failed)
        null -> null
    }
    LaunchedEffect(resultText) {
        if (resultText != null) {
            snackbar.showSnackbar(resultText)
            viewModel.onResultShown()
        }
    }

    val actionsEnabled = state.action == null && state.phase != FilePreviewPhase.LOADING
    val canOpen = openLauncher.canOpenExternally && state.canOpenExternally
    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            AppTopAppBar(
                title = state.name,
                onBack = onBack,
                actions = {
                    when (state.role) {
                        FileRole.OWNER -> {
                            // ⚠ Text had no viewer before, so the hand-off it had stays one tap away; the cut text's
                            // note points at it.
                            if (canOpen && state.kind == SharedFileKind.TEXT) {
                                IconButton(onClick = viewModel::onOpenExternallyClicked, enabled = actionsEnabled) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.OpenInNew,
                                        contentDescription = stringResource(Res.string.preview_open_externally),
                                    )
                                }
                            }
                            IconButton(onClick = showFileActions) {
                                Icon(
                                    Icons.Default.MoreVert,
                                    contentDescription = stringResource(Res.string.image_preview_more_actions),
                                )
                            }
                        }
                        FileRole.MEMBER -> {
                            IconButton(onClick = viewModel::onSaveClicked, enabled = actionsEnabled) {
                                Icon(Icons.Default.Download, contentDescription = saveLabel)
                            }
                            if (canOpen) {
                                IconButton(onClick = viewModel::onOpenExternallyClicked, enabled = actionsEnabled) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.OpenInNew,
                                        contentDescription = stringResource(Res.string.preview_open_externally),
                                    )
                                }
                            }
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            // An owner's file with no viewer shows its own spinner on the open button.
            if (state.action != null && (state.role == FileRole.MEMBER || state.kind != SharedFileKind.OTHER)) {
                TransferProgress(state)
            }
            Box(Modifier.fillMaxSize()) {
                Viewer(state, canOpen = canOpen, onOpenExternally = viewModel::onOpenExternallyClicked)
            }
        }
    }
}

@Composable
private fun TransferProgress(state: FilePreviewUiState) {
    if (state.totalBytes > 0L) {
        LinearProgressIndicator(
            progress = { (state.bytesRead.toFloat() / state.totalBytes).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun Viewer(state: FilePreviewUiState, canOpen: Boolean, onOpenExternally: () -> Unit) {
    val path = state.localPath
    val text = state.text
    when {
        state.phase == FilePreviewPhase.LOADING -> LoadingView(state)
        state.phase == FilePreviewPhase.UNAVAILABLE ->
            Message(state.error?.driveLabel() ?: stringResource(Res.string.shared_file_unavailable), isError = true)
        state.tooLargeToPreview -> Message(stringResource(Res.string.shared_file_too_large))
        state.kind == SharedFileKind.IMAGE && path != null -> LocalImage(path)
        state.kind == SharedFileKind.PDF && path != null -> LocalPdf(path)
        state.kind == SharedFileKind.VIDEO -> FileVideo(state)
        state.kind == SharedFileKind.TEXT && text != null -> TextViewer(text, state.textTruncated, state.role)
        state.role == FileRole.OWNER -> NoViewer(state, canOpen, onOpenExternally)
        state.canOpenExternally -> Message(stringResource(Res.string.shared_file_no_preview))
        else -> Message(stringResource(Res.string.shared_file_no_preview_save_only))
    }
}

/**
 * An owner's file this build cannot show: its type glyph, an honest message, and *Open in another app*
 * (`drive-content-preview.md` §6, D3).
 *
 * ⚠ A video lands here only because this platform has no player, never because the file is unpreviewable: Drive
 * shows a poster frame for it in every listing, so "no preview available" would contradict what the user sees.
 */
@Composable
private fun NoViewer(state: FilePreviewUiState, canOpen: Boolean, onOpenExternally: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val category = fileCategoryForName(state.name)
            Icon(
                imageVector = category.toFileIcon().asImageVector(),
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // ⚠ A HEIC on a Windows PC without the Store's HEIF or HEVC codec says which one to install: the
            // file is fine, and the fix is one click away (`drive-content-preview.md` §3.1). The advice is
            // probed off the UI thread; nothing is said until it is known, so no wrong message flashes first.
            val advice by produceState<ImageCodecAdvice?>(null, state.name) { value = imageCodecAdvice(state.name) }
            when (val known = advice) {
                null -> Unit
                ImageCodecAdvice.NONE -> Text(
                    text = stringResource(
                        if (category == FileCategory.Video) Res.string.video_preview_unsupported
                        else Res.string.preview_unavailable
                    ),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> AppImageCodecAdviceNote(known)
            }
            if (canOpen) {
                if (state.action == FilePreviewAction.OPEN) {
                    CircularProgressIndicator()
                } else {
                    Button(onClick = onOpenExternally) {
                        Text(stringResource(Res.string.preview_open_externally))
                    }
                }
            }
        }
    }
}

@Composable
private fun LoadingView(state: FilePreviewUiState) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (state.totalBytes > 0L && state.bytesRead > 0L) {
                CircularProgressIndicator(
                    progress = { (state.bytesRead.toFloat() / state.totalBytes).coerceIn(0f, 1f) },
                    modifier = Modifier.size(48.dp),
                )
            } else {
                CircularProgressIndicator(Modifier.size(48.dp))
            }
            // How far the download has got, once its size is known (drive-content-preview.md §2.2). After the same
            // moment as the sentence below, so a file already here never flashes a figure.
            if (state.slow && state.totalBytes > 0L) {
                Text(
                    stringResource(
                        Res.string.preview_fetch_progress,
                        formatByteSize(state.bytesRead),
                        formatByteSize(state.totalBytes),
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
            // A load still running after a moment is a download, said as one: a bare spinner reads as a hang.
            if (state.slow) {
                Text(
                    stringResource(Res.string.preview_still_downloading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun Message(text: String, isError: Boolean = false) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            textAlign = TextAlign.Center,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private sealed interface Decoded<out T> {
    data object Loading : Decoded<Nothing>
    data object Failed : Decoded<Nothing>
    data class Ready<T>(val value: T) : Decoded<T>
}

@Composable
private fun LocalImage(path: String) {
    val image by produceState<Decoded<ImageBitmap>>(Decoded.Loading, path) {
        val bitmap = withContext(Dispatchers.Default) {
            readPreviewFile(path)?.let { decodeToImageBitmap(it) }
        }
        value = bitmap?.let { Decoded.Ready(it) } ?: Decoded.Failed
    }
    when (val current = image) {
        Decoded.Loading -> Spinner()
        Decoded.Failed -> Message(DriveErrorKeys.PREVIEW_UNDECODABLE.driveLabel(), isError = true)
        is Decoded.Ready -> Image(
            bitmap = current.value,
            contentDescription = null,
            modifier = Modifier
                .fillMaxSize()
                // Derived from the bitmap's dimensions so a UI test can tell *which* image is on screen, not
                // just that a viewer opened (`FilesScreenIntegrationTest.testTwoUploadsShowCorrectDetailImage`).
                .testTag(previewImageTestTag(current.value.width, current.value.height))
                .zoomable(rememberZoomState()),
        )
    }
}

/** A PDF open on a private file: pages render one at a time and only a few stay in memory. */
private class LocalPdfPages(private val document: PdfDocument) {
    val pageCount: Int = document.pageCount
    private val lock = Mutex()
    private val pages = LinkedHashMap<Int, ImageBitmap>()
    private var closed = false

    suspend fun render(pageIndex: Int, targetWidth: Int): ImageBitmap? = lock.withLock {
        if (closed) return@withLock null
        pages.remove(pageIndex)?.let { hit ->
            pages[pageIndex] = hit
            return@withLock hit
        }
        val bitmap = withContext(Dispatchers.Default) { document.renderPage(pageIndex, targetWidth) }
        if (bitmap != null) {
            pages[pageIndex] = bitmap
            while (pages.size > MAX_RENDERED_PDF_PAGES) pages.remove(pages.keys.first())
        }
        bitmap
    }

    /** Under the lock: neither platform's renderer survives being closed during a render. */
    suspend fun close() = lock.withLock {
        closed = true
        pages.clear()
        document.close()
    }
}

@Composable
private fun LocalPdf(path: String) {
    val pdf by produceState<Decoded<LocalPdfPages>>(Decoded.Loading, path) {
        // Not cancellable: leaving during the open must not lose the only reference to the document.
        val document = withContext(Dispatchers.Default + NonCancellable) { openPdfDocumentFile(path) }
        if (!currentCoroutineContext().isActive) {
            document?.close()
            return@produceState
        }
        if (document == null || document.pageCount <= 0) {
            document?.close()
            value = Decoded.Failed
            return@produceState
        }
        val pages = LocalPdfPages(document)
        value = Decoded.Ready(pages)
        try {
            awaitCancellation()
        } finally {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { pages.close() }
        }
    }
    when (val current = pdf) {
        Decoded.Loading -> Spinner()
        Decoded.Failed -> Message(DriveErrorKeys.PREVIEW_PDF_UNREADABLE.driveLabel(), isError = true)
        is Decoded.Ready -> PdfPager(pageCount = current.value.pageCount, renderPage = current.value::render)
    }
}

/**
 * ⚠⚠ **Two waits, one spinner.** Getting the bytes reachable and getting a picture on screen
 * ([VideoPlaybackState.Buffering]) are separate, and the second is the long one on the streaming path: the player
 * pulls the container header, and for a moov-at-tail MP4 the file's tail, each read a round trip. A spinner for
 * only the first hands the user a black surface for the part that takes time.
 */
@Composable
private fun FileVideo(state: FilePreviewUiState) {
    val source = remember(state.videoStream, state.localPath, state.name) {
        state.videoStream?.let { VideoSource.Stream(it, state.name) }
            ?: state.localPath?.let { VideoSource.File(it) }
    }
    if (source == null) {
        Message(DriveErrorKeys.PREVIEW_VIDEO_UNPLAYABLE.driveLabel(), isError = true)
        return
    }
    // ⚠ Keyed on the source: a new byte source is a new playback attempt, so a failure from the
    // previous one must not survive into it.
    var playback: VideoPlaybackState by remember(source) { mutableStateOf(VideoPlaybackState.Buffering) }
    if (playback is VideoPlaybackState.Failed) {
        // ⚠⚠ The catalogue sentence, not `failure.diagnostic` (`core-error-copy-catalogue.md` §5.0).
        Message(DriveErrorKeys.PREVIEW_VIDEO_UNPLAYABLE.driveLabel(), isError = true)
        return
    }
    Box(Modifier.fillMaxSize()) {
        VideoPlayer(source = source, modifier = Modifier.fillMaxSize(), onStateChanged = { playback = it })
        if (playback == VideoPlaybackState.Buffering) {
            CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
}

@Composable
private fun TextViewer(text: String, truncated: Boolean, role: FileRole) {
    val lines = remember(text) { text.lines() }
    SelectionContainer {
        LazyColumn(
            modifier = Modifier.fillMaxSize().testTag("previewText").padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (truncated) {
                item(key = "truncated") {
                    Text(
                        text = stringResource(
                            if (role == FileRole.MEMBER) Res.string.shared_file_text_truncated
                            else Res.string.preview_text_truncated
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            }
            items(lines) { line ->
                Text(line, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Spinner() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

/** Paginated PDF viewer (`drive-content-preview.md` §4): one page per screen, pinch-zoomable, with "page / total". */
@Composable
internal fun PdfPager(
    pageCount: Int,
    renderPage: suspend (pageIndex: Int, targetWidth: Int) -> ImageBitmap?,
) {
    val pagerState = rememberPagerState(pageCount = { pageCount })

    Box(Modifier.fillMaxSize()) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize().testTag("pdfPager"),
        ) { pageIndex ->
            PdfPage(pageIndex = pageIndex, renderPage = renderPage)
        }

        Surface(
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceVariant,
            tonalElevation = 3.dp,
        ) {
            Text(
                text = stringResource(
                    Res.string.pdf_preview_page_indicator,
                    pagerState.currentPage + 1,
                    pageCount,
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun PdfPage(
    pageIndex: Int,
    renderPage: suspend (pageIndex: Int, targetWidth: Int) -> ImageBitmap?,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val targetWidthPx = with(LocalDensity.current) { maxWidth.toPx() }.toInt()
        var bitmap by remember(pageIndex) { mutableStateOf<ImageBitmap?>(null) }

        LaunchedEffect(pageIndex, targetWidthPx) {
            if (targetWidthPx > 0) bitmap = renderPage(pageIndex, targetWidthPx)
        }

        val rendered = bitmap
        if (rendered != null) {
            Image(
                bitmap = rendered,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().zoomable(rememberZoomState()),
            )
        } else {
            Spinner()
        }
    }
}

/**
 * Stable, deterministic `testTag` for the preview `Image`. Encoding dimensions lets tests assert which bitmap is
 * on screen.
 */
internal fun previewImageTestTag(width: Int, height: Int): String = "previewImage_${width}x${height}"
