package app.tenshu.mail.model

/**
 * The thread index's state row as the mailbox reads it (`MailThreadIndexState`,
 * `mail-mailbox-thread-index.md` §10.3): only what tells a finished index from one being built.
 *
 * @param generation above `0` once a build has been stamped; `0` or below while one is under way.
 * @param leaseUntilEpochMs until when the build under way is known to be alive: every slice of it
 *   renews this, so a build whose lease has run out has stopped.
 */
data class MailIndexState(val generation: Long, val leaseUntilEpochMs: Long) {
    val built: Boolean get() = generation > 0L
}

/**
 * Whether the mailbox's rows and counts can be believed (§10.3).
 *
 * ⚠⚠ **Not built is never empty.** Until Control stamps the index, the views' listings and `viewTotals`
 * hold only what the build has reached, so a folder with no rows may be one the build has not
 * reached, and a count of nothing may be a count not made yet.
 */
enum class MailIndexReadiness {
    /** A build has been stamped: the rows and counts are the mailbox's. */
    READY,

    /** Control is building the index, or is about to: the mailbox says so instead of showing what it has. */
    PREPARING,

    /**
     * The build has stopped without finishing (its lease ran out), or no build ever claimed the
     * index. ⚠ Not a dead end: the next start of Control builds again, and the user may look at
     * what is there meanwhile, told that some may be missing.
     */
    STALLED;

    companion object {
        /**
         * How long the mailbox waits for a state row that is not there before calling it
         * [STALLED]. A Control that has the index claims a build at its start, so absence is
         * normally the moment before that; the same as the build's own lease.
         */
        const val NO_STATE_GRACE_MS: Long = 60_000L

        /**
         * [state] read at [nowMs], by a mailbox that first asked at [askedAtMs]: `null` is "no
         * state row yet".
         */
        fun of(state: MailIndexState?, nowMs: Long, askedAtMs: Long): MailIndexReadiness = when {
            state?.built == true -> READY
            nowMs < deadline(state, askedAtMs) -> PREPARING
            else -> STALLED
        }

        /** When a [PREPARING] [state] becomes [STALLED] if nothing changes before then. */
        fun deadline(state: MailIndexState?, askedAtMs: Long): Long =
            state?.leaseUntilEpochMs ?: (askedAtMs + NO_STATE_GRACE_MS)
    }
}
