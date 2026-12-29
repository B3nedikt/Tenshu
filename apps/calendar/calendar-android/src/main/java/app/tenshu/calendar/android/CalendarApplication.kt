package app.tenshu.calendar.android

import android.app.Application
import app.tenshu.calendar.android.mirror.MirrorJobs
import app.tenshu.calendar.android.reminders.ReminderHandoff
import app.tenshu.calendar.data.ReminderHandoffRefresh
import app.tenshu.calendar.data.RemoteReminderActionHandler
import app.tenshu.calendar.data.external.ExternalCalendarReader
import app.tenshu.calendar.data.external.MirrorBackgroundScheduler
import app.tenshu.calendar.data.external.MirrorDigestStore
import app.tenshu.calendar.data.external.MirrorRefresher
import app.tenshu.calendar.data.external.ProviderCalendarReader
import app.tenshu.calendar.data.external.SharedPreferencesMirrorDigestStore
import app.tenshu.calendar.di.calendarClientModule
import app.tenshu.calendar.di.calendarModules
import app.tenshu.calendar.di.platformClientModule
import app.tenshu.notify.AlertActionHandler
import app.tenshu.notify.AndroidHeldAlertPresenter
import app.tenshu.notify.HeldAlerts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin
import org.koin.dsl.module
import org.tenshu.calendar.common.reminder.ReminderAlertPlans
import org.tenshu.core.common.SCHEMA_LOCKSTEP_LOG_TAG
import org.tenshu.core.common.schemaLockstepLine

// Calendar's Android Application (calendar-app.md CA-2b). Starts Koin with the client
// graph (IPC to Control over Binder) plus the app modules; the month and agenda views read
// the real `:calendar-service` rows Control hosts.
class CalendarApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Schema-lockstep beacon (smoke gate asserts Control + clients share this).
        android.util.Log.i(SCHEMA_LOCKSTEP_LOG_TAG, schemaLockstepLine(packageName))
        startKoin {
            androidLogger()
            androidContext(this@CalendarApplication)
            modules(
                listOf(calendarClientModule, platformClientModule) + calendarModules() +
                    deviceCalendarModule + heldRemindersModule
            )
        }
        get<ReminderHandoff>().onProcessStart()
        // CX-1b: arm the *Keep in sync* jobs. ⚠ Cheap and idempotent, and a no-op without
        // `READ_CALENDAR`; the content-trigger job does not survive a reboot, so every start re-arms it.
        MirrorJobs.schedule(this)
    }
}

/**
 * The calendar-store reader for *Copy from this phone* (CX-1). ⚠ Bound only here: its absence is
 * what keeps the flow off platforms with no store (`ExternalCopyViewModel.supported`).
 */
private val deviceCalendarModule = module {
    single<ExternalCalendarReader> { ProviderCalendarReader(androidContext().contentResolver) }

    // CX-1b — *Keep in sync*. ⚠ The clock enters here, at the composition root, like every other
    // "now" in Calendar.
    single<MirrorDigestStore> { SharedPreferencesMirrorDigestStore(androidContext()) }
    single<MirrorBackgroundScheduler> { MirrorJobs }
    single { MirrorRefresher(get(), get(), get(), nowEpochMs = { System.currentTimeMillis() }) }
}

/**
 * This app holds its own reminders and posts them (`calendar-reminders-fire-in-calendar.md`).
 *
 * ⚠ Bound only here. On every other platform the OS or the proxy holds them, and the absence
 * of these bindings is what keeps the handoff off.
 */
private val heldRemindersModule = module {
    single {
        AndroidHeldAlertPresenter(
            context = androidContext(),
            // ⚠ Required: Android silently drops a notification with no small icon.
            smallIconRes = R.drawable.ic_launcher_monochrome,
            // ⚠ Control's value, by name. The two sides decide who shows a reminder by the
            // same rule, and that only works over the same length.
            lease = ReminderAlertPlans.LEASE,
            nowEpochMs = { System.currentTimeMillis() },
        )
    }
    single<HeldAlerts> { get<AndroidHeldAlertPresenter>() }
    single { ReminderHandoffRefresh(client = get(), holder = get(), nowEpochMs = { System.currentTimeMillis() }) }
    single {
        ReminderHandoff(
            context = androidContext(),
            holder = get(),
            refresh = get(),
            // ⚠ The process's own: a refresh outlives the receiver or activity that asked.
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }
    // ⚠ The bare type `AlertActionReceiver` injects. A press goes to Control as one op.
    single<AlertActionHandler> { RemoteReminderActionHandler(client = get()) }
}

