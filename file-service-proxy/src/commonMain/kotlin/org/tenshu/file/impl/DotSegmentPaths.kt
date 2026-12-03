package org.tenshu.file.impl

import org.tenshu.core.InvalidParameter
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.file.system.hasDotSegment

/**
 * Refuses a write whose destination has a `.` or `..` segment. Called before the op's first
 * mutation; the ops are the guard for every caller, and the client dialogs only report it sooner.
 */
internal fun ExecutionContext.refuseDotSegments(parameter: String, path: String) {
    if (!hasDotSegment(path)) return
    throw TenshuException(
        InvalidParameter.create(
            context = context,
            name = parameter,
            reason = InvalidParameter.Reasons.PATH_TRAVERSAL,
        )
    )
}

/**
 * Drops the bytes of the row keyed [path].
 *
 * ⚠⚠ A row stored with a dot segment owns no bytes, so it is deleted as metadata alone.
 * [org.tenshu.file.proxy.IngestedDeleteRecorder] notes its canonical path for the orphan sweep,
 * which collects it only if no row claims it.
 */
internal fun FileDatabase.deleteBytesOfRow(path: String) {
    if (!hasDotSegment(path)) deleteFile(path)
}
