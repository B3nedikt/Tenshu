@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package org.tenshu.inference.proxy.fts

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.posix.memcpy

/** The files [Fts5TextIndexTest] makes and inspects, on the iOS simulator. */
object IndexTestFiles {
    private val files get() = NSFileManager.defaultManager

    fun newDirectory(): String {
        val dir = NSTemporaryDirectory().trimEnd('/') + "/text-index-" + NSUUID().UUIDString
        files.createDirectoryAtPath(dir, withIntermediateDirectories = true, attributes = null, error = null)
        return dir
    }

    fun bytes(path: String): ByteArray {
        val data = NSData.dataWithContentsOfFile(path) ?: return ByteArray(0)
        val out = ByteArray(data.length.toInt())
        if (out.isNotEmpty()) out.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        return out
    }

    fun exists(path: String): Boolean = files.fileExistsAtPath(path)

    fun write(path: String, bytes: ByteArray) {
        files.createDirectoryAtPath(path.substringBeforeLast('/'), withIntermediateDirectories = true, attributes = null, error = null)
        val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
        check(data.writeToFile(path, atomically = false)) { "could not write $path" }
    }

    fun delete(path: String) {
        files.removeItemAtPath(path, error = null)
    }
}
