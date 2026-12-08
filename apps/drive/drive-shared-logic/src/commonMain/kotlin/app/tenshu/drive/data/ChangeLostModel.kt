package app.tenshu.drive.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * A change this realm lost (CR-2 B4 P3, `content-plane-cr2-b4-spec.md` §2.4): [fileName] was deleted
 * on another device while a change to it waited, and no device held its bytes to put it back. Read
 * from the synced `ChangeLostNotification` rows; [id] is the notification's uuid.
 */
data class ChangeLostModel(val id: String, val fileName: String, val path: String)

/**
 * Every change-lost notice not yet dismissed, as **one** message: [newest] is named, the rest are
 * counted, and dismissing it dismisses all of [ids].
 *
 * ⚠ One message per notice was the earlier shape, and it read as a broken Dismiss button: a run of
 * deletions on another device leaves one notice per file (12 on a real phone, 2026-11-17), each tap
 * swapped in the next near-identical sentence, and nothing said more were queued.
 *
 * [ids] is exactly what was rendered, so a notice arriving between render and tap survives the tap —
 * and every one of them is dismissed through the synced record, not only [ChangeLostDismissals].
 */
data class ChangeLostSummary(val newest: ChangeLostModel, val ids: List<String>) {
    /** The notices behind [newest]. */
    val others: Int get() = ids.size - 1

    companion object {
        /** [notices] newest first, as the repository emits them; `null` ⇒ nothing to say. */
        fun of(notices: List<ChangeLostModel>, dismissed: Set<String>): ChangeLostSummary? {
            val open = notices.filter { it.id !in dismissed }
            return open.firstOrNull()?.let { ChangeLostSummary(it, open.map(ChangeLostModel::id)) }
        }
    }
}

/**
 * Which change-lost notices this run has dismissed — only so the banner goes the moment it is
 * dismissed, before the synced record round-trips. Process-wide rather than per screen, so a notice
 * dismissed in one folder stays dismissed in the next.
 *
 * ⚠ Not where a dismissal lives: that is the synced per-notice record [FilesRepository.dismissChangeLost]
 * writes, which survives restarts and reaches every device. Dismissing never deletes the notice
 * itself — Control's feed keeps showing it.
 */
object ChangeLostDismissals {
    private val dismissed = MutableStateFlow<Set<String>>(emptySet())

    val ids: StateFlow<Set<String>> get() = dismissed

    fun dismiss(ids: Collection<String>) = dismissed.update { it + ids }
}
