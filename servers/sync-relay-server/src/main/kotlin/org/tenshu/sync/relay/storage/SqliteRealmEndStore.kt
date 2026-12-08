package org.tenshu.sync.relay.storage

import java.sql.ResultSet
import org.tenshu.sync.relay.mailbox.RealmEndRegistry

/** Durable [RealmEndRegistry] over `realm_end_record`. ⚠ Never erased with the owner (`AccountErasure.KEPT_TABLES`). */
class SqliteRealmEndStore(private val db: RelayDatabase) : RealmEndRegistry {

    override fun get(realmId: String): RealmEndRegistry.Record? = db.withConnection { conn ->
        conn.prepareStatement("SELECT $COLUMNS FROM realm_end_record WHERE realm_id = ?").use { ps ->
            ps.setString(1, realmId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.record() else null }
        }
    }

    override fun put(record: RealmEndRegistry.Record) = db.withConnection { conn ->
        conn.prepareStatement(
            """
            INSERT INTO realm_end_record($COLUMNS) VALUES(?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(realm_id) DO UPDATE SET
                master_public_key = excluded.master_public_key,
                deleted_at = excluded.deleted_at,
                signature = excluded.signature,
                erases_at = excluded.erases_at,
                state = excluded.state,
                cancelled_through = excluded.cancelled_through,
                erased_at = excluded.erased_at
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, record.realmId)
            ps.setBytes(2, record.masterPublicKey)
            ps.setLong(3, record.deletedAt)
            ps.setBytes(4, record.signature)
            ps.setLong(5, record.erasesAt)
            ps.setString(6, record.state.wire)
            record.cancelledThrough?.let { ps.setLong(7, it) } ?: ps.setNull(7, java.sql.Types.INTEGER)
            record.erasedAt?.let { ps.setLong(8, it) } ?: ps.setNull(8, java.sql.Types.INTEGER)
            ps.executeUpdate()
        }
        Unit
    }

    override fun dueForErasure(nowMs: Long): List<RealmEndRegistry.Record> = db.withConnection { conn ->
        conn.prepareStatement(
            "SELECT $COLUMNS FROM realm_end_record WHERE state = ? AND erases_at <= ?",
        ).use { ps ->
            ps.setString(1, RealmEndRegistry.State.HOLDING.wire)
            ps.setLong(2, nowMs)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.record()) } }
        }
    }

    private fun ResultSet.record() = RealmEndRegistry.Record(
        realmId = getString(1),
        masterPublicKey = getBytes(2),
        deletedAt = getLong(3),
        signature = getBytes(4),
        erasesAt = getLong(5),
        state = RealmEndRegistry.State.entries.first { it.wire == getString(6) },
        cancelledThrough = getLong(7).takeUnless { wasNull() },
        erasedAt = getLong(8).takeUnless { wasNull() },
    )

    private companion object {
        const val COLUMNS =
            "realm_id, master_public_key, deleted_at, signature, erases_at, state, cancelled_through, erased_at"
    }
}
