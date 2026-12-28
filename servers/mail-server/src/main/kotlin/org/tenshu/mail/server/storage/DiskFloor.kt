package org.tenshu.mail.server.storage

import org.slf4j.LoggerFactory

/**
 * Keeps the last [floorBytes] of the volume holding `mail.db` free, by refusing new mail before SQLite runs out (threat
 * model T-ML-14). The same class as the relay's `DiskFloor` (this module depends on nothing of the relay's).
 *
 * Every inbox has its own cap, and enough inboxes at theirs fill any disk. A full disk fails **every** write: the acks and
 * the sweep that would empty the queues, and a registration. A refused message is not lost: the edge answers its sender
 * with a `4xx`, and a Tenshu sender keeps it and retries.
 *
 * ⚠⚠ [reusableBytes], the pages a delete freed inside the database file, count as room: SQLite never gives them back to
 * the volume, so [volumeBytes] alone stays under the floor for good however much is delivered. ⚠ But not down to nothing: a
 * write reaches the WAL first, which grows on the volume, so [WAL_RESERVE_BYTES] must be free there. ⚠ The WAL itself
 * counts as used, so `MailDatabase` has it cut back after a burst; else a drained server would stay under the floor.
 *
 * [reusableBytes] answers `null` while the database is busy, and the last figure then stands.
 */
class DiskFloor(
    val floorBytes: Long,
    private val volumeBytes: () -> Long,
    private val reusableBytes: () -> Long? = { 0L },
    private val refreshMs: Long = DEFAULT_REFRESH_MS,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    init {
        require(floorBytes > 0) { "floorBytes must be positive" }
        require(refreshMs > 0) { "refreshMs must be positive" }
    }

    private val lock = Any()
    private var checkedAtMs: Long? = null
    private var room = true
    private var reusable = 0L

    /** True while the database can still grow by more than [floorBytes]. Asked at most once per [refreshMs]. */
    fun hasRoom(): Boolean = synchronized(lock) {
        val now = nowMs()
        val age = checkedAtMs?.let { now - it }
        // ⚠ `in 0 until`: a wall clock set back must not keep an old answer until it has caught up.
        if (age == null || age !in 0 until refreshMs) {
            reusableBytes()?.let { reusable = it }
            val volume = volumeBytes()
            val usable = volume + reusable
            val hasRoom = usable > floorBytes && volume > minOf(floorBytes, WAL_RESERVE_BYTES)
            if (hasRoom != room) {
                if (hasRoom) {
                    log.info("The database can grow by {} bytes again ({} on the volume); new mail accepted", usable, volume)
                } else {
                    log.error(
                        "The database can grow by {} bytes ({} on the volume), under the floor of {}; new mail is refused with 507",
                        usable, volume, floorBytes,
                    )
                }
            }
            room = hasRoom
            checkedAtMs = now
        }
        room
    }

    /** [hasRoom], for the health check: throws when the floor is reached. */
    fun requireRoom() = check(hasRoom()) { "the database volume is under its free-space floor of $floorBytes bytes" }

    companion object {
        const val DEFAULT_REFRESH_MS: Long = 250L

        /** SQLite checkpoints the WAL every few MiB, but not past a reader: the nightly backup holds it open. */
        const val WAL_RESERVE_BYTES: Long = 128L * 1024 * 1024
        private val log = LoggerFactory.getLogger(DiskFloor::class.java)
    }
}
