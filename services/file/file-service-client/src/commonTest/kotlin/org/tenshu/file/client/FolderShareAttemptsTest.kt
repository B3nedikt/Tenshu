package org.tenshu.file.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.file.client.FolderShareAttempts.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FolderShareAttemptsTest {

    private class Harness {
        val attempts = FolderShareAttempts()
        val created = mutableListOf<String>()
        val filled = mutableListOf<String>()
        var owned: Set<String>? = null
        var ownershipUnreadable = false
        var fill: suspend (String) -> Boolean = { true }

        suspend fun share(folder: String = "/trip"): Outcome = attempts.attempt(
            folderPath = folder,
            ownedRealmIds = { if (ownershipUnreadable) null else owned ?: created.toSet() },
            createRealm = { "realm-${created.size}".also { created += it } },
            shareInto = {
                filled += it
                fill(it)
            },
        )
    }

    @Test
    fun aRetryFillsTheSameRealm() = runTest {
        val h = Harness().apply { fill = { false } }
        assertEquals(Outcome.ShareFailed("realm-0"), h.share())
        assertEquals(Outcome.ShareFailed("realm-0"), h.share())

        h.fill = { true }
        assertEquals(Outcome.Shared("realm-0"), h.share())

        assertEquals(listOf("realm-0"), h.created, "three attempts, one reservation")
    }

    @Test
    fun aFinishedShareIsNeverWrittenIntoAgain() = runTest {
        val h = Harness()
        h.share()
        assertEquals(Outcome.Shared("realm-1"), h.share(), "sharing it again is a new share")
    }

    @Test
    fun anotherFolderNeverGetsAFailedFoldersRealm() = runTest {
        val h = Harness().apply { fill = { false } }
        h.share("/trip")
        h.fill = { true }
        assertEquals(Outcome.Shared("realm-1"), h.share("/work"))
    }

    @Test
    fun aRealmNoLongerOwnedIsNotReused() = runTest {
        val h = Harness().apply { fill = { false } }
        h.share()
        h.owned = emptySet()
        h.fill = { true }
        assertEquals(Outcome.Shared("realm-1"), h.share())
    }

    /** Unknown is not gone: minting here would reserve allowance on every failed read. */
    @Test
    fun unreadableOwnershipMintsNothing_andTheRealmIsStillThereForTheNextTry() = runTest {
        val h = Harness().apply { fill = { false } }
        h.share()
        h.filled.clear()
        h.ownershipUnreadable = true
        h.fill = { true }

        assertEquals(Outcome.ShareFailed("realm-0"), h.share())
        assertEquals(listOf("realm-0"), h.created, "no second reservation")
        assertEquals(emptyList(), h.filled, "and nothing is written into a realm it could not confirm")

        h.ownershipUnreadable = false
        assertEquals(Outcome.Shared("realm-0"), h.share())
        assertEquals(listOf("realm-0"), h.created)
    }

    @Test
    fun anAttemptThatWasCancelledIsRemembered() = runTest {
        val h = Harness().apply { fill = { throw CancellationException("left the screen") } }
        assertFailsWith<CancellationException> { h.share() }

        h.fill = { true }
        assertEquals(Outcome.Shared("realm-0"), h.share())
    }

    @Test
    fun noRealmIsReportedAndRemembersNothing() = runTest {
        val attempts = FolderShareAttempts()
        val outcome = attempts.attempt("/trip", { emptySet() }, { null }, { error("nothing to fill") })
        assertEquals(Outcome.NoRealm, outcome)
    }

    @Test
    fun twoAttemptsAtOnceDoNotFillOneRealmTwice() = runTest {
        val h = Harness()
        val gate = CompletableDeferred<Unit>()
        h.fill = {
            gate.await()
            false
        }
        val first = async { h.share() }
        runCurrent()
        h.fill = { true }
        val second = async { h.share() }
        runCurrent()
        assertEquals(listOf("realm-0"), h.filled, "the second waits for the first")

        gate.complete(Unit)
        assertEquals(Outcome.ShareFailed("realm-0"), first.await())
        assertEquals(Outcome.Shared("realm-0"), second.await())
    }
}
