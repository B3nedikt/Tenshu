@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import platform.posix.O_RDONLY
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.close
import platform.posix.fstat
import platform.posix.open
import platform.posix.pread
import platform.posix.stat
import org.tenshu.core.common.proxy.IncomingFiles
import org.tenshu.core.common.util.wholeFileHashOfRanges
import org.tenshu.file.proxy.ios.IosUploadSourceReader
import org.tenshu.file.proxy.ios.StagedUpload
import platform.Foundation.NSUUID
import platform.Foundation.NSData
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfFile
import platform.posix.memcpy

/**
 * The app-agnostic iOS [IosUploadSourceReader]: a `file://` URL or a bare path into bytes. It is
 * what every route-1 runtime binds by default (`FirstPartyLocalRuntime.assembleBase`).
 *
 * This used to live in `IosFilesRepositoryPlatformDelegate.readFileBytes`, on the *client* side of
 * the upload, where it ran while evaluating the upload op's arguments. That is what made an
 * unreadable source fatal: the throw happened before any `TResult` existed, so nothing converted
 * it and it escaped into an unhandled `viewModelScope.launch` — `abort()` on Kotlin/Native. Here
 * it runs inside the operation and `LocalTaskExecutor` owns the failure.
 * See `docs/proposals/drive-upload-source-read.md`.
 *
 * ⚠⚠ **No PhotoKit here, on purpose** (`ios-per-app-frameworks.md` D6). This module is linked and
 * exported by every app's framework, so a PhotoKit call here would put `Photos.framework` into
 * every app's binary. A `phasset://` source is read by Drive's `IosPhotoUploadSource`, which Drive
 * binds over this one through its `appOverrides`; any other runtime that is handed such a source
 * fails loudly below rather than reading it as a path.
 *
 * ⚠ Still used client-side by `contentHashOf`, which hashes the bytes *before* committing to an
 * upload it may be able to skip. That caller catches; this one must not swallow.
 */
@OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)
@kotlin.native.HiddenFromObjC
object IosFileUploadSource : IosUploadSourceReader {

    /** The scheme Drive's PhotoKit reader owns. Spelled here only to refuse it. */
    const val PHOTO_ASSET_SCHEME: String = "phasset://"

    /**
     * Whole-file read off the calling thread (a picked video can be tens of MB). A `file://` URL or
     * bare path reads from disk.
     *
     * ⚠ Throws rather than returning empty on every failure path — a zero-byte upload reporting
     * success is the failure mode this whole track exists to remove.
     */
    override suspend fun readBytes(uriString: String): ByteArray =
        withContext(Dispatchers.IO) {
            check(!uriString.startsWith(PHOTO_ASSET_SCHEME)) {
                "A PhotoKit source ($uriString) needs Drive's reader, and this runtime binds none"
            }
            val path = pathOf(uriString) ?: error("Unreadable upload source: $uriString")
            // ⚠ `dataWithContentsOfFile` returns nil for a DIRECTORY as well as for a missing
            // file, and an iOS document package (`.key`, `.pages`, `.numbers`, `.rtfd`) IS a
            // directory — which is how a picked Keynote file crashed Drive. Say which case it is;
            // "File not found" for a path that plainly exists sent one investigation the wrong way.
            val data = NSData.dataWithContentsOfFile(path)
                ?: error(
                    "Could not read upload source: $path — it is missing, unreadable, or a " +
                        "directory (an iOS document package is a directory, and cannot be " +
                        "uploaded as a flat file)"
                )
            data.toByteArray()
        }

    /**
     * The file behind [uriString] copied into [incoming] a chunk at a time, hashed on the way:
     * a picked video is as large as it is long, and is never held whole
     * (`file-streaming-upload.md` D6).
     *
     * ⚠ Throws on every failure path, as [readBytes] does, and leaves no file behind, also when
     * it is cancelled.
     *
     * ⚠⚠ Read and written through file descriptors, on purpose: `NSFileHandle` raises an
     * Objective-C exception when a read or a write fails (a full disk, a source on a volume
     * that went away), and Kotlin/Native cannot catch one. Here both are an ordinary failure.
     */
    override suspend fun stage(
        uriString: String,
        incoming: IncomingFiles,
        admit: suspend (size: Long) -> Unit,
    ): StagedUpload {
        check(!uriString.startsWith(PHOTO_ASSET_SCHEME)) {
            "A PhotoKit source ($uriString) needs Drive's reader, and this runtime binds none"
        }
        val path = pathOf(uriString) ?: error("Unreadable upload source: $uriString")
        val name = "pick-" + NSUUID().UUIDString()
        // ⚠ Around the dispatch, not inside it: a cancellation that lands as the copy finishes is
        // thrown here, past any handler inside, and would leave a whole copy behind.
        try {
            return withContext(Dispatchers.IO) { copyInto(incoming, name, path, admit) }
        } catch (e: Throwable) {
            incoming.delete(name)
            throw e
        }
    }

    private suspend fun copyInto(
        incoming: IncomingFiles,
        name: String,
        path: String,
        admit: suspend (size: Long) -> Unit,
    ): StagedUpload {
        val descriptor = open(path, O_RDONLY)
        // ⚠ An iOS document package (`.key`, `.pages`, `.numbers`, `.rtfd`) IS a directory, which
        // opens for reading like a file: the message says which case it is.
        val size = if (descriptor < 0) null else regularFileSize(descriptor)
        if (descriptor < 0 || size == null) {
            if (descriptor >= 0) close(descriptor)
            error(
                "Could not read upload source: $path — it is missing, unreadable, or a " +
                    "directory (an iOS document package is a directory, and cannot be " +
                    "uploaded as a flat file)"
            )
        }
        try {
            admit(size)
            // ⚠ Before the first byte: a copy that fills the disk half-way has already cost the
            // user the space every other app needed.
            val available = incoming.availableSpaceBytes()
            check(available == null || size <= available - FREE_SPACE_MARGIN_BYTES) {
                "Not enough space on this iPhone to copy $path ($size bytes, $available free)"
            }
            // Present even when empty: a 0-byte file is a file.
            incoming.writeRange(name, 0L, ByteArray(0))
            val contentHash = wholeFileHashOfRanges(size) { offset, length ->
                currentCoroutineContext().ensureActive()
                readFully(descriptor, offset, length)?.also { incoming.writeRange(name, offset, it) }
            } ?: error("Upload source changed while it was read: $path")
            return StagedUpload(name, contentHash)
        } finally {
            close(descriptor)
        }
    }

    /** The length of the regular file open at [descriptor], or `null` for anything else. */
    private fun regularFileSize(descriptor: Int): Long? = memScoped {
        val info = alloc<stat>()
        if (fstat(descriptor, info.ptr) != 0) return null
        if ((info.st_mode.toInt() and S_IFMT) != S_IFREG) return null
        info.st_size
    }

    /** Exactly [length] bytes at [offset], or `null` when the file ends first or the read fails. */
    private fun readFully(descriptor: Int, offset: Long, length: Int): ByteArray? {
        val out = ByteArray(length)
        var filled = 0
        out.usePinned { pinned ->
            while (filled < length) {
                val n = pread(descriptor, pinned.addressOf(filled), (length - filled).convert(), offset + filled)
                if (n <= 0) return null
                filled += n.toInt()
            }
        }
        return out
    }

    /** What a copy leaves free at the least: room for the system and for what else is being written. */
    private const val FREE_SPACE_MARGIN_BYTES = 256L * 1024 * 1024

    /** A filesystem path from a picker `file://` URI (percent-decoded via NSURL) or a bare path. */
    fun pathOf(uriString: String): String? =
        if (uriString.startsWith("file:")) NSURL(string = uriString)?.path else uriString

    private fun NSData.toByteArray(): ByteArray {
        val size = length.toInt()
        if (size == 0) return ByteArray(0)
        val result = ByteArray(size)
        result.usePinned { pinned ->
            memcpy(pinned.addressOf(0), bytes, size.convert())
        }
        return result
    }
}
