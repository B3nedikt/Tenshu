package app.tenshu.hub

import app.tenshu.control.data.KeyWitness
import app.tenshu.control.data.WitnessedWrappingKeyStore
import app.tenshu.control.data.keepAside
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.Base64

/**
 * [WrappingKeyStore] backed by an owner-only file under the hub's data directory —
 * the Linux answer to the macOS Keychain-backed `KeychainWrappingKeyStore`.
 *
 * Why it exists: `DesktopMasterKeyStore` falls back to **in-memory** secrets when no
 * wrapping key source is available (the Linux desktop status quo), which means the
 * device re-pairs on every restart. A headless always-on node whose whole point is to
 * *survive reboots* (hub proposal §13 H1) cannot live with that, and a Pi has no OS
 * credential store to lean on.
 *
 * Posture (deliberate, documented): the wrapping key sits on the same disk as the
 * `secrets.enc` blob it protects, so at the *filesystem* level this is equivalent to
 * plaintext-at-rest key custody, gated only by POSIX permissions (0700 data dir,
 * 0600 key file). The disk-level at-rest answer for the Hub is **LUKS on the NVMe**
 * (hub proposal §12.1, ops-level, no code), exactly as recorded for the H3 full-replica
 * role — see `docs/sync/threat-model.md` T-C-17's hub note. What this buys over the
 * fallback is durability, not secrecy-from-root.
 *
 * ⚠⚠ A new key is made only when there are no saved secrets. With some on disk, a key that is gone or does not open them
 * is damage, and a new one would make a paired hub start as a device nobody knows. `null` instead, and the hub refuses to
 * start ([HubRuntime.assemble]), with every file where it was.
 */
class FileWrappingKeyStore(private val file: File) : WitnessedWrappingKeyStore {

    override fun loadOrCreate(witness: KeyWitness): ByteArray? = try {
        val existing = readExisting()
        when {
            witness.exists -> existing?.takeIf(witness::opensWith)
            existing != null -> existing
            file.exists() && keepAside(file) == null -> null
            else -> createFresh()
        }
    } catch (e: Exception) {
        System.err.println("[FileWrappingKeyStore] cannot load or create ${file.absolutePath} (${e.message})")
        null
    }

    override fun clear() {
        file.delete()
    }

    private fun readExisting(): ByteArray? {
        if (!file.exists()) return null
        // ⚠ What cannot be read (no permission, an IO error) throws. Only content that is no key is none.
        val text = file.readText().trim()
        return runCatching { Base64.getDecoder().decode(text) }.getOrNull()?.takeIf { it.size == WRAP_KEY_LEN }
    }

    private fun createFresh(): ByteArray {
        val fresh = ByteArray(WRAP_KEY_LEN).also { SecureRandom().nextBytes(it) }
        file.absoluteFile.parentFile.mkdirs()
        val tmp = File(file.absoluteFile.parentFile, file.name + ".tmp")
        tmp.writeText("")
        restrictToOwner(tmp)
        tmp.writeText(Base64.getEncoder().encodeToString(fresh))
        // ⚠ On disk before anything is sealed with it: a power cut must not leave secrets with no key.
        FileChannel.open(tmp.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return fresh
    }

    /** Best-effort `chmod 600` — non-POSIX filesystems (dev runs) are tolerated. */
    private fun restrictToOwner(file: File) {
        try {
            Files.setPosixFilePermissions(
                file.toPath(),
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        } catch (_: UnsupportedOperationException) {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        }
    }

    private companion object {
        const val WRAP_KEY_LEN = 32
    }
}
