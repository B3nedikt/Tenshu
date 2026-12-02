package org.tenshu.sync.relay.mailbox

import java.util.concurrent.ConcurrentHashMap

/**
 * The relay's record that an owner stopped sharing a realm (`shared-realm-lifecycle.md` §6.2,
 * `realm_end_record`): the master-signed `RealmDeletion`, the hold, and how it ended.
 *
 * ⚠⚠ **Not an [OwnerScopedStore], on purpose.** The record outlives the erasure it schedules
 * (`AccountErasure.KEPT_TABLES`): a member that reconnects after the hold still needs the signed record
 * to delete its copy (R6), and a re-posted deletion must keep answering "erased" rather than starting
 * over. ⚖️ Kept while the service runs (maintainer decision 12.6): an opaque realm id, a public key, two
 * times and a signature. House Rule 1: no content, no realm key, nothing personal.
 */
interface RealmEndRegistry {

    enum class State(val wire: String) {
        /** Access has ended; the realm is erased at [Record.erasesAt] unless the owner cancels. */
        HOLDING("holding"),

        /** The owner cancelled within the hold. [Record.cancelledThrough] refuses this deletion and older ones. */
        CANCELLED("cancelled"),

        /** The hold ran out and the realm was erased. Final. */
        ERASED("erased"),
    }

    data class Record(
        val realmId: String,
        val masterPublicKey: ByteArray,
        val deletedAt: Long,
        val signature: ByteArray,
        val erasesAt: Long,
        val state: State,
        /** The newest cancelled `deletedAt`, or null if no stop of this realm was ever cancelled. */
        val cancelledThrough: Long?,
        val erasedAt: Long?,
    )

    fun get(realmId: String): Record?

    /** Insert or replace the realm's one record. The caller decides the transition. */
    fun put(record: Record)

    /** Records still holding whose hold has run out at [nowMs]. */
    fun dueForErasure(nowMs: Long): List<Record>
}

/** In-memory [RealmEndRegistry]: the default and test backend. Durable twin: `SqliteRealmEndStore`. */
class RealmEndStore : RealmEndRegistry {
    private val records = ConcurrentHashMap<String, RealmEndRegistry.Record>()

    override fun get(realmId: String): RealmEndRegistry.Record? = records[realmId]

    override fun put(record: RealmEndRegistry.Record) {
        records[record.realmId] = record
    }

    override fun dueForErasure(nowMs: Long): List<RealmEndRegistry.Record> =
        records.values.filter { it.state == RealmEndRegistry.State.HOLDING && it.erasesAt <= nowMs }
}
