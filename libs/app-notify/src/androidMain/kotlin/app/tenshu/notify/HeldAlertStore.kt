package app.tenshu.notify

import android.content.Context
import androidx.core.content.edit
import kotlin.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/**
 * The device-local record behind [AndroidHeldAlertPresenter]: each held alert, whole, and the
 * instant the lease began.
 *
 * ⚠ Whole, because the alarm's intent carries the id only. After a reboot this is all there is
 * to set the alarms from, and when an alarm fires this is where the text comes from.
 * ⚠ An entry that does not parse reads as absent, and the next refresh writes it again.
 * ⚠⚠ Every write is `commit()`, not `apply()`. What is written here is then told to another
 * process, which acts on it: an alarm set and confirmed whose record was still queued when this
 * process died would fire into nothing, with the other side trusting that it was shown.
 */
internal class HeldAlertStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(): List<ScheduledAlert> =
        prefs.all.entries.filter { it.key.startsWith(ALERT) }.mapNotNull { decode(it.value as? String) }

    fun get(id: String): ScheduledAlert? = decode(prefs.getString(ALERT + id, null))

    /** One write for a whole reconcile: [removed] go, [added] are stored. */
    fun replace(removed: Collection<String>, added: Collection<ScheduledAlert>) {
        if (removed.isEmpty() && added.isEmpty()) return
        prefs.edit(commit = true) {
            removed.forEach { remove(ALERT + it) }
            added.forEach { putString(ALERT + it.id, encode(it)) }
        }
    }

    /**
     * Forgets [alert] and remembers that it fired, until [forgetAfter].
     *
     * ⚠ Remembered so a plan fetched a moment before the alert's time and applied a moment
     * after cannot set it again: by then it is no longer held, and it would look new.
     */
    fun fired(alert: ScheduledAlert, forgetAfter: Instant) = prefs.edit(commit = true) {
        remove(ALERT + alert.id)
        putLong(FIRED + firedKey(alert), forgetAfter.toEpochMilliseconds())
    }

    fun hasFired(alert: ScheduledAlert): Boolean = prefs.contains(FIRED + firedKey(alert))

    /** Drops what [replace] and [fired] no longer need: held alerts in [ids], and old fired marks. */
    fun prune(ids: Collection<String>, now: Instant) {
        val stale = prefs.all.filter { (key, value) -> key.startsWith(FIRED) && (value as? Long ?: 0L) < now.toEpochMilliseconds() }.keys
        if (ids.isEmpty() && stale.isEmpty()) return
        prefs.edit(commit = true) {
            ids.forEach { remove(ALERT + it) }
            stale.forEach(::remove)
        }
    }

    /** ⚠ Id and instant: the same reminder moved to a later time is a new firing. */
    private fun firedKey(alert: ScheduledAlert) = "${alert.deliverAt.toEpochMilliseconds()}|${alert.id}"

    fun leaseStart(): Instant? =
        prefs.getLong(LEASE_START, NONE).takeIf { it != NONE }?.let(Instant::fromEpochMilliseconds)

    fun startLease(at: Instant?) = prefs.edit(commit = true) {
        if (at == null) remove(LEASE_START) else putLong(LEASE_START, at.toEpochMilliseconds())
    }

    private fun encode(scheduled: ScheduledAlert): String {
        val alert = scheduled.alert
        return JSONObject()
            .put("id", alert.id)
            .put("title", alert.title)
            .put("body", alert.body)
            .put("tapPayload", alert.tapPayload)
            .put("targetApp", alert.targetApp)
            .put("deliverAt", scheduled.deliverAt.toEpochMilliseconds())
            .put("channelId", alert.channel.id)
            .put("channelName", alert.channel.name)
            .put("importance", alert.channel.importance.name)
            .put(
                "actions",
                JSONArray(alert.actions.map { JSONObject().put("id", it.id).put("label", it.label) }),
            )
            .toString()
    }

    private fun decode(text: String?): ScheduledAlert? = runCatching {
        val json = JSONObject(text ?: return null)
        val actions = json.getJSONArray("actions")
        ScheduledAlert(
            alert = AppAlert(
                id = json.getString("id"),
                channel = AlertChannel(
                    id = json.getString("channelId"),
                    name = json.getString("channelName"),
                    importance = AlertImportance.valueOf(json.getString("importance")),
                ),
                title = json.getString("title"),
                body = json.getString("body"),
                tapPayload = json.getString("tapPayload"),
                actions = (0 until actions.length()).map { index ->
                    val action = actions.getJSONObject(index)
                    AlertAction(id = action.getString("id"), label = action.getString("label"))
                },
                targetApp = json.getString("targetApp"),
            ),
            deliverAt = Instant.fromEpochMilliseconds(json.getLong("deliverAt")),
        )
    }.getOrNull()

    private companion object {
        const val PREFS = "tenshu_held_alerts"
        const val ALERT = "alert:"
        const val FIRED = "fired:"
        const val LEASE_START = "leaseStart"
        const val NONE = Long.MIN_VALUE
    }
}
