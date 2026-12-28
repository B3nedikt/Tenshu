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
            // SQLite reuses the WAL but never shrinks it, so one burst would keep that much of the volume for good.
            st.execute("PRAGMA journal_size_limit=$WAL_SIZE_LIMIT_BYTES")
        }
        migrate()
    }

    /** Run [block] against the connection under the single-writer lock. */
    fun <T> withConnection(block: (Connection) -> T): T = lock.withLock { block(connection) }

    /**
     * The bytes of the pages SQLite keeps free in the file for reuse, or `null` while another thread holds the connection.
     *
     * ⚠⚠ Never read this, or anything, by opening the database file here. POSIX drops every lock a process holds on a file
     * when it closes **any** descriptor of it, SQLite's included. The nightly backup then takes itself for the last one
     * out and deletes the live WAL, and every write from then on is lost with the process.
     */
    fun freePageBytesOrNull(): Long? {
        if (!lock.tryLock()) return null
        return try {
            connection.createStatement().use { st ->
                fun pragma(name: String) = st.executeQuery("PRAGMA $name").use { rs -> if (rs.next()) rs.getLong(1) else 0L }
                pragma("freelist_count") * pragma("page_size")
            }
        } catch (_: java.sql.SQLException) {
            null
        } finally {
            lock.unlock()
        }
    }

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
                connection.abandon(t)
                throw t
            } finally {
                connection.autoCommit = true
            }
        }
    }

    private data class Migration(val version: Int, val statements: List<String>)

    private companion object {
        const val WAL_SIZE_LIMIT_BYTES: Long = 64L * 1024 * 1024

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
            Migration(
                version = 2,
                statements = listOf(
                    // M1a's address registry (§3.10): which inbox and key the edge seals an
                    // address's mail to. `account_key` is the registering account's
                    // `SenderAuth.requireAccount` value: an address belongs to the first account.
                    """
                    CREATE TABLE inbox_address (
                        address     TEXT PRIMARY KEY,
                        account_key TEXT NOT NULL,
                        inbox_id    TEXT NOT NULL,
                        key_id      TEXT NOT NULL,
                        public_key  BLOB NOT NULL,
                        updated_at  INTEGER NOT NULL
                    )
                    """.trimIndent(),
                ),
            ),
            Migration(
                version = 3,
                statements = listOf(
                    // M1a's inbox queue and chunk store (§3.10 *What the edge stores*; threat model
                    // A52). A chunk with `seq` NULL is staged and invisible; commit sets `seq`.
                    """
                    CREATE TABLE inbox_message (
                        seq         INTEGER PRIMARY KEY AUTOINCREMENT,
                        inbox_id    TEXT NOT NULL,
                        header      BLOB NOT NULL,
                        chunk_count INTEGER NOT NULL,
                        created_at  INTEGER NOT NULL,
                        expires_at  INTEGER NOT NULL
                    )
                    """.trimIndent(),
                    "CREATE INDEX idx_inbox_message ON inbox_message(inbox_id, seq)",
                    "CREATE INDEX idx_inbox_message_expiry ON inbox_message(expires_at)",
                    """
                    CREATE TABLE inbox_chunk (
                        inbox_id   TEXT NOT NULL,
                        stage_id   TEXT NOT NULL,
                        idx        INTEGER NOT NULL,
                        seq        INTEGER,
                        bytes      BLOB NOT NULL,
                        created_at INTEGER NOT NULL,
                        PRIMARY KEY (inbox_id, stage_id, idx)
                    )
                    """.trimIndent(),
                    "CREATE INDEX idx_inbox_chunk_seq ON inbox_chunk(seq, idx)",
                ),
            ),
            Migration(
                version = 4,
                statements = listOf(
                    // M1b-3 (§3.10 *The registry, bound to accounts*): an address released, or its
                    // account closed, is never reissued. The canonical form alone: no account, no time.
                    "CREATE TABLE inbox_address_tombstone (address TEXT PRIMARY KEY) WITHOUT ROWID",
                    // One address per account, and closing an account, both look an account's rows up.
                    "CREATE INDEX idx_inbox_address_account ON inbox_address(account_key)",
                ),
            ),
            Migration(
                version = 5,
                statements = listOf(
                    // ⚠⚠ A chunk's bytes have a table of their own: SQLite rewrites a whole row when a column of it
                    // changes size, so a commit, which sets `seq`, would copy every byte of the message for every
                    // recipient into the WAL, in one transaction that a nearly full volume cannot take (T-ML-14).
                    "CREATE TABLE inbox_blob (blob_id INTEGER PRIMARY KEY, bytes BLOB NOT NULL)",
                    "INSERT INTO inbox_blob(blob_id, bytes) SELECT rowid, bytes FROM inbox_chunk",
                    """
                    CREATE TABLE inbox_chunk_new (
                        inbox_id   TEXT NOT NULL,
                        stage_id   TEXT NOT NULL,
                        idx        INTEGER NOT NULL,
                        seq        INTEGER,
                        blob_id    INTEGER NOT NULL,
                        byte_count INTEGER NOT NULL,
                        created_at INTEGER NOT NULL,
                        PRIMARY KEY (inbox_id, stage_id, idx)
                    )
                    """.trimIndent(),
                    """
                    INSERT INTO inbox_chunk_new(inbox_id, stage_id, idx, seq, blob_id, byte_count, created_at)
                    SELECT inbox_id, stage_id, idx, seq, rowid, LENGTH(bytes), created_at FROM inbox_chunk
                    """.trimIndent(),
                    "DROP TABLE inbox_chunk",
                    "ALTER TABLE inbox_chunk_new RENAME TO inbox_chunk",
                    "CREATE INDEX idx_inbox_chunk_seq ON inbox_chunk(seq, idx)",
                    // Whatever deletes a chunk deletes its bytes, in the same transaction.
                    """
                    CREATE TRIGGER inbox_chunk_bytes_go_too AFTER DELETE ON inbox_chunk
                    BEGIN DELETE FROM inbox_blob WHERE blob_id = OLD.blob_id; END
                    """.trimIndent(),
                ),
            ),
            Migration(
                version = 6,
                statements = listOf(
                    // Whose a tombstoned address was, and since when: the account may take it back for a while
                    // (`AddressRegistry.RECLAIM_WINDOW_MS`). Both NULL once it may not, and on every older tombstone.
                    "ALTER TABLE inbox_address_tombstone ADD COLUMN account_key TEXT",
                    "ALTER TABLE inbox_address_tombstone ADD COLUMN released_at INTEGER",
                    // One row per new address an account registered, for its yearly number. ⚠ Never the address: kept,
                    // it would say what an account used to be called long after the registry forgot.
                    "CREATE TABLE address_claim (account_key TEXT NOT NULL, claimed_at INTEGER NOT NULL)",
                    "CREATE INDEX idx_address_claim_account ON address_claim(account_key, claimed_at)",
                ),
            ),
        )
    }
}

/**
 * Ends the transaction [cause] broke. ⚠⚠ SQLite has already rolled back by itself when the disk is full, so both calls then
 * fail, and the caller would read "no transaction is active" instead of why.
 */
internal fun Connection.abandon(cause: Throwable) {
    for (step in listOf<() -> Unit>({ rollback() }, { autoCommit = true })) {
        try {
            step()
        } catch (e: java.sql.SQLException) {
            cause.addSuppressed(e)
        }
    }
}
