package org.tenshu.sync.relay.storage

import org.tenshu.identity.Device
import org.tenshu.sync.DeleteBlock
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.relay.EnvelopeOnlySyncBlock
import org.tenshu.sync.relay.MailboxStore
import org.tenshu.sync.relay.RelayConfig
import org.tenshu.sync.relay.SyncMailbox
import org.tenshu.sync.relay.mailbox.OwnerLogStore
import org.tenshu.sync.relay.mailbox.requireErasableOwner
import org.tenshu.core.common.SYNC_CHANGES_PAGE_LIMIT
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable [MailboxStore] backed by [RelayDatabase] (SQLite) — Phase 2b-ii. The ordered
 * sync-block log and tombstone log persist; the **ephemeral** pairing handshake state and
 * the retention-override admin seam stay in-memory (consistent with the in-memory backend).
 *
 * Cursor: a single shared `relay_seq` counter assigns each block/tombstone its arrival seq,
 * matching the in-memory `AtomicLong` — but it **continues across restart** (it must: the
 * blocks it numbered also persist, so resetting would collide seqs / strand client cursors).
 *
 * Body-drop GC: the SQL backend rewrites the stored envelope as an [EnvelopeOnlySyncBlock] (the
 * ciphertext is gone from the row) and marks it [BODY_SCRUBBED]; on read it re-wraps the parsed
 * block with the same wrapper — identical observable behaviour (`getChanges` returns an
 * empty-payload envelope marker). ⚠⚠ A flag alone is not a deletion: until 2026-12 a drop only set
 * `body_dropped = 1` and kept the whole encrypted block in the row, in the file and in every backup
 * (threat model T-R-17). [scrubLegacyDroppedBodies] rewrites those rows once at startup, and
 * `secure_delete` ([RelayDatabase]) zeroes the pages a rewrite frees.
 *
 * The relay never decrypts — envelopes are stored as serialized ciphertext (House Rule #1).
 */
class SqliteSyncMailbox(
    private val db: RelayDatabase,
    private val codec: RelayBinaryCodec,
) : MailboxStore, OwnerLogStore {

    init {
        scrubLegacyDroppedBodies()
    }

    // Ephemeral / admin-seam state — in-memory, like the in-memory backend.
    private val pairingRequests = org.tenshu.sync.relay.PairingRequestInbox()
    private val pairingResponses = org.tenshu.sync.relay.PairingResponseInbox()
    private val retentionWindowOverridesMs = ConcurrentHashMap<String, Long>()

    private fun nextSeq(conn: java.sql.Connection): Long {
        conn.createStatement().use { it.executeUpdate("UPDATE relay_seq SET value = value + 1") }
        return conn.prepareStatement("SELECT value FROM relay_seq WHERE id = 0").use { ps ->
            ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    // --- Sync-block log ---

    override fun pushBlock(ownerId: String, block: SyncBlock) {
        val envelope = codec.serialize(block)
        db.withConnection { conn ->
            val seq = nextSeq(conn)
            conn.prepareStatement(
                """
                INSERT INTO sync_block(seq, owner_id, block_id, target_entity_id_hash, hlc_physical, envelope, body_dropped)
                VALUES(?, ?, ?, ?, ?, ?, 0)
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, seq)
                ps.setString(2, ownerId)
                ps.setString(3, block.blockId.get())
                ps.setString(4, block.targetEntityIdHash?.get())
                ps.setLong(5, block.hlc.physicalTime.get())
                ps.setBytes(6, envelope)
                ps.executeUpdate()
            }
        }
    }

    override fun getChanges(ownerId: String, sinceTimestamp: Long, limit: Int): SyncMailbox.ChangesResult =
        db.withConnection { conn ->
            var maxSeq = sinceTimestamp
            // ⚠ The LIMIT is load-bearing, not an optimisation: without it this query
            // materialises the owner's entire history into one heap-resident list, which is
            // exactly how a from-zero cursor OOM'd the relay (see SYNC_CHANGES_PAGE_LIMIT).
            // `ORDER BY seq` makes the truncation a prefix, so `maxSeq` below is the page end
            // and a caller advancing to it has missed nothing.
            val blocks = conn.prepareStatement(
                "SELECT seq, envelope, body_dropped FROM sync_block WHERE owner_id = ? AND seq > ? ORDER BY seq LIMIT ?"
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.setLong(2, sinceTimestamp)
                ps.setInt(3, limit)
                ps.executeQuery().use { rs ->
                    rs.readBudgeted(limit) { r ->
                        val envelope = r.getBytes(2)
                        Sized(Triple(r.getLong(1), envelope, r.getInt(3) != 0), envelope.size)
                    }.rows
                }
            }.map { (seq, envelope, dropped) ->
                maxSeq = maxOf(maxSeq, seq)
                readBlock(envelope, dropped)
            }
            SyncMailbox.ChangesResult(blocks, maxSeq)
        }

    /**
     * Every block of the entity, oldest first — ⚠⚠ never a truncated subset. Older blocks are NOT
     * superseded by newer ones: property-level updates each carry their own property, and a file's
     * content manifest is found only through this call, so a silent cut makes a file unreadable.
     * The memory bound is a refusal instead: past [ENTITY_FETCH_BYTES] of stored envelopes the read
     * stops and throws [EntityHistoryTooLargeException], which the route answers with an error the
     * client sees, rather than materialising every version of an entity at once.
     */
    override fun fetchEntityBlocks(ownerId: String, entityIdHash: String): List<SyncBlock> =
        db.withConnection { conn ->
            conn.prepareStatement(
                "SELECT envelope, body_dropped FROM sync_block WHERE owner_id = ? AND target_entity_id_hash = ? " +
                    "ORDER BY seq"
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.setString(2, entityIdHash)
                ps.executeQuery().use { rs ->
                    var bytes = 0L
                    buildList {
                        while (rs.next()) {
                            val envelope = rs.getBytes(1)
                            bytes += envelope.size
                            if (bytes > ENTITY_FETCH_BYTES) throw EntityHistoryTooLargeException()
                            add(envelope to (rs.getInt(2) != 0))
                        }
                    }
                }
            }.map { (envelope, dropped) -> readBlock(envelope, dropped) }
        }

    /** Parse a stored envelope; re-wrap as envelope-only if its body was GC'd. */
    private fun readBlock(envelope: ByteArray, bodyDropped: Boolean): SyncBlock {
        val block = codec.parse<SyncBlock>(envelope)
        return if (bodyDropped) EnvelopeOnlySyncBlock(block) else block
    }

    // --- Tombstone log ---

    override fun pushTombstone(ownerId: String, block: DeleteBlock): Long {
        val envelope = codec.serialize(block)
        return db.withConnection { conn ->
            val seq = nextSeq(conn)
            conn.prepareStatement(
                """
                INSERT INTO delete_block(seq, owner_id, block_id, target_entity_id_hash, target_entity_type, hlc_physical, envelope)
                VALUES(?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { ps ->
                ps.setLong(1, seq)
                ps.setString(2, ownerId)
                ps.setString(3, block.blockId.get())
                ps.setString(4, block.targetEntityIdHash.get())
                ps.setString(5, block.targetEntityType.get())
                ps.setLong(6, block.hlc.physicalTime.get())
                ps.setBytes(7, envelope)
                ps.executeUpdate()
            }
            seq
        }
    }

    override fun getTombstones(ownerId: String, sinceTimestamp: Long, limit: Int): SyncMailbox.TombstonesResult =
        db.withConnection { conn ->
            var maxSeq = sinceTimestamp
            val tombstones = conn.prepareStatement(
                "SELECT seq, envelope FROM delete_block WHERE owner_id = ? AND seq > ? ORDER BY seq LIMIT ?"
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.setLong(2, sinceTimestamp)
                ps.setInt(3, limit)
                ps.executeQuery().use { rs ->
                    rs.readBudgeted(limit) { r ->
                        val envelope = r.getBytes(2)
                        Sized(r.getLong(1) to envelope, envelope.size)
                    }.rows
                }
            }.map { (seq, envelope) ->
                maxSeq = maxOf(maxSeq, seq)
                codec.parse<DeleteBlock>(envelope)
            }
            SyncMailbox.TombstonesResult(tombstones, maxSeq)
        }

    /**
     * The merged prefix, as one `UNION ALL … ORDER BY seq` — the SQL statement of the same
     * property the in-memory backend gets by merging two lists: ONE page cut across both
     * kinds, so a single cursor covers both.
     *
     * ⚠ Fetches `limit + 1` rows and keeps `limit`. The extra row IS the `hasMore` answer,
     * exactly and in one round trip — no second COUNT, and none of the guesswork of inferring
     * truncation from `rows.size == limit`, which cannot tell a full page from a full *final*
     * page.
     */
    override fun getSyncLog(
        ownerId: String,
        sinceTimestamp: Long,
        limit: Int
    ): SyncMailbox.SyncLogResult =
        db.withConnection { conn ->
            // kind 0 = sync block, 1 = tombstone. `body_dropped` is meaningless for a
            // tombstone row, so the branch selects a literal 0 to keep the column counts
            // union-compatible.
            val rows = conn.prepareStatement(
                """
                SELECT seq, envelope, body_dropped, 0 AS kind
                  FROM sync_block WHERE owner_id = ? AND seq > ?
                UNION ALL
                SELECT seq, envelope, 0 AS body_dropped, 1 AS kind
                  FROM delete_block WHERE owner_id = ? AND seq > ?
                ORDER BY seq
                LIMIT ?
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.setLong(2, sinceTimestamp)
                ps.setString(3, ownerId)
                ps.setLong(4, sinceTimestamp)
                ps.setInt(5, limit + 1)
                ps.executeQuery().use { rs -> rs.readBudgeted(limit, ::readLogRow) }
            }

            val hasMore = rows.hasMore
            val page = rows.rows
            val nextCursor = page.lastOrNull()?.seq ?: sinceTimestamp

            SyncMailbox.SyncLogResult(
                blocks = page.filter { !it.isTombstone }.map { readBlock(it.envelope, it.bodyDropped) },
                tombstones = page.filter { it.isTombstone }.map { codec.parse<DeleteBlock>(it.envelope) },
                nextCursor = nextCursor,
                hasMore = hasMore
            )
        }

    /**
     * The backward page — same `UNION ALL` as [getSyncLog], `ORDER BY seq DESC`, and the same
     * `limit + 1` trick for an exact `hasMore` in one round trip.
     */
    override fun getSyncLogBefore(
        ownerId: String,
        beforeSeq: Long,
        limit: Int
    ): SyncMailbox.SyncLogResult =
        db.withConnection { conn ->
            val rows = conn.prepareStatement(
                """
                SELECT seq, envelope, body_dropped, 0 AS kind
                  FROM sync_block WHERE owner_id = ? AND seq < ?
                UNION ALL
                SELECT seq, envelope, 0 AS body_dropped, 1 AS kind
                  FROM delete_block WHERE owner_id = ? AND seq < ?
                ORDER BY seq DESC
                LIMIT ?
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.setLong(2, beforeSeq)
                ps.setString(3, ownerId)
                ps.setLong(4, beforeSeq)
                ps.setInt(5, limit + 1)
                ps.executeQuery().use { rs -> rs.readBudgeted(limit, ::readLogRow) }
            }

            val hasMore = rows.hasMore
            // Descending from the query; keep the page's own ascending order for the caller.
            val page = rows.rows.sortedBy { it.seq }
            val floor = page.firstOrNull()?.seq ?: beforeSeq

            SyncMailbox.SyncLogResult(
                blocks = page.filter { !it.isTombstone }.map { readBlock(it.envelope, it.bodyDropped) },
                tombstones = page.filter { it.isTombstone }.map { codec.parse<DeleteBlock>(it.envelope) },
                nextCursor = floor,
                hasMore = hasMore
            )
        }

    /** One row of the merged `getSyncLog` query, before it is split back out by kind. */
    private data class LogRow(
        val seq: Long,
        val envelope: ByteArray,
        val bodyDropped: Boolean,
        val isTombstone: Boolean,
    )

    private fun readLogRow(rs: java.sql.ResultSet): Sized<LogRow> {
        val envelope = rs.getBytes(2)
        return Sized(
            LogRow(seq = rs.getLong(1), envelope = envelope, bodyDropped = rs.getInt(3) != 0, isTombstone = rs.getInt(4) == 1),
            envelope.size,
        )
    }

    private class Sized<T>(val value: T, val bytes: Int)

    private class Budgeted<T>(val rows: List<T>, val hasMore: Boolean)

    /**
     * Step this result set into at most [limit] rows **and** at most [SYNC_LOG_PAGE_BYTES] of stored
     * envelopes, stopping at whichever comes first. The first row is always taken, however large,
     * so a page always makes progress. `hasMore` is whether a further row exists — exact for both
     * cuts, because it steps the cursor once more instead of inferring from a count.
     *
     * ⚠⚠ The row cap alone was not a memory bound: a block or tombstone may be up to 64 MiB
     * (`RequestBodyLimits.BLOCK_BYTES`), so 500 rows could be 32 GiB, read under the global lock and
     * then copied again to serialize — one pull from cursor 0 of a realm holding a few dozen large
     * blocks ran the relay out of memory for every tenant. Stepping stops reading, so rows past the
     * budget are never loaded at all.
     */
    private inline fun <T> java.sql.ResultSet.readBudgeted(limit: Int, read: (java.sql.ResultSet) -> Sized<T>): Budgeted<T> {
        val rows = ArrayList<T>()
        var bytes = 0L
        while (rows.size < limit && (rows.isEmpty() || bytes < SYNC_LOG_PAGE_BYTES)) {
            if (!next()) return Budgeted(rows, hasMore = false)
            val row = read(this)
            rows += row.value
            bytes += row.bytes
        }
        return Budgeted(rows, hasMore = next())
    }

    override fun tombstoneIndex(ownerId: String): Map<String, DeleteBlock> =
        db.withConnection { conn ->
            // Highest-HLC tombstone per target (recreate semantics). Keep the winning
            // envelope bytes per hash, then parse only the winners.
            val winners = HashMap<String, Pair<Long, ByteArray>>()
            conn.prepareStatement(
                "SELECT target_entity_id_hash, hlc_physical, envelope FROM delete_block WHERE owner_id = ?"
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val hash = rs.getString(1)
                        val hlc = rs.getLong(2)
                        val existing = winners[hash]
                        if (existing == null || hlc > existing.first) winners[hash] = hlc to rs.getBytes(3)
                    }
                }
            }
            winners.mapValues { (_, v) -> codec.parse<DeleteBlock>(v.second) }
        }

    override fun tombstoneOwnerIds(): Set<String> =
        db.withConnection { conn ->
            conn.prepareStatement("SELECT DISTINCT owner_id FROM delete_block").use { ps ->
                ps.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
            }
        }

    override fun deviceTombstoneCount(ownerId: String): Long =
        db.withConnection { conn ->
            conn.prepareStatement(
                "SELECT COUNT(*) FROM delete_block WHERE owner_id = ? AND target_entity_type = ?"
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.setString(2, Device.ID)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
            }
        }

    // --- GC body-drop bookkeeping ---

    override fun setRetentionWindowMs(ownerId: String, retentionMs: Long) {
        retentionWindowOverridesMs[ownerId] = retentionMs
    }

    override fun retentionWindowMs(ownerId: String): Long =
        retentionWindowOverridesMs[ownerId] ?: RelayConfig.DEFAULT_RETENTION_WINDOW_MS

    override fun droppedBlockIds(ownerId: String): Set<String> =
        db.withConnection { conn ->
            conn.prepareStatement(
                "SELECT block_id FROM sync_block WHERE owner_id = ? AND body_dropped <> $BODY_KEPT"
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
            }
        }

    override fun dropBodiesFor(ownerId: String, targetEntityIdHash: String, tombstoneHlcPhysical: Long): Int =
        db.inTransaction { conn ->
            // `body_dropped <> 0` is both the freed-bytes marker and the idempotence guard. The seqs
            // first, then one envelope at a time, so an entity with a long history is never all in memory.
            val seqs = conn.prepareStatement(
                """
                SELECT seq FROM sync_block
                WHERE owner_id = ? AND target_entity_id_hash = ? AND hlc_physical < ? AND body_dropped = $BODY_KEPT
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.setString(2, targetEntityIdHash)
                ps.setLong(3, tombstoneHlcPhysical)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
            }
            seqs.count { scrub(conn, it) }
        }

    /**
     * Rewrite the row at [seq] without its ciphertext. ⚠⚠ The deletion itself, not bookkeeping. False, and
     * the row untouched, when its envelope does not parse: one corrupt row must neither stop the relay
     * starting nor roll back the rest of a drop (it already fails that owner's reads, as before).
     */
    private fun scrub(conn: java.sql.Connection, seq: Long): Boolean {
        val envelope = conn.prepareStatement("SELECT envelope FROM sync_block WHERE seq = ?").use { ps ->
            ps.setLong(1, seq)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) else return false }
        }
        val scrubbed = try {
            codec.serialize(EnvelopeOnlySyncBlock(codec.parse<SyncBlock>(envelope)))
        } catch (e: Exception) {
            System.err.println("sync_block seq=$seq: envelope does not parse, body not scrubbed (${e::class.simpleName})")
            return false
        }
        conn.prepareStatement("UPDATE sync_block SET envelope = ?, body_dropped = $BODY_SCRUBBED WHERE seq = ?").use { ps ->
            ps.setBytes(1, scrubbed)
            ps.setLong(2, seq)
            ps.executeUpdate()
        }
        return true
    }

    /**
     * Rows dropped before drops rewrote the envelope ([BODY_DROPPED_LEGACY]) still hold their ciphertext.
     * Rewritten in batches, one transaction each, so a large backlog never holds the lock for long.
     * Idempotent: a later start finds none (the partial index makes that a lookup, not a scan).
     */
    internal fun scrubLegacyDroppedBodies(batch: Int = 500): Int {
        var total = 0
        var after = Long.MIN_VALUE // a cursor, so a row that will not parse is passed, not re-read for ever
        while (true) {
            val seqs = db.inTransaction { conn ->
                val seqs = conn.prepareStatement(
                    "SELECT seq FROM sync_block WHERE body_dropped = $BODY_DROPPED_LEGACY AND seq > ? ORDER BY seq LIMIT ?",
                ).use { ps ->
                    ps.setLong(1, after)
                    ps.setInt(2, batch)
                    ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }
                }
                total += seqs.count { scrub(conn, it) }
                seqs
            }
            if (seqs.size < batch) return total
            after = seqs.last()
        }
    }

    // --- Ephemeral pairing handshake state (in-memory) ---

    override fun addPairingRequest(ownerId: String, request: SyncMailbox.PairingRequestData) {
        pairingRequests.add(ownerId, request)
    }

    override fun getPairingRequests(ownerId: String): List<SyncMailbox.PairingRequestData> =
        pairingRequests.get(ownerId)

    override fun removePairingRequest(ownerId: String, pairingSecretHash: String) {
        pairingRequests.remove(ownerId, pairingSecretHash)
    }

    // F7: keyed by the joiner's pairingSecretHash; TTL + consumed marker in PairingResponseInbox.
    override fun addPairingResponse(
        pairingSecretHash: String,
        encryptedKey: ByteArray,
        registration: org.tenshu.sync.relay.PairingResponseInbox.PendingRegistration?,
    ) = pairingResponses.post(pairingSecretHash, encryptedKey, registration)

    override fun getPairingResponse(pairingSecretHash: String): org.tenshu.sync.relay.PairingResponseInbox.Delivery? =
        pairingResponses.peek(pairingSecretHash)

    override fun pendingPairingRegistrations(ownerId: String, deviceId: String) =
        pairingResponses.pendingRegistrations(ownerId, deviceId)

    override fun ackPairingResponse(pairingSecretHash: String) {
        pairingResponses.ack(pairingSecretHash)
    }

    override fun isPairingResponseConsumed(pairingSecretHash: String): Boolean =
        pairingResponses.isConsumed(pairingSecretHash)

    /**
     * Account closure (F12): the in-memory per-owner state, with the owner's queued pairing responses (attributed by
     * their registration) — see [MailboxStore]. ⚠ The log itself goes in [eraseOwnerLog].
     */
    override fun eraseOwner(ownerId: String): Int {
        requireErasableOwner(ownerId)
        retentionWindowOverridesMs.remove(ownerId)
        return pairingRequests.eraseOwner(ownerId) + pairingResponses.eraseOwner(ownerId)
    }

    override fun eraseOwnerLog(ownerId: String): Int {
        requireErasableOwner(ownerId)
        return eraseInBatches("sync_block", ownerId) + eraseInBatches("delete_block", ownerId)
    }

    /** ⚠ [table] is a constant at both call sites. The lock is free between batches, so requests are answered meanwhile. */
    private fun eraseInBatches(table: String, ownerId: String): Int {
        var erased = 0
        while (true) {
            val rows = db.inTransaction { conn ->
                val through = conn.prepareStatement(
                    "SELECT seq, length(envelope) FROM $table WHERE owner_id = ? ORDER BY seq LIMIT $ERASE_LOG_BATCH_ROWS",
                ).use { ps ->
                    ps.setString(1, ownerId)
                    ps.executeQuery().use { rs ->
                        var last: Long? = null
                        var bytes = 0L
                        while (bytes < ERASE_LOG_BATCH_BYTES && rs.next()) {
                            last = rs.getLong(1)
                            bytes += rs.getLong(2)
                        }
                        last
                    }
                } ?: return@inTransaction 0
                conn.prepareStatement("DELETE FROM $table WHERE owner_id = ? AND seq <= ?").use { ps ->
                    ps.setString(1, ownerId)
                    ps.setLong(2, through)
                    ps.executeUpdate()
                }
            }
            if (rows == 0) return erased
            erased += rows
        }
    }
}

/**
 * Most stored-envelope bytes one log page (or one entity fetch) reads, in the durable backend.
 * Relay-local, not wire: the merged log reports a cut through `hasMore`, and the legacy
 * `/sync/tombstones` reader only resumes from its cursor on the next pull. Ordinary pages are a few
 * hundred KiB; this binds only a realm holding unusually large blocks.
 */
internal const val SYNC_LOG_PAGE_BYTES: Long = 32L * 1024 * 1024

/**
 * The most stored envelope bytes one `fetch-entity-blocks` answer may hold. Two of the largest
 * pushable blocks (64 MiB each, `RequestBodyLimits`) — an entity past it is refused, never cut.
 */
internal const val ENTITY_FETCH_BYTES: Long = 128L * 1024 * 1024

/** The stored-envelope bytes, and the rows, one transaction of an owner's log erasure takes; the WAL grows by about as much. */
internal const val ERASE_LOG_BATCH_BYTES: Long = 8L * 1024 * 1024
private const val ERASE_LOG_BATCH_ROWS: Int = 1_000

/** An entity's stored history is larger than [ENTITY_FETCH_BYTES]; answered as an error, never truncated. */
class EntityHistoryTooLargeException : RuntimeException("entity history exceeds the relay's fetch ceiling")

/** `sync_block.body_dropped`: the row holds its ciphertext. */
internal const val BODY_KEPT = 0

/** Dropped by a relay from before 2026-12: flagged only, ⚠⚠ the ciphertext is still in the row. */
internal const val BODY_DROPPED_LEGACY = 1

/** Dropped, and the envelope rewritten without its ciphertext. */
internal const val BODY_SCRUBBED = 2
