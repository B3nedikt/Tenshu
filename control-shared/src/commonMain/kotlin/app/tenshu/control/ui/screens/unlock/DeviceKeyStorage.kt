package app.tenshu.control.ui.screens.unlock

import androidx.compose.runtime.Composable

/**
 * Where this device keeps its keys between launches, as far as the copy that describes it needs to
 * know. [DeviceProtectionStep] promises secure storage and survival across a restart; that is true
 * for [SecureStorage] only.
 */
enum class DeviceKeyStorage {
    /** The platform's credential store holds the keys (Android Keystore, Keychain, DPAPI, a Linux keyring). */
    SecureStorage,

    /** No credential store could be used: the keys are in memory and gone after a restart. */
    MemoryOnly,

    /**
     * A keyring exists but could not be opened or read: it stayed locked, or a call on it failed. It may
     * hold this device's keys already; they cannot be read or saved now.
     */
    KeyringLocked,

    /**
     * The keyring is open, and this device has saved keys that no key in it opens. The key may be
     * gone, or in a keyring this session does not use. Nothing was changed; the keys of this launch
     * are in memory until the user says the old ones are gone ([rememberDeviceKeyStartOver]).
     */
    KeyMissing,
}

/** What the deliberate step of a [DeviceKeyStorage.KeyMissing] device did. */
enum class DeviceKeyStartOverOutcome {
    /** The old keys were given up (their file is kept under another name) and this device keeps its keys again. */
    StartedOver,

    /** A key that opens the saved keys is there now. Nothing was changed: quit and reopen to have the setup back. */
    KeyFound,

    /** Nothing was given up and nothing is kept: the keyring is locked, unreachable, or refused. */
    Failed,
}

/**
 * This device's [DeviceKeyStorage].
 *  - **Android:** always [DeviceKeyStorage.SecureStorage].
 *  - **Desktop:** what the proxy's key store found at start. Only Linux reports anything else today
 *    (`docs/proposals/desktop-linux-port.md` §3.2).
 */
@Composable
expect fun rememberDeviceKeyStorage(): DeviceKeyStorage

/**
 * The step a [DeviceKeyStorage.KeyMissing] device takes when the user says its old keys are gone:
 * the saved ones are kept under another name and the keyring keeps this device's keys from then on.
 * ⚠ It blocks on the keyring, so call it off the UI thread. It never throws, and answers
 * [DeviceKeyStartOverOutcome.Failed] wherever [DeviceKeyStorage.KeyMissing] cannot occur.
 */
@Composable
expect fun rememberDeviceKeyStartOver(): () -> DeviceKeyStartOverOutcome
