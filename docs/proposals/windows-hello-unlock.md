# Windows Hello unlock for Control

**Status:** planned for the release after the first Microsoft Store submission. Until then Settings
hides **Unlock** and **Advanced → Security** on Windows (`unlockSettingsShown`, `BuildFeatures.kt`).
Nothing below is built. Claims marked *(unverified)* must be settled by the P0 spike.

## 1. What macOS has, and Windows lacks

Three seams, all bound by OS in `apps/control/control-shared-proxy/.../di/PlatformProxyModule.kt`:

| Seam | Role | macOS | Windows today |
|------|------|-------|---------------|
| `BiometricUnlockDelegate` | **hard** unlock: releases the wrap-key that seals the recovery phrase (`BIOMETRIC_WRAPPER`, A1/A9) | `DesktopBiometricUnlockDelegate` → Keychain item gated on Touch ID / password per read | dormant (`isAvailable()` false) |
| `AppLockAvailability` (`DesktopAppLock`) | **soft** app lock, "Require unlock"; no key | `LAContext` / embedded Touch ID | unavailable |
| `Reauthenticator` | re-auth before irreversible actions | same `DesktopAppLock` | ⚠ `Unavailable` passes through: revealing the phrase, forgetting a device and turning encryption off are not gated on Windows |

⚠ The "Encrypt on unlock only" switch is `enabled = requireUnlock && available`, so on Windows a user
who already has a passphrase wrapper cannot turn it off. Hiding the page avoids the trap for now; the
fix (allow turning off when a wrapper exists) belongs in this work.

## 2. Design

- **Soft lock and re-auth:** `UserConsentVerifier` through
  `IUserConsentVerifierInterop::RequestVerificationForWindowAsync(HWND, …)`, so the prompt is owned by
  Control's window. New `libs/windows-helpers/.../WindowsUserConsent.kt`.
- **Hard unlock:** a Windows Hello key (`KeyCredentialManager`), **never** a consent prompt in front of
  a DPAPI-protected key (§3). Enroll: create credential `app.tenshu.control.unlock`, sign a random
  32-byte challenge, HKDF-SHA256 the signature into a key that AES-GCM-seals the wrap-key
  (`hello-wrap.bin`). Unlock: open, sign the same challenge, derive, decrypt. Requires deterministic
  signatures (RSA-2048 PKCS#1 v1.5 is) *(unverified)*. Credential not found (PIN removed, Hello reset)
  → `KeyInvalidated`, which the UI already handles.
- **From the JVM:** FFM over raw WinRT vtables, as `WindowsSyncRootManager` already does on JDK 25
  (`RoGetActivationFactory`, HSTRING, `IAsyncInfo` polling). Fallback: a verb on the .NET tray agent,
  at the cost of key bytes crossing stdout.
- **Threading and window:** a dedicated thread (STA or MTA decided by the spike), never the AWT
  thread; the HWND from `ComposeWindow.windowHandle` via a desktop `BiometricPromptHost(hwnd)`.
  `KeyCredentialManager` has no owner-window interop, so its prompt may open behind Control
  *(unverified; main spike risk)*.
- **When Hello cannot run** (no PIN, policy, RDP *(unverified)*, no TPM → software key
  *(unverified)*): `NotAvailable`, and the passphrase stays. The passphrase floor (`UNLOCK_WRAPPER`)
  always remains.

## 3. Security posture

- A consent prompt in front of a DPAPI-held key is **not** a gate: any same-user process (AD3) can call
  `CryptUnprotectData` and skip it, which would quietly make "Encrypt on unlock only" + Hello as weak
  as headless mode. Only the Hello-key design is acceptable for the hard unlock.
- A soft gate is fine for the app lock and re-auth, which hold no key, exactly as on macOS.
- **Threat-model amendment in the same PR** (House Rule 2): A15 ("no Windows biometric gate yet"),
  T-C-17's Windows paragraph, and the A21 paragraph (DPAPI baseline unchanged; software-key caveat).

## 4. Phases (about 4–6 days)

- **P0 spike (1–1.5 d, real device, packaged MSIX):** a `windows-helpers` spike task like `cfapiSpike`.
  Consent prompt in front of Control's HWND; create/open/sign a `KeyCredential` and assert two
  signatures are equal; whether its prompt opens behind Control; availability with no PIN, over RDP,
  and outside MSIX. Go/no-go on FFM vs the tray-agent verb.
- **P1 (0.5 d):** `WindowsUserConsent` and `WindowsHelloKey` in `:windows-helpers`, house style (FFM in
  a lazily loaded private class, null means no); headless tests pinning IIDs, vtable slots, enums.
- **P2 (0.5–1 d):** Windows in-process local auth in `DesktopAppLock.kt`, wired by OS; extend
  `LockPromptFlowTest` / `DesktopAppLockTest`.
- **P3 (1–1.5 d):** `WindowsHelloUnlockDelegate : BiometricUnlockDelegate` with KDF and file format as
  seams; HWND on `BiometricPromptHost`; tests like `DesktopBiometricUnlockDelegateTest` (mapping,
  invalidation, corrupt blob, `clear()` removes key and file).
- **P4 (0.5 d):** copy, threat-model amendment, `desktop-windows-port.md` §3.8,
  `desktop-masterkeystore.md` §5; set `unlockSettingsShown` true on Windows.

Device checks: enroll then cold-start unlock; cancel; retries exhausted falls back to the passphrase;
PIN removed reads as `KeyInvalidated`; lock firing while Control is minimised or in the tray; RDP;
turning encryption off asks for re-auth.

## 5. Copy on Windows

Name **Windows Hello** in `settings_unlock_support`, `unlock_settings_headline` / `_available` /
`_enabled` / `_unavailable`, `security_require_unlock_support` (today "fingerprint, face, or device
PIN"), `security_require_unlock_unavailable` (point to Settings → Accounts → Sign-in options) and
`locked_use_biometric_instead`. The `*_system_reason` strings are macOS sentence fragments and need
full-sentence Windows variants. `app_lock_touch_id_hint` and `app_lock_use_password` must not show on
Windows.

## 6. Open questions

1. Does the Hello key prompt open behind Control, and is bringing the credential dialog forward
   acceptable?
2. Are signatures deterministic on every provider? If not, use NCrypt encrypt/decrypt through the
   Microsoft Passport KSP.
3. Is a software-only Hello key (no TPM) acceptable for the hard unlock? Recommendation: yes for user
   presence, documented in the threat model; no soft gate for anything holding a key.
4. Does it work outside MSIX (dev runs)?
5. Windows Hello for Business policy and roaming profiles.
