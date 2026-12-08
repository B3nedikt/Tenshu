package app.tenshu.photos.settings

import kotlinx.coroutines.flow.Flow
import org.tenshu.core.common.TenshuClient
import org.tenshu.photo.PreviewBackfillFigures
import org.tenshu.photo.PreviewBackfillStatus
import org.tenshu.photo.client.photoService
import org.tenshu.photo.client.previewBackfill

/**
 * Where Photos' settings read the preview backfill's figures (`suite-sync-status.md` §14.2, SS-4c).
 * An interface so a test or a preview can hand the screen figures without a proxy.
 */
fun interface PreviewBackfillSource {
    /** The newest writer's figures, then every change; `null` while there are none. */
    fun observe(): Flow<PreviewBackfillFigures?>
}

/** The production source: the photo service's local `previewBackfillStatuses` relation. */
class PhotoServicePreviewBackfillSource(private val client: TenshuClient) : PreviewBackfillSource {
    override fun observe(): Flow<PreviewBackfillFigures?> = client.photoService.previewBackfill()
}

/**
 * The status line in Photos' settings, decided — the words are the UI's, the decision is here so a
 * test can pin every state (`suite-sync-status.md` §14.2 (2)):
 *
 * > **Previews on this device** — 1,240 of 5,000 · *Waiting for Wi-Fi*
 * > **Previews on this device** — All 5,000 · *12 have no preview*
 *
 * ⚠⚠ **The reason is half the line.** A number that is not moving with no reason beside it is the
 * stuck-looking state iCloud's forums are full of (§14.6); [reason] is null only while the pass is
 * downloading or when a newer writer sent a state this build cannot name.
 *
 * @property done stills accounted for — `LARGE` here or recorded unavailable.
 * @property total the run's fixed denominator; `0` while nothing has been counted yet.
 * @property unavailable stills the relay has no preview for — named only when there are any, so
 *   "All 5,000" is reachable and true.
 */
data class PreviewBackfillLine(
    val done: Long,
    val total: Long,
    val unavailable: Long,
    val complete: Boolean,
    val reason: Reason?,
) {
    enum class Reason { DOWNLOADING, WAITING_WIFI, WAITING_CATCH_UP, LOW_SPACE, WAITING_CONNECTION, PAUSED }

    /** Whether there is a count to show; `false` before the pass's first walk. */
    val counted: Boolean get() = total > 0

    companion object {
        /**
         * The line for [figures], or `null` when there is nothing to say: no row yet, or a finished
         * pass over a library with no photos (a line saying "All 0" is noise).
         *
         * ⚠ "Done" is decided by the **counts** as well as the state: a row whose counts already
         * cover the total reads "All", whatever reason a waiting run left on it.
         *
         * ⚠⚠ A `downloading` row no run has refreshed for [STALE_DOWNLOADING_MS] reads [Reason.PAUSED],
         * not "Downloading". On Android the schedule's own constraints (unmetered, battery not low,
         * SS-D9) keep WorkManager from starting a run at all, so no run is there to write
         * `waiting_wifi` and the last run's `downloading` would otherwise stand for days
         * (`suite-sync-status.md` §15.2). [nowMillis] `null` skips the check.
         */
        fun of(figures: PreviewBackfillFigures?, nowMillis: Long? = null): PreviewBackfillLine? {
            figures ?: return null
            val total = figures.total.coerceAtLeast(0)
            val done = figures.done.coerceIn(0, maxOf(total, 0))
            val complete = total > 0 && done >= total
            if (total == 0L && figures.state == PreviewBackfillStatus.STATE_DONE) return null
            val reason = if (complete) null else when (figures.state) {
                PreviewBackfillStatus.STATE_DOWNLOADING ->
                    if (nowMillis != null && nowMillis - figures.updatedAtMillis > STALE_DOWNLOADING_MS) {
                        Reason.PAUSED
                    } else {
                        Reason.DOWNLOADING
                    }
                PreviewBackfillStatus.STATE_WAITING_WIFI -> Reason.WAITING_WIFI
                PreviewBackfillStatus.STATE_WAITING_CATCH_UP -> Reason.WAITING_CATCH_UP
                PreviewBackfillStatus.STATE_LOW_SPACE -> Reason.LOW_SPACE
                PreviewBackfillStatus.STATE_WAITING_CONNECTION -> Reason.WAITING_CONNECTION
                // SS-D5's rule: a state this build cannot read is "no reason to give", never an error.
                else -> null
            }
            // Nothing counted and nothing to say about why: no line rather than a bare title.
            if (total == 0L && reason == null) return null
            return PreviewBackfillLine(
                done = done,
                total = total,
                unavailable = figures.unavailable.coerceAtLeast(0),
                complete = complete,
                reason = reason,
            )
        }

        /**
         * How long a `downloading` row may go unrefreshed before the line stops saying so: four
         * periods of the 30-minute schedule, so one late or slow run does not flip it.
         */
        const val STALE_DOWNLOADING_MS: Long = 2L * 60 * 60 * 1000

        /**
         * [value] with its thousands grouped by [separator] — `1,240` in English, `1.240` in German.
         * ⚠ The separator comes from the string catalogue, so the digits follow the UI's language
         * rather than a locale API common code does not have.
         */
        fun grouped(value: Long, separator: String): String {
            val digits = kotlin.math.abs(value).toString()
            val head = digits.length % 3
            val groups = buildList {
                if (head > 0) add(digits.substring(0, head))
                var i = head
                while (i < digits.length) {
                    add(digits.substring(i, i + 3))
                    i += 3
                }
            }
            return (if (value < 0) "-" else "") + groups.joinToString(separator)
        }
    }
}
