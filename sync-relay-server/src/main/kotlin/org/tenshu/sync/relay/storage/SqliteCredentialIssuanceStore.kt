package org.tenshu.sync.relay.storage

import org.tenshu.sync.relay.mailbox.CredentialIssuanceRegistry
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable [CredentialIssuanceRegistry] (`owner_credential_issued`, relay migration v4).
 *
 * ⚠⚠ Durable, because it is what holds a contested closure: a value lost to a restart would let the erasure go ahead at
 * its cap although the owner is using the realm. [raise] runs on every credentialed write, so the value already stored
 * is remembered and the database is touched only when it rises (once per newly issued credential).
 */
class SqliteCredentialIssuanceStore(private val db: RelayDatabase) : CredentialIssuanceRegistry {
    private val stored = ConcurrentHashMap<String, Long>()

    override fun raise(ownerId: String, issuedAtMs: Long) {
        val known = latest(ownerId)
        if (known != null && known >= issuedAtMs) return
        db.withConnection { conn ->
            conn.prepareStatement(
                "INSERT INTO owner_credential_issued(owner_id, latest_issued_at) VALUES(?, ?) " +
                    "ON CONFLICT(owner_id) DO UPDATE SET latest_issued_at = excluded.latest_issued_at " +
                    "WHERE excluded.latest_issued_at > owner_credential_issued.latest_issued_at",
            ).use { ps ->
                ps.setString(1, ownerId)
                ps.setLong(2, issuedAtMs)
                ps.executeUpdate()
            }
        }
        stored.merge(ownerId, issuedAtMs, ::maxOf)
    }

    /** From memory once read or raised in this process (the single writer), else from the table. */
    override fun latest(ownerId: String): Long? = stored[ownerId] ?: db.withConnection { conn ->
        conn.prepareStatement("SELECT latest_issued_at FROM owner_credential_issued WHERE owner_id = ?").use { ps ->
            ps.setString(1, ownerId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }
    }?.also { value -> stored.merge(ownerId, value, ::maxOf) }

    override fun eraseOwner(ownerId: String): Int {
        stored.remove(ownerId)
        return db.deleteOwnerRows(ownerId, "owner_credential_issued" to "owner_id")
    }
}
