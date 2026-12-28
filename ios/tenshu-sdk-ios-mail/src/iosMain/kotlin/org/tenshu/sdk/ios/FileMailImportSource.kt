@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import app.tenshu.mail.data.MailImportSource
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSFileHandle
import platform.Foundation.closeFile
import platform.Foundation.fileHandleForReadingAtPath
import platform.Foundation.readDataOfLength
import platform.posix.memcpy

/**
 * A file the user chose to import, read in [CHUNK_BYTES] pieces so an export of gigabytes is never
 * held whole (`MailImportSource`; `mail-private-email-service.md` §3.9 *Importing mail*).
 *
 * ⚠ [path] is the shell's own copy of the picked file, not the picker's security-scoped URL: the
 * import reads the file twice (once to ask about it, then to import it), from coroutines that
 * outlive the picker callback, so scoped access could end between the reads.
 *
 * ⚠ No Thunderbird index: the document picker grants the one file picked, never the `Name.msf`
 * beside it, so read state is taken from the messages' own headers alone, and an IMAP offline copy
 * is imported whole (`isServerCopy` stays false).
 */
internal class FileMailImportSource(private val path: String) : MailImportSource {

    override suspend fun read(onChunk: suspend (chunk: ByteArray, length: Int) -> Unit) {
        val handle = NSFileHandle.fileHandleForReadingAtPath(path) ?: error("cannot open the file to import")
        try {
            while (true) {
                // ⚠⚠ The pool is what keeps this bounded: `readDataOfLength` returns an
                // autoreleased `NSData`, and a worker thread with no run loop frees none until it
                // ends, so an export would otherwise be held whole (`IosFileDatabase.readBytesRange`).
                // The bytes are copied out before the pool pops; `onChunk` suspends, so it runs after.
                val chunk = autoreleasepool {
                    val data = handle.readDataOfLength(CHUNK_BYTES.convert())
                    val length = data.length.toInt()
                    if (length == 0) return@autoreleasepool null
                    ByteArray(length).also { bytes ->
                        bytes.usePinned { pinned -> memcpy(pinned.addressOf(0), data.bytes, length.convert()) }
                    }
                } ?: break
                onChunk(chunk, chunk.size)
            }
        } finally {
            handle.closeFile()
        }
    }

    private companion object {
        const val CHUNK_BYTES = 1 shl 20
    }
}
