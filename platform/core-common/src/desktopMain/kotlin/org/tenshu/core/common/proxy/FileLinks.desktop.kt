package org.tenshu.core.common.proxy

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Read without following links. ⚠ `isOther` is what a Windows junction or another reparse point
 * reads as: `Files.isSymbolicLink` is false for a junction, which would otherwise be descended into.
 */
internal actual fun isLinkOrReparsePoint(file: File): Boolean {
    val attributes = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: IOException) {
        return false
    }
    return attributes.isSymbolicLink || attributes.isOther
}
