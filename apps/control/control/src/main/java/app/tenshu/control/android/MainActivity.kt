package app.tenshu.control.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.fragment.app.FragmentActivity
import app.tenshu.control.ui.App
import app.tenshu.control.ui.navigation.Destination
import app.tenshu.ui.theme.TenshuTheme

/**
 * Hosts the Control Compose UI. Extends [FragmentActivity] (not the
 * bare `ComponentActivity` it used before this change) because
 * `androidx.biometric.BiometricPrompt` requires a `FragmentActivity` to
 * host the prompt — `AndroidBiometricUnlockDelegate` resolves this
 * activity via `LocalContext.current as FragmentActivity` inside
 * `rememberBiometricPromptHost()`.
 *
 * `FragmentActivity` extends `ComponentActivity`, so `enableEdgeToEdge()`
 * + `setContent { ... }` keep working unchanged.
 *
 * **Control's own deep links** ([EXTRA_DEEPLINK]): Control's notifications open a page here
 * (the notification center, the Sync surface). [App] applies one only when the app is in its
 * Active state. An already-running instance is handled via [onNewIntent] → [recreate].
 *
 * ⚠⚠ **Not a cross-app contract any more** (`control-settings-topics.md` ST-6). Another app opens a
 * page in Control through a settings topic, which reaches [App] in-process and is gated on who is in
 * front. This activity is the exported LAUNCHER, so any app can set the extra: it names only pages
 * that are harmless to land on, and must stay that way.
 */
class MainActivity : FragmentActivity() {

    /** The answer needs no handling: every poster checks the grant at post time. */
    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) maybeAskForNotifications()
        val deepLink = deepLinkFrom(intent)
        setContent {
            TenshuTheme {
                // The soft app-lock gate lives inside App() now (control-keep-device-unlocked.md
                // §4.2) — it wraps only the active app UI, so it never stacks over the
                // LockedScreen / onboarding.
                App(deepLink = deepLink)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Re-launch with the new intent so a deep link applied to an
        // already-running Control takes effect (recompose from onCreate).
        recreate()
    }

    /**
     * Asks, **once**, for `POST_NOTIFICATIONS` on Android 13+.
     *
     * ⚠⚠ **Control is the process that posts for the whole suite.** It owns the alarm, so it posts
     * Calendar's reminders (`AndroidNotificationPresenter`, CA-5f), plus pairing requests, the
     * schema-fence warning and the foreground-service text. A permission is per-app, so no other
     * app can ask on Control's behalf — and nothing here asked, so on Android 13+ every one of
     * those was silently dropped: an app targeting 33+ starts with notifications **off** until it
     * requests them.
     *
     * ⚠ Asked here, on a genuine launch of Control, because Control is where a user goes to set the
     * suite up — the moment the prompt is understood. Guarded by a pref so a refusal is not a
     * prompt on every launch; the system stops showing the dialog after two refusals anyway, and
     * the user can still turn it on in Settings.
     */
    private fun maybeAskForNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)) return
        prefs.edit { putBoolean(KEY_ASKED_NOTIFICATIONS, true) }
        runCatching { requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    private fun deepLinkFrom(intent: Intent?): Destination? =
        when (intent?.getStringExtra(EXTRA_DEEPLINK)) {
            DEEPLINK_NOTIFICATIONS -> Destination.Notifications
            DEEPLINK_SYNC -> Destination.Sync
            DEEPLINK_MODELS -> Destination.Models
            else -> null
        }

    companion object {
        private const val PREFS = "tenshu_control_permissions"
        private const val KEY_ASKED_NOTIFICATIONS = "asked_post_notifications"

        /** Control's own deep links, from its notifications. ⚠ Mirrored in `AndroidPendingRequestNotifier`. */
        const val EXTRA_DEEPLINK = "app.tenshu.control.deeplink"

        /** Internal deep link — a central-notifications OS alert opens the center (§4.3.4). */
        const val DEEPLINK_NOTIFICATIONS = "notifications"

        /** Internal deep link — the host-pairing FGS notification opens the Sync surface so
         *  the app-global approval modal (control-pairing-ux.md §3.5 / Phase 1.5) shows. */
        const val DEEPLINK_SYNC = "sync"

        /** Internal deep link: an app turned features on, and the notice opens Settings → Models (OB-D6). */
        const val DEEPLINK_MODELS = "models"
    }
}
