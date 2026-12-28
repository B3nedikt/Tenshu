package org.tenshu.sync.relay.storage

import org.tenshu.sync.relay.RelayConfig
import org.tenshu.sync.relay.mailbox.ContentBlobRegistry

/**
 * Durable [ContentBlobRegistry]. Splits storage by size: the multi-MB opaque
 * **ciphertext** chunk bodies go in a [BlobStore], while SQLite holds only
 * the `(ownerId, ref) → last_referenced_at` index that drives the retention/orphan GC. The
 * relay never decrypts (House Rule #1).
 *
 * Liveness/GC semantics match the in-memory backend: every put/get refreshes
 * `last_referenced_at`; a blob is collectible once untouched for
 * [contentRetentionWindowMs] (`Long.MAX_VALUE` disables GC).
 */
class SqliteContentBlobStore(
    private val db: RelayDatabase,
    private val blobs: BlobStore,
    private val contentRetentionWindowMs: Long = RelayConfig.CONTENT_RETENTION_WINDOW_MS,
) : ContentBlobRegistry {

    private fun blobKey(ownerId: String, ref: String): String = "$ownerId/$ref"

    /**
     * Whether [mayReplace] refuses the bytes at [ref]. Called under this ref's [keyLock], before any
     * write, so a refused PUT neither revives a ref queued for deletion nor refreshes its liveness.
     *
     * ⚠ Asks the [BlobStore], not the index: `get` serves whatever bytes exist, including a blob whose
     * index row a crash or a failed delete left behind. ⚠ It can read a whole stored blob, which is
     * why it must never run under the database lock.
     */
    private fun refused(ownerId: String, ref: String, mayReplace: ((ByteArray) -> Boolean)?): Boolean {
        if (mayReplace == null) return false
        val stored = blobs.get(blobKey(ownerId, ref)) ?: return false
        return !mayReplace(stored)
    }

    /**
     * Serialises PUTs of one `(ownerId, ref)` — and only those — across the immutability check, the
     * byte write and the commit, so two racing PUTs of one ref cannot both pass the check against an
     * absent blob and let the non-chunk body land last. Striped, so the lock set is fixed-size.
     */
    private val keyLocks = Array(KEY_LOCK_STRIPES) { java.util.concurrent.locks.ReentrantLock() }

    private inline fun <T> keyLock(ownerId: String, ref: String, block: () -> T): T {
        val lock = keyLocks[Math.floorMod(blobKey(ownerId, ref).hashCode(), KEY_LOCK_STRIPES)]
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    override fun put(
        ownerId: String,
        ref: String,
        ciphertext: ByteArray,
        nowMs: Long,
        mayReplace: ((stored: ByteArray) -> Boolean)?,
    ): ContentBlobRegistry.PutResult = store(ownerId, ref, ciphertext, nowMs, mayReplace, quotaBytes = null)

    override fun putWithinQuota(
        ownerId: String,
        ref: String,
        ciphertext: ByteArray,
        quotaBytes: Long,
        nowMs: Long,
        mayReplace: ((stored: ByteArray) -> Boolean)?,
    ): ContentBlobRegistry.PutResult = store(ownerId, ref, ciphertext, nowMs, mayReplace, quotaBytes)

    /**
     * A content PUT in three steps, of which only the two short index steps hold the database lock.
     *
     * ⚠⚠ The bytes are read and written OUTSIDE that lock. It is the one lock every request on the
     * relay takes (JWT checks included), and it used to be held across an 8 MiB object-store PUT and,
     * for a non-chunk body, a full GET of the stored blob: a stream of 40-byte PUTs aimed at existing
     * chunk refs queued every tenant behind it.
     *
     * 1. Under [keyLock] only: the immutability check ([refused]). Then, under the database lock, the
     *    quota check (an over-quota PUT writes nothing) and the dequeue.
     * 2. The byte write, under neither.
     * 3. Under the database lock: take the ref out of the deletion queue, refuse an owner erased
     *    meanwhile, **confirm the bytes are still there** if any deletion ran since step 1
     *    ([RelayDatabase.contentByteDeletions]), re-check the quota for a new ref, and only then write
     *    the index row.
     *
     * ⚠⚠ Step 3's existence check is what keeps "never an index row without bytes" now that the write
     * is unlocked. `ContentReclaimJob.drain` and closure delete bytes while HOLDING the database lock,
     * and a sweep `free` can queue a ref at any moment — so a drain may delete these bytes between
     * steps 2 and 3 (a `free` re-queued the ref after step 1's dequeue). Checked under the same lock the
     * drain holds, the answer cannot change before the row commits; if the bytes are gone the PUT fails
     * and the client retries, and step 3's own dequeue means a later drain spares them. A crash between 2 and 3 leaves an orphan object,
     * as the bytes-first order always has (nothing reclaims it: `BlobStore` is not listable by owner).
     */
    private fun store(
        ownerId: String,
        ref: String,
        ciphertext: ByteArray,
        nowMs: Long,
        mayReplace: ((stored: ByteArray) -> Boolean)?,
        quotaBytes: Long?,
    ): ContentBlobRegistry.PutResult = keyLock(ownerId, ref) {
        if (refused(ownerId, ref, mayReplace)) return@keyLock ContentBlobRegistry.PutResult.REFUSED_IMMUTABLE
        val admitted = db.withConnection { conn ->
            // Reject BEFORE writing anything — an over-quota PUT must leave nothing retrievable.
            // (get() serves bytes straight from the BlobStore, so writing them speculatively would
            // expose an unindexed, uncounted, un-GC'd orphan.)
            if (quotaBytes != null && overQuota(conn, ownerId, ref, ciphertext.size, quotaBytes)) return@withConnection null
            // ⚠ Out of the deletion queue BEFORE the fallible byte write, so a PUT that dies there
            // leaves its ref unqueued, never fresh bytes queued for deletion — and a drain batch that
            // holds the lock now finishes before these bytes exist.
            dequeue(conn, ownerId, ref)
            db.contentByteDeletions.get()
        }
        if (admitted == null) return@keyLock ContentBlobRegistry.PutResult.OVER_QUOTA
        val key = blobKey(ownerId, ref)
        blobs.put(key, ciphertext)
        // ⚠ The commit only DECIDES under the database lock; a refused PUT's bytes are removed after it
        // is released (on S3 a delete is a network round trip). This ref's lock is still held, so no
        // other PUT of it can land in between.
        val outcome = db.withConnection { conn ->
            dequeue(conn, ownerId, ref)
            // An owner erased while these bytes were in flight: closure's prefix delete may already
            // have run, so they could vanish under a committed row. Remove them and fail.
            if (isErased(conn, ownerId)) return@withConnection Commit.ERASED
            // ⚠ Asked only when some deletion ran since step 1: on S3 `exists` is a HEAD, a network round
            // trip under the lock every request takes. An unchanged counter proves no deleter ran.
            if (db.contentByteDeletions.get() != admitted) {
                check(blobs.exists(key)) { "content bytes were reclaimed while their PUT was in flight; retry" }
            }
            // Concurrent PUTs of DIFFERENT refs both passed step 1 against the same total; the one that
            // commits second is refused here, and its bytes (a new ref, so nothing indexed names them)
            // are removed.
            // ⚠⚠ Only a NEW ref may be refused here. An indexed ref's bytes were replaced in step 2, so
            // refusing would leave the index recording the old length for the new bytes — uncounted
            // storage the owner could repeat on every ref. It commits instead, overshooting by at most
            // what concurrent PUTs passed step 1 with (the in-memory backend's posture).
            if (quotaBytes != null && storedLength(conn, ownerId, ref) == null &&
                overQuota(conn, ownerId, ref, ciphertext.size, quotaBytes)
            ) {
                return@withConnection Commit.OVER_QUOTA
            }
            upsertIndex(conn, ownerId, ref, ciphertext.size.toLong(), nowMs)
            Commit.STORED
        }
        when (outcome) {
            Commit.STORED -> ContentBlobRegistry.PutResult.STORED
            Commit.OVER_QUOTA -> {
                blobs.delete(key)
                ContentBlobRegistry.PutResult.OVER_QUOTA
            }
            Commit.ERASED -> {
                blobs.delete(key)
                error("the realm was erased while this PUT was in flight")
            }
        }
    }

    /** What a PUT's commit decided under the database lock; the refused ones clean up after it. */
    private enum class Commit { STORED, OVER_QUOTA, ERASED }

    /**
     * A new ref, or a re-PUT that grows one, is checked on its growth; a re-PUT at no growth is a retry
     * or an in-place re-seal and always lands (see the registry's KDoc).
     */
    private fun overQuota(conn: java.sql.Connection, ownerId: String, ref: String, size: Int, quotaBytes: Long): Boolean {
        val storedLength = storedLength(conn, ownerId, ref)
        if (storedLength != null && size <= storedLength) return false
        val used = sumBytes(conn, ownerId) - (storedLength ?: 0L)
        return used + size > quotaBytes
    }

    private fun isErased(conn: java.sql.Connection, ownerId: String): Boolean =
        conn.prepareStatement("SELECT 1 FROM erased_realm WHERE owner_id = ?").use { ps ->
            ps.setString(1, ownerId)
            ps.executeQuery().use { it.next() }
        }

    override fun bytesUsed(ownerId: String): Long =
        db.withConnection { conn -> sumBytes(conn, ownerId) }

    override fun storedLength(ownerId: String, ref: String): Long? =
        db.withConnection { conn -> storedLength(conn, ownerId, ref) }

    private fun storedLength(conn: java.sql.Connection, ownerId: String, ref: String): Long? =
        conn.prepareStatement("SELECT byte_len FROM content_blob WHERE owner_id = ? AND ref = ?").use { ps ->
            ps.setString(1, ownerId)
            ps.setString(2, ref)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }

    override fun totalBytes(): Long =
        db.withConnection { conn ->
            conn.prepareStatement("SELECT COALESCE(SUM(byte_len), 0) FROM content_blob").use { ps ->
                ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
            }
        }

    override fun blobIndex(ownerId: String): Map<String, ContentBlobRegistry.BlobEntry> =
        db.withConnection { conn ->
            conn.prepareStatement(
                "SELECT ref, byte_len, last_referenced_at FROM content_blob WHERE owner_id = ?",
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.executeQuery().use { rs ->
                    buildMap {
                        while (rs.next()) {
                            put(rs.getString(1), ContentBlobRegistry.BlobEntry(rs.getLong(2), rs.getLong(3)))
                        }
                    }
                }
            }
        }

    override fun lastReferencedAt(ownerId: String, refs: Collection<String>): Map<String, Long> {
        if (ownerId.isBlank() || refs.isEmpty()) return emptyMap()
        // ⚠ Chunked rather than one giant `IN (...)`: SQLite's default parameter ceiling is 999, and
        // a page of content objects can name more refs than that — the same bound
        // `SqliteContentRefStore.referencedRefs` works under.
        return refs.distinct().chunked(500).flatMap { batch ->
            db.withConnection { conn ->
                val placeholders = batch.joinToString(",") { "?" }
                conn.prepareStatement(
                    "SELECT ref, last_referenced_at FROM content_blob " +
                        "WHERE owner_id = ? AND ref IN ($placeholders)",
                ).use { ps ->
                    ps.setString(1, ownerId)
                    batch.forEachIndexed { i, ref -> ps.setString(i + 2, ref) }
                    ps.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getString(1) to rs.getLong(2)) }
                    }
                }
            }
        }.toMap()
    }

    private fun sumBytes(conn: java.sql.Connection, ownerId: String): Long =
        conn.prepareStatement("SELECT COALESCE(SUM(byte_len), 0) FROM content_blob WHERE owner_id = ?").use { ps ->
            ps.setString(1, ownerId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

    /**
     * ⚠⚠ Take [ref] out of the deletion queue (`ContentReclaimJob`). Called under the store lock the
     * drain holds, and **before anything that can fail**: a PUT before its byte write, a GET before its
     * read. ⚠ A GET does this only for an operator row: a freed or erased ref stays queued (T-R-18). A process that dies after this call leaves a ref that is simply not queued any more,
     * the safe direction. One that dies after a byte write but before this call would
     * leave the fresh bytes queued for deletion.
     */
    private fun dequeue(conn: java.sql.Connection, ownerId: String, ref: String) {
        conn.prepareStatement("DELETE FROM content_free_queue WHERE owner_id = ? AND ref = ?").use { ps ->
            ps.setString(1, ownerId)
            ps.setString(2, ref)
            ps.executeUpdate()
        }
    }

    private fun upsertIndex(conn: java.sql.Connection, ownerId: String, ref: String, byteLen: Long, nowMs: Long) {
        // byte_len is content-addressed (ref = sha256 of ciphertext) so a re-PUT carries the same
        // length; refreshing it on conflict is a harmless idempotent write.
        conn.prepareStatement(
            """
            INSERT INTO content_blob(owner_id, ref, last_referenced_at, byte_len) VALUES(?, ?, ?, ?)
            ON CONFLICT(owner_id, ref) DO UPDATE SET
                last_referenced_at = excluded.last_referenced_at,
                byte_len = excluded.byte_len
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, ownerId)
            ps.setString(2, ref)
            ps.setLong(3, nowMs)
            ps.setLong(4, byteLen)
            ps.executeUpdate()
        }
    }

    override fun get(ownerId: String, ref: String, nowMs: Long): ByteArray? {
        // ⚠⚠ A read proves use. So BEFORE reading, and in ONE lock section, it takes the ref out of the
        // deletion queue AND refreshes its timestamp. Two sections, or a refresh only
        // after the read, would leave a gap in which an `enqueue` from a plan taken earlier still sees the
        // old timestamp, re-queues the ref, and a drain deletes bytes this call has just served. Holding
        // the lock across the byte read itself would serialise every download. After this section, any
        // later plan sees the ref as recently touched, and any earlier plan's digest no longer matches.
        val restoreLen = db.withConnection { conn ->
            // ⚠ A queued ref whose index row a drain already dropped (its byte delete failed) has the queue
            // row as its ONLY record, carrying its byte count. Read it before the dequeue,
            // so a read that finds the bytes can restore the index rather than leave them in neither table.
            val (queuedLen, origin) = conn.prepareStatement(
                "SELECT byte_len, origin FROM content_free_queue WHERE owner_id = ? AND ref = ?"
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.setString(2, ref)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) to rs.getString(2) else null to null }
            }
            // ⚠⚠ A read rescues only an OPERATOR candidate: that one was merely undescribed, and a read is the
            // evidence it is live. A FREED ref belongs to content with no edge and no description, so a read
            // is a stale view, and taking it back out of the queue kept bytes the quota had stopped charging
            // (they were held, not charged), as often as the owner liked (threat model T-R-18).
            if (!FreeQueueOrigin.isDecided(origin)) dequeue(conn, ownerId, ref) else return@withConnection null
            val refreshed = conn.prepareStatement(
                "UPDATE content_blob SET last_referenced_at = ? WHERE owner_id = ? AND ref = ?"
            ).use { ps ->
                ps.setLong(1, nowMs)
                ps.setString(2, ownerId)
                ps.setString(3, ref)
                ps.executeUpdate()
            }
            if (refreshed == 0) queuedLen else null
        }
        val bytes = blobs.get(blobKey(ownerId, ref)) ?: return null
        // The bytes survived a failed delete, and nothing else names them now: put the index back.
        if (restoreLen != null) db.withConnection { conn -> upsertIndex(conn, ownerId, ref, restoreLen, nowMs) }
        return bytes
    }

    /**
     * Delete the bytes of a ref whose index row was just dropped — unless a PUT has re-indexed it since.
     *
     * ⚠⚠ For the paths that drop rows under the database lock but delete bytes after releasing it. A
     * PUT of the ref writes its bytes outside that lock and commits a fresh row, and a blind delete
     * after that commit leaves a row with no bytes. Under the ref's own lock no PUT of it is in flight,
     * so "no row now" is final until the delete is done. One request per ref rather than one batch:
     * both callers are rare, and correctness is per ref.
     */
    private fun deleteUnlessReindexed(ownerId: String, ref: String) = keyLock(ownerId, ref) {
        val reindexed = db.withConnection { conn -> storedLength(conn, ownerId, ref) != null }
        if (!reindexed) blobs.delete(blobKey(ownerId, ref))
    }

    override fun gcSweep(nowMs: Long): Int {
        if (contentRetentionWindowMs == Long.MAX_VALUE) return 0
        val threshold = nowMs - contentRetentionWindowMs
        // SELECT + DELETE under one held lock → atomic: put/get can't refresh between them
        // (they need the same lock), so a blob touched after the SELECT predicate is safe.
        val dropped = db.withConnection { conn ->
            val refs = conn.prepareStatement(
                "SELECT owner_id, ref FROM content_blob WHERE last_referenced_at < ?"
            ).use { ps ->
                ps.setLong(1, threshold)
                ps.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) }
                }
            }
            conn.prepareStatement("DELETE FROM content_blob WHERE last_referenced_at < ?").use { ps ->
                ps.setLong(1, threshold)
                ps.executeUpdate()
            }
            refs
        }
        for ((ownerId, ref) in dropped) deleteUnlessReindexed(ownerId, ref)
        return dropped.size
    }

    /**
     * Content-keyspace reclamation (Face A / D4) — see the SPI KDoc for the safety notes. Account
     * closure does not call this directly: `AccountErasure` runs [eraseOwner] inside its row
     * transaction and [eraseOwnerBytes] after it.
     *
     * It is exactly those two phases (F12), so it inherits their crash safety. ⚠⚠ Deleting the index
     * rows and *then* the bytes with no ledger in between would leave, on a throw, bodies nothing
     * would ever name again (`BlobStore` cannot be listed by owner).
     */
    override fun reclaimOwner(ownerId: String): ContentBlobRegistry.ReclaimResult {
        require(ownerId.isNotBlank()) { "reclaimOwner requires a non-blank ownerId." }
        db.inTransaction { eraseOwner(ownerId) }
        return eraseOwnerBytes(ownerId)
    }

    /**
     * Account closure, phase 1 (F12): move every `content_blob` index row of [ownerId] into
     * `content_free_queue` — the durable deletion ledger `ContentReclaimJob` already drains — and drop
     * the index rows. From the commit on, nothing serves or counts these blobs.
     *
     * ⚠⚠ The ledger is what makes closure crash-safe: deleting the index and *then* the bytes would
     * leave, on a throw between them, bytes nothing names, for ever. Here a throw in
     * [eraseOwnerBytes] leaves queue rows, and the next closure post finishes them.
     * `byte_len` is copied (as the reclaim job does) so the drain can still say what it freed.
     */
    override fun eraseOwner(ownerId: String): Int {
        org.tenshu.sync.relay.mailbox.requireErasableOwner(ownerId)
        return db.withConnection { conn ->
            conn.prepareStatement(
                """
                INSERT OR IGNORE INTO content_free_queue(owner_id, ref, enqueued_at, byte_len, origin)
                SELECT owner_id, ref, ?, byte_len, '${FreeQueueOrigin.ERASURE}' FROM content_blob WHERE owner_id = ?
                """.trimIndent(),
            ).use { ps ->
                ps.setLong(1, System.currentTimeMillis())
                ps.setString(2, ownerId)
                ps.executeUpdate()
            }
            conn.prepareStatement("DELETE FROM content_blob WHERE owner_id = ?").use { ps ->
                ps.setString(1, ownerId)
                ps.executeUpdate()
            }
        }
    }

    /**
     * Account closure, phase 2 (F12): delete the bytes of every queued ref of [ownerId], then its queue
     * row, in batches.
     *
     * ⚠⚠ Each batch holds the store lock across its byte delete, exactly as `ContentReclaimJob.drain`
     * does: a PUT dequeues its ref and confirms its bytes exist under the same lock before it commits,
     * so a PUT either commits before the batch — its ref leaves the queue and is spared — or after it,
     * onto a clean slate, or fails and is retried. A batch is one S3 `DeleteObjects` call.
     *
     * ⚠ A key the backend will not delete is stepped over and keeps its queue row: everything else goes, and the call
     * throws at the end, so the next closure post (or the sweep's drain) tries it again.
     *
     * ⚠ Also drains refs a sweep free or an operator enqueue had already queued for this owner: they were
     * committed to deletion anyway, and the owner is going.
     */
    override fun eraseOwnerBytes(ownerId: String): ContentBlobRegistry.ReclaimResult {
        org.tenshu.sync.relay.mailbox.requireErasableOwner(ownerId)
        var dropped = 0
        var freed = 0L
        val stuck = linkedSetOf<String>()
        var after = ""
        while (true) {
            val progressed = db.withConnection { conn ->
                val batch = conn.prepareStatement(
                    "SELECT ref, byte_len FROM content_free_queue WHERE owner_id = ? AND ref > ? ORDER BY ref LIMIT ?",
                ).use { ps ->
                    ps.setString(1, ownerId)
                    ps.setString(2, after)
                    ps.setInt(3, ERASE_BATCH)
                    ps.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1), rs.getLong(2)) } }
                }
                if (batch.isEmpty()) return@withConnection false
                // Bytes first: a throw here leaves the queue rows, which are the only record of the bytes.
                db.contentByteDeletions.incrementAndGet()
                val kept = blobs.deleteAllReturningKept(batch.keys.map { ref -> blobKey(ownerId, ref) })
                val gone = batch.filterKeys { ref -> blobKey(ownerId, ref) !in kept }
                stuck += kept
                after = batch.keys.last()
                conn.prepareStatement("DELETE FROM content_free_queue WHERE owner_id = ? AND ref = ?").use { ps ->
                    for (ref in gone.keys) {
                        ps.setString(1, ownerId)
                        ps.setString(2, ref)
                        ps.executeUpdate()
                    }
                }
                dropped += gone.size
                freed += gone.values.sum()
                true
            }
            if (!progressed) break
        }
        // Objects no row names (a crash between a PUT's byte write and its commit). ⚠⚠ Once, after the
        // ledger is empty, and outside the lock: it lists the owner's whole key space (on the file store,
        // every owner's), so inside the batch loop it held the lock every request needs for as long as
        // that listing took — once per batch.
        db.contentByteDeletions.incrementAndGet()
        try {
            blobs.deleteByPrefix("$ownerId/")
        } catch (e: BlobsNotDeletedException) {
            stuck += e.keys
        }
        if (stuck.isNotEmpty()) {
            throw BlobsNotDeletedException(stuck, "${stuck.size} of an erased owner's objects were not deleted ($dropped were)")
        }
        return ContentBlobRegistry.ReclaimResult(blobsDropped = dropped, bytesFreed = freed)
    }

    override fun dropRefs(
        ownerId: String,
        refs: Collection<String>,
    ): ContentBlobRegistry.ReclaimResult {
        require(ownerId.isNotBlank()) { "dropRefs requires a non-blank ownerId." }
        if (refs.isEmpty()) return ContentBlobRegistry.ReclaimResult.NOTHING
        // Distinct so a caller repeating a ref cannot double-count what it freed.
        val wanted = refs.toSet()
        val (dropped, bytes) = db.withConnection { conn ->
            var freed = 0L
            val gone = mutableListOf<String>()
            // ⚠ Sized per ref rather than by one SUM over the owner: the owner may be uploading
            // concurrently, so a before/after difference would attribute someone else's writes to
            // this reclamation. Measured inside the same held connection as the delete.
            conn.prepareStatement(
                "SELECT byte_len FROM content_blob WHERE owner_id = ? AND ref = ?"
            ).use { ps ->
                for (ref in wanted) {
                    ps.setString(1, ownerId)
                    ps.setString(2, ref)
                    ps.executeQuery().use { rs -> if (rs.next()) { gone += ref; freed += rs.getLong(1) } }
                }
            }
            conn.prepareStatement("DELETE FROM content_blob WHERE owner_id = ? AND ref = ?").use { ps ->
                for (ref in wanted) {
                    ps.setString(1, ownerId)
                    ps.setString(2, ref)
                    ps.executeUpdate()
                }
            }
            gone to freed
        }
        for (ref in dropped) deleteUnlessReindexed(ownerId, ref)
        return ContentBlobRegistry.ReclaimResult(blobsDropped = dropped.size, bytesFreed = bytes)
    }

    override fun blobCount(ownerId: String): Int =
        db.withConnection { conn ->
            conn.prepareStatement("SELECT COUNT(*) FROM content_blob WHERE owner_id = ?").use { ps ->
                ps.setString(1, ownerId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
        }

    private companion object {
        /**
         * Refs per held lock in [eraseOwnerBytes]. S3's `DeleteObjects` ceiling, so one batch is one
         * request; a PUT waits at most that long.
         */
        const val ERASE_BATCH = 1_000

        /** [keyLock] stripes: collisions only serialise two unrelated PUTs, never deadlock. */
        const val KEY_LOCK_STRIPES = 256
    }
}
