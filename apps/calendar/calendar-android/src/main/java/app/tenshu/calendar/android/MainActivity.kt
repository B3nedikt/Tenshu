package app.tenshu.calendar.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import app.tenshu.calendar.android.reminders.ReminderHandoff
import app.tenshu.calendar.android.widget.CalendarWidget
import app.tenshu.calendar.ui.App
import app.tenshu.calendar.ui.interop.IcsOpenRelay
import app.tenshu.calendar.ui.interop.icsUri
import app.tenshu.calendar.ui.interop.readOpenedIcs
import app.tenshu.notify.AlertIntents
import app.tenshu.notify.AndroidHeldAlertPresenter
import org.koin.android.ext.android.getKoin
import org.koin.android.ext.android.inject
import org.tenshu.core.common.app.OpenTargetInbox
import org.tenshu.core.common.app.OpenTargetIntents
import kotlinx.coroutines.launch
import app.tenshu.ui.theme.TenshuTheme

// Calendar's Android entry point (calendar-app.md CA-2b). ComponentActivity
// provides ViewModelStore / SavedState / Lifecycle owners for free, so the shell is just
// TenshuTheme { App() }.
class MainActivity : ComponentActivity() {

    /**
     * The notification payload that brought us here (CA-5f).
     *
     * ⚠⚠ Held in state and refreshed from [onNewIntent], not read once in
     * [onCreate]. Calendar's launcher activity is `singleTask` by default only in
     * the sense that Android reuses the existing instance — so a second reminder
     * tapped while the app is open arrives through `onNewIntent` and would
     * otherwise be silently dropped.
     */
    private var tapPayload by mutableStateOf<String?>(null)

    /**
     * `.ics` files Android handed us — *Open with* on a file, or *Share* from a mail
     * client (CA-6d).
     *
     * ⚠⚠ A relay rather than a second `mutableStateOf`, because the launch intent is
     * read here *before* `setContent` has run and there is nothing collecting yet.
     * `IcsOpenRelay` replays one emission for exactly that; a state field would work
     * too, but the desktop shell has the same problem with no composition to hold
     * state in, and one answer beats two.
     */
    private val icsOpens = IcsOpenRelay()

    /**
     * Where a cross-app open goes (`control-cross-app-open.md` TT-1c).
     *
     * ⚠⚠ Resolved from Koin rather than constructed here: the *same* inbox is what the transport
     * pushes a warm request into, so a second instance would make the running-app path deliver to
     * something nobody collects — and that path is the silent one, since a cold start visibly
     * launches the app either way.
     */
    private val openTargets: OpenTargetInbox by lazy { getKoin().get() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        tapPayload = intent?.getStringExtra(AlertIntents.EXTRA_TAP_PAYLOAD)
        // ⚠⚠ **Only on a genuine launch.** A rotation recreates this activity and
        // hands it the *same* launch intent, so an unguarded read would re-deliver a
        // `.ics` the user has already imported and put the chooser back up over
        // whatever they were doing — possibly importing the same file a second time,
        // into a second calendar. `savedInstanceState` is the only thing here that
        // distinguishes the two, since `setIntent` does not survive recreation.
        if (savedInstanceState == null) intent?.let(::readIcs)
        // ⚠ Guarded like `readIcs` and for the same reason: a rotation re-delivers the launch
        // intent, and re-opening the editor over whatever the user had moved on to is the same
        // class of bug as re-importing a `.ics`.
        if (savedInstanceState == null) intent?.let(::readOpenTarget)
        setContent {
            TenshuTheme {
                App(
                    tapPayload = tapPayload,
                    openedIcsFiles = icsOpens.files,
                    // ⚠⚠ `unhandledTargets`: the back stack outlives a rotation (`CalendarNavState`),
                    // and `targets` would replay the last open into it, reopening that editor.
                    openTargets = this@MainActivity.openTargets.unhandledTargets,
                )
            }
        }
    }

    /**
     * ⚠ `lifecycleScope`, so a read still in flight when the user leaves is cancelled
     * rather than delivering into a dead composition.
     *
     * ⚠⚠ No-ops for an ordinary launch — [icsUri] returns `null` for the
     * `ACTION_MAIN` intent the launcher sends, which is what stops the import sheet
     * appearing every time the app is opened.
     */
    private fun readIcs(intent: Intent) {
        val uri = intent.icsUri() ?: return
        lifecycleScope.launch { icsOpens.deliver(contentResolver.readOpenedIcs(uri)) }
    }

    /**
     * Coming to the foreground refreshes the held reminders, then asks for the notification
     * permission if there is a reminder to show and the user has never been asked.
     *
     * ⚠ The refresh comes first because it is what tells whether any reminder exists. An
     * existing user, or one whose reminders sync in from another device, never passes through
     * "the first reminder saved", so the ask cannot hang off that.
     * ⚠ It also runs every time for a second reason: a user who has just allowed notifications
     * in system settings comes back through here, and only a refresh confirms the handoff.
     */
    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            reminderHandoff.refresh()
            // ⚠ The refresh can take seconds against a cold Control. Asking after the user has
            // left would spend the one ask on a dialog nobody saw.
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) maybeAskForNotifications()
        }
    }

    private val reminderHandoff: ReminderHandoff by inject()
    private val heldAlerts: AndroidHeldAlertPresenter by inject()


    /**
     * Asks, **once**, on Android 13 and up, and only while this app holds a reminder.
     *
     * Until it is granted this app confirms nothing and Control posts the reminders, so a
     * refusal loses none. ⚠ The grant is followed by a refresh: nothing else would confirm
     * until the next signal.
     */
    private fun maybeAskForNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (heldAlerts.heldCount() == 0) return
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)) return
        prefs.edit { putBoolean(KEY_ASKED_NOTIFICATIONS, true) }
        runCatching { requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) lifecycleScope.launch { reminderHandoff.refresh() }
        }

    /**
     * ⚠⚠ **The widget's other refresh trigger, and the reason it exists.** The OS
     * ticks `updatePeriodMillis` at best every 30 minutes and not at all while the
     * device sleeps, so a widget that only waited for that would show a stale
     * agenda right after the user had edited it. Leaving the app is the moment
     * their calendar is most likely to have changed.
     *
     * ⚠ `onStop`, not `onPause`: a transient pause (a permission dialog, the
     * notification shade) is not the user leaving, and redrawing on every one of
     * those would cross IPC for nothing.
     */
    override fun onStop() {
        super.onStop()
        lifecycleScope.launch { CalendarWidget.refresh(applicationContext) }
    }

    /**
     * The cold-start half of a cross-app open (CO-D3): Control could not deliver over IPC because
     * this app was not running, so the target rode the launch itself.
     *
     * ⚠ No-ops for an ordinary launch — the extra is simply absent.
     */
    private fun readOpenTarget(intent: Intent) {
        OpenTargetIntents.targetFrom(intent) { getKoin().get() }?.let(openTargets::deliver)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // ⚠⚠ Load-bearing, and easy to miss: Control only mints a launch ticket when the app is
        // NOT connected — but a process can be alive and unconnected (Control's own `BIND_AUTO_
        // CREATE` rebind restarts it without a transport), so a launch can perfectly well reuse a
        // live activity. Reading only in `onCreate` would make that case a silent no-op.
        readOpenTarget(intent)
        tapPayload = intent.getStringExtra(AlertIntents.EXTRA_TAP_PAYLOAD)
        // ⚠ The same reason `tapPayload` is refreshed here: a `.ics` opened while
        // Calendar is already running reuses this instance and never reaches
        // `onCreate`, so reading only there would make the intent filter work exactly
        // once per app launch.
        readIcs(intent)
    }

    private companion object {
        const val PREFS = "calendar_shell"
        const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
    }
}
