package app.tenshu.drive.data

import app.tenshu.error.ErrorCopyKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class EndedSharesMonitorTest {

    private class Store : SharedFileStore {
        val cleared = mutableListOf<String>()
        val bounds = mutableListOf<Long>()
        override fun create(fileName: String, realmId: String): SharedFileWriter? = null
        override fun delete(path: String) = Unit
        override fun deleteRealm(realmId: String, createdBefore: Long) {
            cleared += realmId
            bounds += createdBefore
        }
    }

    private class Membership : MembershipRepository {
        var answer: RepositoryResult<List<EndedShareModel>> = RepositoryResult.Success(emptyList())
        val dismissed = mutableListOf<String>()
        override suspend fun endedShares() = answer
        override suspend fun dismissEndedShare(realmId: String): RepositoryResult<Unit> {
            dismissed += realmId
            answer = RepositoryResult.Success(emptyList())
            return RepositoryResult.Success(Unit)
        }
        override suspend fun grant(realmId: String, personId: String, label: String) = error("unused")
        override suspend fun accept(grantorFingerprint: String) = error("unused")
        override suspend fun members(realmId: String) = error("unused")
        override suspend fun invitations(realmId: String) = error("unused")
        override suspend fun remove(realmId: String, memberId: String) = error("unused")
        override suspend fun pollPendingGrants() = error("unused")
        override suspend fun declinePendingGrant(grantorFingerprint: String) = error("unused")
    }

    private val trip = EndedShareModel("realm-1", "Trip", cleanedUp = true)

    @Test
    fun anEndedFoldersPrivateFilesAreClearedAndItIsPublished() = runTest {
        val membership = Membership().apply { answer = RepositoryResult.Success(listOf(trip)) }
        val store = Store()
        val monitor = EndedSharesMonitor(membership, store)

        monitor.refresh()

        assertEquals(listOf(trip), monitor.latest.value)
        assertEquals(listOf("realm-1"), store.cleared)
    }

    /** ⚠ An older Control, or a failed read, has ended nothing. */
    @Test
    fun anUnreadableAnswerKeepsTheLastOne_andClearsNothing() = runTest {
        val membership = Membership().apply { answer = RepositoryResult.Success(listOf(trip)) }
        val store = Store()
        val monitor = EndedSharesMonitor(membership, store)
        monitor.refresh()
        store.cleared.clear()

        membership.answer = RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
        monitor.refresh()

        assertEquals(listOf(trip), monitor.latest.value)
        assertEquals(emptyList(), store.cleared)
    }

    @Test
    fun isEndedNow_asksControlAndHasNoAnswerWhenUnreadable() = runTest {
        val membership = Membership().apply { answer = RepositoryResult.Success(listOf(trip)) }
        val monitor = EndedSharesMonitor(membership, Store())

        assertEquals(true, monitor.isEndedNow("realm-1"))
        assertEquals(false, monitor.isEndedNow("realm-2"))

        membership.answer = RepositoryResult.Error(RepositoryError.Unknown(ErrorCopyKey.UNEXPECTED))
        assertEquals(null, monitor.isEndedNow("realm-1"))
    }

    /** ⚠⚠ Whoever reads the ends starts the checks: a viewer must not depend on the Shared screen having run. */
    @Test
    fun readingTheEnds_startsTheChecks() = runTest {
        val membership = Membership().apply { answer = RepositoryResult.Success(listOf(trip)) }
        val store = Store()
        val monitor = EndedSharesMonitor(membership, store, scope = backgroundScope)

        val seen = monitor.ended.first { it.isNotEmpty() }

        assertEquals(listOf(trip), seen)
        assertEquals(listOf("realm-1"), store.cleared)
    }

    /** ⚠⚠ An answer that lands after a rejoin must leave the files the rejoined viewer made since the question. */
    @Test
    fun theCleanupIsBoundedByWhenItAsked() = runTest {
        var now = 1_000L
        val membership = object : MembershipRepository by Membership() {
            override suspend fun endedShares(): RepositoryResult<List<EndedShareModel>> {
                now = 9_000L // the answer takes a while
                return RepositoryResult.Success(listOf(trip))
            }
        }
        val store = Store()
        val monitor = EndedSharesMonitor(membership, store, nowMs = { now })

        monitor.refresh()

        assertEquals(listOf(1_000L), store.bounds)
    }

    @Test
    fun dismissingRemovesTheNotice() = runTest {
        val membership = Membership().apply { answer = RepositoryResult.Success(listOf(trip)) }
        val monitor = EndedSharesMonitor(membership, Store())
        monitor.refresh()

        monitor.dismiss("realm-1")

        assertEquals(listOf("realm-1"), membership.dismissed)
        assertEquals(emptyList(), monitor.latest.value)
    }
}
