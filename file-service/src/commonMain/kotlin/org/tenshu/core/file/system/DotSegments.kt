package org.tenshu.core.file.system

import org.tenshu.core.InvalidParameter
import org.tenshu.core.TError

/**
 * `.` and `..` are directory aliases, so neither can name a file or folder.
 *
 * ⚠⚠ A path is a row's identity and also where its bytes live, so a key holding one of these
 * segments has no bytes of its own. Code that writes, moves or deletes a row's bytes skips such a key.
 */
fun isDotSegment(name: String): Boolean = name == "." || name == ".."

/**
 * Whether any segment of [path] is a [isDotSegment].
 *
 * ⚠⚠ `\` counts as a separator even though it is legal in a name on macOS and Linux: Windows treats
 * it as one, and a row syncs to every device.
 */
fun hasDotSegment(path: String): Boolean = path.splitToSequence('/', '\\').any(::isDotSegment)

/**
 * The canonical form of [path], or null when it names no file: the root, above the root, or a path
 * with a `\`, whose meaning depends on the platform.
 */
fun normalizedDotSegmentPath(path: String): String? {
    if ('\\' in path) return null
    val resolved = ArrayDeque<String>()
    for (segment in path.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> resolved.removeLastOrNull() ?: return null
            else -> resolved.addLast(segment)
        }
    }
    return if (resolved.isEmpty()) null else resolved.joinToString(separator = "/", prefix = "/")
}

/** The refusal `MoveFile`, `CreateFolder` and `UploadFile` raise for a path with a dot segment. */
fun TError.isDotSegmentRefusal(): Boolean =
    this is InvalidParameter && reason.get() == InvalidParameter.Reasons.PATH_TRAVERSAL
