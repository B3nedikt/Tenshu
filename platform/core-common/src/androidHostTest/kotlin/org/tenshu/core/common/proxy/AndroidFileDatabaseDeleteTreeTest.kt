package org.tenshu.core.common.proxy

import android.content.ContextWrapper
import java.io.File
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** ⚠⚠ A removed member's cleanup deletes the realm's directory: a link in it is removed, never followed. */
class AndroidFileDatabaseDeleteTreeTest {

    private val sandbox: File = createTempDirectory("android-file-db-delete-tree").toFile()
    private val filesDir: File = File(sandbox, "files").apply { mkdirs() }
    private val db = AndroidFileDatabaseImpl(
        object : ContextWrapper(null) {
            override fun getFilesDir(): File = this@AndroidFileDatabaseDeleteTreeTest.filesDir
            override fun getDataDir(): File = sandbox
        }
    )

    @AfterTest
    fun cleanUp() {
        sandbox.deleteRecursively()
    }

    @Test
    fun aLinkIsRemovedAndItsTargetKept() {
        val outside = File(sandbox, "outside").apply { mkdirs() }
        File(outside, "keep").writeBytes(byteArrayOf(9))
        db.writeRawByteArray("/.shared/realm/file", byteArrayOf(1))
        val realm = File(db.contentRoot(), ".shared/realm")
        assertTrue(realm.isDirectory)
        Files.createSymbolicLink(File(realm, "link").toPath(), outside.toPath())
        val linkedRealm = File(realm.parentFile, "linked")
        Files.createSymbolicLink(linkedRealm.toPath(), outside.toPath())

        assertTrue(db.deleteTree("/.shared/realm"))
        assertTrue(db.deleteTree("/.shared/linked"))

        assertTrue(File(outside, "keep").exists(), "a link was followed out of the store")
        assertFalse(realm.exists())
        assertFalse(Files.isSymbolicLink(linkedRealm.toPath()))
    }
}
