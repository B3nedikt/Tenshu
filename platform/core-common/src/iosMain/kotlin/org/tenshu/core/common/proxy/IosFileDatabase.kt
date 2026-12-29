package org.tenshu.core.common.proxy

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.value
import platform.Foundation.NSError
import kotlinx.cinterop.usePinned
import org.tenshu.core.TByteArray
import org.tenshu.core.common.impl.TByteArrayDto
import org.tenshu.core.common.proxy.db.sharedReplicaDirectory
import platform.Foundation.NSData
import platform.Foundation.NSDataWritingAtomic
import platform.Foundation.NSDate
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSFileSize
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSURLVolumeAvailableCapacityForImportantUsageKey
import platform.Foundation.NSFileType
import platform.Foundation.NSFileTypeDirectory
import platform.Foundation.NSFileTypeRegular
import platform.Foundation.closeFile
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.fileHandleForReadingAtPath
import platform.Foundation.fileHandleForUpdatingAtPath
import platform.Foundation.readDataOfLength
import platform.Foundation.seekToFileOffset
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeData
import platform.Foundation.writeToFile
import platform.posix.memcpy
import platform.posix.O_CREAT
import platform.posix.O_WRONLY
import platform.posix.close
import platform.posix.errno
import platform.posix.open
import platform.posix.pwrite
import platform.posix.rename
import platform.posix.rmdir
import platform.posix.unlink

/**
 * Durable iOS [FileDatabase] — the plaintext content cache on disk, replacing the
 * `InMemoryFileDatabase` that made every cached byte die with the process
 * (`ios-fit-timeline-maps-parity.md` P4 / B-2).
 *
 * ## What it unblocks, and why it was blocking
 *
 * Three surfaces silently forgot their work on iOS because this was in memory:
 * Timeline's **keep-offline**, Drive's **plaintext byte cache** (a file opened
 * offline had to be re-fetched after any app restart), and Maps' **downloaded
 * regions** (a multi-hundred-MB region evaporated on the next launch). ⚠ The
 * keep-offline case is the sharpest: the *button* worked, so the failure looked
 * like a sync bug rather than a missing store.
 *
 * ## Where the bytes live
 *
 * The same [sharedReplicaDirectory] the route-1 object-store replica uses — the
 * shared App-Group container (app-local Documents only on the simulator / test
 * host; a device build without the container throws) — under a `files/` subdirectory beside
 * `objects/`. ⚠ That means co-resident first-party apps can read the cache, which
 * is the trust extension route-1 already made deliberately (threat-model A5, C4e
 * amendment: the apps are realm co-owners); this slice extends it from metadata
 * rows to **content bytes** and the amendment says so.
 *
 * ## Bounded memory is the whole point
 *
 * ⚠⚠ [readBytesRange] / [writeBytesRange] are true positional IO over
 * `NSFileHandle`, not read-modify-write over the whole file. The default
 * implementations on the interface are *correct but unbounded*, and inheriting
 * them here would reintroduce the OOM the two-plane content path exists to avoid
 * — on the platform where the byte bridge is already the tightest constraint
 * (`ios-drive-parity.md` P4: multi-MB must never cross SKIE).
 *
 * ⚠ [readBytes] is deliberately left whole-file: it is the convenience path the
 * interface defines, every other impl behaves the same way, and the bounded
 * callers use the ranged pair. A lazy file-backed `TByteArray` (Android's
 * `FileByteArrayDto`) would be the next improvement if a caller needs it.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class IosFileDatabase(
    private val root: String = sharedReplicaDirectory(CONTENT_SUBDIRECTORY),
) : FileDatabase {

    private val normalizedRoot: String = normalize(root)

    override fun writeRawByteArray(filePath: String, bytes: ByteArray) {
        val target = resolveForWrite(filePath)
        ensureParentDirectory(target)
        clearEmptyDirectory(filePath, target)
        // `atomically = true` writes a temp file and renames, so a crash mid-write
        // leaves the previous bytes rather than a truncated file. The reassembly
        // path already promotes through `moveFile`, but the direct writers
        // (thumbnails, small blobs) get the same guarantee for free.
        //
        // ⚠⚠⚠ **The Boolean is read, not discarded.** Every caller that keeps durable state — the
        // append-log stores especially — decides what it may now believe from whether this returned.
        // Dropping the result made a refused write indistinguishable from a successful one, so a
        // store would clear its memory, advance its offset or mark a wipe done while the file was
        // untouched; the next start then replays everything it thought it had removed. iOS was the
        // only implementation that did this: the JVM raises `IOException` and Android propagates.
        val written = memScoped {
            val failure = alloc<ObjCObjectVar<NSError?>>()
            // ⚠ `NSDataWritingAtomic` is what `atomically = true` meant — a temp file and a rename, so a
            // crash mid-write leaves the previous bytes rather than a truncated file. The
            // error-reporting overload takes it as an option rather than a flag, and passing 0
            // here would silently drop that guarantee while still compiling.
            if (bytes.toNSData().writeToFile(target, options = NSDataWritingAtomic, error = failure.ptr)) {
                null
            } else {
                failure.value?.localizedDescription ?: "no NSError reported"
            }
        }
        if (written != null) {
            error("writeRawByteArray($filePath, ${bytes.size} bytes) failed: $written")
        }
    }

    override fun writeByteArray(filePath: String, bytes: TByteArray) {
        writeRawByteArray(filePath, bytes.get())
    }

    override fun readBytes(filePath: String): TByteArray? {
        val path = resolve(filePath) ?: return null
        val data = NSData.dataWithContentsOfFile(path) ?: return null
        return TByteArrayDto(data.toByteArray())
    }

    /**
     * O(1) — reads the directory entry, never the file (interface note).
     *
     * ⚠⚠ `null` for a directory. This is how callers ask "are the bytes here?", and a folder's
     * leftover directory would otherwise answer with its own entry size for a file row at that path.
     */
    override fun fileSize(filePath: String): Long? {
        val path = resolve(filePath) ?: return null
        val attributes = regularFileAttributes(path) ?: return null
        return (attributes[NSFileSize] as? Number)?.toLong()
    }

    override fun localPath(filePath: String): String? =
        resolve(filePath)?.takeIf { regularFileAttributes(it) != null }

    /**
     * True positional read — one `CHUNK`-sized window, never the whole file.
     * Returns an empty array past EOF and a short array for the final chunk,
     * matching every other implementation.
     */
    override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? {
        val path = resolve(filePath) ?: return null
        if (regularFileAttributes(path) == null) return null
        // ⚠⚠ The pool is what makes this bounded. `readDataOfLength` returns an AUTORELEASED
        // `NSData`, and a worker thread with no run loop drains nothing until it ends — so a
        // caller reading a 555 MB file in 1 MiB windows held all 555 MB (measured on a phone,
        // `ios-on-device-inference.md` §9). The bytes are copied out before the pool pops.
        return autoreleasepool {
            val handle = NSFileHandle.fileHandleForReadingAtPath(path) ?: return@autoreleasepool null
            try {
                handle.seekToFileOffset(offset.convert())
                handle.readDataOfLength(length.convert()).toByteArray()
            } finally {
                handle.closeFile()
            }
        }
    }

    /**
     * True positional write, extending the file when needed. ⚠ An *updating*
     * handle refuses to open a path that does not exist, so an absent file is
     * created empty first — the reassembly path always starts from nothing.
     */
    override fun writeBytesRange(filePath: String, offset: Long, bytes: ByteArray) {
        val path = resolveForWrite(filePath)
        ensureParentDirectory(path)
        clearEmptyDirectory(filePath, path)
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) {
            NSFileManager.defaultManager.createFileAtPath(path, contents = null, attributes = null)
        }
        // ⚠⚠⚠ **An unavailable handle is a FAILURE, not a quiet no-op.** This used to `return`, so a
        // read-only volume, a protected file or an unreachable path looked exactly like a completed
        // write — and every append-log store advanced its offset and mutated its in-memory map over
        // bytes that were never persisted, losing an accepted write or resurrecting a removed row on
        // the next open. The durable-write-before-memory ordering those stores rely on is only worth
        // anything if the durable write says when it did not happen.
        val handle = NSFileHandle.fileHandleForUpdatingAtPath(path)
            ?: error("writeBytesRange($filePath @ $offset) failed: cannot open the path for updating")
        try {
            handle.seekToFileOffset(offset.convert())
            handle.writeData(bytes.toNSData())
        } finally {
            handle.closeFile()
        }
    }

    /**
     * O(1) rename, so the manifest applier's promote step stays `O(CHUNK)`.
     * ⚠ The destination is removed first: `moveItemAtPath` fails rather than
     * replacing, unlike `File.renameTo`.
     *
     * ⚠ Only a regular file moves. A directory source is the absent-source no-op, as on the JVM and
     * Android: `moveItemAtPath` would carry the whole tree, and the removal below would first clear
     * the destination for it.
     */
    override fun moveFile(fromPath: String, toPath: String) {
        // A source outside the root holds no bytes of this store, so it is the absent case below.
        val from = resolve(fromPath) ?: return
        if (regularFileAttributes(from) == null) return
        moveOnto(from, fromPath, toPath)
    }

    /** The regular file at the absolute path [from] becomes the file at [toPath]; [fromName] is for the message. */
    private fun moveOnto(from: String, fromName: String, toPath: String) {
        val fm = NSFileManager.defaultManager
        // ⚠ Resolved only once there are bytes to move: `MoveFileImplementation` has already detached
        // the row by now, so a metadata-only move must not start throwing here.
        val to = resolveForWrite(toPath)
        clearEmptyTree(to)
        // ⚠⚠ A path such as `/folder/.` normalises to a real directory, and the removal below is
        // recursive. What a removed folder left empty is cleared above; a directory still holding
        // files, possibly this source, is refused.
        if (fm.contentsOfDirectoryAtPath(to, error = null)?.isNotEmpty() == true) {
            throw RefusedFilePathException(toPath, "names a directory that holds files")
        }
        ensureParentDirectory(to)
        if (fm.fileExistsAtPath(to)) fm.removeItemAtPath(to, error = null)
        // ⚠⚠ The failure is NOT swallowed, unlike every other `error = null` in this file.
        // `moveFile` is how the P2 manifest applier promotes a temp reassembly onto the real path
        // *after* the whole-file integrity gate passes, so a silent failure leaves the caller
        // believing a verified file landed while the old contents are still there. And on a file
        // move it leaves the bytes at the old path while the row names the new one — a device that
        // then answers "not me" to every content repair, because repair reads the row's path
        // (`content-plane-refcount.md` §6d D3).
        //
        // ⚠ The `error = null` calls above stay: an absent source is a documented no-op, and
        // failing to remove a destination that is about to be replaced is not a failure of the
        // move — if it matters, the move itself fails next and says so.
        val failureReason = memScoped {
            val failure = alloc<ObjCObjectVar<NSError?>>()
            if (fm.moveItemAtPath(from, toPath = to, error = failure.ptr)) {
                null
            } else {
                // ⚠ Carry the reason, not just the fact. The common cause is a destination whose
                // parent is occupied by a FILE — `ensureParentDirectory` could not create it —
                // and that is invisible from the two paths alone.
                failure.value?.localizedDescription ?: "no NSError reported"
            }
        }
        if (failureReason != null) {
            error("moveFile($fromName -> $toPath) failed: $failureReason")
        }
    }

    /**
     * A directory **beside** the root, which no logical path resolves into, in the same container
     * and so on the same volume. ⚠ Every process that opens this store shares it.
     */
    private val incoming: IncomingFiles by lazy {
        val directory = normalizedRoot + INCOMING_SUFFIX
        val store = IosFileDatabase(directory)
        object : IncomingFiles {
            private fun path(name: String): String {
                IncomingFiles.requireName(name)
                return "/$name"
            }

            /**
             * ⚠⚠ Through `pwrite`, not [writeBytesRange]: `NSFileHandle.writeData` raises an
             * Objective-C exception on a full disk, which Kotlin/Native cannot catch, and a file
             * written here is as large as a video. A full disk must fail the write, not the app.
             */
            override fun writeRange(name: String, offset: Long, bytes: ByteArray) {
                IncomingFiles.requireName(name)
                NSFileManager.defaultManager.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
                val target = "$directory/$name"
                val descriptor = open(target, O_WRONLY or O_CREAT, 0x180)
                check(descriptor >= 0) { "cannot open incoming file '$name' for writing (errno $errno)" }
                try {
                    var written = 0
                    bytes.usePinned { pinned ->
                        while (written < bytes.size) {
                            val n = pwrite(descriptor, pinned.addressOf(written), (bytes.size - written).convert(), offset + written)
                            check(n > 0) { "writing incoming file '$name' failed at ${offset + written} (errno $errno)" }
                            written += n.toInt()
                        }
                    }
                } finally {
                    close(descriptor)
                }
            }

            override fun availableSpaceBytes(): Long? = this@IosFileDatabase.availableSpaceForUserRequestBytes()

            override fun size(name: String): Long? = store.fileSize(path(name))

            override fun readRange(name: String, offset: Long, length: Int): ByteArray? =
                store.readBytesRange(path(name), offset, length)

            override fun moveInto(name: String, toPath: String): Boolean {
                val from = directory + path(name)
                if (regularFileAttributes(from) == null) return false
                // ⚠⚠ `rename` replaces in one step: the destination holds the old file or the new one,
                // never neither, and a failure leaves the old one. [moveOnto] removes first, and is
                // for what a rename cannot do (a destination that is a directory left empty).
                val to = resolveForWrite(toPath)
                ensureParentDirectory(to)
                if (rename(from, to) != 0) moveOnto(from, "incoming $name", toPath)
                return true
            }

            override fun delete(name: String) = store.deleteFile(path(name))

            override fun deleteWrittenBefore(epochMs: Long) {
                val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, error = null) ?: return
                for (name in names) {
                    val written = store.lastModifiedMs("/$name") ?: continue
                    if (written < epochMs) store.deleteFile("/$name")
                }
            }
        }
    }

    override fun incomingFiles(): IncomingFiles = incoming

    /**
     * Removes the file at [filePath] and never a directory, as on the JVM and Android.
     *
     * ⚠⚠ `unlink`, because `removeItemAtPath` is recursive. A folder's path reaches this call while
     * files under it must stay: a folder reap keeps children newer than the delete, and their bytes
     * may not have been uploaded yet. `unlink` refuses a directory itself, so no check can go stale
     * before the removal.
     */
    override fun deleteFile(filePath: String) {
        val path = resolve(filePath) ?: return
        unlink(path)
    }

    override fun deleteTree(directoryPath: String): Boolean {
        // `resolve` answers only for a path strictly inside the root, so this cannot reach the root itself.
        val path = resolve(directoryPath) ?: return false
        val files = NSFileManager.defaultManager
        return !files.fileExistsAtPath(path) || files.removeItemAtPath(path, error = null)
    }

    /** Reads the directory entry — no file content is touched. `null` for a directory. */
    override fun lastModifiedMs(filePath: String): Long? {
        val path = resolve(filePath) ?: return null
        val attributes = regularFileAttributes(path) ?: return null
        val modified = attributes[NSFileModificationDate] as? NSDate ?: return null
        // ⚠ NSDate is seconds-since-2001 as a Double; the SPI contract is epoch millis.
        return (modified.timeIntervalSince1970 * 1000.0).toLong()
    }

    /** ⚠⚠ A full disk is `0`, not unknown: unknown switches the free-disk floor off. */
    override fun availableSpaceBytes(): Long? {
        val attributes = NSFileManager.defaultManager
            .attributesOfFileSystemForPath(root, error = null)
            ?: return null
        return (attributes[NSFileSystemFreeSize] as? Number)?.toLong()
    }

    /** ⚠ Falls back to the free blocks when the volume does not answer: unknown is not none. */
    override fun availableSpaceForUserRequestBytes(): Long? {
        val values = NSURL.fileURLWithPath(root)
            .resourceValuesForKeys(listOf(NSURLVolumeAvailableCapacityForImportantUsageKey), error = null)
        val important: Long? = (values?.get(NSURLVolumeAvailableCapacityForImportantUsageKey) as? NSNumber)
            ?.longLongValue
            ?.takeIf { it > 0L }
        return important ?: availableSpaceBytes()
    }

    /**
     * Maps a logical path onto a file strictly inside the content root, or `null` when it names
     * none: blank, carrying a NUL (the C string the OS receives would end there, naming a different
     * file from the one checked), outside the root once normalised, or the root itself. The single
     * resolver behind every entry point here, and the returned path is the normalised one, so what
     * was checked is what gets opened.
     *
     * ⚠⚠ The root is refused outright because `removeItemAtPath` is recursive: a path that
     * normalises to it would otherwise delete the whole store.
     *
     * ⚠ Callers pass paths that may be absolute-looking (`/.health/streams/x`): they are keys in a
     * virtual tree, not host paths, so joining them under the root is what a leading separator means.
     *
     * A refused path follows the side of the contract it is on. A reader answers as for an absent
     * file and [deleteFile] has nothing to do, so one bad row cannot abort a sweep over many. A
     * writer, and the destination of [moveFile], raises through [resolveForWrite], because its
     * caller goes on to believe the bytes landed.
     */
    private fun resolve(filePath: String): String? {
        if (filePath.isBlank() || '\u0000' in filePath) return null
        return normalize("$normalizedRoot/$filePath").takeIf { it.startsWith("$normalizedRoot/") }
    }

    private fun resolveForWrite(filePath: String): String {
        require(filePath.isNotBlank()) { "File path cannot be blank." }
        return resolve(filePath) ?: throw RefusedFilePathException(filePath)
    }

    /**
     * Lexical, like `File.normalize` on the JVM and Android: drops empty and `.` segments and folds
     * `..` into its parent. A `..` with no parent left is **kept**, so a path climbing above the
     * filesystem root still fails the prefix check rather than clamping back inside it.
     */
    private fun normalize(path: String): String {
        val segments = ArrayList<String>()
        for (segment in path.split('/')) {
            when {
                segment.isEmpty() || segment == "." -> Unit
                segment == ".." && segments.isNotEmpty() && segments.last() != ".." ->
                    segments.removeAt(segments.lastIndex)
                else -> segments.add(segment)
            }
        }
        return (if (path.startsWith('/')) "/" else "") + segments.joinToString("/")
    }

    /** The entry's attributes when [absolutePath] is a regular file, else `null`. */
    private fun regularFileAttributes(absolutePath: String): Map<Any?, *>? =
        NSFileManager.defaultManager.attributesOfItemAtPath(absolutePath, error = null)
            ?.takeIf { it[NSFileType] == NSFileTypeRegular }

    /**
     * Lets a file take a path where only empty directories are left. [deleteFile] does not remove
     * directories, so a deleted or moved folder leaves its tree, and neither writer can replace it.
     *
     * ⚠ Judged on the logical [filePath], because normalising drops it: a trailing separator names
     * a directory rather than a file.
     */
    private fun clearEmptyDirectory(filePath: String, absolutePath: String) {
        if (filePath.endsWith('/')) return
        clearEmptyTree(absolutePath)
    }

    /**
     * Removes the directory at [absolutePath] when it holds nothing but directories, else changes
     * nothing, so a write that is about to fail over a folder with files leaves that folder as it was.
     *
     * ⚠ `rmdir` refuses a directory that holds anything and any path that is not a directory, so
     * this cannot cost a byte, even if a file lands in the tree after it was walked.
     */
    private fun clearEmptyTree(absolutePath: String) {
        val directories = ArrayList<String>()
        if (collectEmptyTree(absolutePath, directories)) directories.forEach { rmdir(it) }
    }

    /**
     * Adds [path] and every directory under it to [into], deepest first. `false` at the first entry
     * that is not a directory.
     *
     * ⚠⚠ The type comes from `attributesOfItemAtPath`, which does not follow a symbolic link, so the
     * walk cannot leave the content root through one.
     */
    private fun collectEmptyTree(path: String, into: MutableList<String>): Boolean {
        val fm = NSFileManager.defaultManager
        if (fm.attributesOfItemAtPath(path, error = null)?.get(NSFileType) != NSFileTypeDirectory) return false
        val entries = fm.contentsOfDirectoryAtPath(path, error = null) ?: return false
        for (entry in entries) {
            if (!collectEmptyTree("$path/$entry", into)) return false
        }
        into.add(path)
        return true
    }

    private fun ensureParentDirectory(absolutePath: String) {
        val parent = absolutePath.substringBeforeLast('/', missingDelimiterValue = "")
        if (parent.isEmpty()) return
        NSFileManager.defaultManager.createDirectoryAtPath(
            path = parent,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
    }

    companion object {
        private const val INCOMING_SUFFIX = ".incoming"

        /** The [incomingFiles] directory of the store at [CONTENT_SUBDIRECTORY], beside it in the container. */
        const val INCOMING_SUBDIRECTORY: String = "files" + INCOMING_SUFFIX

        /** Sibling of the object store's `objects/` in the same replica root. */
        const val CONTENT_SUBDIRECTORY: String = "files"
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun ByteArray.toNSData(): NSData =
    if (isEmpty()) {
        NSData()
    } else {
        memScoped { NSData.create(bytes = allocArrayOf(this@toNSData), length = size.convert()) }
    }

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, length) }
    return out
}
