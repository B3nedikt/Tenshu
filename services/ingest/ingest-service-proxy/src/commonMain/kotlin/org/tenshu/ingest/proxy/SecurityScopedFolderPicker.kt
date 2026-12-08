package org.tenshu.ingest.proxy

/** What the user's interaction with the native folder picker produced. */
sealed interface SecurityScopedFolderPick {
    /** [grant] is the opaque `SecurityScopedFolderGrant` handle. */
    data class Granted(val grant: String) : SecurityScopedFolderPick
    data object Cancelled : SecurityScopedFolderPick

    /** The user chose Tenshu Drive's own location. No bookmark was created. */
    data object RefusedOwnDrive : SecurityScopedFolderPick
}

/**
 * Platform capability used by the ingest proxy's interactive folder-pick operation.
 * The implementation is supplied only by desktop Control; other hosts return an empty
 * result rather than pretending they can create a security-scoped grant.
 */
fun interface SecurityScopedFolderPicker {
    suspend fun pick(): SecurityScopedFolderPick
}

/** Counts what backup would take from a granted folder, in the process holding the bookmark. */
fun interface SecurityScopedFolderMediaCounter {
    /** `null` when the grant is unknown or its folder cannot be opened. */
    suspend fun count(grant: String): Int?
}
