package app.tenshu.control.di

import android.content.Context
import android.content.SharedPreferences
import kotlin.time.Instant
import org.json.JSONArray
import org.json.JSONObject
import org.tenshu.calendar.common.reminder.HeldAlert
import org.tenshu.calendar.common.reminder.ServedAlert
import org.tenshu.calendar.proxy.ReminderDeliveryLedger

/**
 * [ReminderDeliveryLedger] over a private `SharedPreferences` file. Each per-firing entry is a
 * delivery key under [EXPECTED], [POSTED] or [HELD], with the epoch millisecond it may be dropped
 * at. The plan last served and the revision last confirmed are one entry each.
 *
 * ⚠ Device-local bookkeeping, not Tenshu data: it is not in the object store and never syncs.
 * ⚠ Every call is best-effort. A preferences failure reads as "not expected", "not shown" and
 * "not held", a failed claim as taken and a failed confirmation as refused. A reminder may be
 * missed or shown twice, where throwing would cost the op, and with it the next wake.
 *
 * `commit()`, not `apply()`: the run that posts may be the only thing keeping the process up,
 * and an asynchronous write could be lost with it.
 */
internal class SharedPreferencesReminderDeliveryLedger(context: Context) : ReminderDeliveryLedger {

    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun expect(keepUntilByDeliveryKey: Map<String, Instant>, now: Instant): Unit = synchronized(LOCK) {
        runCatching {
            val fresh = keepUntilByDeliveryKey.filterKeys { !prefs.contains(EXPECTED + it) }
            if (fresh.isEmpty()) return@runCatching
            val editor = prefs.edit().dropExpired(now)
            fresh.forEach { (key, keepUntil) -> editor.putLong(EXPECTED + key, keepUntil.toEpochMilliseconds()) }
            editor.commit()
        }
    }

    override fun wasExpected(deliveryKey: String, now: Instant): Boolean = current(EXPECTED + deliveryKey, now)

    override fun wasPosted(deliveryKey: String, now: Instant): Boolean = current(POSTED + deliveryKey, now)

    override fun claim(deliveryKey: String, keepUntil: Instant, now: Instant): Boolean = synchronized(LOCK) {
        runCatching {
            if (prefs.contains(POSTED + deliveryKey)) return@runCatching false
            prefs.edit().dropExpired(now).putLong(POSTED + deliveryKey, keepUntil.toEpochMilliseconds()).commit()
        }.getOrDefault(false)
    }

    private fun current(key: String, now: Instant): Boolean = synchronized(LOCK) {
        runCatching {
            val keepUntil = prefs.getLong(key, NOT_SET)
            keepUntil != NOT_SET && keepUntil >= now.toEpochMilliseconds()
        }.getOrDefault(false)
    }

    override fun served(revision: String, alerts: List<ServedAlert>, now: Instant): Unit = synchronized(LOCK) {
        runCatching {
            if (servedPlan()?.first == revision) return@runCatching
            val encoded = JSONObject()
                .put(REVISION, revision)
                .put(
                    ALERTS,
                    JSONArray(
                        alerts.map {
                            JSONArray(
                                listOf(
                                    it.deliveryKey,
                                    it.fingerprint,
                                    it.fireAt.toEpochMilliseconds(),
                                    it.keepUntil.toEpochMilliseconds(),
                                )
                            )
                        }
                    ),
                )
            val editor = prefs.edit().putString(SERVED, encoded.toString())
            // Still ahead and no longer in the plan: the holder cancels it once it has fetched.
            val inPlan = alerts.mapTo(mutableSetOf()) { HELD + it.deliveryKey }
            val nowMs = now.toEpochMilliseconds()
            prefs.all.forEach { (key, value) ->
                if (!key.startsWith(HELD) || key in inPlan) return@forEach
                val fireAt = heldEntry(value as? String)?.fireAt ?: return@forEach
                if (fireAt > nowMs) editor.remove(key)
            }
            if (prefs.getString(CONFIRMED, null) != revision) editor.remove(CONFIRMED)
            editor.commit()
        }
    }

    override fun confirm(revision: String, now: Instant): Boolean = synchronized(LOCK) {
        runCatching {
            val (servedRevision, alerts) = servedPlan() ?: return@runCatching false
            if (servedRevision != revision) return@runCatching false
            val editor = prefs.edit().dropExpired(now)
            val nowMs = now.toEpochMilliseconds()
            alerts.forEach {
                // Already due and not held before: the holder dropped it, outside any lease.
                if (it.fireAt.toEpochMilliseconds() <= nowMs && !prefs.contains(HELD + it.deliveryKey)) return@forEach
                editor.putString(
                    HELD + it.deliveryKey,
                    listOf(it.keepUntil.toEpochMilliseconds(), nowMs, it.fireAt.toEpochMilliseconds(), it.fingerprint)
                        .joinToString("|"),
                )
            }
            editor.putString(CONFIRMED, revision).commit()
        }.getOrDefault(false)
    }

    override fun held(deliveryKey: String, now: Instant): HeldAlert? = synchronized(LOCK) {
        runCatching {
            val entry = heldEntry(prefs.getString(HELD + deliveryKey, null)) ?: return@runCatching null
            if (entry.keepUntil < now.toEpochMilliseconds()) return@runCatching null
            HeldAlert(entry.fingerprint, Instant.fromEpochMilliseconds(entry.confirmedAt))
        }.getOrNull()
    }

    override fun confirmedRevision(): String? = synchronized(LOCK) {
        runCatching { prefs.getString(CONFIRMED, null) }.getOrNull()
    }

    /** ⚠ Null when the entry does not parse, so the next [served] writes over it. */
    private fun servedPlan(): Pair<String, List<ServedAlert>>? = runCatching { parseServedPlan() }.getOrNull()

    private fun parseServedPlan(): Pair<String, List<ServedAlert>>? {
        val json = JSONObject(prefs.getString(SERVED, null) ?: return null)
        val array = json.getJSONArray(ALERTS)
        val alerts = List(array.length()) { index ->
            val entry = array.getJSONArray(index)
            ServedAlert(
                deliveryKey = entry.getString(0),
                fingerprint = entry.getString(1),
                fireAt = Instant.fromEpochMilliseconds(entry.getLong(2)),
                keepUntil = Instant.fromEpochMilliseconds(entry.getLong(3)),
            )
        }
        return json.getString(REVISION) to alerts
    }

    private class HeldEntry(val keepUntil: Long, val confirmedAt: Long, val fireAt: Long, val fingerprint: String)

    /** A held entry, or null when it does not parse. */
    private fun heldEntry(value: String?): HeldEntry? {
        val parts = value?.split('|', limit = 4) ?: return null
        if (parts.size != 4) return null
        return HeldEntry(
            keepUntil = parts[0].toLongOrNull() ?: return null,
            confirmedAt = parts[1].toLongOrNull() ?: return null,
            fireAt = parts[2].toLongOrNull() ?: return null,
            fingerprint = parts[3],
        )
    }

    /**
     * Removes every per-firing entry whose time has passed or that does not parse.
     * ⚠ By prefix: [SERVED] and [CONFIRMED] are not per-firing and are never dropped here.
     */
    private fun SharedPreferences.Editor.dropExpired(now: Instant): SharedPreferences.Editor {
        val nowMs = now.toEpochMilliseconds()
        prefs.all.forEach { (key, value) ->
            val keepUntil = when {
                key.startsWith(EXPECTED) || key.startsWith(POSTED) -> value as? Long
                key.startsWith(HELD) -> heldEntry(value as? String)?.keepUntil
                else -> return@forEach
            }
            if (keepUntil == null || keepUntil < nowMs) remove(key)
        }
        return this
    }

    private companion object {
        const val FILE = "tenshu_calendar_reminder_deliveries"
        const val EXPECTED = "expected:"
        const val POSTED = "posted:"
        const val HELD = "held:"
        /** The plan last served: its revision and its alerts, as JSON. No colon, so no prefix matches it. */
        const val SERVED = "served"
        const val CONFIRMED = "confirmed"
        const val REVISION = "revision"
        const val ALERTS = "alerts"
        const val NOT_SET = -1L
        /** One lock for every instance: Koin holds one, a test may make more over the same file. */
        val LOCK = Any()
    }
}
