package app.tenshu.drive.ui.screens.shared

import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.RepositoryResult

/**
 * Whether a placement may go to a path (`drive-shared-placements.md` §4.5), asked before `placeSharedRealm` so a clash
 * reads as "that name exists": Control refuses it too, but with the generic error, which reads as broken.
 */
object PlacementTargets {

    /**
     * `true` when [name] under [parentPath] is a personal entry, or another of the user's placements, or cannot be
     * read: an unknown answer is never taken for free.
     */
    suspend fun nameTaken(repository: FilesRepository, realmId: String, parentPath: String, name: String): Boolean {
        val path = PlacementNames.pathOf(parentPath, name)
        if (repository.filesAt(listOf(path))?.isNotEmpty() != false) return true
        val placements = (repository.memberPlacements() as? RepositoryResult.Success)?.value ?: return true
        return placements.any { it.sharedRealmId != realmId && PlacementNames.pathOf(it.parentPath, it.name) == path }
    }
}
