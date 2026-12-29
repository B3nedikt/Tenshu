package app.tenshu.control.lifecycle.sni

import app.tenshu.control.bridge.SyncStateCode
import app.tenshu.control.data.Event
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

/** One row of the tray menu. A row without a label is a separator; a row that is not [enabled] is information. */
internal data class TrayMenuRow(val id: Int, val label: String? = null, val enabled: Boolean = true)

/**
 * What the menu says above its actions: the sync state code `getSyncState` reports (null until it
 * has been read) and the newest events, already worded.
 */
data class TrayStatus(val state: String? = null, val recent: List<String> = emptyList()) {
    companion object {
        /** How many recent events the menu shows; more are dropped. */
        const val MAX_RECENT = 4
    }
}

/** One event as a menu row, in the words of the macOS tray agent (`TrayAgent/main.swift`). */
fun trayEventText(event: Event): String = when (event) {
    is Event.FileEvent.Added -> if (event.isFolder) "Added folder ${event.fileName}" else "Added ${event.fileName}"
    is Event.FileEvent.MultipleAdded -> "Added ${event.firstFileName} + ${event.otherFilesCount} more"
    is Event.FileEvent.Deleted -> if (event.isFolder) "Deleted folder ${event.fileName}" else "Deleted ${event.fileName}"
    is Event.FileEvent.ChangeLost -> "${event.fileName} was deleted on another device while your change was waiting"
    is Event.AppEvent.Registered -> "${event.appName} connected"
    is Event.AppEvent.Removed -> "${event.appName} removed"
}

/**
 * What Control's Linux tray shows for a pause state: the three actions of the macOS agent and the
 * Windows tray, in the same order and with the same wording.
 *
 * Pure, so the menu and the icon are testable on any host without a session bus.
 */
internal object ControlTrayModel {
    const val OPEN = 1
    const val TOGGLE_PAUSE = 2
    const val SEPARATOR = 3
    const val QUIT = 4
    const val STATUS = 10
    const val STATUS_SEPARATOR = 11
    const val RECENT_HEADER = 20

    /** The first of the recent-event rows; they follow one another from here. */
    const val RECENT_FIRST = 21
    const val RECENT_SEPARATOR = 29

    /** The menu stays short: this many events, each cut to [RECENT_LABEL_MAX] characters. */
    const val RECENT_MAX = TrayStatus.MAX_RECENT
    const val RECENT_LABEL_MAX = 60

    /** Pixel sizes offered to the host, which picks the one nearest its panel height. */
    val ICON_SIZES = listOf(22, 24, 32, 48)

    /**
     * The menu, top to bottom: what sync is doing, the newest events, then the three actions.
     *
     * ⚠ The host opens this menu on a single click and offers nothing else (`desktop-linux-port.md`
     * §8.1), so it carries what the other trays put in a flyout. The information rows are disabled,
     * which a host draws greyed; an event row is enabled and opens Control, where the feed is.
     */
    fun rows(paused: Boolean, status: TrayStatus = TrayStatus()): List<TrayMenuRow> = buildList {
        headline(status.state)?.let {
            add(TrayMenuRow(STATUS, it, enabled = false))
            add(TrayMenuRow(STATUS_SEPARATOR))
        }
        val recent = status.recent.take(RECENT_MAX)
        if (recent.isNotEmpty()) {
            add(TrayMenuRow(RECENT_HEADER, "Recent", enabled = false))
            recent.forEachIndexed { index, text -> add(TrayMenuRow(RECENT_FIRST + index, menuLabel(text))) }
            add(TrayMenuRow(RECENT_SEPARATOR))
        }
        add(TrayMenuRow(OPEN, "Open Control"))
        add(TrayMenuRow(TOGGLE_PAUSE, if (paused) "Resume sync" else "Pause sync"))
        add(TrayMenuRow(SEPARATOR))
        add(TrayMenuRow(QUIT, "Quit Tenshu Control"))
    }

    /** Whether a click on [row] is a click on one of the recent-event rows. */
    fun isRecent(row: Int): Boolean = row in RECENT_FIRST until RECENT_FIRST + RECENT_MAX

    /**
     * The state line, in the words of the macOS tray agent (`TrayAgent/main.swift`). A code this
     * build does not know is shown as no line at all, never as a raw code.
     */
    fun headline(state: String?): String? = when (state) {
        "SYNCED" -> "Synced"
        "UPDATE_PENDING" -> "Synced. Some data is waiting for a Control update"
        "SYNCING" -> "Syncing…"
        "OFFLINE" -> "Offline"
        "DIVERGENCE" -> "Consistency warning"
        "NEEDS_UPDATE" -> "Update Control to keep syncing"
        "PAUSED" -> "Paused"
        "LOCKED" -> "Locked"
        "DISABLED" -> "Sync off"
        else -> null
    }

    /**
     * Free text (a file or app name) as a dbusmenu label of at most [RECENT_LABEL_MAX] characters.
     *
     * ⚠⚠ A dbusmenu host does not show a single `_`: it reads it as the marker of an access key, so
     * `IMG_2041.jpg` would be drawn as `IMG2041.jpg`. Each one is doubled, which a host draws as one.
     * Control characters become a space (a name may hold a line break, and a row is one line), and
     * the cut counts code points, so it never leaves half of an emoji behind.
     */
    fun menuLabel(text: String): String {
        val oneLine = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").replace(Regex(" {2,}"), " ").trim()
        val shown = if (oneLine.codePointCount(0, oneLine.length) <= RECENT_LABEL_MAX) {
            oneLine
        } else {
            oneLine.substring(0, oneLine.offsetByCodePoints(0, RECENT_LABEL_MAX - 1)).trimEnd() + "…"
        }
        return shown.replace("_", "__")
    }

    /**
     * The headline for every code `getSyncState` can report today. A new [SyncStateCode] without a
     * line here would silently show nothing, so the test walks the enum.
     */
    fun headline(state: SyncStateCode): String = requireNotNull(headline(state.name)) { "no tray wording for $state" }

    fun title(paused: Boolean): String = if (paused) "Tenshu Control (sync paused)" else "Tenshu Control"

    /**
     * The glyph at [size] px: the app's own icon, dimmed with pause bars while sync is paused, so
     * the state reads without opening the menu. A drawn tile stands in when the app ships no icon.
     * [appIcon] returns the icon nearest a requested size, or null.
     */
    fun icon(size: Int, paused: Boolean, appIcon: (Int) -> BufferedImage?): BufferedImage {
        val out = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val source = appIcon(size)
            if (source != null) {
                if (paused) g.composite = java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, PAUSED_ALPHA)
                g.drawImage(source, 0, 0, size, size, null)
                g.composite = java.awt.AlphaComposite.SrcOver
            } else {
                g.color = if (paused) PAUSED_TILE else ACTIVE_TILE
                val arc = (size * 0.44f).toInt()
                g.fillRoundRect(0, 0, size, size, arc, arc)
            }
            if (paused) {
                g.color = Color.WHITE
                val barWidth = (size * 0.16f).toInt().coerceAtLeast(2)
                val barHeight = (size * 0.52f).toInt()
                val top = (size - barHeight) / 2
                g.fillRect((size * 0.30f).toInt(), top, barWidth, barHeight)
                g.fillRect((size * 0.54f).toInt(), top, barWidth, barHeight)
            }
        } finally {
            g.dispose()
        }
        return out
    }

    /**
     * [image] as the `(iiay)` a StatusNotifierItem carries: ARGB32, one pixel after another from
     * the top-left, each as the four bytes A R G B (network byte order).
     */
    fun pixmap(image: BufferedImage): IconPixmap {
        val width = image.width
        val height = image.height
        val bytes = ByteArray(width * height * 4)
        var i = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val argb = image.getRGB(x, y)
                bytes[i++] = (argb ushr 24).toByte()
                bytes[i++] = (argb ushr 16).toByte()
                bytes[i++] = (argb ushr 8).toByte()
                bytes[i++] = argb.toByte()
            }
        }
        return IconPixmap(width, height, bytes)
    }

    private const val PAUSED_ALPHA = 0.45f
    private val ACTIVE_TILE = Color(0x3B, 0x6F, 0xD4)
    private val PAUSED_TILE = Color(0x7A, 0x7A, 0x7A)
}

/**
 * Reads what the menu shows above its actions, so that a caller never waits longer than it says.
 *
 * ⚠ [read] blocks on the proxy. A proxy that hangs must not leave the last "Synced" on screen for
 * good, so a read that runs out of time gives the empty status (no state line, no events), where
 * the Windows agent's bridge client would time out. A read that throws gives the same.
 *
 * ⚠⚠ The read runs on a thread of this poller's own and the caller waits on a `Future`, not on the
 * read: a coroutine timeout returns only once the blocked code does, and code stuck in a monitor or
 * a native call ignores an interrupt. While one read is still out, later polls answer empty at once
 * and start no second one behind it.
 */
class TrayStatusPoller(private val read: () -> TrayStatus) {

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tenshu-tray-status").apply { isDaemon = true }
    }

    /**
     * A read is out. ⚠ Set and cleared by this class, never read off the `Future`: a cancelled
     * `Future` says it is done while its thread is still stuck in the read.
     */
    private val reading = AtomicBoolean(false)

    @Volatile
    private var reader: Thread? = null

    /** One poll, back within [timeoutMs]. Blocks: call it off the UI thread. */
    fun poll(timeoutMs: Long): TrayStatus {
        if (!reading.compareAndSet(false, true)) return TrayStatus()
        val future = try {
            executor.submit(
                Callable {
                    // An interrupt meant for the read before this one must not end this one.
                    Thread.interrupted()
                    reader = Thread.currentThread()
                    try {
                        read()
                    } finally {
                        reader = null
                        // The interrupt of a poll that gave up must not reach the next read.
                        Thread.interrupted()
                        reading.set(false)
                    }
                },
            )
        } catch (e: Throwable) {
            reading.set(false)
            if (e is Error) throw e
            return TrayStatus()
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // Interrupted where it listens; where it does not, it stays out and later polls step round it.
            reader?.interrupt()
            TrayStatus()
        } catch (_: ExecutionException) {
            TrayStatus()
        } catch (_: InterruptedException) {
            reader?.interrupt()
            Thread.currentThread().interrupt()
            TrayStatus()
        }
    }
}

/**
 * Brings a hidden window back ([show]) when the tray host is gone, and only then. Runs until
 * cancelled.
 *
 * ⚠⚠ GNOME switches its extensions off while its screen shield is up, so the tray host leaves at
 * every blank screen and every lock and returns a moment after the shield is down. Showing a hidden
 * window for that would put Control on screen after each of them. So a host that is away is waited
 * for ([awaitTrayHostGoneForGood]), and `collectLatest` drops the wait the moment it is back.
 *
 * @param shieldUp whether the screen shield is up; `null` when that could not be told.
 * @param retry asked on every tick while the host is away: a registration that failed once must not
 *   be the last.
 */
suspend fun showWindowWhenTrayHostIsGone(
    hosted: StateFlow<Boolean>,
    shieldUp: suspend () -> Boolean?,
    retry: suspend () -> Unit,
    show: () -> Unit,
    graceMs: Long = TRAY_HOST_GRACE_MS,
    pollMs: Long = TRAY_HOST_POLL_MS,
) {
    hosted.collectLatest { isHosted ->
        if (!isHosted) {
            awaitTrayHostGoneForGood(graceMs, pollMs, retry, shieldUp)
            // The host may have come back with the last answer still on its way here.
            if (!hosted.value) show()
        }
    }
}

/**
 * Returns once the tray host has stayed away for [graceMs] with the screen shield down the whole
 * time: a host that is gone, not one that is only switched off while the screen is blank or locked.
 * The caller cancels this when the host comes back.
 *
 * The count starts again whenever [shieldUp] is true, so it also covers the moment between the
 * shield going down and the host coming back. ⚠ An answer of `null` (the shell did not say) neither
 * counts nor resets, up to [MAX_UNKNOWN_TICKS] in a row: after that the shield is taken for down,
 * because a window that never comes back is the worse failure.
 */
suspend fun awaitTrayHostGoneForGood(
    graceMs: Long = TRAY_HOST_GRACE_MS,
    pollMs: Long = TRAY_HOST_POLL_MS,
    retry: suspend () -> Unit = {},
    shieldUp: suspend () -> Boolean?,
) {
    var quietMs = 0L
    var unknown = 0
    while (quietMs < graceMs) {
        delay(pollMs)
        retry()
        when (shieldUp()) {
            true -> {
                quietMs = 0L
                unknown = 0
            }
            false -> {
                quietMs += pollMs
                unknown = 0
            }
            null -> if (++unknown > MAX_UNKNOWN_TICKS) quietMs += pollMs
        }
    }
}

/** How long a tray host may be away, with the screen in use, before it counts as gone. */
const val TRAY_HOST_GRACE_MS = 5_000L

const val TRAY_HOST_POLL_MS = 1_000L

/** How many answers in a row may fail before the screen shield is taken for down. */
const val MAX_UNKNOWN_TICKS = 30
