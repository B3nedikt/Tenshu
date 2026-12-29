package app.tenshu.ingest.backup

/**
 * The right to run the backup drain, where more than one process on a device could
 * (`photos-ios-standalone-library.md` §6.4).
 *
 * On iPhone the backup settings and cursors are rows of the store Drive and Photos share, so a
 * drain in each would walk the same library from the same cursor. The controller asks here before
 * it drains, before each file and before each cursor write.
 *
 * ⚠ [Unshared] everywhere one process owns the drain (Android, desktop): it grants always and costs
 * nothing.
 */
interface BackupDrainRight {

    /** Take the right, or keep it. Asked once per drain, before anything is enumerated. */
    suspend fun acquire(): DrainGrant

    /**
     * Whether this process still drains, asked at each **file boundary** and before each cursor
     * write. `false` once the right was lost or another app asked for it: the drain then stops
     * before its next file and writes no cursor.
     */
    suspend fun stillHeld(): Boolean

    /**
     * Whether the right is still this drain's, for the **file in hand**: asked immediately before
     * its upload and before its cursor is written. ⚠ Unlike [stillHeld] it does not give way to
     * another app's request: a file this drain started is finished, cursor included, by it. It is
     * `false` only when the hold is gone (it lapsed and was taken, or cannot be read).
     */
    suspend fun holds(): Boolean

    /** Keep the right while one file is in hand; the heartbeat. Gives way to nobody. */
    suspend fun renew()

    /**
     * Give the right back at the end of a drain. [completed] is true only when the drain walked
     * every source to its end and wrote every cursor: only then is everything behind the cursors
     * checked by this app, and its next drain is no hand-over ([DrainGrant.Granted.handOver]).
     */
    suspend fun release(completed: Boolean)

    /** How often [renew] is called while a drain runs; `null` for none. */
    val heartbeatMs: Long? get() = null

    object Unshared : BackupDrainRight {
        override suspend fun acquire(): DrainGrant = DrainGrant.Granted(handOver = false)
        override suspend fun stillHeld(): Boolean = true
        override suspend fun holds(): Boolean = true
        override suspend fun renew() = Unit
        override suspend fun release(completed: Boolean) = Unit
    }
}

sealed interface DrainGrant {
    /**
     * This process drains. [handOver]: this app's last drain did not run to its end, or another
     * app has drained since, or none is on record. The content check then runs whatever the
     * skip-duplicates setting says ([DuplicateContentGate.openForHandOver]).
     */
    data class Granted(val handOver: Boolean) : DrainGrant

    /** Another app drains, or this one may not. [retryAfterMs]: when asking again can succeed. */
    data class Denied(val retryAfterMs: Long?) : DrainGrant
}

/**
 * The apps that can drain on one device. The higher [rank] drains when both are installed, and a
 * lower-ranked holder gives way to its request at the next file boundary.
 */
enum class BackupDrainer(val id: String, val rank: Int) {
    DRIVE("drive", 2),
    PHOTOS("photos", 1);

    companion object {
        fun of(id: String?): BackupDrainer? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The lease as stored: one small device-local record, never synced.
 *
 * [trusted] is the app whose last drain ran to its end, with no other app's drain since. It
 * outlives the hold, and is cleared the moment another app takes the lease.
 *
 * [newer] is never stored: it marks a record written in a format this build does not know. Such a
 * record is another build's, so it is neither held, taken nor written by this one
 * ([BackupDrainLease]); a store writes nothing when a change returns the record it was given.
 */
data class DrainLeaseRecord(
    val holder: String? = null,
    val token: String? = null,
    val renewedAtMs: Long = 0,
    val wantedBy: String? = null,
    val wantedAtMs: Long = 0,
    val trusted: String? = null,
    val newer: Boolean = false,
) {
    fun encode(): String =
        listOf(VERSION, holder.orEmpty(), token.orEmpty(), renewedAtMs, wantedBy.orEmpty(), wantedAtMs, trusted.orEmpty())
            .joinToString(SEPARATOR)

    companion object {
        /**
         * ⚠⚠ Before this is raised: **every app that can drain must already read the new version
         * in a released build.** A build that meets a later version neither takes nor writes the
         * lease ([newer]), so one app writing version 2 while the other still reads 1 stops the
         * backup on that phone with nothing on screen: the older app is denied for good, and the
         * newer one may not be the one that drains (`photos-ios-standalone-library.md` §6.4).
         */
        private const val VERSION = "1"
        private const val SEPARATOR = "|"

        /**
         * ⚠ Anything unreadable is an empty record: a lease nobody holds, by no trusted app.
         * ⚠⚠ Except a **later version**: that is a newer app's live record, and reading it as
         * empty would let this build overwrite a lease it cannot see ([newer]).
         */
        fun decode(text: String?): DrainLeaseRecord {
            val parts = text?.trim()?.split(SEPARATOR) ?: return DrainLeaseRecord()
            val version = parts[0].toIntOrNull()
            if (version != null && version > VERSION.toInt()) return DrainLeaseRecord(newer = true)
            if (parts.size != 7 || parts[0] != VERSION) return DrainLeaseRecord()
            return DrainLeaseRecord(
                holder = parts[1].ifEmpty { null },
                token = parts[2].ifEmpty { null },
                renewedAtMs = parts[3].toLongOrNull() ?: 0,
                wantedBy = parts[4].ifEmpty { null },
                wantedAtMs = parts[5].toLongOrNull() ?: 0,
                trusted = parts[6].ifEmpty { null },
            )
        }
    }
}

/**
 * Where the record lives. [update] is one atomic read-modify-write **across processes**: no other
 * process reads or writes the record between [change] reading it and its result being stored.
 *
 * `null` when the record could not be locked or read. ⚠ Callers treat that as "not mine": a lease
 * that cannot be checked is never assumed held.
 */
interface DrainLeaseStore {
    fun <T> update(change: (DrainLeaseRecord) -> Pair<DrainLeaseRecord, T>): T?
}

/**
 * [BackupDrainRight] over a [DrainLeaseStore]: a record with a deadline, not a held lock. A
 * process that is suspended or killed while it holds the lease simply stops renewing, and the
 * lease lapses [ttlMs] later.
 *
 * ## What it guarantees, and what it leaves to the store
 *
 * Two live processes never both hold it: every transition is one [DrainLeaseStore.update]. What a
 * deadline cannot rule out is a holder that was suspended **mid-file**, lapsed, and resumes after
 * another app took over. That one file is covered where it is written, not here: both apps upload
 * to the same `/Backup/<device>/<bucket>/<name>` row of the same store, and the resumed holder
 * writes no cursor ([BackupDrainRight.stillHeld]).
 *
 * @param mayDrain whether this app is the one that should drain at all. Photos answers `false`
 *   while Drive is installed. Read at every [acquire] and [stillHeld].
 * @param token identifies one **engine's** hold; a new one per engine, so neither a relaunched
 *   app nor an engine rebuilt in the same process mistakes its predecessor's hold for its own,
 *   and a predecessor still winding down cannot give back its successor's.
 */
class BackupDrainLease(
    private val app: BackupDrainer,
    private val store: DrainLeaseStore,
    private val token: String,
    private val now: () -> Long,
    private val mayDrain: suspend () -> Boolean = { true },
    private val ttlMs: Long = DEFAULT_TTL_MS,
    override val heartbeatMs: Long? = ttlMs / 3,
) : BackupDrainRight {

    override suspend fun acquire(): DrainGrant {
        if (!mayDrain()) {
            // Not this app's drain: a hold left from before that changed is given up at once.
            giveUp(completed = false)
            return DrainGrant.Denied(retryAfterMs = null)
        }
        val at = now()
        return store.update { record ->
            if (record.newer) return@update record to DrainGrant.Denied(retryAfterMs = ttlMs)
            // ⚠ A hold under this app's name and another token is this app's own earlier engine,
            // which is gone or being torn down: it is taken over, not waited out.
            val other = record.liveHolder(at)?.takeIf { it != app }
            val waiting = record.liveRequest(at)?.takeIf { it.rank > app.rank }
            if (other == null && waiting != null) {
                // The holder gave way to a higher-ranked app that has not taken the lease yet:
                // it is that app's, not this one's to take back.
                record to DrainGrant.Denied(retryAfterMs = (record.wantedAtMs + ttlMs - at).coerceAtLeast(HAND_OVER_POLL_MS))
            } else if (other != null) {
                // ⚠ Only the higher rank asks a live holder to give way. The request is what makes
                // the switch happen at the holder's next file, not at its lease's end.
                val ask = app.rank > other.rank
                val next = if (ask) record.copy(wantedBy = app.id, wantedAtMs = at) else record
                next to DrainGrant.Denied(retryAfterMs = if (ask) HAND_OVER_POLL_MS else (record.renewedAtMs + ttlMs - at).coerceAtLeast(HAND_OVER_POLL_MS))
            } else {
                val next = record.copy(
                    holder = app.id,
                    token = token,
                    renewedAtMs = at,
                    wantedBy = record.wantedBy.takeUnless { it == app.id },
                    // ⚠ Another app drains from here: whatever it leaves behind the cursors is
                    // unchecked by the app that was trusted, however little it gets through.
                    trusted = record.trusted.takeIf { it == app.id },
                )
                next to DrainGrant.Granted(handOver = record.trusted != app.id)
            }
        } ?: DrainGrant.Denied(retryAfterMs = HAND_OVER_POLL_MS)
    }

    override suspend fun stillHeld(): Boolean {
        if (!mayDrain()) {
            giveUp(completed = false)
            return false
        }
        val at = now()
        return store.update { record ->
            when {
                // Lapsed and taken, or lapsed and cleared: never taken back mid-drain.
                !record.isMine() -> record to false
                // A higher-ranked app is waiting: this file boundary is where it gets the drain.
                record.liveRequest(at)?.let { it.rank > app.rank } == true ->
                    record.copy(holder = null, token = null) to false
                else -> record.copy(renewedAtMs = at) to true
            }
        } ?: false
    }

    override suspend fun holds(): Boolean {
        val at = now()
        return store.update { record ->
            if (record.isMine()) record.copy(renewedAtMs = at) to true else record to false
        } ?: false
    }

    override suspend fun renew() {
        val at = now()
        store.update { record ->
            (if (record.isMine()) record.copy(renewedAtMs = at) else record) to Unit
        }
    }

    override suspend fun release(completed: Boolean) = giveUp(completed)

    private fun giveUp(completed: Boolean) {
        store.update { record ->
            val next = if (!record.isMine()) record else record.copy(
                holder = null,
                token = null,
                trusted = if (completed) app.id else record.trusted,
            )
            next to Unit
        }
    }

    private fun DrainLeaseRecord.isMine(): Boolean = !newer && holder == app.id && token == this@BackupDrainLease.token

    /**
     * The app holding the lease at [at], or `null` when nobody does. ⚠ A stamp further in the
     * future than one lease length is a clock that moved, not a live holder: it counts as lapsed,
     * or a clock set back would hold the lease for as long as it was set back.
     */
    private fun DrainLeaseRecord.liveHolder(at: Long): BackupDrainer? {
        val app = BackupDrainer.of(holder) ?: return null
        return app.takeIf { fresh(renewedAtMs, at) }
    }

    private fun DrainLeaseRecord.liveRequest(at: Long): BackupDrainer? {
        val app = BackupDrainer.of(wantedBy) ?: return null
        return app.takeIf { fresh(wantedAtMs, at) }
    }

    private fun fresh(stampMs: Long, at: Long): Boolean = at - stampMs < ttlMs && stampMs - at < ttlMs

    companion object {
        /** A suspended or removed holder's lease lapses this long after its last renewal. */
        const val DEFAULT_TTL_MS = 60_000L

        /** How soon an app that asked a live holder to give way looks again. */
        const val HAND_OVER_POLL_MS = 2_000L
    }
}
