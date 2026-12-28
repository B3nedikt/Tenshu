package org.tenshu.sync.relay.mailbox

import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [AdmissionRevocationRegistry] — the default + test backend
 * (`delegated-device-admission-authority.md` §5). Durable sibling:
 * `org.tenshu.sync.relay.storage.SqliteAdmissionRevocationStore`.
 */
class AdmissionRevocationStore : AdmissionRevocationRegistry, OwnerScopedStore {

    /** `ownerId → revocations`, the newest of each device and key. */
    private val revocations =
        ConcurrentHashMap<String, MutableList<AdmissionRevocationRegistry.RevocationRecord>>()

    override fun appendRevocation(record: AdmissionRevocationRegistry.RevocationRecord, maxOnRecord: Int): Boolean {
        fun AdmissionRevocationRegistry.RevocationRecord.namesTheSame() =
            deviceId == record.deviceId && deviceA33PublicKey.contentEquals(record.deviceA33PublicKey)
        val held = revocations(record.ownerId)
        if (held.size >= maxOnRecord && held.none { it.namesTheSame() }) return false
        revocations.compute(record.ownerId) { _, current ->
            val kept = current.orEmpty().firstOrNull { it.namesTheSame() }
            (current.orEmpty().filterNot { it.namesTheSame() } + (kept?.takeIf { it.revokedAt >= record.revokedAt } ?: record))
                .toMutableList()
        }
        return true
    }

    override fun revocations(ownerId: String): List<AdmissionRevocationRegistry.RevocationRecord> =
        revocations[ownerId]?.toList() ?: emptyList()

    override fun revocationsOf(ownerId: String, deviceId: String): List<AdmissionRevocationRegistry.RevocationRecord> =
        revocations(ownerId).filter { it.deviceId == deviceId }

    override fun recordCount(): Int = revocations.values.sumOf { it.size }

    override fun eraseOwner(ownerId: String): Int {
        val list = revocations.remove(ownerId)
        return list?.size ?: 0
    }
}
