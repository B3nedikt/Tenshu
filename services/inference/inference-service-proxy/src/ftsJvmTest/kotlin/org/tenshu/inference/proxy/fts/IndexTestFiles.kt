package org.tenshu.inference.proxy.fts

import java.io.File
import kotlin.io.path.createTempDirectory

/** The files [Fts5TextIndexTest] makes and inspects, on the JVM. */
object IndexTestFiles {
    fun newDirectory(): String = createTempDirectory("text-index").toString()
    fun bytes(path: String): ByteArray = File(path).readBytes()
    fun exists(path: String): Boolean = File(path).exists()
    fun write(path: String, bytes: ByteArray) {
        File(path).apply { parentFile.mkdirs() }.writeBytes(bytes)
    }
    fun delete(path: String) {
        File(path).delete()
    }
}
