package org.tenshu.sync.relay.storage

import org.tenshu.sync.relay.mailbox.MembershipRegistry

/**
 * Durable [MembershipRegistry] backed by [RelayDatabase] (SQLite) —
 * `shared-realm-membership-grant.md` §4, the `sync-relay-persistence.md`
 * pattern. Durability is **load-bearing** here (unlike the ephemeral grant
 * mailbox): the revocation list and the admitted-device associations must
 * survive a restart, or a revoked member's devices would be silently
 * re-admissible. Every column is a public key, an opaque id, or a master-signed
 * token (House Rule #1).
 */
class SqliteMembershipStore(private val db: RelayDatabase) : MembershipRegistry {

    override fun recordAdmission(
        realmId: String,
        memberAuthorityPublicKey: ByteArray,
        deviceId: String,
    ) = db.withConnection { conn ->
        conn.prepareStatement(
            """
            INSERT OR IGNORE INTO member_admission(realm_id, member_authority_pub, device_id)
            VALUES(?, ?, ?)
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, realmId)
            ps.setBytes(2, memberAuthorityPublicKey)
            ps.setString(3, deviceId)
            ps.executeUpdate()
        }
        Unit
    }

    override fun admittedDevices(realmId: String, memberAuthorityPublicKey: ByteArray): Set<String> =
        db.withConnection { conn ->
            conn.prepareStatement(
                "SELECT device_id FROM member_admission WHERE realm_id = ? AND member_authority_pub = ?"
            ).use { ps ->
                ps.setString(1, realmId)
                ps.setBytes(2, memberAuthorityPublicKey)
                ps.executeQuery().use { rs ->
                    buildSet { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }

    override fun isMemberDevice(realmId: String, deviceId: String): Boolean =
        db.withConnection { conn ->
            conn.prepareStatement(
                "SELECT 1 FROM member_admission WHERE realm_id = ? AND device_id = ? LIMIT 1"
            ).use { ps ->
                ps.setString(1, realmId)
                ps.setString(2, deviceId)
                ps.executeQuery().use { rs -> rs.next() }
            }
        }

    override fun memberDevices(realmId: String): Set<String> = db.withConnection { conn ->
        conn.prepareStatement("SELECT DISTINCT device_id FROM member_admission WHERE realm_id = ?").use { ps ->
            ps.setString(1, realmId)
            ps.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    override fun recordAdmittedCapability(realmId: String, memberAuthorityPublicKey: ByteArray, issuedAt: Long) =
        db.withConnection { conn ->
            conn.prepareStatement(
                """
                UPDATE member_admission SET capability_issued_at = MAX(COALESCE(capability_issued_at, ?), ?)
                WHERE realm_id = ? AND member_authority_pub = ?
                """.trimIndent(),
            ).use { ps ->
                ps.setLong(1, issuedAt)
                ps.setLong(2, issuedAt)
                ps.setString(3, realmId)
                ps.setBytes(4, memberAuthorityPublicKey)
                ps.executeUpdate()
            }
            Unit
        }

    override fun newestAdmittedCapability(realmId: String, unknownAt: Long): Long? = db.withConnection { conn ->
        conn.prepareStatement(
            "UPDATE member_admission SET capability_issued_at = ? WHERE realm_id = ? AND capability_issued_at IS NULL",
        ).use { ps ->
            ps.setLong(1, unknownAt)
            ps.setString(2, realmId)
            ps.executeUpdate()
        }
        conn.prepareStatement("SELECT MAX(capability_issued_at) FROM member_admission WHERE realm_id = ?").use { ps ->
            ps.setString(1, realmId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1).takeUnless { rs.wasNull() } else null }
        }
    }

    override fun clearAdmissions(realmId: String, memberAuthorityPublicKey: ByteArray) =
        db.withConnection { conn ->
            conn.prepareStatement(
                "DELETE FROM member_admission WHERE realm_id = ? AND member_authority_pub = ?"
            ).use { ps ->
                ps.setString(1, realmId)
                ps.setBytes(2, memberAuthorityPublicKey)
                ps.executeUpdate()
            }
            Unit
        }

    override fun appendRevocation(record: MembershipRegistry.RevocationRecord, maxOnRecord: Int) = db.inTransaction { conn ->
        val newestKept = conn.prepareStatement(
            "SELECT MAX(revoked_at) FROM member_revocation WHERE realm_id = ? AND member_authority_pub = ?",
        ).use { ps ->
            ps.setString(1, record.realmId)
            ps.setBytes(2, record.memberAuthorityPublicKey)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1).takeUnless { rs.wasNull() } else null }
        }
        if (newestKept != null && newestKept >= record.revokedAt) return@inTransaction true
        if (newestKept == null && isFull(conn, record.realmId, maxOnRecord) &&
            admittedDevices(record.realmId, record.memberAuthorityPublicKey).isEmpty()
        ) {
            return@inTransaction false
        }
        conn.prepareStatement(
            "DELETE FROM member_revocation WHERE realm_id = ? AND member_authority_pub = ?",
        ).use { ps ->
            ps.setString(1, record.realmId)
            ps.setBytes(2, record.memberAuthorityPublicKey)
            ps.executeUpdate()
        }
        conn.prepareStatement(
            """
            INSERT INTO member_revocation(realm_id, member_authority_pub, epoch, revoked_at, signature)
            VALUES(?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { ps ->
            ps.setString(1, record.realmId)
            ps.setBytes(2, record.memberAuthorityPublicKey)
            ps.setLong(3, record.epoch)
            ps.setLong(4, record.revokedAt)
            ps.setBytes(5, record.signature)
            ps.executeUpdate()
        }
        true
    }

    /** ⚠ Counts no further than the cap: members with a device are recorded past it, so the list has no end. */
    private fun isFull(conn: java.sql.Connection, realmId: String, maxOnRecord: Int): Boolean =
        conn.prepareStatement("SELECT COUNT(*) FROM (SELECT 1 FROM member_revocation WHERE realm_id = ? LIMIT ?)").use { ps ->
            ps.setString(1, realmId)
            ps.setInt(2, maxOnRecord)
            ps.executeQuery().use { rs -> rs.next() && rs.getInt(1) >= maxOnRecord }
        }

    override fun revocationOf(
        realmId: String,
        memberAuthorityPublicKey: ByteArray,
    ): MembershipRegistry.RevocationRecord? = db.withConnection { conn ->
        conn.prepareStatement(
            """
            SELECT epoch, revoked_at, signature FROM member_revocation
            WHERE realm_id = ? AND member_authority_pub = ? ORDER BY revoked_at DESC LIMIT 1
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, realmId)
            ps.setBytes(2, memberAuthorityPublicKey)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return@withConnection null
                MembershipRegistry.RevocationRecord(
                    realmId = realmId,
                    memberAuthorityPublicKey = memberAuthorityPublicKey,
                    epoch = rs.getLong(1),
                    revokedAt = rs.getLong(2),
                    signature = rs.getBytes(3),
                )
            }
        }
    }

    override fun revocations(realmId: String): List<MembershipRegistry.RevocationRecord> =
        db.withConnection { conn ->
            conn.prepareStatement(
                """
                SELECT member_authority_pub, epoch, revoked_at, signature
                FROM member_revocation WHERE realm_id = ?
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, realmId)
                ps.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                MembershipRegistry.RevocationRecord(
                                    realmId = realmId,
                                    memberAuthorityPublicKey = rs.getBytes(1),
                                    epoch = rs.getLong(2),
                                    revokedAt = rs.getLong(3),
                                    signature = rs.getBytes(4),
                                )
                            )
                        }
                    }
                }
            }
        }

    override fun hasMemberHistory(realmId: String): Boolean = db.withConnection { conn ->
        conn.prepareStatement(
            """
            SELECT 1 FROM member_admission WHERE realm_id = ?
            UNION ALL SELECT 1 FROM member_revocation WHERE realm_id = ?
            LIMIT 1
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, realmId)
            ps.setString(2, realmId)
            ps.executeQuery().use { it.next() }
        }
    }

    override fun recordCount(): Int = db.withConnection { conn ->
        conn.prepareStatement("SELECT COUNT(*) FROM member_revocation").use { ps ->
            ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }

    /**
     * Account closure (F12): the admitted-device associations and member revocations of the realm [ownerId] (`realm_id`).
     */
    override fun eraseOwner(ownerId: String): Int {
        val admissions = db.deleteOwnerRows(ownerId, "member_admission" to "realm_id")
        val revocations = db.deleteOwnerRows(ownerId, "member_revocation" to "realm_id")
        return admissions + revocations
    }
}
