package app.tenshu.control.ui.screens.unlock

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import app.tenshu.control.data.DeviceKeyStartOver
import app.tenshu.control.data.KeyAtRest
import app.tenshu.control.data.KeyAtRestSource
import app.tenshu.control.data.StartOver
import org.koin.mp.KoinPlatform

/**
 * Read from the running proxy graph, where there is one. A screen composed without it (a layout
 * test, a preview) is not a device to warn about, and reads as [DeviceKeyStorage.SecureStorage].
 */
@Composable
actual fun rememberDeviceKeyStorage(): DeviceKeyStorage = remember {
    val keyAtRest = KoinPlatform.getKoinOrNull()?.getOrNull<KeyAtRestSource>()?.keyAtRest() ?: KeyAtRest.KEPT
    deviceKeyStorageFor(System.getProperty("os.name").orEmpty(), keyAtRest)
}

/** The proxy graph's start over, where there is one; a screen composed without it changes nothing. */
@Composable
actual fun rememberDeviceKeyStartOver(): () -> DeviceKeyStartOverOutcome = remember {
    val startOver = KoinPlatform.getKoinOrNull()?.getOrNull<DeviceKeyStartOver>()
    return@remember {
        when (runCatching { startOver?.startOver() }.getOrNull()) {
            StartOver.STARTED_OVER -> DeviceKeyStartOverOutcome.StartedOver
            StartOver.KEY_FOUND -> DeviceKeyStartOverOutcome.KeyFound
            StartOver.FAILED, null -> DeviceKeyStartOverOutcome.Failed
        }
    }
}

/**
 * What the copy may say on [osName], given what the key store found.
 *
 * ⚠ macOS and Windows always read as [DeviceKeyStorage.SecureStorage], also in their own in-memory
 * fallback (`security` or DPAPI unavailable). Their wording is unchanged by the Linux port; telling
 * those users is a change of its own, with copy that does not speak of a keyring.
 */
internal fun deviceKeyStorageFor(osName: String, keyAtRest: KeyAtRest): DeviceKeyStorage {
    val macOrWindows = osName.startsWith("Mac", ignoreCase = true) || osName.startsWith("Windows", ignoreCase = true)
    return when {
        macOrWindows -> DeviceKeyStorage.SecureStorage
        keyAtRest == KeyAtRest.KEPT -> DeviceKeyStorage.SecureStorage
        // Locked or unreadable: either way a key may be there, and the copy says how to get it back.
        keyAtRest == KeyAtRest.KEYRING_LOCKED || keyAtRest == KeyAtRest.KEYRING_UNREADABLE -> DeviceKeyStorage.KeyringLocked
        keyAtRest == KeyAtRest.KEY_MISSING -> DeviceKeyStorage.KeyMissing
        else -> DeviceKeyStorage.MemoryOnly
    }
}
