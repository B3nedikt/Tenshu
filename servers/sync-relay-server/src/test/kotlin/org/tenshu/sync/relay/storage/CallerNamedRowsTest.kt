package org.tenshu.sync.relay.storage

import org.tenshu.core.common.util.HlcStamp
import org.tenshu.sync.relay.auth.DeviceRegistry
import org.tenshu.sync.relay.auth.DeviceRegistry.Companion.MAX_REMOVALS_OF_UNKNOWN_DEVICES
import org.tenshu.sync.relay.auth.DeviceRevocation
import org.tenshu.sync.relay.auth.KnownDevicesStore
import org.tenshu.sync.relay.mailbox.AdmissionRevocationRegistry
import org.tenshu.sync.relay.mailbox.HlcTipStore
import org.tenshu.sync.relay.mailbox.MAX_REVOCATIONS_PER_REALM
import org.tenshu.sync.relay.mailbox.MembershipRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Rows whose key the caller makes up are counted per realm (threat model T-R-19): the relay creates a realm for anybody,
 * and whoever holds its master key signs as many as they like.
 */
class CallerNamedRowsTest {

    private val realm = "realm"
    private val at = HlcStamp(1_000, 0, "author")
    private fun key(n: Int) = ByteArray(32) { if (it < 4) (n shr (8 * it)).toByte() else 0 }

    private fun onBoth(memory: () -> Unit, durable: (RelayDatabase) -> Unit) {
        memory()
        RelayDatabase("jdbc:sqlite::memory:").use(durable)
    }

    @Test
    fun removalsOfUnknownDevices_stopBeingRecorded_andARealDevicesNever() {
        fun check(devices: DeviceRegistry) {
            repeat(MAX_REMOVALS_OF_UNKNOWN_DEVICES) { devices.recordRemoval(realm, "made-up-$it") }
            devices.register(realm, "phone", key(1), null)
            val queued = mapOf("tablet" to HlcStamp(500, 0, "author"))
            val revocation = DeviceRevocation(devices, HlcTipStore(), pendingAdmittedAt = { _, id -> queued[id] })
            for (id in listOf("made-up", "phone", "tablet")) assertTrue(revocation.applyAccessRevocation(realm, id, at))
            assertEquals(listOf(false, true, true), listOf("made-up", "phone", "tablet").map { devices.wasRemoved(realm, it) })
            assertTrue(devices.revokeIfNotStale("another-realm", "made-up", at))
            assertTrue(devices.wasRemoved("another-realm", "made-up"))
        }
        onBoth({ check(KnownDevicesStore()) }) { check(SqliteDeviceRegistry(it)) }
    }

    @Test
    fun memberRevocations_stopAtTheCap_andOneOnRecordIsStillRenewed() {
        fun check(store: MembershipRegistry) {
            fun revoke(realmId: String, n: Int, revokedAt: Long = 1) =
                store.appendRevocation(MembershipRegistry.RevocationRecord(realmId, key(n), 1, revokedAt, ByteArray(64)))
            repeat(MAX_REVOCATIONS_PER_REALM) { assertTrue(revoke(realm, it)) }
            assertFalse(revoke(realm, MAX_REVOCATIONS_PER_REALM))
            assertTrue(revoke(realm, 7, revokedAt = 2))
            assertEquals(2, store.revocationOf(realm, key(7))?.revokedAt)
            assertEquals(MAX_REVOCATIONS_PER_REALM, store.recordCount())
            assertTrue(revoke("another-realm", 7))
            store.recordAdmission(realm, key(MAX_REVOCATIONS_PER_REALM), "phone")
            assertTrue(revoke(realm, MAX_REVOCATIONS_PER_REALM), "a member with a device is always revoked")
        }
        // The in-memory store copies its list on every append, so only the durable one is filled for real.
        RelayDatabase("jdbc:sqlite::memory:").use { check(SqliteMembershipStore(it)) }
    }

    @Test
    fun admissionRevocations_stopAtTheCap_andOneOnRecordIsStillRenewed() {
        fun check(store: AdmissionRevocationRegistry) {
            fun revoke(ownerId: String, n: Int, revokedAt: Long = 1) =
                store.appendRevocation(AdmissionRevocationRegistry.RevocationRecord(ownerId, "device", 1, revokedAt, ByteArray(64), key(n)))
            repeat(MAX_REVOCATIONS_PER_REALM) { assertTrue(revoke(realm, it)) }
            assertFalse(revoke(realm, MAX_REVOCATIONS_PER_REALM))
            assertTrue(revoke(realm, 7, revokedAt = 2))
            assertEquals(MAX_REVOCATIONS_PER_REALM, store.recordCount())
            assertTrue(revoke("another-realm", 7))
            assertEquals(1, store.revocationsOf("another-realm", "device").size)
            assertEquals(0, store.revocationsOf("another-realm", "another-device").size)
        }
        RelayDatabase("jdbc:sqlite::memory:").use { check(SqliteAdmissionRevocationStore(it)) }
    }

    /** ⚠ SQLite reuses the WAL and never shrinks it by itself: what one burst took would stay gone from the volume. */
    @Test
    fun theWalIsCutBackAfterABurst() {
        val dir = java.nio.file.Files.createTempDirectory("relay-wal").toFile()
        try {
            val file = java.io.File(dir, "relay.db")
            fun walBytes() = java.io.File("${file.absolutePath}-wal").length()
            RelayDatabase("jdbc:sqlite:${file.absolutePath}").use { db ->
                fun run(sql: String) = db.withConnection { conn -> conn.createStatement().use { it.execute(sql) } }
                run("CREATE TABLE filler (bytes BLOB)")
                run("INSERT INTO filler VALUES (zeroblob(${100 * 1024 * 1024}))")
                assertTrue(walBytes() > 100L * 1024 * 1024)
                run("INSERT INTO filler VALUES (zeroblob(1))")
                assertTrue(walBytes() <= RelayDatabase.WAL_SIZE_LIMIT_BYTES, "${walBytes()}")
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
