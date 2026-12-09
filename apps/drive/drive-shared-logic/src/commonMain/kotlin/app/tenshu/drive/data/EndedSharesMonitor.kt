package app.tenshu.drive.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A shared folder this device lost access to (`shared-realm-lifecycle.md` §5.4). */
data class EndedShareModel(
    val realmId: String,
    /** The folder's name, or `null` if it never synced. */
    val name: String?,
    /** Control finished removing its copy. Only then may the notice say so. */
    val cleanedUp: Boolean,
    /** Why: one of `EndedShare.Reason`. An unknown one is shown as a removal. */
    val reason: String = org.tenshu.identity.EndedShare.Reason.REMOVED,
)

/**
 * Tells Drive which shared folders ended, and deletes Drive's own decrypted temp files for them.
 *
 * ⚠⚠ Those files are in Drive's private storage, where Control's cleanup cannot reach. A viewer that is open
 * closes itself from [ended]. This also clears what a killed viewer left, which the age-based sweep would keep
 * for up to an hour.
 *
 * App-scoped, because a viewer outlives the screen that opened it.
 */
class EndedSharesMonitor(
    private val membership: MembershipRepository,
    private val store: SharedFileStore = platformSharedFileStore(),
    private val intervalMs: Long = CHECK_INTERVAL_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val nowMs: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
) {
    private val _ended = MutableStateFlow<List<EndedShareModel>>(emptyList())

    /** The last answer, without starting anything. */
    val latest: StateFlow<List<EndedShareModel>> get() = _ended

    /**
     * ⚠⚠ Collecting this starts the checks. Every viewer and screen that reacts to an end reads it, so none depends
     * on another having started them: a viewer can be reached without the Shared screen (a restored back stack).
     */
    val ended: Flow<List<EndedShareModel>> = _ended.onSubscription { start() }

    private val watching = MutableStateFlow<Job?>(null)

    /** Idempotent. */
    fun start() {
        if (watching.value?.isActive == true) return
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            while (isActive) {
                refresh()
                delay(intervalMs)
            }
        }
        if (watching.compareAndSet(watching.value, job)) job.start() else job.cancel()
    }

    /** ⚠ An unreadable answer keeps the last one: it says nothing about any folder. */
    suspend fun refresh() {
        // ⚠⚠ Taken before asking: only files made before the question can belong to the access it reports ended.
        val askedAt = nowMs()
        val result = membership.endedShares() as? RepositoryResult.Success ?: return
        result.value.forEach { store.deleteRealm(it.realmId, createdBefore = askedAt) }
        _ended.value = result.value
    }

    /**
     * Asks Control now, rather than trusting [ended]: a poll that began before a re-invitation can answer after
     * it. ⚠ An unreadable answer is `null`, never "ended": closing a viewer on a guess loses the user's place. The
     * caller asks again.
     */
    suspend fun isEndedNow(realmId: String): Boolean? =
        (membership.endedShares() as? RepositoryResult.Success)?.value?.any { it.realmId == realmId }

    suspend fun dismiss(realmId: String) {
        membership.dismissEndedShare(realmId)
        refresh()
    }

    private companion object {
        const val CHECK_INTERVAL_MS = 30_000L
    }
}
