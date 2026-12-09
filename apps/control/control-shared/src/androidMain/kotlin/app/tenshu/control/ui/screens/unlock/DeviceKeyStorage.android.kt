package app.tenshu.control.ui.screens.unlock

import androidx.compose.runtime.Composable

/** The Android Keystore always holds the keys. */
@Composable
actual fun rememberDeviceKeyStorage(): DeviceKeyStorage = DeviceKeyStorage.SecureStorage

/** Android's keys are in the Keystore: there is no missing-key state to leave. */
@Composable
actual fun rememberDeviceKeyStartOver(): () -> DeviceKeyStartOverOutcome = { DeviceKeyStartOverOutcome.Failed }
