package org.tenshu.mail.server.storage

import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The mail server's SQLite database: one connection behind a lock, WAL, and a versioned migration
 * list. The same shape as the relay's `RelayDatabase`, and a separate file on a separate host —
 * which is the point of this server (`mail-private-email-service.md` §3.5).
 *
 * It holds sealed ciphertext and routing metadata only.
 */
class MailDatabase(
    jdbcUrl: String,
    private val connection: Connection = DriverManager.getConnection(jdbcUrl),
) : AutoCloseable {

    private val lock = ReentrantLock()

    init {
        connection.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute("PRAGMA busy_timeout=5000")
            // ⚠⚠ FULL, not WAL's usual NORMAL: under NORMAL a power loss can drop the last commits,
            // and a sender that was told "stored" would have lost its message.
            st.execute("PRAGMA synchronous=FULL")
        }
        migrate()
    }

    /** Run [block] against the connection under the single-writer lock. */
    fun <T> withConnection(block: (Connection) -> T): T = lock.withLock { block(connection) }

    override fun close() = lock.withLock { connection.close() }

    private fun migrate() = lock.withLock {
        connection.createStatement().use { st ->
            st.execute("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER NOT NULL)")
        }
        val current = connection.createStatement().use { st ->
            st.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version").use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }
        for (migration in MIGRATIONS.filter { it.version > current }) {
            connection.autoCommit = false
            try {
                connection.createStatement().use { st -> migration.statements.forEach { st.execute(it) } }
                connection.prepareStatement("INSERT INTO schema_version(version) VALUES(?)").use { ps ->
                    ps.setInt(1, migration.version)
                    ps.executeUpdate()
                }
                connection.commit()
            } catch (t: Throwable) {
                connection.rollback()
                throw t
            } finally {
                connection.autoCommit = true
            }
        }
    }

    private data class Migration(val version: Int, val statements: List<String>)

    private companion object {
        // Append-only. NEVER edit a shipped migration — add a new version.
        val MIGRATIONS = listOf(
            Migration(
                version = 1,
                statements = listOf(
                    // An append-only queue of sealed messages per address, read without deleting
                    // and deleted on ack. AUTOINCREMENT, so a seq is never reused and a reader's
                    // cursor stays valid across deletes. `sender_key` is what the per-sender cap
                    // counts under (`SenderAuth.senderKeyOf`); there is no recipient column.
                    """
                    CREATE TABLE mail_message (
                        seq            INTEGER PRIMARY KEY AUTOINCREMENT,
                        address        TEXT NOT NULL,
                        sender_key     TEXT NOT NULL,
                        sealed_message BLOB NOT NULL,
                        created_at     INTEGER NOT NULL,
                        expires_at     INTEGER NOT NULL
                    )
                    """.trimIndent(),
                    "CREATE INDEX idx_mail_address ON mail_message(address, seq)",
                    "CREATE INDEX idx_mail_sender ON mail_message(sender_key)",
                ),
            ),
        )
    }
}
