package org.tenshu.file.proxy.ios

import org.tenshu.core.common.proxy.IncomingFiles

/**
 * Resolves the platform source reference carried by
 * [org.tenshu.core.file.system.UploadSourceFile.Params.URI] to bytes — a `phasset://<localIdentifier>`
 * PhotoKit asset, a `file://` URL, or a bare path.
 *
 * ## Why this is a seam rather than a read in this module
 *
 * PhotoKit knowledge lives in `:tenshu-sdk-ios-drive` (`IosPhotoLibrary`), and the dependency runs
 * **that** way — `:tenshu-sdk-ios-drive` → `:tenshu-sdk-ios-core` → `:control-shared-proxy` → `api(:file-service-proxy)` — so this
 * module cannot import it. Injecting also means one implementation serves both readers: the upload
 * op here, and the client-side `contentHashOf` duplicate check, which hashes the source before an
 * upload it may avoid. Two copies of "turn a source reference into bytes" is exactly the kind of
 * thing that drifts.
 *
 * ## The contract
 *
 * ⚠⚠ **Throwing is correct here, and is the entire point of the phase.** A source that cannot be
 * read — an iOS document *package* (`.key` is a directory), a lapsed PhotoKit identifier, a file
 * deleted mid-drain — must throw, because this runs **inside** the operation and
 * `LocalTaskExecutor`'s catch-all converts the throw into a `TResult.Failure` the caller already
 * handles. That is precisely what reading client-side could not do: there, the read happened while
 * evaluating the op's *arguments*, so no `TResult` existed yet and the throw escaped into an
 * unhandled `viewModelScope.launch` — `abort()` on Kotlin/Native.
 * See `docs/proposals/drive-upload-source-read.md` §1.
 *
 * ⚠⚠ **Never return an empty array to signal failure.** A zero-byte upload that reports success is
 * the failure mode this whole track exists to remove, and it would be silent.
 */
fun interface IosUploadSourceReader {

    /** The bytes behind [uriString]. Throws if the source cannot be read at all. */
    suspend fun readBytes(uriString: String): ByteArray

    /**
     * The source behind [uriString] as a file written into [incoming], for a source that should
     * not be held in memory (`file-streaming-upload.md` D6a), or `null` for one this reader
     * hands over as bytes: the upload then asks [readBytes].
     *
     * The file is the upload's from the moment this returns: it is stored under the
     * destination's name or removed, and the reader does not touch it again.
     *
     * [admit] is the upload's own refusals (the destination is taken, the realm is full), which
     * need the source's size: the reader calls it once, with the size, **before it writes
     * anything**, when the source tells its size at all, and lets what it throws pass. A source of several gigabytes is then not
     * copied only to be refused.
     *
     * ⚠⚠ Throws on a source that cannot be read, exactly as [readBytes] does, and leaves no
     * file behind when it does, or when it is cancelled.
     */
    suspend fun stage(
        uriString: String,
        incoming: IncomingFiles,
        admit: suspend (size: Long) -> Unit = {},
    ): StagedUpload? = null
}

/**
 * A file in the store's incoming area: its [name] there, and the whole-file hash
 * ([org.tenshu.core.common.util.wholeFileHashOf]) of exactly the bytes written, folded while
 * they were written.
 */
class StagedUpload(val name: String, val contentHash: String)
