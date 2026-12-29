package org.tenshu.sync.proxy

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf

/**
 * The Android half of RE-D5's punctual class: a one-shot that must land **at an
 * instant** goes to `AlarmManager`, not `WorkManager`.
 *
 * ⚠⚠ **Why not WorkManager.** It batches deliberately — that is its job, and the
 * right behaviour for maintenance. For "turn the porch light on at sunset" it is
 * the wrong tool: a routine batched into the next convenient wake-up has not
 * been slightly late, it has failed. The two schedulers coexist; `punctual` in
 * the plan is the switch.
 *
 * ⚖️ **Permission posture, and a decision that is easy to get wrong.** We use
 * `setExactAndAllowWhileIdle` **only when the user has already granted
 * `SCHEDULE_EXACT_ALARM`**, and fall back to `setAndAllowWhileIdle` otherwise —
 * inexact but Doze-aware, which is still far better than WorkManager's
 * 15-minute floor.
 *
 * ⚠⚠ **`USE_EXACT_ALARM` is deliberately NOT declared.** It grants exactness
 * without asking, but Play policy restricts it to apps whose *core* function is
 * alarms or calendars; claiming it for a smart-home app is a review risk that
 * would put the whole app at stake for one feature. `SCHEDULE_EXACT_ALARM` is
 * the honest route, and it should be requested **only** at the moment a user
 * creates a time routine in a household with no always-on device — the one
 * configuration where it is genuinely load-bearing. Everywhere else the
 * inexact path is fine, because a hub or a resident desktop wins the RE-D2
 * claim and fires on time anyway.
 *
 * ⚠⚠ **Every alarm is also written down** ([PunctualAlarmRecord]), because `AlarmManager` drops
 * all of them at a reboot and at a force-stop. [restore] sets them again; [PunctualAlarmLedger]
 * has the reasoning.
 */
class PunctualAlarmScheduler(
    private val context: Context,
) {

    private val record = PunctualAlarmRecord(context)

    private val alarms: AlarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    /** True when the OS will honour an *exact* alarm from this app right now. */
    fun canScheduleExact(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarms.canScheduleExactAlarms()
        } else {
            // Pre-12 there is no permission gate; exact alarms are simply allowed.
            true
        }

    fun schedule(dedupKey: String, opId: String, triggerAtEpochMs: Long) {
        val alarm = PunctualAlarm(dedupKey = dedupKey, opId = opId, triggerAtEpochMs = triggerAtEpochMs)
        synchronized(PunctualAlarmRecord.LOCK) {
            // Recorded first: if the OS refuses the alarm, the next [restore] tries it again.
            val recorded = record.put(alarm)
            set(alarm, recorded)
        }
    }

    /**
     * @param recorded the alarm has an entry, so its firing must take that entry to run the op
     *   ([PunctualAlarmReceiver]). ⚠ False when the write failed: that alarm runs its op
     *   unconditionally, because a wake that depends on a record it does not have never runs.
     */
    private fun set(alarm: PunctualAlarm, recorded: Boolean) {
        val pending = pendingIntent(alarm.dedupKey, alarm.opId, alarm.triggerAtEpochMs.takeIf { recorded })
        val triggerAtEpochMs = alarm.triggerAtEpochMs
        // Wall-clock, not elapsed-realtime: a routine is anchored to a time of
        // day, so it must follow the clock across a reboot or a timezone move.
        val type = AlarmManager.RTC_WAKEUP
        if (canScheduleExact()) {
            alarms.setExactAndAllowWhileIdle(type, triggerAtEpochMs, pending)
        } else {
            // ⚠ Inexact, but still Doze-aware — the OS may slide it, and the run
            // record's own catch-up window (RE-D6) is what stops a very late
            // wake from acting at 3 a.m.
            alarms.setAndAllowWhileIdle(type, triggerAtEpochMs, pending)
        }
    }

    fun cancel(dedupKey: String) {
        synchronized(PunctualAlarmRecord.LOCK) {
            record.remove(dedupKey)
            alarms.cancel(pendingIntent(dedupKey, opId = ""))
        }
    }

    /**
     * Sets again every recorded alarm that is still ahead, and runs the op of each one that is
     * already past. Called after a boot ([PunctualAlarmBootReceiver]) and at process start.
     *
     * ⚠ Safe to call at any time and more than once: setting an alarm replaces the one with the
     * same key, and a past entry is taken before its op is queued, so a second call finds nothing
     * to run.
     *
     * ⚠⚠ **An entry runs its op once, for whoever takes it.** Control's process is often started
     * by the alarm itself, and then this runs before [PunctualAlarmReceiver] does: the entry is
     * past and still recorded. Both take the entry under one lock, and only the one that gets it
     * queues the op. A past entry's alarm is cancelled as well, for an inexact alarm that is only
     * late.
     */
    fun restore(nowEpochMs: Long = System.currentTimeMillis()) {
        synchronized(PunctualAlarmRecord.LOCK) {
            val plan = PunctualAlarmLedger.restore(record.all(), nowEpochMs)
            plan.rearm.forEach { alarm -> runCatching { set(alarm, recorded = true) } }
            plan.overdue.forEach { alarm ->
                if (!record.take(alarm.dedupKey, alarm.triggerAtEpochMs)) return@forEach
                runCatching { alarms.cancel(pendingIntent(alarm.dedupKey, opId = "")) }
                runCatching { enqueuePunctualOp(context, alarm.opId) }
            }
        }
    }

    private fun pendingIntent(
        dedupKey: String,
        opId: String,
        recordedTriggerAtEpochMs: Long? = null,
        mutable: Boolean = false,
    ): PendingIntent {
        val intent = Intent(context, PunctualAlarmReceiver::class.java).apply {
            action = ACTION_FIRE
            // The key rides in the data URI so two dedup keys never collide into
            // one PendingIntent (extras are NOT part of PendingIntent identity —
            // a classic way to have every alarm overwrite the last).
            data = android.net.Uri.parse(PunctualAlarmReceiver.KEY_URI_PREFIX + dedupKey)
            putExtra(PunctualAlarmReceiver.KEY_OP_ID, opId)
            recordedTriggerAtEpochMs?.let { putExtra(PunctualAlarmReceiver.KEY_RECORDED_TRIGGER_AT, it) }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    private companion object {
        const val ACTION_FIRE = "app.tenshu.PUNCTUAL_ALARM"
    }
}

/**
 * The alarms this device has set and not yet seen fire, in a private `SharedPreferences` file
 * keyed by `dedupKey`.
 *
 * ⚠ Device-local bookkeeping, not Tenshu data: it is not in the object store and never syncs.
 * Every call is best-effort, so a preferences failure costs a restore, never the schedule call.
 *
 * `commit()`, not `apply()`: an alarm receiver's process may be gone before an asynchronous write
 * lands, and an entry that outlives its alarm would run the op once more at the next start.
 */
internal class PunctualAlarmRecord(context: Context) {

    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Whether the entry was written. */
    fun put(alarm: PunctualAlarm): Boolean = runCatching {
        prefs.edit().putString(alarm.dedupKey, PunctualAlarmLedger.encode(alarm)).commit()
    }.getOrDefault(false)

    fun remove(dedupKey: String) {
        runCatching { if (prefs.contains(dedupKey)) prefs.edit().remove(dedupKey).commit() }
    }

    /**
     * Removes [dedupKey]'s entry if it is still the one for [triggerAtEpochMs], and says whether
     * it did. ⚠ The instant is compared because a key is re-armed under the same name: a firing
     * that arrives after the re-arm must not take the new entry.
     */
    fun take(dedupKey: String, triggerAtEpochMs: Long): Boolean = synchronized(LOCK) {
        runCatching {
            val entry = PunctualAlarmLedger.decode(dedupKey, prefs.getString(dedupKey, null))
            if (entry?.triggerAtEpochMs != triggerAtEpochMs) return@runCatching false
            prefs.edit().remove(dedupKey).commit()
            true
        }.getOrDefault(false)
    }

    fun all(): List<PunctualAlarm> = runCatching {
        prefs.all.mapNotNull { (key, value) -> PunctualAlarmLedger.decode(key, value as? String) }
    }.getOrDefault(emptyList())

    companion object {
        private const val FILE = "tenshu_punctual_alarms"

        /**
         * Held across every change to an entry together with its alarm. Process-wide, because
         * the receivers build their own instances.
         */
        val LOCK = Any()
    }
}

/**
 * Queues [opId] as expedited work, to run as soon as the OS allows.
 *
 * A punctual alarm's run goes through here. So does a host receiver that must run a scheduled
 * op outside its alarm: the device's time zone changed, and what the op planned by the old
 * one is wrong.
 */
fun enqueuePunctualOp(context: Context, opId: String) {
    val request = OneTimeWorkRequestBuilder<TenshuOperationWorker>()
        .setInputData(workDataOf(TenshuOperationWorker.KEY_OP_ID to opId))
        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        .addTag(TenshuOperationWorker.TAG)
        .build()
    WorkManager.getInstance(context)
        .enqueueUniqueWork("punctual:$opId", ExistingWorkPolicy.REPLACE, request)
}

/**
 * Receives a punctual alarm and hands the op to the ordinary scheduled-op path.
 *
 * ⚠ A broadcast receiver has ~10 seconds and no guarantee the proxy is up, so it
 * does **not** run the op inline: it enqueues an *expedited* WorkManager one-shot,
 * which is the existing mechanism for "run this now, app possibly closed"
 * (`enqueueExpeditedOneShot`). The alarm supplies the *punctuality*; WorkManager
 * supplies the *execution context*. Using each for what it is good at is the
 * whole trick.
 */
class PunctualAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val opId = intent.getStringExtra(KEY_OP_ID)?.takeIf { it.isNotBlank() } ?: return
        // A recorded alarm runs its op only by taking its entry: a restore that ran first has
        // taken it and queued the op already ([PunctualAlarmScheduler.restore]).
        // ⚠ An alarm with no recorded instant always runs: its entry was never written, or a
        // build without the record set it.
        if (intent.hasExtra(KEY_RECORDED_TRIGGER_AT)) {
            val dedupKey = intent.dataString?.removePrefix(KEY_URI_PREFIX).orEmpty()
            val triggerAt = intent.getLongExtra(KEY_RECORDED_TRIGGER_AT, 0L)
            if (!PunctualAlarmRecord(context).take(dedupKey, triggerAt)) return
        }
        enqueuePunctualOp(context, opId)
    }

    companion object {
        const val KEY_OP_ID = "tenshu.punctual.opId"

        /** The instant the alarm was recorded under. Absent on an alarm that has no entry. */
        internal const val KEY_RECORDED_TRIGGER_AT = "tenshu.punctual.recordedTriggerAt"

        /** The alarm's data URI is this plus its `dedupKey`. */
        internal const val KEY_URI_PREFIX = "tenshu-punctual://"
    }
}

/**
 * Sets the recorded alarms again after a reboot, which clears every one of them, and after an
 * update of the app: AOSP keeps an app's alarms across an update, but not every install path does.
 *
 * ⚠ A force-stop clears them too and sends no broadcast: that case is covered by the restore the
 * host runs at process start. ⚠ `BOOT_COMPLETED` arrives only once the device is unlocked, so a
 * wake due between a reboot and the first unlock is late.
 */
class PunctualAlarmBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        PunctualAlarmScheduler(context.applicationContext).restore()
    }
}
