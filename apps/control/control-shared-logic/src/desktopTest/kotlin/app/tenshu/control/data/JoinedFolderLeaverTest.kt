package app.tenshu.control.data

import kotlinx.coroutines.test.runTest
import org.tenshu.identity.SharedRealmMembership
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `shared-realm-lifecycle.md` §7.1: on an in-app account deletion, leave every folder joined as a member. */
class JoinedFolderLeaverTest {

    private val member = SharedRealmMembership.Role.MEMBER
    private val owner = SharedRealmMembership.Role.OWNER

    @Test
    fun leavesEveryJoinedFolder_andNoOwnedOne() = runTest {
        val asked = mutableListOf<String>()
        val outcome = leaveJoined(listOf("trip" to member, "mine" to owner, "work" to member)) { asked += it; true }

        assertEquals(listOf("trip", "work"), asked, "an owned folder ends by §7.2 on the server, never by Leave")
        assertEquals(JoinedFolderLeaver.Outcome(left = 2, notLeft = 0), outcome)
        assertTrue(outcome.complete)
    }

    @Test
    fun oneFolderThatCannotBeLeft_doesNotStopTheRest() = runTest {
        val asked = mutableListOf<String>()
        val outcome = leaveJoined(listOf("a" to member, "b" to member, "c" to member)) { realmId ->
            asked += realmId
            when (realmId) {
                "a" -> error("realm locked")
                "b" -> false
                else -> true
            }
        }

        assertEquals(listOf("a", "b", "c"), asked)
        assertEquals(JoinedFolderLeaver.Outcome(left = 1, notLeft = 2), outcome)
        assertFalse(outcome.complete, "a folder still listing this account is reported")
    }

    @Test
    fun anUnreadableMembershipList_isNotReadAsNothingToLeave() = runTest {
        var asked = 0
        val outcome = leaveJoined(null) { asked++; true }

        assertEquals(0, asked)
        assertTrue(outcome.couldNotList)
        assertFalse(outcome.complete, "'could not look' must not read as 'nothing was joined'")
    }

    @Test
    fun noJoinedFolders_isComplete() = runTest {
        val outcome = leaveJoined(listOf("mine" to owner)) { error("nothing to leave") }
        assertTrue(outcome.complete)
    }
}
