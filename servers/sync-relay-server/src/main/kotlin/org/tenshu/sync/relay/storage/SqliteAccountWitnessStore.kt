package org.tenshu.sync.relay.storage

import org.tenshu.sync.relay.mailbox.AccountWitnessRegistry
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable [AccountWitnessRegistry]. ⚠ Durability is what lets a closure be honoured long after the
 * account's last write: a lost row keeps that realm's data rather than deleting it.
 *
 * [record] runs on every token-carrying write, so rows already stored are remembered in memory and
 * the hot path does not touch the database for them.
 */
class SqliteAccountWitnessStore(private val db: RelayDatabase) : AccountWitnessRegistry {
    private data class Row(val ownerId: String, val witness: String, val deviceId: String)

    private val stored: MutableSet<Row> = ConcurrentHashMap.newKeySet()

    override fun record(ownerId: String, witness: String, deviceId: String) {
        val row = Row(ownerId, witness, deviceId)
        if (row in stored) return
        db.withConnection { conn ->
            conn.prepareStatement(
                "INSERT OR IGNORE INTO account_witness(owner_id, witness, device_id) VALUES(?, ?, ?)",
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.setString(2, witness)
                ps.setString(3, deviceId)
                ps.executeUpdate()
            }
        }
        stored += row
    }

    override fun isKnown(ownerId: String, witness: String, deviceId: String): Boolean = Row(ownerId, witness, deviceId) in stored

    override fun devices(ownerId: String, witness: String): Set<String> = db.withConnection { conn ->
        conn.prepareStatement("SELECT device_id FROM account_witness WHERE owner_id = ? AND witness = ?").use { ps ->
            ps.setString(1, ownerId)
            ps.setString(2, witness)
            ps.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    override fun hasAnyWitness(ownerId: String): Boolean = db.withConnection { conn ->
        conn.prepareStatement("SELECT 1 FROM account_witness WHERE owner_id = ? LIMIT 1").use { ps ->
            ps.setString(1, ownerId)
            ps.executeQuery().use { it.next() }
        }
    }

    override fun eraseOwner(ownerId: String): Int {
        stored.removeIf { it.ownerId == ownerId }
        return db.deleteOwnerRows(ownerId, "account_witness" to "owner_id")
    }
}
