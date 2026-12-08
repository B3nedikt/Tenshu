package org.tenshu.zip

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.zlib.Z_DEFAULT_COMPRESSION
import platform.zlib.Z_DEFAULT_STRATEGY
import platform.zlib.Z_DEFLATED
import platform.zlib.Z_FINISH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.deflate
import platform.zlib.deflateBound
import platform.zlib.deflateEnd
import platform.zlib.deflateInit2
import platform.zlib.z_stream

/**
 * The Apple [Deflate]: the system zlib, which Kotlin/Native ships for every Apple target (as Fit's
 * `IosArchiveReader` inflates with it). ⚠⚠ Window bits **-15**: negative is raw DEFLATE, with no zlib
 * header or checksum, which is what [inflateRaw] reads.
 *
 * One call: the output buffer is `deflateBound`, which zlib guarantees a single `Z_FINISH` fits.
 */
@OptIn(ExperimentalForeignApi::class)
val appleDeflate: Deflate = { bytes ->
    // ⚠ An empty array cannot be pinned for its address: its stream is one empty final fixed block.
    if (bytes.isEmpty()) {
        byteArrayOf(3, 0)
    } else {
        memScoped {
            val stream = alloc<z_stream>()
            check(deflateInit2(stream.ptr, Z_DEFAULT_COMPRESSION, Z_DEFLATED, RAW_WINDOW_BITS, MEMORY_LEVEL, Z_DEFAULT_STRATEGY) == Z_OK) {
                "deflateInit2 failed"
            }
            try {
                val out = ByteArray(deflateBound(stream.ptr, bytes.size.convert()).toInt())
                val written = bytes.usePinned { input ->
                    out.usePinned { output ->
                        stream.next_in = input.addressOf(0).reinterpret()
                        stream.avail_in = bytes.size.convert()
                        stream.next_out = output.addressOf(0).reinterpret()
                        stream.avail_out = out.size.convert()
                        val result = deflate(stream.ptr, Z_FINISH)
                        check(result == Z_STREAM_END) { "deflate failed ($result)" }
                        out.size - stream.avail_out.toInt()
                    }
                }
                out.copyOf(written)
            } finally {
                deflateEnd(stream.ptr)
            }
        }
    }
}

actual val platformDeflate: Deflate? = appleDeflate

private const val RAW_WINDOW_BITS = -15
private const val MEMORY_LEVEL = 8
