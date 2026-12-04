package app.tenshu.drive.ui.common

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val COPY_BUFFER_BYTES = 64 * 1024
private const val UNKNOWN_MIME_TYPE = "application/octet-stream"

/** Outlives the screen: a rotation must not abandon a copy the member already chose a place for. */
private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** `CreateDocument` fixes its MIME type at construction, and here it depends on the file. */
private class CreateDocumentForName : ActivityResultContracts.CreateDocument(UNKNOWN_MIME_TYPE) {
    override fun createIntent(context: Context, input: String): Intent {
        val extension = input.substringAfterLast('.', "").lowercase()
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: UNKNOWN_MIME_TYPE
        return super.createIntent(context, input).setType(mimeType)
    }
}

@Composable
actual fun rememberFileSaver(dialogTitle: String, onFinished: (saved: Boolean?) -> Unit): FileSaver {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val finished by rememberUpdatedState(onFinished)
    // Saveable: the system picker can outlive this activity instance.
    var pendingSource by rememberSaveable { mutableStateOf<String?>(null) }

    val launcher = rememberLauncherForActivityResult(CreateDocumentForName()) { target: Uri? ->
        val source = pendingSource
        pendingSource = null
        when {
            target == null -> finished(null)
            // ⚠ Nothing was written, and the member may have picked a file they already had.
            source == null -> finished(false)
            else -> saveScope.launch {
                val saved = copyToDocument(appContext, source, target)
                withContext(Dispatchers.Main) { finished(saved) }
            }
        }
    }

    return remember(launcher) {
        FileSaver { sourcePath, suggestedName ->
            pendingSource = sourcePath
            try {
                launcher.launch(suggestedName)
            } catch (_: ActivityNotFoundException) {
                pendingSource = null
                finished(false)
            }
        }
    }
}

private fun copyToDocument(context: Context, sourcePath: String, target: Uri): Boolean {
    var writing = false
    return try {
        File(sourcePath).inputStream().use { input ->
            val output = checkNotNull(context.contentResolver.openOutputStream(target, "wt"))
            writing = true
            output.use { input.copyTo(it, COPY_BUFFER_BYTES) }
        }
        true
    } catch (_: Exception) {
        // ⚠ Only once this copy has truncated it. Before that the target may be the member's own
        // intact file, picked to be replaced.
        if (writing) deleteDocument(context, target)
        false
    }
}

/** A failed copy would otherwise leave a partial file that looks like the real one. */
private fun deleteDocument(context: Context, target: Uri) {
    try {
        DocumentsContract.deleteDocument(context.contentResolver, target)
    } catch (_: Exception) {
    }
}
