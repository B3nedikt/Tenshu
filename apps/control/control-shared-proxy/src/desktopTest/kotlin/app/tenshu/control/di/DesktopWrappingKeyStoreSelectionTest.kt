package app.tenshu.control.di

import app.tenshu.control.data.DpapiWrappingKeyStore
import app.tenshu.control.data.FakeKeyring
import app.tenshu.control.data.KeychainWrappingKeyStore
import app.tenshu.control.data.NoWrappingKeyStore
import app.tenshu.control.data.SecretServiceWrappingKeyStore
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame

/**
 * Which credential store each desktop OS keeps its wrapping key in. Linux used to reach the
 * in-memory store through an `else`; it is named now, and so is everything that is not one of the three.
 */
class DesktopWrappingKeyStoreSelectionTest {

    private val dir: File = Files.createTempDirectory("key-store-selection").toFile()
    private val pkg = "app.tenshu.control.desktop"

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun theOsFamilyIsReadFromTheJvmsOsName() {
        assertEquals(DesktopOsFamily.MAC, DesktopOsFamily.of("Mac OS X"))
        assertEquals(DesktopOsFamily.WINDOWS, DesktopOsFamily.of("Windows 11"))
        assertEquals(DesktopOsFamily.LINUX, DesktopOsFamily.of("Linux"))
        assertEquals(DesktopOsFamily.OTHER, DesktopOsFamily.of("FreeBSD"))
        assertEquals(DesktopOsFamily.OTHER, DesktopOsFamily.of(""))
    }

    @Test
    fun linuxKeepsItsKeyInTheLoginKeyring() {
        val keyring = FakeKeyring()
        val store = desktopWrappingKeyStore(DesktopOsFamily.LINUX, pkg, dir, explicitRoot = null, secretService = keyring)

        assertIs<SecretServiceWrappingKeyStore>(store)
        assertNotNull(store.loadOrCreate())
        // The same per-data-root name the Keychain item has, so a dev run never shares the installed app's key.
        assertEquals("app.tenshu.control.desktop.master-key-store", keyring.items.single().attributes["service"])
    }

    @Test
    fun aLinuxControlWithItsOwnDataRootHasItsOwnItem() {
        val keyring = FakeKeyring()
        desktopWrappingKeyStore(DesktopOsFamily.LINUX, pkg, dir, explicitRoot = null, secretService = keyring).loadOrCreate()
        desktopWrappingKeyStore(DesktopOsFamily.LINUX, pkg, dir, explicitRoot = File("/tmp/tenshu-dev"), secretService = keyring).loadOrCreate()

        assertEquals(2, keyring.items.map { it.attributes["service"] }.toSet().size)
    }

    /** The two stores that existed before Linux was named must be the ones they were. */
    @Test
    fun macKeepsTheKeychain_windowsKeepsDpapi_andAnUnknownOsKeepsNothing() {
        val keyring = FakeKeyring()
        assertIs<KeychainWrappingKeyStore>(desktopWrappingKeyStore(DesktopOsFamily.MAC, pkg, dir, explicitRoot = null, secretService = keyring))
        assertIs<DpapiWrappingKeyStore>(desktopWrappingKeyStore(DesktopOsFamily.WINDOWS, pkg, dir, explicitRoot = null, secretService = keyring))
        assertEquals(0, keyring.openConnections + keyring.unlockRequests + keyring.creates, "neither asks the Secret Service anything")
        assertSame(NoWrappingKeyStore, desktopWrappingKeyStore(DesktopOsFamily.OTHER, pkg, dir, explicitRoot = null, secretService = keyring))
    }
}
