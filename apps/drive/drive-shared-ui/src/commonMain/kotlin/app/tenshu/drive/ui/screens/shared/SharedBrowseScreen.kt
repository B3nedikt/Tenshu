package app.tenshu.drive.ui.screens.shared

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.produceState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import app.tenshu.ui.image.decodePreviewBitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tenshu.drive.data.SharedFolderEntry
import app.tenshu.drive.shared.resources.Res
import app.tenshu.drive.shared.resources.shared_browse_empty
import app.tenshu.drive.shared.resources.shared_browse_error
import app.tenshu.ui.chrome.AppTopAppBar
import org.jetbrains.compose.resources.stringResource

/**
 * Browse screen for a shared realm's folder tree
 * (`docs/proposals/drive-shared-realm-file-model.md` §6 Phase 3d.2b). Folder rows
 * drill in ([onOpenFolder] pushes a nested browse destination), file rows open
 * their own viewer ([onOpenFile]).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedBrowseScreen(
    viewModel: SharedBrowseViewModel,
    onBack: () -> Unit,
    onOpenFolder: (fileId: String, name: String) -> Unit,
    onOpenFile: (fileId: String, name: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsState()
    // SL-8's D10: the owner's changes reach an open listing without reopening it.
    LaunchedEffect(viewModel) { viewModel.watchWhileShown() }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = { AppTopAppBar(title = uiState.title, onBack = onBack) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                uiState.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                uiState.error -> CenteredMessage(stringResource(Res.string.shared_browse_error))
                uiState.entries.isEmpty() -> CenteredMessage(stringResource(Res.string.shared_browse_empty))
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(uiState.entries, key = { it.fileId }) { entry ->
                        SharedEntryRow(
                            entry = entry,
                            thumbnail = { px -> viewModel.thumbnail(entry, px)?.decodePreviewBitmap() },
                            onClick = {
                                if (entry.isFolder) onOpenFolder(entry.fileId, entry.name)
                                else onOpenFile(entry.fileId, entry.name)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SharedEntryRow(
    entry: SharedFolderEntry,
    thumbnail: suspend (px: Int) -> ImageBitmap?,
    onClick: () -> Unit,
) {
    // The owner's stored thumbnail (`drive-shared-placements.md` §11.4), sized for the row on this screen's density.
    val px = with(LocalDensity.current) { THUMBNAIL_SIZE.roundToPx() }
    val image: ImageBitmap? by produceState<ImageBitmap?>(null, entry.fileId, entry.thumbnails, px) {
        if (!entry.isFolder) value = thumbnail(px)
    }
    androidx.compose.foundation.layout.Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val loaded = image
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(THUMBNAIL_SIZE).clip(RoundedCornerShape(4.dp)),
            )
        } else {
            Icon(
                imageVector = if (entry.isFolder) Icons.Default.Folder
                else Icons.AutoMirrored.Filled.InsertDriveFile,
                contentDescription = null,
            )
        }
        androidx.compose.foundation.layout.Column {
            Text(entry.name, style = MaterialTheme.typography.bodyMedium)
            entry.subLine?.let { line ->
                Text(
                    line,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** A row's thumbnail, the size of a two-line list item's leading image. */
private val THUMBNAIL_SIZE = 40.dp

@Composable
private fun CenteredMessage(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
