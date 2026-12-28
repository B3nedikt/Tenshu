package org.tenshu.file.proxy

import org.tenshu.core.common.storage.AppUploadStaging
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.ConcurrentHashMap

/**
 * The files the desktop's `UploadSourceFile` / `ReplaceSourceFile` may read
 * (`file-streaming-upload.md` D5). Two kinds, both by name:
 *
 * - one **offered** by code in the proxy's own process that holds the file, for the length of
 *   one upload ([offering]);
 * - one another app **staged** for upload, in the directory [staged] opens from.
 *
 * ⚠⚠ The op takes a **name, never a path**. It is reachable by every app connected to the
 * proxy, and a path would let any of them have the proxy read, and upload into the realm,
 * whatever file the proxy's process can open.
 *
 * ⚠ One instance per proxy, shared by whoever offers and by the op: two instances never meet,
 * and every upload by name is then refused.
 */
class OfferedSourceFiles(private val staged: AppUploadStaging? = null) {

    /** A source opened for one upload; [release] it when the upload is over, however it ends. */
    internal class Opened(val channel: SeekableByteChannel, private val onRelease: () -> Unit) {
        fun release() {
            runCatching { channel.close() }
            onRelease()
        }
    }

    private val offered = ConcurrentHashMap<String, () -> SeekableByteChannel>()

    /**
     * Offers the file [open] opens under [name] while [upload] runs, and withdraws it however
     * that ends. [open] is called once per upload that names it, and the channel is closed by
     * the op.
     */
    suspend fun <T> offering(name: String, open: () -> SeekableByteChannel, upload: suspend () -> T): T {
        check(offered.putIfAbsent(name, open) == null) { "'$name' is already offered to an upload" }
        try {
            return upload()
        } finally {
            offered.remove(name)
        }
    }

    /**
     * The file behind [name], opened, or `null` when nothing is offered or staged under it now.
     *
     * ⚠ A staged file is removed when its upload is over: it is plaintext outside the store,
     * and the app that staged it may be gone by then.
     */
    internal fun open(name: String): Opened? {
        offered[name]?.let { return Opened(it()) {} }
        val staging = staged ?: return null
        return staging.open(name)?.let { Opened(it) { staging.discard(name) } }
    }
}
