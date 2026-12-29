package app.tenshu.mail.android

import android.app.Application
import app.tenshu.mail.di.mailClientModule
import app.tenshu.mail.di.mailModules
import app.tenshu.mail.di.platformClientModule
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin
import org.tenshu.core.common.SCHEMA_LOCKSTEP_LOG_TAG
import org.tenshu.core.common.schemaLockstepLine

/**
 * Mail Android Application (`mail-private-email-service.md` §3.9). Starts Koin with the client graph
 * (IPC to Control over Binder) plus the app modules: the same list `:mail-desktop` starts.
 *
 * ⚠ The schema-lockstep beacon is not boilerplate: HR #9 keeps clients moving across a service
 * version bump in lockstep, and the smoke gate asserts every installed app logs the same line as
 * Control.
 */
class MailApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        android.util.Log.i(SCHEMA_LOCKSTEP_LOG_TAG, schemaLockstepLine(packageName))
        startKoin {
            androidLogger()
            androidContext(this@MailApplication)
            modules(listOf(mailClientModule, platformClientModule) + mailModules())
        }
    }
}
