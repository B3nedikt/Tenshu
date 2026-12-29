package app.tenshu.mail.ui

import kotlinx.coroutines.delay
import kotlin.time.Clock

/**
 * The wall clock the mailbox reads a build's lease against (`MailIndexReadiness`). A seam, so a
 * test can let a lease run out without waiting a minute or depending on virtual time, which a test
 * over a real proxy cannot hold still.
 */
interface MailClock {
    fun nowMs(): Long

    /** Returns once [nowMs] has reached [epochMs]. */
    suspend fun waitUntil(epochMs: Long)

    companion object System : MailClock {
        override fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

        override suspend fun waitUntil(epochMs: Long) {
            while (true) {
                val left = epochMs - nowMs()
                if (left <= 0L) return
                delay(left)
            }
        }
    }
}
