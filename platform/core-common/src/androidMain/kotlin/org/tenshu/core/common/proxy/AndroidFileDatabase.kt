package org.tenshu.core.common.proxy

import java.io.File

interface AndroidFileDatabase : FileDatabase {

    fun getFile(androidInternalFilePath: String): File?

    /**
     * The directory logical paths resolve under, for a reader that must open a host path itself
     * (a native runtime loading a model). Never `filesDir`, which also holds Control's own state.
     *
     * Safe to call while wiring dependencies: it never raises. Until content has finished moving
     * into place, files can be missing from it, so a reader sees them as not installed.
     */
    fun contentRootLocation(): File
}
