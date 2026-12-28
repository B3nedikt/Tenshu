package org.tenshu.sync.relay.storage

import org.slf4j.LoggerFactory

/**
 * Keeps the last [floorBytes] of the volume holding `relay.db` free, by refusing pushes before SQLite runs out
 * (threat model T-R-16).
 *
 * Pushed blocks and tombstones are the delivery log. It has no per-owner budget (`retention-quota-model.md`), and the
 * [StorageCeiling] measures object storage, not this disk. A full disk fails **every** write for every realm, the
 * deletions, erasures and compactions that would free space included; a relay that stops taking new log entries a
 * little earlier still does all of those.
 *
 * ⚠ A refused push is not lost: the client keeps the block queued and retries, like any other `5xx`.
 *
 * ⚠⚠ [reusableBytes], the pages a delete freed inside the database file, count as room: SQLite never gives them back to
 * the volume, so [volumeBytes] alone stays under the floor for good however much is deleted. ⚠ But not down to nothing: a
 * write reaches the WAL first, which grows on the volume whatever is free in the file, so [WAL_RESERVE_BYTES] of the
 * floor must be free on the volume itself.
 *
 * The floor has two levels. Under it, whatever a client sends in bulk is refused ([hasRoom]). Under half of it, so is
 * what is small but anyone may mint without end ([hasRoomForNewRows]): a new device or realm, an invitation, a grant, a
 * sealed key for a device being paired, and a realm's removals past the first few hundred. ⚠ In between they are still taken: an app that accepts a shared folder and
 * is refused there keeps half a membership it does not repair.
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
    private var roomForNewRows = true
    private var reusable = 0L

    /** True while the database can still grow by more than [floorBytes]. Asked at most once per [refreshMs]. */
    fun hasRoom(): Boolean = synchronized(lock) {
        look()
        room
    }

    /** True while half of [floorBytes] is still free: room for a small row somebody new may ask for. */
    fun hasRoomForNewRows(): Boolean = synchronized(lock) {
        look()
        roomForNewRows
    }

    private fun look() {
        val now = nowMs()
        val age = checkedAtMs?.let { now - it }
        // ⚠ `in 0 until`: a wall clock set back must not keep an old answer until it has caught up.
        if (age == null || age !in 0 until refreshMs) {
            reusableBytes()?.let { reusable = it }
            val volume = volumeBytes()
            val usable = volume + reusable
            fun isFree(bytes: Long, onVolume: Long) = usable > bytes && volume > minOf(bytes, onVolume)
            val hasRoom = isFree(floorBytes, WAL_RESERVE_BYTES)
            val hasRoomForNewRows = isFree(floorBytes / 2, WAL_RESERVE_BYTES / 2)
            if (!hasRoomForNewRows && roomForNewRows) {
                log.error("Under half the floor, with {} bytes ({} on the volume): new devices, realms and invitations are refused too", usable, volume)
            }
            if (hasRoom != room) {
                if (hasRoom) {
                    log.info("The database can grow by {} bytes again ({} on the volume); writes accepted", usable, volume)
                } else {
                    log.error(
                        "The database can grow by {} bytes ({} on the volume), under the floor of {}; pushes, uploads and new shares are refused with 507",
                        usable, volume, floorBytes,
                    )
                }
            }
            room = hasRoom
            roomForNewRows = hasRoomForNewRows
            checkedAtMs = now
        }
    }

    /** [hasRoom], as a health probe: throws when the floor is reached. */
    fun requireRoom() = check(hasRoom()) { "the database volume is under its free-space floor of $floorBytes bytes" }

    companion object {
        /** ⚠ Short: whatever is written between two looks is not seen, and one push can be 64 MiB. */
        const val DEFAULT_REFRESH_MS: Long = 250L

        /** SQLite checkpoints the WAL every few MiB, but not past a reader: a backup holds it open for minutes. */
        const val WAL_RESERVE_BYTES: Long = 128L * 1024 * 1024
        private val log = LoggerFactory.getLogger(DiskFloor::class.java)
    }
}
