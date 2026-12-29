package org.tenshu.mail.server.storage

import org.tenshu.mail.server.inbox.InboxStore
import org.tenshu.mail.server.inbox.MailInboxLimits

/**
 * Durable [InboxStore] over [MailDatabase] (SQLite, `synchronous=FULL`).
 *
 * ⚠⚠ [commit] is one transaction: the header row and the chunks' move from the stage to the
 * message are committed together, or neither is. The edge answers `250` only after it returns, so
 * a power loss after that cannot lose a chunk of a message the sender was told is delivered.
 */
class SqliteInboxStore(private val db: MailDatabase) : InboxStore {

    override fun stageChunk(inboxId: String, stageId: String, index: Int, bytes: ByteArray, nowMs: Long, limits: MailInboxLimits): InboxStore.StageResult =
        db.withConnection { conn ->
            val queued = conn.prepareStatement("SELECT COUNT(*) FROM inbox_message WHERE inbox_id = ? AND expires_at > ?").use { ps ->
                ps.setString(1, inboxId)
                ps.setLong(2, nowMs)
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
            if (queued >= limits.maxMessagesPerInbox) return@withConnection InboxStore.StageResult.Full
            val held = conn.prepareStatement(
                "SELECT COALESCE(SUM(byte_count), 0) FROM inbox_chunk WHERE inbox_id = ? AND seq IS NULL AND NOT (stage_id = ? AND idx = ?)",
            ).use { ps ->
                ps.setString(1, inboxId)
                ps.setString(2, stageId)
                ps.setInt(3, index)
                ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
            if (held + bytes.size > limits.maxStagedBytesPerInbox) return@withConnection InboxStore.StageResult.Full
            if (conn.queuedBytes(inboxId, nowMs) + conn.stagedBytes(inboxId, stageId, exceptIndex = index) + bytes.size > limits.maxBytesPerInbox) {
                return@withConnection InboxStore.StageResult.Full
            }
            conn.autoCommit = false
            try {
                // A chunk sent again replaces the staged one; one that is part of a message already stays as it is.
                conn.prepareStatement("DELETE FROM inbox_chunk WHERE inbox_id = ? AND stage_id = ? AND idx = ? AND seq IS NULL").use { ps ->
                    ps.setString(1, inboxId)
                    ps.setString(2, stageId)
                    ps.setInt(3, index)
                    ps.executeUpdate()
                }
                val committed = conn.prepareStatement("SELECT 1 FROM inbox_chunk WHERE inbox_id = ? AND stage_id = ? AND idx = ?").use { ps ->
                    ps.setString(1, inboxId)
                    ps.setString(2, stageId)
                    ps.setInt(3, index)
                    ps.executeQuery().use { rs -> rs.next() }
                }
                if (!committed) insertStaged(conn, inboxId, stageId, index, bytes, nowMs)
                conn.commit()
            } catch (t: Throwable) {
                conn.abandon(t)
                throw t
            } finally {
                conn.autoCommit = true
            }
            InboxStore.StageResult.Staged
        }

    /** Chunk bytes of the messages [inboxId] holds and nobody acked. */
    private fun java.sql.Connection.queuedBytes(inboxId: String, nowMs: Long): Long = prepareStatement(
        """
        SELECT COALESCE(SUM(c.byte_count), 0) FROM inbox_message m JOIN inbox_chunk c ON c.seq = m.seq
        WHERE m.inbox_id = ? AND m.expires_at > ?
        """.trimIndent()
    ).use { ps ->
        ps.setString(1, inboxId)
        ps.setLong(2, nowMs)
        ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
    }

    private fun java.sql.Connection.stagedBytes(inboxId: String, stageId: String, exceptIndex: Int = -1): Long = prepareStatement(
        "SELECT COALESCE(SUM(byte_count), 0) FROM inbox_chunk WHERE inbox_id = ? AND stage_id = ? AND seq IS NULL AND idx <> ?",
    ).use { ps ->
        ps.setString(1, inboxId)
        ps.setString(2, stageId)
        ps.setInt(3, exceptIndex)
        ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
    }

    private fun insertStaged(conn: java.sql.Connection, inboxId: String, stageId: String, index: Int, bytes: ByteArray, nowMs: Long) {
        val blobId = conn.prepareStatement("INSERT INTO inbox_blob(bytes) VALUES(?)", java.sql.Statement.RETURN_GENERATED_KEYS).use { ps ->
            ps.setBytes(1, bytes)
            ps.executeUpdate()
            ps.generatedKeys.use { rs -> rs.next(); rs.getLong(1) }
        }
        conn.prepareStatement(
            "INSERT INTO inbox_chunk(inbox_id, stage_id, idx, seq, blob_id, byte_count, created_at) VALUES(?, ?, ?, NULL, ?, ?, ?)",
        ).use { ps ->
            ps.setString(1, inboxId)
            ps.setString(2, stageId)
            ps.setInt(3, index)
            ps.setLong(4, blobId)
            ps.setInt(5, bytes.size)
            ps.setLong(6, nowMs)
            ps.executeUpdate()
        }
    }

    override fun commit(
        inboxId: String,
        stageId: String,
        header: ByteArray,
        chunkCount: Int,
        nowMs: Long,
        expiresAtMs: Long,
        limits: MailInboxLimits,
    ): InboxStore.CommitResult = db.withConnection { conn ->
        conn.autoCommit = false
        try {
            val staged = conn.prepareStatement(
                "SELECT idx FROM inbox_chunk WHERE inbox_id = ? AND stage_id = ? AND seq IS NULL",
            ).use { ps ->
                ps.setString(1, inboxId)
                ps.setString(2, stageId)
                ps.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getInt(1)) } }
            }
            if (staged != (0 until chunkCount).toSet()) {
                conn.rollback()
                return@withConnection InboxStore.CommitResult.ChunksMissing
            }
            val queued = conn.prepareStatement("SELECT COUNT(*) FROM inbox_message WHERE inbox_id = ? AND expires_at > ?").use { ps ->
                ps.setString(1, inboxId)
                ps.setLong(2, nowMs)
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
            if (queued >= limits.maxMessagesPerInbox ||
                conn.queuedBytes(inboxId, nowMs) + conn.stagedBytes(inboxId, stageId) > limits.maxBytesPerInbox
            ) {
                conn.rollback()
                return@withConnection InboxStore.CommitResult.InboxFull
            }
            val seq = conn.prepareStatement(
                "INSERT INTO inbox_message(inbox_id, header, chunk_count, created_at, expires_at) VALUES(?, ?, ?, ?, ?)",
                java.sql.Statement.RETURN_GENERATED_KEYS,
            ).use { ps ->
                ps.setString(1, inboxId)
                ps.setBytes(2, header)
                ps.setInt(3, chunkCount)
                ps.setLong(4, nowMs)
                ps.setLong(5, expiresAtMs)
                ps.executeUpdate()
                ps.generatedKeys.use { rs -> rs.next(); rs.getLong(1) }
            }
            conn.prepareStatement("UPDATE inbox_chunk SET seq = ? WHERE inbox_id = ? AND stage_id = ? AND seq IS NULL").use { ps ->
                ps.setLong(1, seq)
                ps.setString(2, inboxId)
                ps.setString(3, stageId)
                ps.executeUpdate()
            }
            conn.commit()
            InboxStore.CommitResult.Stored(seq)
        } catch (t: Throwable) {
            conn.abandon(t)
            throw t
        } finally {
            conn.autoCommit = true
        }
    }

    override fun commitBatch(
        items: List<InboxStore.BatchItem>,
        nowMs: Long,
        expiresAtMs: Long,
        limits: MailInboxLimits,
        stillRouted: () -> Boolean,
    ): InboxStore.BatchResult = db.withConnection { conn ->
        conn.autoCommit = false
        try {
            for (item in items) {
                val staged = conn.prepareStatement(
                    "SELECT idx FROM inbox_chunk WHERE inbox_id = ? AND stage_id = ? AND seq IS NULL",
                ).use { ps ->
                    ps.setString(1, item.inboxId)
                    ps.setString(2, item.stageId)
                    ps.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getInt(1)) } }
                }
                if (staged != (0 until item.chunkCount).toSet()) {
                    return@withConnection refuse(conn, items, InboxStore.BatchResult.ChunksMissing)
                }
            }
            for ((inboxId, adding) in items.groupingBy { it.inboxId }.eachCount()) {
                val queued = conn.prepareStatement("SELECT COUNT(*) FROM inbox_message WHERE inbox_id = ? AND expires_at > ?").use { ps ->
                    ps.setString(1, inboxId)
                    ps.setLong(2, nowMs)
                    ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
                }
                val bytes = items.filter { it.inboxId == inboxId }.sumOf { conn.stagedBytes(inboxId, it.stageId) }
                if (queued + adding > limits.maxMessagesPerInbox || conn.queuedBytes(inboxId, nowMs) + bytes > limits.maxBytesPerInbox) {
                    return@withConnection refuse(conn, items, InboxStore.BatchResult.InboxFull(inboxId))
                }
            }
            // Inside the transaction and under the database's single-writer lock, so the registry
            // cannot change between this read and the commit. The lock is reentrant: a registry over the
            // same database reads through this connection.
            if (!stillRouted()) {
                return@withConnection refuse(conn, items, InboxStore.BatchResult.NotRouted)
            }
            val seqs = conn.prepareStatement(
                "INSERT INTO inbox_message(inbox_id, header, chunk_count, created_at, expires_at) VALUES(?, ?, ?, ?, ?)",
                java.sql.Statement.RETURN_GENERATED_KEYS,
            ).use { insert ->
                conn.prepareStatement("UPDATE inbox_chunk SET seq = ? WHERE inbox_id = ? AND stage_id = ? AND seq IS NULL").use { attach ->
                    items.map { item ->
                        insert.setString(1, item.inboxId)
                        insert.setBytes(2, item.header)
                        insert.setInt(3, item.chunkCount)
                        insert.setLong(4, nowMs)
                        insert.setLong(5, expiresAtMs)
                        insert.executeUpdate()
                        val seq = insert.generatedKeys.use { rs -> rs.next(); rs.getLong(1) }
                        attach.setLong(1, seq)
                        attach.setString(2, item.inboxId)
                        attach.setString(3, item.stageId)
                        attach.executeUpdate()
                        seq
                    }
                }
            }
            conn.commit()
            InboxStore.BatchResult.Stored(seqs)
        } catch (t: Throwable) {
            conn.abandon(t)
            throw t
        } finally {
            conn.autoCommit = true
        }
    }

    /**
     * Ends a refused batch: nothing it would have written is written, and every item's stage is
     * dropped in the same transaction, because the edge's retry is a new session with new stage ids.
     */
    private fun refuse(conn: java.sql.Connection, items: List<InboxStore.BatchItem>, result: InboxStore.BatchResult): InboxStore.BatchResult {
        conn.prepareStatement(DROP_STAGE).use { ps ->
            for (item in items) {
                ps.setString(1, item.inboxId)
                ps.setString(2, item.stageId)
                ps.executeUpdate()
            }
        }
        conn.commit()
        return result
    }

    override fun dropStage(inboxId: String, stageId: String): Unit = db.withConnection { conn ->
        conn.prepareStatement(DROP_STAGE).use { ps ->
            ps.setString(1, inboxId)
            ps.setString(2, stageId)
            ps.executeUpdate()
        }
    }

    override fun list(inboxId: String, afterSeq: Long, limit: Int, nowMs: Long): List<InboxStore.Header> = db.withConnection { conn ->
        conn.prepareStatement(
            "SELECT seq, header, chunk_count FROM inbox_message WHERE inbox_id = ? AND seq > ? AND expires_at > ? ORDER BY seq LIMIT ?",
        ).use { ps ->
            ps.setString(1, inboxId)
            ps.setLong(2, afterSeq)
            ps.setLong(3, nowMs)
            ps.setInt(4, limit)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(InboxStore.Header(rs.getLong(1), rs.getBytes(2), rs.getInt(3))) }
            }
        }
    }

    override fun chunk(inboxId: String, seq: Long, index: Int, nowMs: Long): ByteArray? = db.withConnection { conn ->
        conn.prepareStatement(
            """
            SELECT b.bytes FROM inbox_chunk c JOIN inbox_message m ON m.seq = c.seq JOIN inbox_blob b ON b.blob_id = c.blob_id
            WHERE c.inbox_id = ? AND c.seq = ? AND c.idx = ? AND m.inbox_id = ? AND m.expires_at > ?
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, inboxId)
            ps.setLong(2, seq)
            ps.setInt(3, index)
            ps.setString(4, inboxId)
            ps.setLong(5, nowMs)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) else null }
        }
    }

    override fun ack(inboxId: String, seqs: Collection<Long>): Int = db.withConnection { conn ->
        conn.autoCommit = false
        try {
            var deleted = 0
            conn.prepareStatement("DELETE FROM inbox_chunk WHERE inbox_id = ? AND seq = ?").use { chunks ->
                conn.prepareStatement("DELETE FROM inbox_message WHERE inbox_id = ? AND seq = ?").use { headers ->
                    for (seq in seqs.toSet()) {
                        chunks.setString(1, inboxId); chunks.setLong(2, seq); chunks.executeUpdate()
                        headers.setString(1, inboxId); headers.setLong(2, seq); deleted += headers.executeUpdate()
                    }
                }
            }
            conn.commit()
            deleted
        } catch (t: Throwable) {
            conn.abandon(t)
            throw t
        } finally {
            conn.autoCommit = true
        }
    }

    override fun gcSweep(nowMs: Long): Int = db.withConnection { conn ->
        conn.autoCommit = false
        try {
            conn.prepareStatement("DELETE FROM inbox_chunk WHERE seq IN (SELECT seq FROM inbox_message WHERE expires_at <= ?)").use { ps ->
                ps.setLong(1, nowMs); ps.executeUpdate()
            }
            val dropped = conn.prepareStatement("DELETE FROM inbox_message WHERE expires_at <= ?").use { ps ->
                ps.setLong(1, nowMs); ps.executeUpdate()
            }
            conn.prepareStatement("DELETE FROM inbox_chunk WHERE seq IS NULL AND created_at <= ?").use { ps ->
                ps.setLong(1, nowMs - InboxStore.STAGE_TTL_MS); ps.executeUpdate()
            }
            conn.commit()
            dropped
        } catch (t: Throwable) {
            conn.abandon(t)
            throw t
        } finally {
            conn.autoCommit = true
        }
    }

    override fun counts(): Pair<Int, Int> = db.withConnection { conn ->
        fun count(sql: String) = conn.prepareStatement(sql).use { ps -> ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
        count("SELECT COUNT(*) FROM inbox_message") to count("SELECT COUNT(*) FROM inbox_chunk")
    }
}

private const val DROP_STAGE = "DELETE FROM inbox_chunk WHERE inbox_id = ? AND stage_id = ? AND seq IS NULL"
