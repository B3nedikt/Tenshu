package org.tenshu.file.client

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Creates a shared realm for a folder and fills it, going back to the same realm when an earlier
 * attempt did not finish.
 *
 * ⚠⚠ A realm reserves part of the account's shared-folder limit as soon as it is created
 * (`SharedRealmBootstrapper`, `shared-realm-lifecycle.md` §13.1), and a realm with no
 * `Placement` appears nowhere the user could free it. So a share that fails partway and mints a new
 * realm on every retry uses up the limit with folders nobody can see (`shared-realm-lifecycle.md`
 * SL-1). Filling the same realm again is safe: a share that runs again addresses the rows an earlier
 * run wrote, and content is content-addressed.
 *
 * ⚠ Kept in memory, so a process that dies between the failure and the retry still leaves one realm.
 * Attempts run one at a time: two at once on one folder would each create a realm for it.
 */
class FolderShareAttempts {
    sealed interface Outcome {
        data object NoRealm : Outcome
        data class ShareFailed(val realmId: String) : Outcome
        data class Shared(val realmId: String) : Outcome
    }

    private val lock = Mutex()
    private val unfinished = mutableMapOf<String, String>()

    /**
     * @param ownedRealmIds the realms this user still owns, or null when unreadable. A remembered realm
     *   outside it is gone (this device was forgotten, say), and a new one is created. While it is
     *   unreadable the attempt fails with nothing created or written.
     * @param shareInto fills the realm, returning whether every row and its content landed.
     */
    suspend fun attempt(
        folderPath: String,
        ownedRealmIds: suspend () -> Set<String>?,
        createRealm: suspend () -> String?,
        shareInto: suspend (realmId: String) -> Boolean,
    ): Outcome = lock.withLock {
        val remembered = unfinished[folderPath]
        // ⚠ Unreadable is not "gone": minting here would reserve allowance on every failed read.
        val reusable = remembered?.let { realm ->
            val owned = ownedRealmIds() ?: return@withLock Outcome.ShareFailed(realm)
            realm.takeIf { it in owned }
        }
        val realmId = reusable ?: createRealm() ?: return@withLock Outcome.NoRealm
        // Before the attempt, so a cancelled or crashing one is remembered too.
        unfinished[folderPath] = realmId
        if (!shareInto(realmId)) return@withLock Outcome.ShareFailed(realmId)
        unfinished.remove(folderPath)
        Outcome.Shared(realmId)
    }
}
