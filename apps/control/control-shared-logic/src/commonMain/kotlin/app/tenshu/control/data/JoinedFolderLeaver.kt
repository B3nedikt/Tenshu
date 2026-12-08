package app.tenshu.control.data

import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.identity.SharedRealmMembership
import org.tenshu.identity.client.identityService
import org.tenshu.identity.getSharedRealmMemberships
import org.tenshu.sync.client.syncService
import org.tenshu.sync.leaveSharedRealm

/**
 * Leaves every shared folder this account is a **member** of (`shared-realm-lifecycle.md` §7.1), for the in-app account
 * deletion. Commerce does not know which folders a member belongs to and must not (T-GR-05), so only the app can do this.
 *
 * ⚠ Best effort, one folder at a time: a folder that cannot be left (a locked realm, a Control without the op) does not
 * stop the rest, and nothing here throws. Folders this account **owns** are skipped: their end is §7.2's, on the server.
 *
 * ⚠ No timeout of its own: Leave signs and stores its notice, then reaches the relay, then removes the local copy, and a
 * cancellation between those would leave the folder half-left. The relay calls carry their own HTTP timeouts.
 */
fun interface JoinedFolderLeaver {
    suspend fun leaveAll(): Outcome

    /** What [leaveAll] did. [complete] is false when any folder may still list this account as a member. */
    data class Outcome(val left: Int, val notLeft: Int, val couldNotList: Boolean = false) {
        val complete: Boolean get() = notLeft == 0 && !couldNotList
    }
}

/** [JoinedFolderLeaver] over the in-realm [TenshuClient]: `getSharedRealmMemberships`, then `leaveSharedRealm` each. */
class TenshuJoinedFolderLeaver(
    private val client: TenshuClient,
) : JoinedFolderLeaver {

    override suspend fun leaveAll(): JoinedFolderLeaver.Outcome {
        val memberships = runCatchingCancellable { client.identityService.getSharedRealmMemberships() }.getOrNull()
        val rows = (memberships as? TResult.Success)
            ?.let { ok -> ok.value?.toList().orEmpty().map { it.sharedRealmId.get() to it.role.get() } }
        return leaveJoined(rows) { realmId ->
            runCatchingCancellable { client.syncService.leaveSharedRealm(realmId) }.getOrNull() is TResult.Success
        }
    }
}

/**
 * The rule behind [TenshuJoinedFolderLeaver], kept pure: leave each realm [memberships] lists as a member (`realmId to
 * role`), one at a time, counting the ones [leave] did not confirm. `null` memberships = the list could not be read.
 */
internal suspend fun leaveJoined(
    memberships: List<Pair<String, String>>?,
    leave: suspend (realmId: String) -> Boolean,
): JoinedFolderLeaver.Outcome {
    if (memberships == null) return JoinedFolderLeaver.Outcome(left = 0, notLeft = 0, couldNotList = true)
    val joined = memberships.filter { it.second == SharedRealmMembership.Role.MEMBER }.map { it.first }.distinct()
    val left = joined.count { realmId -> runCatchingCancellable { leave(realmId) }.getOrDefault(false) }
    return JoinedFolderLeaver.Outcome(left = left, notLeft = joined.size - left)
}
