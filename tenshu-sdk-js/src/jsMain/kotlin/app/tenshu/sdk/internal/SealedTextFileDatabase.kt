package app.tenshu.sdk.internal

import org.tenshu.core.TByteArray
import org.tenshu.core.common.impl.TByteArrayDto
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.util.hkdfSha256
import org.tenshu.core.security.SyncCryptoManager

/**
 * The browser's file store, with every synced extracted text in it **sealed** (CS6-D1,
 * `drive-content-search.md` §27.6).
 *
 * The web reads another device's published text through the same slot and resolver as every other
 * platform (`ExtractedTextSlot`, on-demand resolution), and that resolver writes the opened blob to
 * the file store at `FileBytesPropertyWriter.textPath`. In a browser that store is the origin's
 * IndexedDB (`tenshu-sdk-files`), so without this a cache of every document's words would sit there
 * in the clear (deflated, which is no protection). This decorator seals what is written under
 * [TEXT_ROOTS] before it reaches IndexedDB and opens it on the way back, so the cache needs the realm
 * key to read, as the relay's copy does.
 *
 * ⚠⚠ **What it buys, and what it does not.** Reading the cache needs the personal realm's volume key,
 * derived per [INFO]. Where the browser keeps that key wrapped (a passkey), the cache is as closed as
 * the relay's ciphertext. Where it does not (no passkey yet: the derived keys sit in
 * `tenshu-sdk-secure` beside it), someone who can read the origin's storage can read both, as they can
 * already read every file this browser opened and every row it holds. The seal adds no plaintext,
 * which is the claim CS6-D1 makes; it is not a defence the rest of the origin's storage lacks.
 *
 * ⚠⚠ **No key, nothing stored.** A write under [TEXT_ROOTS] while the realm's keys are not in memory
 * is dropped, never written in the clear, and a read then answers "absent": the slot reads as not
 * fetched, and the next pass asks again.
 *
 * ⚠ The path is the AEAD's associated data, so a sealed blob copied to another content's path does
 * not open there. A move under [TEXT_ROOTS] (the resolver's partial → final promote) is therefore an
 * open-and-reseal, never a byte copy.
 */
internal class SealedTextFileDatabase(
    private val inner: FileDatabase,
    private val crypto: SyncCryptoManager,
    /** The personal realm's volume key, or `null` while the realm is not unlocked here. Read per call. */
    private val volumeKey: () -> ByteArray?,
) : FileDatabase by inner {

    private fun sealed(path: String): Boolean = TEXT_ROOTS.any { path.startsWith("$it/") }

    private fun key(): ByteArray? = volumeKey()?.let {
        hkdfSha256(ikm = it, salt = ByteArray(0), info = INFO.encodeToByteArray(), length = KEY_BYTES)
    }

    override fun writeRawByteArray(filePath: String, bytes: ByteArray) {
        if (!sealed(filePath)) return inner.writeRawByteArray(filePath, bytes)
        val key = key()
        if (key == null) {
            // ⚠⚠ Never in the clear. Any copy the path held is from a key this session cannot open.
            inner.deleteFile(filePath)
            return
        }
        inner.writeRawByteArray(filePath, crypto.encryptWithAad(bytes, key, filePath.encodeToByteArray()))
    }

    override fun writeByteArray(filePath: String, bytes: TByteArray) {
        if (!sealed(filePath)) return inner.writeByteArray(filePath, bytes)
        writeRawByteArray(filePath, bytes.get())
    }

    override fun readBytes(filePath: String): TByteArray? {
        if (!sealed(filePath)) return inner.readBytes(filePath)
        return opened(filePath)?.let(::TByteArrayDto)
    }

    override fun fileSize(filePath: String): Long? {
        if (!sealed(filePath)) return inner.fileSize(filePath)
        return opened(filePath)?.size?.toLong()
    }

    override fun readBytesRange(filePath: String, offset: Long, length: Int): ByteArray? {
        if (!sealed(filePath)) return inner.readBytesRange(filePath, offset, length)
        val all = opened(filePath) ?: return null
        if (offset >= all.size) return ByteArray(0)
        return all.copyOfRange(offset.toInt(), minOf(all.size.toLong(), offset + length).toInt())
    }

    override fun writeBytesRange(filePath: String, offset: Long, bytes: ByteArray) {
        if (!sealed(filePath)) return inner.writeBytesRange(filePath, offset, bytes)
        val existing = opened(filePath) ?: ByteArray(0)
        val end = (offset + bytes.size).toInt()
        val merged = if (end > existing.size) existing.copyOf(end) else existing.copyOf()
        bytes.copyInto(merged, offset.toInt())
        writeRawByteArray(filePath, merged)
    }

    override fun moveFile(fromPath: String, toPath: String) {
        if (!sealed(fromPath) && !sealed(toPath)) return inner.moveFile(fromPath, toPath)
        // ⚠ Through this class's own read and write: the path is bound into the seal.
        val bytes = readBytes(fromPath)?.get()
        if (bytes == null) {
            inner.deleteFile(fromPath)
            return
        }
        writeRawByteArray(toPath, bytes)
        inner.deleteFile(fromPath)
    }

    /** The opened bytes at [path], or `null` when absent, sealed under another key, or damaged. */
    private fun opened(path: String): ByteArray? {
        val stored = inner.readBytes(path)?.get() ?: return null
        val key = key() ?: return null
        return try {
            crypto.decryptWithAad(stored, key, path.encodeToByteArray())
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        /**
         * Where the text slots land (`FileBytesPropertyWriter.textPath`) and where a withdrawn blob waits
         * (`ExtractedTextSlot.withdrawnPath`). ⚠ A third text root added there must be added here, or
         * it is stored in the clear: `SealedTextFileDatabaseTest` pins both against those functions.
         */
        val TEXT_ROOTS: List<String> = listOf("/.text", "/.text-withdrawn")

        /** The HKDF label. ⚠ Changing it orphans every sealed blob in every browser (they read as absent). */
        const val INFO = "tenshu/web/extracted-text-cache/v1"

        private const val KEY_BYTES = 32
    }
}
