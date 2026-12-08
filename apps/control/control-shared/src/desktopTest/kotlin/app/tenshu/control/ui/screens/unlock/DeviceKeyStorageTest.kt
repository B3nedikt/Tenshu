package app.tenshu.control.ui.screens.unlock

import app.tenshu.control.data.KeyAtRest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What onboarding and Settings may say about where this device's keys are. The default copy promises
 * secure storage and a setup that survives a restart, so it may only show where that is true.
 */
class DeviceKeyStorageTest {

    @Test
    fun aLinuxDeviceWithItsKeyInTheKeyringKeepsTheDefaultCopy() {
        assertEquals(DeviceKeyStorage.SecureStorage, deviceKeyStorageFor("Linux", KeyAtRest.KEPT))
    }

    @Test
    fun aLinuxDeviceWithoutAKeyringIsToldItForgets() {
        assertEquals(DeviceKeyStorage.MemoryOnly, deviceKeyStorageFor("Linux", KeyAtRest.NO_KEYRING))
    }

    @Test
    fun aLinuxDeviceWithALockedKeyringIsToldToUnlockIt() {
        assertEquals(DeviceKeyStorage.KeyringLocked, deviceKeyStorageFor("Linux", KeyAtRest.KEYRING_LOCKED))
    }

    /** ⚠⚠ A keyring that answered and then failed may hold the key: it gets the notice that holds a fresh start back. */
    @Test
    fun aLinuxDeviceWhoseKeyringCouldNotBeReadIsTreatedLikeALockedOne() {
        assertEquals(DeviceKeyStorage.KeyringLocked, deviceKeyStorageFor("Linux", KeyAtRest.KEYRING_UNREADABLE))
    }

    /** ⚠⚠ An open keyring without this device's key is its own state: the key may be elsewhere, and nothing was minted. */
    @Test
    fun aLinuxDeviceWhoseKeyIsNotInTheKeyringIsToldSo() {
        assertEquals(DeviceKeyStorage.KeyMissing, deviceKeyStorageFor("Linux", KeyAtRest.KEY_MISSING))
    }

    @Test
    fun anOsWithNoCredentialStoreWiredIsToldItForgets() {
        assertEquals(DeviceKeyStorage.MemoryOnly, deviceKeyStorageFor("FreeBSD", KeyAtRest.NO_KEYRING))
    }

    /** Their wording is deliberately unchanged, whatever their store reports. */
    @Test
    fun macAndWindowsKeepTheirCopy() {
        for (os in listOf("Mac OS X", "Windows 11")) {
            for (state in KeyAtRest.entries) assertEquals(DeviceKeyStorage.SecureStorage, deviceKeyStorageFor(os, state), "$os / $state")
        }
    }

    /**
     * The memory-only copy must not make the two promises the default copy makes, in either language,
     * and no user-facing string added for it uses an em dash.
     */
    @Test
    fun theMemoryOnlyCopyPromisesNeitherSecureStorageNorSurvivingARestart() {
        val added = listOf(
            "device_protection_memory_only_title",
            "device_protection_memory_only_body",
            "device_protection_keyring_locked_title",
            "device_protection_keyring_locked_body",
            "settings_key_not_kept_headline",
            "settings_key_not_kept_support",
            "settings_keyring_locked_headline",
            "settings_keyring_locked_support",
            "welcome_key_missing_title",
            "welcome_key_missing_body",
            "welcome_key_missing_set_up_again",
            "welcome_key_missing_found",
            "welcome_key_missing_not_saved",
            "settings_key_missing_headline",
            "settings_key_missing_support",
        )
        for (dir in listOf("values", "values-de")) {
            val strings = strings(dir)
            for (name in added) {
                val text = strings[name] ?: error("$dir is missing $name")
                assertFalse("—" in text, "$dir/$name uses an em dash")
                assertFalse("secure storage" in text || "sicheren Speicher" in text, "$dir/$name promises secure storage")
                assertFalse("even after a restart" in text || "auch nach einem Neustart" in text, "$dir/$name promises to survive a restart")
            }
            assertTrue("secure storage" in strings.getValue("device_protection_body") || "sicheren Speicher" in strings.getValue("device_protection_body"))
        }
    }

    private fun strings(dir: String): Map<String, String> {
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "apps/control/control-shared/src/commonMain/composeResources/$dir/strings.xml") }
            .first { it.isFile }
        return Regex("""<string name="([^"]+)">(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(file.readText())
            .associate { it.groupValues[1] to it.groupValues[2] }
    }
}
