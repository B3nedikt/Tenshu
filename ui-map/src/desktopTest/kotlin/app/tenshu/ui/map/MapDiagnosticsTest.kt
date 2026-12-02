package app.tenshu.ui.map

import app.tenshu.diagnostics.DiagnosticSink
import app.tenshu.diagnostics.Diagnostics
import app.tenshu.diagnostics.LogItem
import app.tenshu.diagnostics.LogLevel
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MapDiagnosticsTest {

    private val items = mutableListOf<LogItem>()
    private val sink = object : DiagnosticSink {
        override fun append(level: LogLevel, tag: String, message: String, code: String?) {
            items += LogItem(0L, level, tag, message, code)
        }
        override fun recent(limit: Int) = items.takeLast(limit)
        override fun clear() = items.clear()
    }

    @AfterTest
    fun restoreTheGlobalFacade() = Diagnostics.install(DiagnosticSink.NoOp)

    @Test
    fun aDroppedZoomWarnsOnceAndNamesNoRegion() {
        Diagnostics.install(sink)
        val region = "secret-region-${System.nanoTime()}"

        repeat(3) { reportDroppedZooms(region, setOf(13, 14)) }

        val item = items.single()
        assertEquals(LogLevel.WARN, item.level)
        assertEquals("mapstream_zoom_dropped", item.code)
        assertFalse(region in item.message)
    }

    @Test
    fun nothingDroppedRecordsNothing() {
        Diagnostics.install(sink)

        reportDroppedZooms("region-${System.nanoTime()}", emptySet())

        assertTrue(items.isEmpty())
    }

    @Test
    fun aMacLogStaysOutOfTheSharedDataRoot() {
        val file = desktopDiagnosticsFile(appId = "TenshuFit", dataRootOverride = null, isMac = true, home = "/h")

        assertEquals(File("/h/Library/Logs/app.tenshu.TenshuFit/diagnostics.log"), file)
    }
}
