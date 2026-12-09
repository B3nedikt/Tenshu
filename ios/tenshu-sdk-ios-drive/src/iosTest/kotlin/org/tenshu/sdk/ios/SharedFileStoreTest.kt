@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import app.tenshu.drive.data.platformSharedFileStore
import app.tenshu.drive.data.sweepSharedFileLeftovers
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.dataWithContentsOfFile
import platform.posix.memcpy
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The iOS private file a shared file is written to: exact bytes, and nothing left afterwards. */
class SharedFileStoreTest {

    @Test
    fun aFileIsWrittenExactlyAndDeletedWithItsDirectory() {
        val store = platformSharedFileStore()
        val first = ByteArray(300_000) { (it * 31).toByte() }
        val second = ByteArray(17) { 0x5A }

        val writer = assertNotNull(store.create("notes.txt"))
        assertTrue(writer.write(first))
        assertTrue(writer.write(second))
        assertTrue(writer.close())
        assertTrue(writer.close(), "closing twice is harmless")
        assertFalse(writer.write(second), "a closed file takes no more bytes")

        assertEquals("notes.txt", writer.path.substringAfterLast('/'))
        assertContentEquals(first + second, read(writer.path))

        store.delete(writer.path)

        val manager = NSFileManager.defaultManager
        assertFalse(manager.fileExistsAtPath(writer.path))
        assertFalse(manager.fileExistsAtPath(writer.path.substringBeforeLast('/')))
    }

    @Test
    fun aLeftoverFromAKilledProcessIsSweptAndARecentFileIsNot() {
        val manager = NSFileManager.defaultManager
        val root = NSTemporaryDirectory().trimEnd('/')
        val old = "$root/shared-open-test-old-${NSUUID().UUIDString}"
        val recent = "$root/shared-open-test-recent-${NSUUID().UUIDString}"
        listOf(old, recent).forEach {
            manager.createDirectoryAtPath(it, withIntermediateDirectories = false, attributes = null, error = null)
        }
        manager.setAttributes(
            mapOf<Any?, Any?>(NSFileModificationDate to NSDate.dateWithTimeIntervalSinceNow(-7200.0)),
            ofItemAtPath = old,
            error = null,
        )

        sweepSharedFileLeftovers(olderThanSeconds = 3600.0)

        assertFalse(manager.fileExistsAtPath(old))
        assertTrue(manager.fileExistsAtPath(recent))
        manager.removeItemAtPath(recent, error = null)
    }

    private fun read(path: String): ByteArray {
        val data = assertNotNull(NSData.dataWithContentsOfFile(path))
        val out = ByteArray(data.length.toInt())
        out.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        return out
    }
}
