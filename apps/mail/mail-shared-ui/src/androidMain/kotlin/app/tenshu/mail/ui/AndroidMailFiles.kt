package app.tenshu.mail.ui

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import app.tenshu.mail.data.MailImportSource
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [MailFiles] over the Storage Access Framework: `OpenDocument` to attach or import, and
 * `CreateDocument` to save an attachment.
 *
 * ⚠⚠ **No storage permission**, and none is declared: each picker hands back one URI the user
 * chose, with a grant scoped to that file. Reading shared storage the other way would put every
 * file on the device in reach for the sake of one.
 *
 * ⚠ The pickers are activity results, so they need an activity to open from: [attach] is called
 * by `MainActivity` before its content is set. Without one attached (the activity is gone) a pick
 * is `null` and a save `false`, as if the user had cancelled.
 *
 * ⚠ Activity recreation while a picker is open (a rotation) cancels the coroutine that was waiting
 * for it, so that one choice is lost and the user picks again. The recreated activity registers the
 * same keys, so the result itself is never delivered to a stale callback.
 */
class AndroidMailFiles(private val context: Context) : MailFiles {

    private class Host(
        val open: ActivityResultLauncher<Array<String>>,
        val create: ActivityResultLauncher<String>,
    )

    private var host: Host? = null
    private var pendingOpen: CompletableDeferred<Uri?>? = null
    private var pendingCreate: CompletableDeferred<Uri?>? = null

    /** Opens the pickers from [activity] until it is destroyed. Call before `setContent`. */
    fun attach(activity: ComponentActivity) {
        val open = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            pendingOpen?.complete(uri)
            pendingOpen = null
        }
        val create = activity.registerForActivityResult(CreateNamedDocument()) { uri ->
            pendingCreate?.complete(uri)
            pendingCreate = null
        }
        val attached = Host(open, create)
        host = attached
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                if (host === attached) host = null
            }
        })
    }

    /** One picker at a time: a second launch would orphan the first one's result. */
    private suspend fun chooseToOpen(): Uri? = withContext(Dispatchers.Main) {
        val launcher = host?.open ?: return@withContext null
        if (pendingOpen != null) return@withContext null
        val result = CompletableDeferred<Uri?>()
        pendingOpen = result
        // `*/*`: providers report `.eml` and mbox files under many types, or as octet-stream, and
        // a picker that greys out the file the user is looking for is worse than none.
        launcher.launch(arrayOf("*/*"))
        try {
            result.await()
        } finally {
            if (pendingOpen === result) pendingOpen = null
        }
    }

    override suspend fun pick(maxBytes: Long): PickedFile? {
        val uri = chooseToOpen() ?: return null
        val resolver = context.contentResolver
        return withContext(Dispatchers.IO) {
            val (name, size) = describe(resolver, uri)
            // ⚠ The size is checked before a byte is read when the provider says it; when it does
            // not, the read stops one byte past the limit.
            if (size != null && size > maxBytes) return@withContext PickedFile(name, "", ByteArray(0), tooLarge = true)
            val bytes = resolver.openInputStream(uri)?.use { readAtMost(it, maxBytes) } ?: return@withContext null
            if (bytes.size > maxBytes) return@withContext PickedFile(name, "", ByteArray(0), tooLarge = true)
            PickedFile(name, resolver.getType(uri).orEmpty(), bytes)
        }
    }

    override suspend fun pickImport(): MailImportSource? {
        val uri = chooseToOpen() ?: return null
        return UriImportSource(context.contentResolver, uri)
    }

    override suspend fun save(suggestedName: String, bytes: ByteArray): Boolean {
        val uri = withContext(Dispatchers.Main) {
            val launcher = host?.create ?: return@withContext null
            if (pendingCreate != null) return@withContext null
            val result = CompletableDeferred<Uri?>()
            pendingCreate = result
            // ⚠ The name is a contact's: only its last path segment is ever suggested.
            launcher.launch(File(suggestedName).name)
            try {
                result.await()
            } finally {
                if (pendingCreate === result) pendingCreate = null
            }
        } ?: return false
        withContext(Dispatchers.IO) {
            // ⚠ `"wt"`, not `"w"`: without the truncate flag, overwriting a longer file leaves its tail.
            context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                ?: error("the chosen file could not be opened for writing")
        }
        return true
    }

    /**
     * An mbox or `.eml` the user chose, read in chunks off the main thread: an export may be many
     * gigabytes. ⚠ Through a URI there is no folder beside the file, so Thunderbird's `.msf` index
     * cannot be found and the file cannot be told apart as an IMAP offline copy: such an import
     * keeps every message, read state as the file itself says (§3.9 *Importing mail*).
     */
    private class UriImportSource(private val resolver: ContentResolver, private val uri: Uri) : MailImportSource {
        override suspend fun read(onChunk: suspend (chunk: ByteArray, length: Int) -> Unit) {
            val buffer = ByteArray(CHUNK)
            val stream = withContext(Dispatchers.IO) { resolver.openInputStream(uri) }
                ?: error("the chosen file could not be opened")
            stream.use {
                while (true) {
                    val read = withContext(Dispatchers.IO) { it.read(buffer) }
                    if (read < 0) break
                    if (read > 0) onChunk(buffer, read)
                }
            }
        }

        private companion object {
            const val CHUNK = 256 * 1024
        }
    }

    /** `CreateDocument` typed by the suggested name's extension, so the provider keeps it. */
    private class CreateNamedDocument : ActivityResultContracts.CreateDocument("application/octet-stream") {
        override fun createIntent(context: Context, input: String): Intent =
            super.createIntent(context, input).setType(mimeTypeOf(input))
    }

    internal companion object {
        /** The registered type for [name]'s extension, or octet-stream. */
        fun mimeTypeOf(name: String): String {
            val extension = name.substringAfterLast('.', "").lowercase()
            return extension.takeIf { it.isNotEmpty() }
                ?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
                ?: "application/octet-stream"
        }

        /** The display name and the size, when the provider reports them. */
        fun describe(resolver: ContentResolver, uri: Uri): Pair<String, Long?> {
            var name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
            var size: Long? = null
            runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameColumn >= 0 && !cursor.isNull(nameColumn)) name = cursor.getString(nameColumn)
                        if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                    }
                }
            }
            return name.ifEmpty { "attachment" } to size
        }

        /**
         * At most [max] + 1 bytes of [input], so a caller can tell "over the limit" from "at it".
         * ⚠ Not `InputStream.readNBytes`: that is API 33, and Mail runs from 24.
         */
        fun readAtMost(input: InputStream, max: Long): ByteArray {
            val limit = (max + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (out.size() < limit) {
                val read = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
                if (read < 0) break
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }
}
