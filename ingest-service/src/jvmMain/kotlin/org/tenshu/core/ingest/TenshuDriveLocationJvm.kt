package org.tenshu.core.ingest

import java.io.File

/** This machine's Windows sync root, `%USERPROFILE%\Tenshu Drive`, from the real profile; null off Windows. */
fun TenshuDriveLocation.windowsSyncRootOfThisMachine(): String? {
    if (!System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) return null
    val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return null
    return File(home, TenshuDriveLocation.WINDOWS_FOLDER_NAME).path
}

/** [TenshuDriveLocation.contains] with this machine's Windows sync root filled in. */
fun TenshuDriveLocation.containsOnThisMachine(path: String): Boolean =
    contains(path, windowsSyncRootOfThisMachine())
