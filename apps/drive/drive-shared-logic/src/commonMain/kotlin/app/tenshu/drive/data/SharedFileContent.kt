package app.tenshu.drive.data

import org.tenshu.sync.StreamingContentHandle

import org.tenshu.core.file.FileCategory
import org.tenshu.core.file.fileCategoryForName
import org.tenshu.core.file.isPdf

/** One range read. `ReadContentRange` returns its bytes inline, so this stays under the Binder cap. */
const val SHARED_FILE_READ_BYTES: Int = 256 * 1024

/** The largest image decoded in-app: decoding needs the whole file in memory. */
const val MAX_SHARED_IMAGE_PREVIEW_BYTES: Long = 32L * 1024 * 1024

/** How much of a text file is shown. The rest is one *Save a copy* away. */
const val MAX_SHARED_TEXT_PREVIEW_BYTES: Int = 128 * 1024

private const val MAX_FILE_NAME_BYTES = 120
private const val MAX_EXTENSION_CHARS = 16
private const val FALLBACK_FILE_NAME = "shared-file"

private val TEXT_EXTENSIONS = setOf(
    "txt", "text", "md", "markdown", "log", "csv", "tsv", "json", "xml", "yaml", "yml", "toml", "ini",
)

/** Characters that reorder how a name displays, which can make `exe.jpg` read as a different type. */
private val BIDI_CONTROLS = setOf(
    '‎', '‏', '‪', '‫', '‬', '‭', '‮',
    '⁦', '⁧', '⁨', '⁩',
)

private val RESERVED_NAME_CHARS = setOf(':', '*', '?', '"', '<', '>', '|')

/** Device names Windows reserves whatever the extension: `NUL.txt` is not a file. */
private val RESERVED_DEVICE_NAMES =
    setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }

private val INERT_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "tif", "tiff", "avif",
    "pdf",
    "mp4", "m4v", "mov", "webm", "mkv", "avi",
    "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus",
    "txt", "text", "md", "markdown", "log", "csv", "tsv", "json", "yaml", "yml", "toml", "ini",
    "docx", "xlsx", "pptx", "odt", "ods", "odp",
)

/** Which viewer a shared file opens in, judged from its name before any byte is fetched. */
enum class SharedFileKind { IMAGE, PDF, VIDEO, TEXT, OTHER }

fun sharedFileKindFor(name: String): SharedFileKind = when {
    isPdf(name) -> SharedFileKind.PDF
    else -> when (fileCategoryForName(name)) {
        FileCategory.Image -> SharedFileKind.IMAGE
        FileCategory.Video -> SharedFileKind.VIDEO
        else ->
            if (name.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS) SharedFileKind.TEXT
            else SharedFileKind.OTHER
    }
}

/**
 * [name] reduced to one safe path segment.
 *
 * ⚠⚠ A shared file's name is written by another account, and the realm's ingest rule constrains
 * its `fileId`, not its name. Nothing derived from it may choose a location on this device, so every
 * temp file and suggested save name goes through here.
 */
fun safeSharedFileName(name: String): String {
    val cleaned = name
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .filterNot { it.isISOControl() || it in BIDI_CONTROLS || it in RESERVED_NAME_CHARS }
        .trim()
        .trimEnd('.', ' ') // Windows drops these, so the name on disk would differ from the one shown.
    if (cleaned.isEmpty()) return FALLBACK_FILE_NAME

    val dot = cleaned.lastIndexOf('.')
    val extension =
        if (dot > 0 && cleaned.length - dot - 1 in 1..MAX_EXTENSION_CHARS) cleaned.substring(dot) else ""
    var base = cleaned.removeSuffix(extension).take(MAX_FILE_NAME_BYTES)
    while (base.isNotEmpty() && (base + extension).encodeToByteArray().size > MAX_FILE_NAME_BYTES) {
        base = base.dropLast(1)
    }
    if (base.lastOrNull()?.isHighSurrogate() == true) base = base.dropLast(1)
    if (base.isEmpty()) return FALLBACK_FILE_NAME
    val safe = base + extension
    return if (safe.substringBefore('.').uppercase() in RESERVED_DEVICE_NAMES) "_$safe" else safe
}

/**
 * Whether a file from another account may be handed to the OS to open.
 *
 * ⚠⚠ An allowlist, because the OS decides what "open" means by extension: on Windows a `.bat`, `.lnk`
 * or `.hta` *runs*, and a file Drive wrote carries no Mark-of-the-Web for SmartScreen to warn on.
 * Anything not known to be a passive document or media type can still be saved, which leaves running
 * it as a separate, deliberate step. Macro-enabled Office types, HTML and SVG are left out on purpose.
 */
fun isInertSharedFile(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in INERT_EXTENSIONS

/** A private file being written. [close] is idempotent, and `false` means the bytes may not be there. */
interface SharedFileWriter {
    val path: String
    fun write(bytes: ByteArray): Boolean
    fun close(): Boolean
}

/**
 * Where a shared file's decrypted bytes wait while a viewer or a save needs a real file. App-private
 * and transient, under the same threat-model A5 terms as the personal preview's temp file.
 */
interface SharedFileStore {
    /**
     * A new private file named [fileName] (already [safeSharedFileName]), or `null` if none can be made.
     * [realmId] is the shared folder it came from, so [deleteRealm] can find it.
     */
    fun create(fileName: String, realmId: String = ""): SharedFileWriter?

    /** Remove a file [create] made, and its private directory. Best-effort, never throws. */
    fun delete(path: String)

    /**
     * Remove every private file of [realmId] made before [createdBefore] (epoch millis), however recent: access to
     * that folder ended. ⚠ Bounded by the time the end was asked about, so an answer that lands after a rejoin
     * leaves the files the rejoined session made since. Best-effort, never throws.
     */
    fun deleteRealm(realmId: String, createdBefore: Long = Long.MAX_VALUE)
}

/**
 * The part of a private directory's name that says which folder it belongs to. ⚠ A hash, because a desktop's
 * temp directory lists names to other users, and a realm id must not appear there.
 */
internal fun sharedRealmDirectoryTag(realmId: String): String =
    org.tenshu.core.common.util.sha256(realmId.encodeToByteArray())
        .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        .take(16)

expect fun platformSharedFileStore(): SharedFileStore

/**
 * Copy the whole stream to [writer] in bounded reads. `false` unless exactly [StreamingContentHandle.totalSize]
 * bytes arrived and were written, so a short or failed stream can never pass as a complete file.
 */
internal suspend fun StreamingContentHandle.copyTo(
    writer: SharedFileWriter,
    onProgress: (bytesRead: Long) -> Unit,
): Boolean {
    var offset = 0L
    while (offset < totalSize) {
        val wanted = minOf(SHARED_FILE_READ_BYTES.toLong(), totalSize - offset).toInt()
        val bytes = readRange(offset, wanted) ?: return false
        if (bytes.isEmpty() || bytes.size > wanted || !writer.write(bytes)) return false
        offset += bytes.size
        onProgress(offset)
    }
    return true
}

/** The first [length] bytes of the stream, or `null` if they cannot all be read. */
internal suspend fun StreamingContentHandle.readPrefix(length: Int): ByteArray? {
    val out = ByteArray(length)
    var filled = 0
    while (filled < length) {
        val wanted = minOf(SHARED_FILE_READ_BYTES, length - filled)
        val bytes = readRange(filled.toLong(), wanted) ?: return null
        if (bytes.isEmpty() || bytes.size > wanted) return null
        bytes.copyInto(out, filled)
        filled += bytes.size
    }
    return out
}

/** The longest prefix of [bytes] that does not end inside a UTF-8 sequence. */
internal fun utf8SafeLength(bytes: ByteArray): Int {
    var lead = bytes.size - 1
    var continuation = 0
    while (lead >= 0 && continuation < 3 && (bytes[lead].toInt() and 0xC0) == 0x80) {
        lead--
        continuation++
    }
    if (lead < 0) return bytes.size
    val first = bytes[lead].toInt() and 0xFF
    val sequence = when {
        first >= 0xF0 -> 4
        first >= 0xE0 -> 3
        first >= 0xC0 -> 2
        else -> 1
    }
    return if (lead + sequence > bytes.size) lead else bytes.size
}
