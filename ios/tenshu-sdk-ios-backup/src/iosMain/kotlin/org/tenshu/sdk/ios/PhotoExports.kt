package org.tenshu.sdk.ios

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tenshu.core.common.proxy.IncomingFiles
import org.tenshu.core.common.proxy.IosFileDatabase
import org.tenshu.file.proxy.ios.StagedUpload
import platform.Foundation.NSUUID

/**
 * The photo library's originals as files, exported **once per backup item**
 * (`file-streaming-upload.md` §1a). The backup asks about an asset twice: for its hash, to learn
 * whether the realm already holds it, and then to upload it. The file made for the first is kept
 * here and handed to the second, so the original is fetched once and never held in memory.
 *
 * ⚠⚠ A kept export is a whole original on the phone's disk that no row names. It leaves this
 * object by one of three ways: the upload takes it; it is pushed out by a later export
 * ([KEPT_BYTES]); or nothing asks for it within [UNCLAIMED_AFTER_MS], as for an asset the
 * realm already holds. A process that dies leaves it to the store's own sweep, a day later.
 *
 * ⚠ One process's: Drive and Photos each keep their own, and neither reads the other's.
 * ⚠ One export at a time: a second caller waits for the first, however long iCloud takes.
 */
internal class PhotoExports(
    /** Where an export is written when its caller names no place. */
    private val incomingFiles: () -> IncomingFiles,
    /** Writes the original behind a `phasset://` reference to a file: [IosPhotoLibrary.exportOriginal] outside a test. */
    private val export: suspend (uri: String, incoming: IncomingFiles, name: String, copies: Int, admit: suspend (Long) -> Unit) -> ExportedOriginal,
    /** Refuses a kept export the disk has no room to upload: [IosPhotoLibrary.requireRoomFor] outside a test. */
    private val requireRoomFor: (size: Long, available: Long?) -> Unit = { size, available ->
        IosPhotoLibrary.requireRoomFor(size, available, copies = 1)
    },
    /** Records whether the upload of the original behind a uri was just refused for want of room. */
    private val noteShortOfSpace: (uri: String, short: Boolean) -> Unit = { uri, short ->
        IosPhotoLibrary.localIdentifierOf(uri)?.let { IosPhotoLibrary.shortOfSpace(it, short) }
    },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val unclaimedAfterMs: Long = UNCLAIMED_AFTER_MS,
    private val keptBytes: Long = KEPT_BYTES,
) {
    private class Kept(val uri: String, val original: ExportedOriginal, val incoming: IncomingFiles)

    private val lock = Mutex()
    private val kept = ArrayDeque<Kept>()

    /**
     * The whole-file hash of the original behind [uri], which is exported for it and kept for
     * the upload that may follow. Throws when the original cannot be had.
     */
    suspend fun hashOf(uri: String): String = lock.withLock {
        // ⚠ A new attempt at the item: what an earlier one was refused for no longer stands.
        // A refusal here is not recorded; the upload that follows meets the disk itself.
        noteShortOfSpace(uri, false)
        kept.firstOrNull { it.uri == uri }?.let { return@withLock it.original.contentHash }
        val incoming = incomingFiles()
        // ⚠ One copy: the question is only whether the realm holds it.
        val original = exported(uri, incoming, copies = 1) {}
        val entry = Kept(uri, original, incoming)
        kept.addLast(entry)
        // ⚠ The newest always stays, whatever its size: it is the one about to be asked for.
        while (kept.size > 1 && kept.sumOf { it.original.size } > keptBytes) drop(kept.removeFirst())
        scope.launch {
            delay(unclaimedAfterMs)
            lock.withLock { if (kept.remove(entry)) drop(entry) }
        }
        original.contentHash
    }

    /**
     * The original behind [uri] as a file in [incoming] for an upload to take: the one kept by
     * [hashOf] when it is still there, else a fresh export. The file is the caller's from here.
     *
     * ⚠ Everything exported before the one taken is dropped: the backup handles its items in
     * order, so those were asked about and then not uploaded.
     */
    suspend fun take(uri: String, incoming: IncomingFiles, admit: suspend (size: Long) -> Unit): StagedUpload {
        noteShortOfSpace(uri, false)
        try {
            return taken(uri, incoming, admit)
        } catch (e: NotEnoughSpaceOnDeviceException) {
            // ⚠ Both ways an upload meets the disk end here: a kept export with no room for
            // its second copy, and a fresh export with no room at all.
            noteShortOfSpace(uri, true)
            throw e
        }
    }

    private suspend fun taken(uri: String, incoming: IncomingFiles, admit: suspend (size: Long) -> Unit): StagedUpload = lock.withLock {
        val at = kept.indexOfFirst { it.uri == uri }
        if (at >= 0) {
            repeat(at) { drop(kept.removeFirst()) }
            val entry = kept.removeFirst()
            // ⚠ Still there, and in the store that asks: a swept or foreign file is exported again.
            if (incoming.size(entry.original.name) == entry.original.size) {
                try {
                    admit(entry.original.size)
                    // The file is there; the upload's staged chunks are as large again.
                    requireRoomFor(entry.original.size, incoming.availableSpaceBytes())
                } catch (e: Throwable) {
                    drop(entry)
                    throw e
                }
                return@withLock StagedUpload(entry.original.name, entry.original.contentHash)
            }
            drop(entry)
        }
        val original = exported(uri, incoming, copies = 2, admit)
        StagedUpload(original.name, original.contentHash)
    }

    /**
     * ⚠ Removes the file on any throw, also one the export itself did not see: a cancellation
     * that lands as the export's own dispatch returns is thrown past it, with the file whole.
     */
    private suspend fun exported(uri: String, incoming: IncomingFiles, copies: Int, admit: suspend (Long) -> Unit): ExportedOriginal {
        val name = newName()
        try {
            return export(uri, incoming, name, copies, admit)
        } catch (e: Throwable) {
            runCatching { incoming.delete(name) }
            throw e
        }
    }

    /** How many exports are kept now. */
    suspend fun keptCount(): Int = lock.withLock { kept.size }

    private fun drop(entry: Kept) = runCatching { entry.incoming.delete(entry.original.name) }

    private fun newName(): String = "photo-" + NSUUID().UUIDString()

    companion object {
        /**
         * The most bytes kept, the newest export always among them whatever its size: what the
         * backup hashes ahead of an upload (`DUPLICATE_LOOKAHEAD_BYTES`), so a batch of photos
         * stays and a video is alone.
         */
        const val KEPT_BYTES: Long = 64L * 1024 * 1024

        /** How long an export nothing took is kept. Far longer than the realm lookup between the two questions. */
        const val UNCLAIMED_AFTER_MS: Long = 10L * 60 * 1000

        /** The exports of this process, written into the shared store's incoming area. */
        val shared: PhotoExports by lazy {
            PhotoExports(
                incomingFiles = { IosFileDatabase().incomingFiles() },
                export = { uri, incoming, name, copies, admit ->
                    withContext(Dispatchers.IO) {
                        val asset = IosPhotoLibrary.assetFor(uri) ?: error("PhotoKit asset not found: $uri")
                        IosPhotoLibrary.exportOriginal(asset, incoming, name, copies = copies, admit = admit)
                    }
                },
            )
        }
    }
}
