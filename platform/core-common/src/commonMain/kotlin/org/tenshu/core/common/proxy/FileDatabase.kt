package org.tenshu.core.common.proxy

import org.tenshu.core.TByteArray

/** A logical path a [FileDatabase] will not write to. See the interface for the rule. */
class RefusedFilePathException(filePath: String, reason: String = "is outside the content root") :
    IllegalArgumentException("File path $reason: $filePath")

/**
 * Byte storage addressed by **logical** paths: keys in a virtual tree (`/Photos/a.jpg`,
 * `/.thumbnails/<id>/list`), never host paths.
 *
 * A store on a real filesystem keeps every logical path, once normalised, inside its content root,
 * and refuses anything else. On Android and iOS a refused path follows the side of the contract it
 * is on:
 *  - [writeRawByteArray], [writeByteArray], [writeBytesRange] and the destination of [moveFile]
 *    raise [IllegalArgumentException], because the caller goes on to believe the bytes landed;
 *  - [readBytes], [fileSize], [readBytesRange] and [lastModifiedMs] answer as for an absent file,
 *    [deleteFile] does nothing, and a refused source makes [moveFile] the absent-source no-op, so
 *    one bad row cannot abort a sweep over many.
 *
 * ⚠ `JvmFileDatabase` enforces the same boundary but raises on the read side too.
 *
 * A refusal is a [RefusedFilePathException], so sync ingest can drop that one write and keep its
 * page moving while a genuine IO failure still propagates and is retried.
 */
interface FileDatabase {

    fun writeRawByteArray(filePath: String, bytes: ByteArray)

    fun writeByteArray(filePath: String, bytes: TByteArray)

    fun readBytes(filePath: String): TByteArray?

    /**
     * Length in bytes of the file at [filePath], or `null` if absent.
     *
     * Default reads the whole file to measure it; the file-content
     * emit path (`docs/adr/0017-file-content-two-plane-channel.md` P1) only calls this once
     * up-front and then streams chunks via [readBytesRange], so an impl
     * backed by a real filesystem SHOULD override this with an
     * O(1) `length()` to keep the emit path strictly `O(CHUNK)`. The
     * in-memory + Android impls do.
     */
    fun fileSize(filePath: String): Long? =
        readBytes(filePath)?.get()?.size?.toLong()

    /**
     * Read at most [length] bytes starting at [offset] from the file at
     * [filePath]. Returns the (possibly shorter, for the final chunk)
     * slice, or `null` if the file is absent. The returned array's size
     * is the number of bytes actually read.
     *
     * This is the **bounded-memory chunk source** for the two-plane
     * file-content emit (`docs/adr/0017-file-content-two-plane-channel.md` / Phase P1):
     * the emitter pulls one `CHUNK`-sized window at a time so peak heap
     * is `O(CHUNK)` regardless of file size. The default delegates to
     * [readBytes] (whole-file) for impls that don't override it — that
     * is correct but NOT bounded; real-filesystem impls MUST override
     * with a true positional read (`RandomAccessFile.seek` /
     * `FileChannel`) to actually realise the memory bound on that
     * platform. `InMemoryFileDatabase` (tests/desktop) and
     * `AndroidFileDatabaseImpl` override it.
     */
    fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? {
        val all = readBytes(filePath)?.get() ?: return null
        if (offset >= all.size) return ByteArray(0)
        val end = minOf(all.size.toLong(), offset + length).toInt()
        return all.copyOfRange(offset.toInt(), end)
    }

    /**
     * Append/positional-write [bytes] at [offset] in the file at
     * [filePath], extending it if needed. The **bounded-memory sink**
     * for the two-plane file-content *read* path
     * (`docs/adr/0017-file-content-two-plane-channel.md` / Phase P2) — the manifest
     * applier reassembles a file one decrypted `CHUNK` at a time by
     * calling this once per chunk into a temp path, so read-side peak
     * heap is `O(CHUNK)` (mirror of [readBytesRange] on emit).
     *
     * The default does a whole-file read-modify-write — correct but NOT
     * bounded; real-filesystem impls MUST override with a true
     * positional write (`RandomAccessFile.seek` / `FileChannel`) to
     * actually realise the memory bound on that platform.
     * `InMemoryFileDatabase` (tests/desktop) and `AndroidFileDatabaseImpl`
     * override it.
     */
    fun writeBytesRange(filePath: String, offset: Long, bytes: ByteArray) {
        val existing = readBytes(filePath)?.get() ?: ByteArray(0)
        val end = (offset + bytes.size).toInt()
        val merged = if (end > existing.size) existing.copyOf(end) else existing.copyOf()
        bytes.copyInto(merged, destinationOffset = offset.toInt())
        writeRawByteArray(filePath, merged)
    }

    /**
     * Atomically move/rename [fromPath] onto [toPath] (replacing
     * [toPath] if present). Used by the P2 manifest applier to promote
     * a fully-fetched-and-verified temp reassembly onto the real file
     * path **only after the whole-file integrity gate passes** — so a
     * partial or tampered chunk set never surfaces as a valid file
     * (`docs/adr/0017-file-content-two-plane-channel.md`). O(1) on real filesystems
     * (`File.renameTo`) and on the in-memory store (map key move) —
     * keeps the read path `O(CHUNK)`. The default is a non-atomic
     * copy+delete fallback; impls SHOULD override with a true rename.
     *
     * Moves a file only: a [fromPath] that is absent or a directory is a no-op.
     */
    fun moveFile(fromPath: String, toPath: String) {
        val bytes = readBytes(fromPath)?.get() ?: return
        writeRawByteArray(toPath, bytes)
        deleteFile(fromPath)
    }

    /**
     * Where a file can be written before it is moved into this store, or `null` when this store
     * has no such place, and then a write that needs one is refused by its caller.
     * ⚠ `null` by default: a place inside the namespace would not be one (see [IncomingFiles]).
     */
    fun incomingFiles(): IncomingFiles? = null

    /**
     * Delete the file at [filePath] if it exists (no-op otherwise).
     * Used to clean up the P2 temp reassembly when the integrity gate
     * fails (clean no-op + retry-on-next-resolve, no partial-corrupt
     * write left behind). Default is a no-op for impls that don't
     * model deletion; `InMemoryFileDatabase`/`AndroidFileDatabaseImpl`
     * override it.
     *
     * ⚠⚠ Never recursive. A path that names a directory is a no-op, and everything under it stays:
     * folder reaps call this on a folder's path while keeping children newer than the delete.
     */
    fun deleteFile(filePath: String) {
        // no-op default
    }

    /**
     * Delete the directory at [directoryPath] and everything under it, returning whether this store
     * did so. An absent directory counts as done.
     *
     * For a whole namespace this device must stop holding: a removed member's shared folder, where a
     * partial download or a file no row names any more would otherwise stay as plaintext
     * (`shared-realm-lifecycle.md` §5.3).
     *
     * ⚠⚠ Refuses the store's root. ⚠ `false` is the default, so a store that cannot do this says so
     * rather than looking finished.
     */
    fun deleteTree(directoryPath: String): Boolean = false

    /**
     * The name under which the file at [filePath] is stored, or `null` when there is none. ⚠⚠ A Mac's or a Windows PC's disk
     * takes "/Report.pdf" and "/report.pdf" for one file: for one of the two names the bytes there belong to the other.
     */
    fun storedPath(filePath: String): String? = filePath

    /**
     * Where the file at [filePath] is on this device's disk, for a platform reader that takes a
     * file by its path and nothing else (a video decoder). `null` when there is no such file, or
     * the store is not a directory of plain files.
     * ⚠ For reading only, and only for as long as the caller's own read: the store moves and
     * deletes its files without telling whoever holds a path.
     */
    fun localPath(filePath: String): String? = null

    /**
     * Whether the two names lead to one file. ⚠ What [storedPath] answers does not tell: a Mac's disk also takes two Unicode
     * spellings of one name for the same.
     */
    fun isSameFile(filePath: String, otherPath: String): Boolean = filePath == otherPath

    /**
     * Suspends until every write and delete issued before this call is durable. A store that applies them
     * synchronously has nothing to wait for. ⚠ A caller that records "done" (a cleanup's journal) waits here
     * first, or a crash can leave the record without the deletes it describes.
     */
    suspend fun awaitWrites() = Unit

    /**
     * When the local copy at [filePath] was last written, in epoch millis, or
     * `null` if the file is absent **or this implementation cannot tell**.
     *
     * The recency signal behind the local-cache ceiling's coldest-first eviction
     * (`retention-quota-model.md` Face B). ⚠ It is a *write* time, not an access
     * time: a real filesystem's `atime` is unreliable (`relatime`/`noatime`) and
     * not portable, so this orders by **least-recently-fetched**, which for a
     * write-once content cache is the same thing until something starts touching
     * files on read. Callers must treat `null` as "unknown", never as "epoch 0" —
     * an impl that cannot report it (in-memory, JS) must not thereby have its
     * whole cache classified as maximally cold.
     */
    fun lastModifiedMs(filePath: String): Long? = null

    /**
     * Free space on the volume backing this database, in bytes, or `null` if
     * unknown.
     *
     * The other half of the ceiling (`retention-quota-model.md` D6's "hard
     * free-disk floor"): the cache yields disk when the *device* is low, whatever
     * the user's configured maximum. `null` disables the floor check — an impl
     * that cannot report free space must not be treated as having none.
     */
    fun availableSpaceBytes(): Long? = null

    /**
     * Free space for something the **user asked for** (a model they pressed *Download* on), in
     * bytes, or `null` if unknown. ⚠ Counts what the system frees on demand: on iOS that is
     * `volumeAvailableCapacityForImportantUsage`, the figure Settings → iPhone Storage shows as
     * available, which can be tens of GB above [availableSpaceBytes] (purgeable data, seen on the
     * iPhone 17e 2026-11-27: 193.1 GB free blocks against ~213 GB in Settings).
     *
     * ⚠⚠ **Never for sizing a cache.** A cache that counted purgeable space would grow into room the
     * system is about to reclaim: `ThumbnailCachePass`, `OfflineKeeperImplementation` and
     * `VerifiedContentCopy` read [availableSpaceBytes]. The model download and its prepare step read
     * this one, so a download it admits is not refused at the compile. Defaults to [availableSpaceBytes].
     *
     * ⚠⚠ A wrapper `object : FileDatabase by x` that overrides [availableSpaceBytes] alone does **not**
     * change this one: `by` forwards a defaulted member to `x`. Override both.
     */
    fun availableSpaceForUserRequestBytes(): Long? = availableSpaceBytes()
}
