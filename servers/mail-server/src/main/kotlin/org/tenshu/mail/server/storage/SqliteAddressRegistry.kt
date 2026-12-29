package org.tenshu.mail.server.storage

import java.sql.Connection
import org.tenshu.mail.server.inbox.AddressRegistry

/**
 * Durable [AddressRegistry] over [MailDatabase]. Every check-then-write runs under its single-writer
 * lock, and every change of more than one row in one transaction, so no crash leaves an address
 * released but claimable, or registered but not counted.
 */
class SqliteAddressRegistry(
    private val db: MailDatabase,
    private val maxNewPerYear: Int = AddressRegistry.DEFAULT_MAX_NEW_PER_YEAR,
) : AddressRegistry {

    override fun register(address: String, accountKey: String, entry: AddressRegistry.Entry, nowMs: Long, heldOnly: Boolean): AddressRegistry.RegisterResult =
        db.withConnection { conn ->
            val holder = conn.prepareStatement("SELECT account_key FROM inbox_address WHERE address = ?").use { ps ->
                ps.setString(1, address)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
            if (holder == accountKey) {
                conn.put(address, accountKey, entry, nowMs)
                return@withConnection AddressRegistry.RegisterResult.Registered
            }
            if (heldOnly) return@withConnection AddressRegistry.RegisterResult.Taken
            conn.addressesOf(accountKey).firstOrNull()?.let { return@withConnection AddressRegistry.RegisterResult.Limit(it) }
            if (holder != null) return@withConnection AddressRegistry.RegisterResult.Taken
            val tombstoned = conn.isTombstoned(address)
            val takesBack = tombstoned && conn.mayTakeBack(address, accountKey, nowMs)
            if (tombstoned && !takesBack) return@withConnection AddressRegistry.RegisterResult.Taken
            if (!takesBack && maxNewPerYear in 1..conn.newAddressesOf(accountKey, since = nowMs - AddressRegistry.YEAR_MS)) {
                return@withConnection AddressRegistry.RegisterResult.YearlyLimit
            }
            conn.inTransaction {
                if (takesBack) {
                    update("DELETE FROM inbox_address_tombstone WHERE address = ?", address)
                } else {
                    update("INSERT INTO address_claim(account_key, claimed_at) VALUES(?, ?)", accountKey, nowMs)
                }
                put(address, accountKey, entry, nowMs)
            }
            AddressRegistry.RegisterResult.Registered
        }

    override fun release(address: String, accountKey: String, nowMs: Long) {
        db.withConnection { conn ->
            if (address in conn.addressesOf(accountKey)) conn.retire(listOf(address), accountKey, nowMs)
        }
    }

    override fun closeAccount(accountKey: String, nowMs: Long): Int = db.withConnection { conn ->
        val held = conn.addressesOf(accountKey)
        if (held.isNotEmpty()) conn.retire(held, accountKey, nowMs)
        held.size
    }

    override fun isTombstoned(address: String): Boolean = db.withConnection { conn -> conn.isTombstoned(address) }

    override fun holds(address: String, accountKey: String): Boolean = db.withConnection { conn -> address in conn.addressesOf(accountKey) }

    override fun lookup(address: String): AddressRegistry.Entry? = db.withConnection { conn ->
        conn.prepareStatement("SELECT inbox_id, key_id, public_key FROM inbox_address WHERE address = ?").use { ps ->
            ps.setString(1, address)
            ps.executeQuery().use { rs ->
                if (rs.next()) AddressRegistry.Entry(rs.getString(1), rs.getString(2), rs.getBytes(3)) else null
            }
        }
    }

    override fun sweep(nowMs: Long) {
        db.withConnection { conn ->
            conn.update(
                "UPDATE inbox_address_tombstone SET account_key = NULL, released_at = NULL WHERE released_at <= ?",
                nowMs - AddressRegistry.RECLAIM_WINDOW_MS,
            )
            conn.update("DELETE FROM address_claim WHERE claimed_at <= ?", nowMs - AddressRegistry.YEAR_MS)
        }
    }

    private fun Connection.put(address: String, accountKey: String, entry: AddressRegistry.Entry, nowMs: Long) = update(
        """
        INSERT INTO inbox_address(address, account_key, inbox_id, key_id, public_key, updated_at)
        VALUES(?, ?, ?, ?, ?, ?)
        ON CONFLICT(address) DO UPDATE SET
            inbox_id = excluded.inbox_id, key_id = excluded.key_id,
            public_key = excluded.public_key, updated_at = excluded.updated_at
        """.trimIndent(),
        address, accountKey, entry.inboxId, entry.keyId, entry.publicKey, nowMs,
    )

    private fun Connection.isTombstoned(address: String): Boolean =
        prepareStatement("SELECT 1 FROM inbox_address_tombstone WHERE address = ?").use { ps ->
            ps.setString(1, address)
            ps.executeQuery().use { it.next() }
        }

    private fun Connection.mayTakeBack(address: String, accountKey: String, nowMs: Long): Boolean =
        prepareStatement("SELECT 1 FROM inbox_address_tombstone WHERE address = ? AND account_key = ? AND released_at > ?").use { ps ->
            ps.setString(1, address)
            ps.setString(2, accountKey)
            ps.setLong(3, nowMs - AddressRegistry.RECLAIM_WINDOW_MS)
            ps.executeQuery().use { it.next() }
        }

    private fun Connection.newAddressesOf(accountKey: String, since: Long): Int =
        prepareStatement("SELECT COUNT(*) FROM address_claim WHERE account_key = ? AND claimed_at > ?").use { ps ->
            ps.setString(1, accountKey)
            ps.setLong(2, since)
            ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }

    private fun Connection.addressesOf(accountKey: String): List<String> =
        prepareStatement("SELECT address FROM inbox_address WHERE account_key = ?").use { ps ->
            ps.setString(1, accountKey)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }

    /** Deletes [addresses] and tombstones each as [accountKey]'s, in one transaction. */
    private fun Connection.retire(addresses: List<String>, accountKey: String, nowMs: Long) = inTransaction {
        for (address in addresses) {
            update("INSERT OR REPLACE INTO inbox_address_tombstone(address, account_key, released_at) VALUES(?, ?, ?)", address, accountKey, nowMs)
            update("DELETE FROM inbox_address WHERE address = ?", address)
        }
    }

    private fun Connection.update(sql: String, vararg values: Any) {
        prepareStatement(sql).use { ps ->
            values.forEachIndexed { i, value -> ps.setObject(i + 1, value) }
            ps.executeUpdate()
        }
    }

    private fun Connection.inTransaction(block: Connection.() -> Unit) {
        autoCommit = false
        try {
            block()
            commit()
        } catch (t: Throwable) {
            abandon(t)
            throw t
        } finally {
            autoCommit = true
        }
    }
}
