@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package org.tenshu.sdk.ios

import app.tenshu.ingest.backup.BackupDrainLease
import app.tenshu.ingest.backup.BackupDrainer
import app.tenshu.ingest.backup.DrainLeaseRecord
import app.tenshu.ingest.backup.DrainLeaseStore
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import org.tenshu.core.common.proxy.db.FileAdvisoryLock
import org.tenshu.core.common.proxy.db.sharedReplicaDirectory
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile
import platform.posix.usleep

/**
 * The one-drainer lease's record as a file in the shared App-Group container, beside the replica
 * and never in it (`photos-ios-standalone-library.md` §6.4). Device-local: it is no row of the
 * store, so it is never synced, and it outlives a store wipe and the removal of either app.
 *
 * ⚠⚠ The `flock` is held for one read and one write, never across a drain: iOS kills an app that
 * is suspended holding a lock in a shared container (`0xdead10cc`). That is also why the lease is a
 * record with a deadline. A lock that cannot be taken in [LOCK_ATTEMPTS] tries answers `null`,
 * which every caller reads as "not mine".
 */
class AppGroupDrainLeaseStore(
    private val directory: String = sharedReplicaDirectory(SUBDIRECTORY),
) : DrainLeaseStore {

    private val statePath get() = "$directory/$STATE_FILE"
    private val lockPath get() = "$directory/$LOCK_FILE"

    override fun <T> update(change: (DrainLeaseRecord) -> Pair<DrainLeaseRecord, T>): T? {
        NSFileManager.defaultManager.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
        repeat(LOCK_ATTEMPTS) {
            val lock = runCatching { FileAdvisoryLock.open(lockPath) }.getOrNull() ?: return null
            try {
                if (lock.tryLock()) {
                    try {
                        val current = read()
                        val (next, result) = change(current)
                        // ⚠ A record that could not be written was not changed: the caller's answer
                        // would describe a hold nobody else can see.
                        if (next != current && !write(next)) return null
                        return result
                    } finally {
                        lock.unlock()
                    }
                }
            } finally {
                lock.close()
            }
            usleep(LOCK_BACKOFF_MICROS)
        }
        return null
    }

    /** The record as it stands, without the lock. For a screen; never for a decision. */
    fun read(): DrainLeaseRecord =
        DrainLeaseRecord.decode(NSString.stringWithContentsOfFile(statePath, NSUTF8StringEncoding, null))

    private fun write(record: DrainLeaseRecord): Boolean {
        val bytes = record.encode().encodeToByteArray()
        val data = memScoped { NSData.create(bytes = allocArrayOf(bytes), length = bytes.size.convert()) }
        return data.writeToFile(statePath, atomically = true)
    }

    companion object {
        const val SUBDIRECTORY = "backup-drain"
        private const val STATE_FILE = "lease.state"
        private const val LOCK_FILE = "lease.lock"
        private const val LOCK_ATTEMPTS = 5
        private const val LOCK_BACKOFF_MICROS = 20_000u
    }
}

/**
 * One backup engine's claim on the device's photo-backup drain. ⚠ One per engine, not per
 * process: the token is what tells this engine's hold from an earlier launch's, and from an engine
 * of the same process that is being torn down.
 *
 * @param mayDrain whether [app] is the one that should drain here at all.
 */
fun appGroupDrainLease(
    app: BackupDrainer,
    mayDrain: suspend () -> Boolean = { true },
    store: DrainLeaseStore = AppGroupDrainLeaseStore(),
): BackupDrainLease = BackupDrainLease(
    app = app,
    store = store,
    token = NSUUID().UUIDString,
    now = { (NSDate().timeIntervalSince1970 * 1000.0).toLong() },
    mayDrain = mayDrain,
)
