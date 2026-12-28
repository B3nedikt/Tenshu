package app.tenshu.mail.bench

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.tenshu.core.common.proxy.db.openSqliteObjectStore
import java.io.File

/**
 * **MR-0 on a phone, in-process** (`mail-mailbox-thread-index.md` §2.2, step A): the same
 * harness as `MailboxScaleBenchmarkTest`, on the device's CPU and its ART, over the store Control
 * binds there (`SqliteObjectStore` in this test app's own files). ⚠ **No IPC and no realm**: the
 * store is this test's, created and deleted here; nothing syncs. The Binder half is
 * `:mail-android`'s `MailboxBinderBenchmark`.
 *
 * ⚠⚠ **Not a gate**: it returns at once without `-e mailBench`. Run it as the runbook says:
 * ```
 * ./gradlew :mail-shared-logic:installAndroidDeviceTest   # or assemble + adb install the test APK
 * adb shell am instrument -w -e class app.tenshu.mail.bench.MailboxScaleDeviceBenchmark \
 *   -e mailBench 10000,30000,100000 -e mailBenchStore sqlite -e mailBenchRuns 3 \
 *   app.tenshu.mail.logic.test/androidx.test.runner.AndroidJUnitRunner
 * adb logcat -d -s MAIL-BENCH
 * ```
 * Every line also lands in `mail-bench.txt` under the test app's external files directory.
 */
@RunWith(AndroidJUnit4::class)
class MailboxScaleDeviceBenchmark {

    @Test
    fun mailbox_at_takeout_size_on_this_device() {
        val args = InstrumentationRegistry.getArguments()
        val sizes = args.getString("mailBench")?.split(',')?.mapNotNull { it.trim().toIntOrNull() } ?: return
        val stores = args.getString("mailBenchStore")?.split(',')?.map { it.trim() } ?: listOf(MailboxScaleBench.SQLITE)
        val runs = args.getString("mailBenchRuns")?.toIntOrNull() ?: 3
        val oldRead = args.getString("mailBenchOld") != "no"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = File(context.getExternalFilesDir(null), "mail-bench.txt").apply { delete() }
        fun log(line: String) {
            Log.i(TAG, line)
            report.appendText(line + "\n")
        }
        val emulator = Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish")
        log("MAIL-BENCH ${if (emulator) "EMULATOR (host figures)" else "device"} ${Build.MANUFACTURER} ${Build.MODEL} sdk ${Build.VERSION.SDK_INT} " +
            "${Runtime.getRuntime().availableProcessors()} cores, heap ${Runtime.getRuntime().maxMemory() / (1 shl 20)} MB, debuggable test APK")

        val dir = File(context.cacheDir, "mail-bench").apply { deleteRecursively(); mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val bench = MailboxScaleBench(
                scope = scope,
                // The presenter diffs on the main thread, as the shell's does.
                presenterContext = Dispatchers.Main,
                sqliteStore = { name, runScope -> openSqliteObjectStore(File(dir, "$name.db").absolutePath, runScope) },
                runs = runs,
                oldRead = oldRead,
                log = ::log,
                gcMs = { android.os.Debug.getRuntimeStat("art.gc.gc-time")?.toLongOrNull() ?: 0L },
            )
            runBlocking(Dispatchers.Default) {
                for (store in stores) for (size in sizes) bench.run(size, store)
            }
            stores.forEach { log(MailboxScaleBench.table(bench.results, it).replace("JVM in-process", "device in-process")) }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private companion object {
        const val TAG = "MAIL-BENCH"
    }
}
