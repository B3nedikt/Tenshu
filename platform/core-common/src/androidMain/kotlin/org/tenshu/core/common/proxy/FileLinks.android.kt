package org.tenshu.core.common.proxy

import java.io.File

/** API 24 has no `Files.isSymbolicLink`: a link is a name whose canonical path is not its own. */
internal actual fun isLinkOrReparsePoint(file: File): Boolean {
    val parent = file.absoluteFile.parentFile?.canonicalFile ?: return false
    val named = File(parent, file.name)
    return named.canonicalFile != named
}
