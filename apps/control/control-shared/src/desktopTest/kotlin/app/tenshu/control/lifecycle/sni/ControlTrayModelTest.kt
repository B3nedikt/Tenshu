package app.tenshu.control.lifecycle.sni

import app.tenshu.control.bridge.SyncStateCode
import app.tenshu.control.data.Event
import java.awt.Color
import java.awt.image.BufferedImage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

/** The Linux tray's menu and glyph, which need no session bus (`desktop-linux-port.md` §3.4). */
@OptIn(ExperimentalCoroutinesApi::class)
class ControlTrayModelTest {

    /** The same three actions, order and wording as the macOS agent and the Windows tray. */
    @Test
    fun theMenuCarriesOpenThePauseSwitchAndQuit() {
        assertEquals(
            listOf("Open Control", "Pause sync", null, "Quit Tenshu Control"),
            ControlTrayModel.rows(paused = false).map { it.label },
        )
        assertEquals(
            listOf(ControlTrayModel.OPEN, ControlTrayModel.TOGGLE_PAUSE, ControlTrayModel.SEPARATOR, ControlTrayModel.QUIT),
            ControlTrayModel.rows(paused = false).map { it.id },
        )
    }

    /** The pause row says what a click will do, and keeps its id so a click still reaches the switch. */
    @Test
    fun thePauseRowFlipsItsLabelAndKeepsItsId() {
        val row = ControlTrayModel.rows(paused = true).single { it.id == ControlTrayModel.TOGGLE_PAUSE }
        assertEquals("Resume sync", row.label)
        assertEquals("Tenshu Control (sync paused)", ControlTrayModel.title(paused = true))
        assertEquals("Tenshu Control", ControlTrayModel.title(paused = false))
    }

    /** ⚠ A host reads `(iiay)` as A R G B per pixel; any other order tints or blanks the icon. */
    @Test
    fun aPixmapIsArgbInNetworkByteOrderRowByRow() {
        val image = BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, 0x80112233.toInt())
        image.setRGB(1, 0, 0xFFAABBCC.toInt())

        val pixmap = ControlTrayModel.pixmap(image)

        assertEquals(2, pixmap.width)
        assertEquals(1, pixmap.height)
        assertContentEquals(
            byteArrayOf(0x80.toByte(), 0x11, 0x22, 0x33, 0xFF.toByte(), 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()),
            pixmap.argb,
        )
    }

    /** With no shipped icon a tile stands in, so the item is never an empty square. */
    @Test
    fun withoutAnAppIconATileIsDrawnAtTheRequestedSize() {
        val icon = ControlTrayModel.icon(size = 24, paused = false) { null }

        assertEquals(24, icon.width)
        assertEquals(24, icon.height)
        assertEquals(0xFF, icon.getRGB(12, 12) ushr 24, "the tile's centre is opaque")
    }

    /** Paused reads from the icon alone: the app icon is dimmed and two white bars are drawn over it. */
    @Test
    fun pausedDimsTheAppIconAndDrawsThePauseBars() {
        val source = BufferedImage(48, 48, BufferedImage.TYPE_INT_ARGB).apply {
            createGraphics().run { color = Color(0x20, 0x40, 0x80); fillRect(0, 0, 48, 48); dispose() }
        }

        val active = ControlTrayModel.icon(size = 48, paused = false) { source }
        val paused = ControlTrayModel.icon(size = 48, paused = true) { source }

        assertEquals(0xFF, active.getRGB(2, 2) ushr 24, "active: the icon as shipped")
        assertTrue(paused.getRGB(2, 2) ushr 24 < 0xFF, "paused: dimmed outside the bars")
        // The left bar spans x in [0.30, 0.46) of the width, vertically centred.
        assertEquals(0xFFFFFFFF.toInt(), paused.getRGB(17, 24), "paused: a white bar")
        assertEquals(active.getRGB(17, 24), 0xFF204080.toInt(), "active: no bar")
    }

    /** The source is asked for the size being drawn, so a caller can hand back the nearest shipped one. */
    @Test
    fun theAppIconIsRequestedAtEachOfferedSize() {
        val asked = mutableListOf<Int>()
        ControlTrayModel.ICON_SIZES.forEach { size -> ControlTrayModel.icon(size, paused = false) { asked += it; null } }
        assertEquals(ControlTrayModel.ICON_SIZES, asked)
    }

    /**
     * The host opens only this menu on a click (`desktop-linux-port.md` §8.1), so it carries what the
     * other trays put in a flyout: the sync state on top, as a row that cannot be clicked.
     */
    @Test
    fun theStateLineLeadsTheMenuAndIsNotAnAction() {
        val rows = ControlTrayModel.rows(paused = false, status = TrayStatus(state = "SYNCING"))

        assertEquals(TrayMenuRow(ControlTrayModel.STATUS, "Syncing…", enabled = false), rows.first())
        assertEquals(null, rows[1].label, "a separator sets it apart from the actions")
        assertEquals(listOf("Open Control", "Pause sync", null, "Quit Tenshu Control"), rows.drop(2).map { it.label })
    }

    /** ⚠ Walks the enum: a state code added later must get a line, or the menu would silently show none. */
    @Test
    fun everyStateCodeTheBridgeCanReportHasALine() {
        SyncStateCode.entries.forEach { code -> assertTrue(ControlTrayModel.headline(code).isNotBlank(), "$code") }
        assertEquals(SyncStateCode.entries.size, SyncStateCode.entries.map(ControlTrayModel::headline).toSet().size, "each its own")
    }

    /** The words are the macOS agent's, and a code this build does not know shows no line, never the code. */
    @Test
    fun everyStateCodeHasTheOtherTraysWordsAndAnUnknownOneHasNone() {
        assertEquals(
            listOf(
                "Synced", "Synced. Some data is waiting for a Control update", "Syncing…", "Offline", "Consistency warning",
                "Update Control to keep syncing", "Paused", "Locked", "Sync off",
            ),
            listOf("SYNCED", "UPDATE_PENDING", "SYNCING", "OFFLINE", "DIVERGENCE", "NEEDS_UPDATE", "PAUSED", "LOCKED", "DISABLED")
                .map(ControlTrayModel::headline),
        )
        assertEquals(null, ControlTrayModel.headline("SOMETHING_NEW"))
        assertEquals(null, ControlTrayModel.headline(null))
        assertEquals(
            listOf("Open Control", "Pause sync", null, "Quit Tenshu Control"),
            ControlTrayModel.rows(paused = false, status = TrayStatus(state = "SOMETHING_NEW")).map { it.label },
        )
    }

    /** The newest events sit under a heading, each a row that opens Control; the menu stays short. */
    @Test
    fun recentEventsAreListedUnderAHeadingAndCappedAtFour() {
        val events = (1..6).map { "Added file-$it.jpg" }

        val rows = ControlTrayModel.rows(paused = false, status = TrayStatus(state = "SYNCED", recent = events))

        val heading = rows.indexOfFirst { it.id == ControlTrayModel.RECENT_HEADER }
        assertEquals(TrayMenuRow(ControlTrayModel.RECENT_HEADER, "Recent", enabled = false), rows[heading])
        val listed = rows.subList(heading + 1, heading + 5)
        assertEquals(events.take(4), listed.map { it.label })
        assertTrue(listed.all { it.enabled && ControlTrayModel.isRecent(it.id) })
        assertEquals(null, rows[heading + 5].label, "a separator closes the list")
        assertEquals(rows.map { it.id }.distinct(), rows.map { it.id }, "every row has an id of its own")
    }

    /** Only the event rows count as recent: a click on an action must never be read as one. */
    @Test
    fun onlyEventRowsAreRecent() {
        listOf(ControlTrayModel.OPEN, ControlTrayModel.TOGGLE_PAUSE, ControlTrayModel.QUIT, ControlTrayModel.STATUS,
            ControlTrayModel.RECENT_HEADER, ControlTrayModel.RECENT_SEPARATOR).forEach { assertFalse(ControlTrayModel.isRecent(it), "row $it") }
        assertTrue(ControlTrayModel.isRecent(ControlTrayModel.RECENT_FIRST))
        assertTrue(ControlTrayModel.isRecent(ControlTrayModel.RECENT_FIRST + ControlTrayModel.RECENT_MAX - 1))
    }

    /** A long file name must not make the menu as wide as the screen. */
    @Test
    fun aLongEventIsCutShortWithAnEllipsis() {
        val long = "Added " + "a".repeat(200) + ".jpg"

        val row = ControlTrayModel.rows(paused = false, status = TrayStatus(recent = listOf(long))).first { ControlTrayModel.isRecent(it.id) }

        assertEquals(ControlTrayModel.RECENT_LABEL_MAX, row.label!!.length)
        assertTrue(row.label!!.endsWith("…"))
    }

    /** With nothing to report the menu is the three actions and nothing else. */
    @Test
    fun withoutAStateOrEventsTheMenuIsJustTheActions() {
        assertEquals(ControlTrayModel.rows(paused = true), ControlTrayModel.rows(paused = true, status = TrayStatus()))
        assertEquals(4, ControlTrayModel.rows(paused = true).size)
    }

    /**
     * ⚠⚠ A dbusmenu host swallows a single underscore as an access-key marker, so a camera file name
     * would lose its underscore in the menu. Doubled, the host draws one.
     */
    @Test
    fun anUnderscoreInAnEventIsDoubledSoTheHostDrawsIt() {
        assertEquals("Added IMG__2041.jpg", ControlTrayModel.menuLabel("Added IMG_2041.jpg"))
        val row = ControlTrayModel.rows(paused = false, status = TrayStatus(recent = listOf("my_app connected")))
            .first { ControlTrayModel.isRecent(it.id) }
        assertEquals("my__app connected", row.label)
    }

    /** A file name may hold a line break or a tab; a menu row is one line. */
    @Test
    fun controlCharactersInAnEventBecomeASpace() {
        assertEquals("Added two lines.txt", ControlTrayModel.menuLabel("Added two\nlines.txt"))
        assertEquals("Added a b", ControlTrayModel.menuLabel("Added a\t\u0007 b"))
    }

    /** The cut counts code points, so an emoji at the edge is kept whole or dropped, never halved. */
    @Test
    fun theCutNeverSplitsASurrogatePair() {
        val emoji = "\uD83D\uDE00"
        val label = ControlTrayModel.menuLabel(emoji.repeat(100))

        assertEquals(ControlTrayModel.RECENT_LABEL_MAX, label.codePointCount(0, label.length))
        assertTrue(label.endsWith("…"))
        assertEquals(emoji.repeat(ControlTrayModel.RECENT_LABEL_MAX - 1) + "…", label)
    }

    /** Every event kind is worded as the macOS agent words it. */
    @Test
    fun eachEventKindHasTheOtherTraysWords() {
        val at = Instant.fromEpochMilliseconds(0)
        assertEquals("Added a.jpg", trayEventText(Event.FileEvent.Added("1", at, "a.jpg")))
        assertEquals("Added folder Trip", trayEventText(Event.FileEvent.Added("1", at, "Trip", isFolder = true)))
        assertEquals("Added a.jpg + 3 more", trayEventText(Event.FileEvent.MultipleAdded("1", at, "a.jpg", 3)))
        assertEquals("Deleted a.jpg", trayEventText(Event.FileEvent.Deleted("1", at, "a.jpg")))
        assertEquals("Deleted folder Trip", trayEventText(Event.FileEvent.Deleted("1", at, "Trip", isFolder = true)))
        assertEquals("Drive connected", trayEventText(Event.AppEvent.Registered("1", at, "Drive")))
        assertEquals("Drive removed", trayEventText(Event.AppEvent.Removed("1", at, "Drive")))
    }

    @Test
    fun aPollReturnsWhatWasRead() {
        val read = TrayStatus(state = "SYNCED", recent = listOf("Added a.jpg"))
        assertEquals(read, TrayStatusPoller { read }.poll(HANG_GUARD_MS))
    }

    /** A proxy that fails leaves the lines empty and the actions in place. */
    @Test
    fun aPollThatThrowsShowsNothingRatherThanFailing() {
        assertEquals(TrayStatus(), TrayStatusPoller { error("the proxy is gone") }.poll(HANG_GUARD_MS))
    }

    /**
     * ⚠⚠ A proxy that hangs must not leave the last state on screen for good: the read is given up,
     * its thread is interrupted, and the menu shows no state line.
     */
    @Test
    fun aPollThatHangsIsGivenUpAndItsThreadInterrupted() {
        val interrupted = CountDownLatch(1)
        val never = CountDownLatch(1)
        val poller = TrayStatusPoller {
            try {
                never.await()
            } catch (e: InterruptedException) {
                interrupted.countDown()
                throw e
            }
            TrayStatus(state = "SYNCED")
        }

        // wall-clock: the subject is a real timeout on a blocked thread
        assertEquals(TrayStatus(), poller.poll(timeoutMs = 2_000))
        assertTrue(interrupted.await(HANG_GUARD_MS, TimeUnit.MILLISECONDS), "the blocked read was interrupted")
    }

    /**
     * ⚠⚠ A read stuck where an interrupt does not reach (a monitor, a native call) must not hold the
     * caller either, and the polls after it must neither wait on it nor start another behind it.
     */
    @Test
    fun aReadThatIgnoresItsInterruptIsSteppedRound_andReadAgainOnceItIsBack() {
        val release = CountDownLatch(1)
        val reads = AtomicInteger(0)
        val poller = TrayStatusPoller {
            if (reads.incrementAndGet() == 1) {
                // Deaf to interrupts, like a thread parked on a lock.
                while (release.count > 0) runCatching { release.await() }
            }
            TrayStatus(state = "SYNCED")
        }
        try {
            // wall-clock: the subject is a real timeout on a thread that will not be interrupted
            assertEquals(TrayStatus(), poller.poll(timeoutMs = 2_000))
            repeat(20) { assertEquals(TrayStatus(), poller.poll(HANG_GUARD_MS)) }
            assertEquals(1, reads.get(), "a poll started a read behind the stuck one")
        } finally {
            release.countDown()
        }
        // The stuck read is back: a poll reads again. Asked until its thread has finished the first.
        var status = TrayStatus()
        val pause = CountDownLatch(1)
        repeat(3_000) {
            if (status.state == null) {
                status = poller.poll(HANG_GUARD_MS)
                // wall-clock: gives the reading thread a moment to leave the first read; bounded by the repeat
                if (status.state == null) pause.await(10, TimeUnit.MILLISECONDS)
            }
        }
        assertEquals("SYNCED", status.state)
        assertEquals(2, reads.get())
    }

    /** A host that is simply gone: the window comes back after the grace, not before. */
    @Test
    fun aHostGoneWithTheScreenInUseCountsAsGoneAfterTheGrace() = runTest {
        var returnedAt = -1L
        val wait = launch {
            awaitTrayHostGoneForGood(graceMs = 5_000, pollMs = 1_000) { false }
            returnedAt = currentTime
        }
        advanceTimeBy(4_999)
        assertEquals(-1L, returnedAt, "a host that left a moment ago was taken for gone")
        advanceUntilIdle()
        assertEquals(5_000L, returnedAt)
        wait.join()
    }

    /**
     * ⚠⚠ GNOME's tray host is switched off for as long as the screen is blank or locked. However long
     * that lasts, it is not a host that left: the count runs only while the shield is down.
     */
    @Test
    fun aHostAwayBehindTheScreenShieldIsNotGone_howeverLongTheShieldStaysUp() = runTest {
        val shieldDownAt = 3_600_000L
        var returnedAt = -1L
        launch {
            awaitTrayHostGoneForGood(graceMs = 5_000, pollMs = 1_000) { currentTime <= shieldDownAt }
            returnedAt = currentTime
        }
        advanceTimeBy(shieldDownAt)
        assertEquals(-1L, returnedAt, "the window would have come back behind the lock screen")
        advanceUntilIdle()
        assertEquals(shieldDownAt + 5_000, returnedAt, "the grace runs from the moment the shield is down")
    }

    /**
     * ⚠⚠ The whole of it, as the tray uses it: a lock and an unlock, with the host back three seconds
     * after the shield is down, must not show the window. Before, it was shown the moment the host left.
     */
    @Test
    fun aLockAndUnlockNeverShowsTheWindow() = runTest {
        val hosted = MutableStateFlow(true)
        var shows = 0
        val watching = launch {
            showWindowWhenTrayHostIsGone(hosted, shieldUp = { currentTime in 10_000..70_000 }, retry = {}, show = { shows += 1 })
        }
        advanceTimeBy(10_000)
        hosted.value = false // the shield is up and the shell has switched its tray host off
        advanceTimeBy(60_000)
        assertEquals(0, shows, "the window came back behind the lock screen")
        advanceTimeBy(3_000) // shield down at 70 s, host back at 73 s
        hosted.value = true
        advanceTimeBy(60_000)
        assertEquals(0, shows, "the window came back after the unlock")
        watching.cancel()
    }

    /** A host that is really gone still brings the window back, once, and again if it happens again. */
    @Test
    fun aHostThatStaysAwayShowsTheWindowOncePerLoss() = runTest {
        val hosted = MutableStateFlow(true)
        var shows = 0
        val watching = launch { showWindowWhenTrayHostIsGone(hosted, shieldUp = { false }, retry = {}, show = { shows += 1 }) }
        hosted.value = false
        advanceTimeBy(4_999)
        assertEquals(0, shows)
        advanceTimeBy(60_000)
        assertEquals(1, shows)
        hosted.value = true
        advanceTimeBy(1_000)
        hosted.value = false
        advanceTimeBy(60_000)
        assertEquals(2, shows)
        watching.cancel()
    }

    /** A tray that never got a host (a start with none there) is a host that is gone, too. */
    @Test
    fun aTrayThatWasNeverHostedShowsTheWindowAfterTheGrace() = runTest {
        var shows = 0
        val watching = launch { showWindowWhenTrayHostIsGone(MutableStateFlow(false), { false }, {}, { shows += 1 }) }
        advanceTimeBy(60_000)
        assertEquals(1, shows)
        watching.cancel()
    }

    /**
     * ⚠⚠ The watcher's return is answered with one registration, and that one can fail. Asked again on
     * every tick, a registration that succeeds the second time ends the wait and nothing is shown.
     */
    @Test
    fun whileTheHostIsAwayRegistrationIsTriedAgain_andASuccessStopsTheWindow() = runTest {
        val hosted = MutableStateFlow(false)
        var tries = 0
        var shows = 0
        val watching = launch {
            showWindowWhenTrayHostIsGone(hosted, shieldUp = { false }, retry = { if (++tries == 3) hosted.value = true }, show = { shows += 1 })
        }
        advanceTimeBy(60_000)
        assertEquals(3, tries, "the retries went on after the host was back")
        assertEquals(0, shows)
        watching.cancel()
    }

    /**
     * A shell that does not answer is not a shield that is down: the count waits. ⚠ Not for ever, since
     * a window that never comes back is the worse failure.
     */
    @Test
    fun anUnansweredShieldQuestionHoldsTheCount_butNotForEver() = runTest {
        var returnedAt = -1L
        launch {
            awaitTrayHostGoneForGood(graceMs = 5_000, pollMs = 1_000) { null }
            returnedAt = currentTime
        }
        advanceTimeBy(MAX_UNKNOWN_TICKS * 1_000L)
        assertEquals(-1L, returnedAt, "a shell that did not answer was taken for an unlocked screen")
        advanceUntilIdle()
        assertEquals((MAX_UNKNOWN_TICKS + 5) * 1_000L, returnedAt)
    }

    private companion object {
        /** Far longer than any step here takes: reached only by a hang. */
        const val HANG_GUARD_MS = 30_000L
    }
}
