package org.tenshu.zip

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

/**
 * The JVM/Android [Deflate]: `Deflater` at its default level. ⚠⚠ `nowrap = true`, as for
 * [jvmInflate]: raw DEFLATE, with no zlib header or checksum, is what [inflateRaw] reads.
 */
val jvmDeflate: Deflate = { bytes ->
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
    try {
        deflater.setInput(bytes)
        deflater.finish()
        val out = ByteArrayOutputStream(bytes.size / 2 + 64)
        val buffer = ByteArray(16 * 1024)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        out.toByteArray()
    } finally {
        deflater.end()
    }
}

actual val platformDeflate: Deflate? = jvmDeflate
