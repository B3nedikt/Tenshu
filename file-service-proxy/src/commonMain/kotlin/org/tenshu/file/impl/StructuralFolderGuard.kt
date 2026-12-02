package org.tenshu.file.impl

import org.tenshu.core.InvalidParameter
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.file.isStructuralFolderPath

/**
 * Refuses an op whose [path] names a structural folder ([isStructuralFolderPath]): the root may not
 * be deleted, moved, renamed or written over, and no row may be stored under a path with no name in it.
 *
 * Called before the op's first mutation, so a refusal leaves no row changed and no tombstone emitted.
 * The ops are the guard for every caller; a client is never trusted to withhold the path.
 */
internal fun ExecutionContext.refuseStructuralFolder(parameter: String, path: String) {
    if (!isStructuralFolderPath(path)) return
    throw TenshuException(
        InvalidParameter.create(
            context = context,
            name = parameter,
            reason = InvalidParameter.Reasons.OUT_OF_RANGE,
        )
    )
}
