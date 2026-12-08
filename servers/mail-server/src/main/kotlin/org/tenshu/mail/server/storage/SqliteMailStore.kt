package org.tenshu.mail.server.storage

import org.tenshu.mail.server.mailbox.MailRegistry

/**
 * Durable [MailRegistry] over [MailDatabase] (SQLite) — `mail-private-email-service.md` §3.5.
 * ⚠⚠ Durability is the point here, not a convenience: the sender is told "stored" and keeps no
 * copy to resend only because this row survives a restart.
 *
 * `seq` is `AUTOINCREMENT`, so a value is never reused after its row is deleted — a reader's
 * `after` cursor stays valid across acks and sweeps.
 *
 * Count-then-insert runs inside [MailDatabase.withConnection]'s single-writer lock.
 */
class SqliteMailStore(private val db: MailDatabase) : MailRegistry {

    override fun append(
        address: String,
        senderKey: String,
        sealedMessage: ByteArray,
        expiresAtMs: Long,
        nowMs: Long,
        maxOpenPerSender: Int,
        maxPerAddress: Int,
    ): MailRegistry.AppendResult = db.withConnection { conn ->
        fun liveCount(column: String, value: String): Int =
            conn.prepareStatement("SELECT COUNT(*) FROM mail_message WHERE $column = ? AND expires_at > ?").use { ps ->
                ps.setString(1, value)
                ps.setLong(2, nowMs)
                ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
            }
        if (liveCount("sender_key", senderKey) >= maxOpenPerSender) {
            return@withConnection MailRegistry.AppendResult.SenderCapExceeded
        }
        if (liveCount("address", address) >= maxPerAddress) {
            return@withConnection MailRegistry.AppendResult.MailboxFull
        }
        conn.prepareStatement(
            "INSERT INTO mail_message(address, sender_key, sealed_message, created_at, expires_at) VALUES(?, ?, ?, ?, ?)",
            java.sql.Statement.RETURN_GENERATED_KEYS,
        ).use { ps ->
            ps.setString(1, address)
            ps.setString(2, senderKey)
            ps.setBytes(3, sealedMessage)
            ps.setLong(4, nowMs)
            ps.setLong(5, expiresAtMs)
            ps.executeUpdate()
            ps.generatedKeys.use { rs ->
                rs.next()
                MailRegistry.AppendResult.Stored(rs.getLong(1))
            }
        }
    }

    override fun list(address: String, afterSeq: Long, limit: Int, nowMs: Long): List<MailRegistry.Message> =
        db.withConnection { conn ->
            conn.prepareStatement(
                """
                SELECT seq, sealed_message FROM mail_message
                WHERE address = ? AND seq > ? AND expires_at > ?
                ORDER BY seq LIMIT ?
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, address)
                ps.setLong(2, afterSeq)
                ps.setLong(3, nowMs)
                ps.setInt(4, limit)
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) add(MailRegistry.Message(rs.getLong(1), rs.getBytes(2)))
                    }
                }
            }
        }

    override fun ack(address: String, seqs: Collection<Long>): Int = db.withConnection { conn ->
        conn.prepareStatement("DELETE FROM mail_message WHERE address = ? AND seq = ?").use { ps ->
            seqs.toSet().sumOf { seq ->
                ps.setString(1, address)
                ps.setLong(2, seq)
                ps.executeUpdate()
            }
        }
    }

    override fun gcSweep(nowMs: Long): Int = db.withConnection { conn ->
        conn.prepareStatement("DELETE FROM mail_message WHERE expires_at <= ?").use { ps ->
            ps.setLong(1, nowMs)
            ps.executeUpdate()
        }
    }

    override fun recordCount(): Int = db.withConnection { conn ->
        conn.prepareStatement("SELECT COUNT(*) FROM mail_message").use { ps ->
            ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }
}
