package app.tenshu.photos.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.photos.ui.screens.duplicates.DuplicatesCopy
import app.tenshu.photos.ui.screens.duplicates.DuplicatesReport
import app.tenshu.photos.ui.screens.duplicates.duplicatesConsequenceText
import app.tenshu.photos.ui.screens.duplicates.duplicatesHeadingText
import app.tenshu.photos.ui.screens.duplicates.duplicatesReportMessage
import app.tenshu.photos.ui.screens.duplicates.duplicatesReportTitle
import app.tenshu.photos.ui.screens.duplicates.duplicatesSummaryText
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The editor, Duplicates and the routes into them stay translated.
 *
 * ⚠ A JVM reader of the sources and catalogues, `StringResourceFormatTest`'s shape: a literal compiles
 * and passes every screen test under the pinned English locale, so only reading the file catches it.
 */
class PhotosEditorDuplicatesStringsTest {

    private val moduleRoot = File(".").canonicalFile
    private val screens = "src/commonMain/kotlin/app/tenshu/photos/ui"
    private val catalogues = "src/commonMain/composeResources"

    private fun source(path: String) = File(moduleRoot, "$screens/$path").readText()

    private fun catalogue(dir: String) = File(moduleRoot, "$catalogues/$dir/strings.xml").readText()

    private fun keys(xml: String) =
        Regex("""<(?:string|plurals|string-array)\s+name="([^"]+)"""").findAll(xml).map { it.groupValues[1] }.toSet()

    /** The translated entries' text, comments excluded. */
    private fun guardedText(xml: String) =
        Regex("""<(string|plurals)\s+name="(photos_(?:editor|duplicates|viewer)_[^"]+)"[^>]*>(.*?)</\1>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { it.groupValues[2] to it.groupValues[3] }.toList()

    @Test
    fun theseScreensDrawNoLiteralCopy() {
        val offenders = SCREENS.flatMap { path ->
            source(path).lineSequence().withIndex()
                .filter { (_, line) -> !line.trimStart().startsWith("//") && !line.trimStart().startsWith("*") }
                .filter { (_, line) -> LITERAL_COPY.containsMatchIn(line) }
                .map { (index, line) -> "$path:${index + 1}: ${line.trim()}" }
                .toList()
        }
        assertTrue(offenders.isEmpty(), "Move these to composeResources:\n" + offenders.joinToString("\n"))
    }

    /** The shared English must not reach Compose by the back door. Filter looks are product names. */
    @Test
    fun theseScreensDoNotDrawSharedEnglish() {
        val editor = source("screens/editor/PhotoEditorScreen.kt")
        val duplicates = source("screens/duplicates/DuplicatesScreen.kt")
        val english = Regex("""\b(?:tab|tool|open|preset|color|width)\.label\b""").findAll(editor).map { it.value }.toList()
        assertEquals(emptyList(), english)
        assertTrue("DuplicatesCopy." !in duplicates, "DuplicatesCopy is the SwiftUI shell's English")
        for (field in listOf("status.text", "state.summary", "report.title", "report.message", "confirmation.title")) {
            assertTrue(field !in duplicates, "$field is English: render it from the state's facts")
        }
    }

    @Test
    fun germanMirrorsEnglishKeyForKey() {
        val en = keys(catalogue("values"))
        val de = keys(catalogue("values-de"))
        assertEquals(emptySet(), en - de, "missing from German")
        assertEquals(emptySet(), de - en, "missing from English")
    }

    @Test
    fun theCopySaysNeitherTapNorUsesAnEmDash() {
        for (dir in listOf("values", "values-de")) {
            val entries = guardedText(catalogue(dir))
            assertTrue(entries.size > 100, "the scan found only ${entries.size} entries in $dir")
            val offenders = entries.filter { (_, text) -> '—' in text || TOUCH_ONLY.containsMatchIn(text) }
            assertEquals(emptyList(), offenders, dir)
        }
    }

    /** SwiftUI words these from `DuplicatesCopy`; the two English copies may not drift. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun englishMatchesTheCopyTheSwiftUiShellDraws() = runComposeUiTest {
        val reports = listOf(
            DuplicatesCopy.STILL_WAITING,
            DuplicatesCopy.CHANGED,
            DuplicatesCopy.survivorUnconfirmed("IMG_1.jpg"),
            DuplicatesCopy.keepReport(3, 2, 0, 0, 0, true),
            DuplicatesCopy.keepReport(1, 1, 0, 0, 0, false),
            DuplicatesCopy.keepReport(4, 0, 1, 2, 1, false),
            DuplicatesCopy.keepReport(5, 0, 2, 1, 2, false),
        )
        val rendered = mutableListOf<Pair<String, String>>()
        setContent {
            pair(duplicatesSummaryText(1, 1), DuplicatesCopy.summary(1, 1), rendered)
            pair(duplicatesSummaryText(3, 812), DuplicatesCopy.summary(3, 812), rendered)
            pair(duplicatesHeadingText(2, locked = false), DuplicatesCopy.heading(2), rendered)
            pair(duplicatesHeadingText(2, locked = true), DuplicatesCopy.lockedHeading(2), rendered)
            for (permanently in listOf(false, true)) for (others in listOf(1, 2)) {
                pair(duplicatesConsequenceText(others, permanently), DuplicatesCopy.consequence(others, permanently), rendered)
            }
            reports.forEach { report -> reportPair(report, rendered) }
        }
        waitForIdle()
        assertTrue(rendered.size >= 22, "rendered only ${rendered.size}")
        rendered.forEach { (compose, shared) -> assertEquals(shared, compose) }
    }

    @Composable
    private fun reportPair(report: DuplicatesReport, out: MutableList<Pair<String, String>>) {
        pair(duplicatesReportTitle(report.reason), report.title, out)
        pair(duplicatesReportMessage(report.reason), report.message, out)
    }

    private fun pair(compose: String, shared: String, out: MutableList<Pair<String, String>>) {
        out += compose to shared
    }

    private companion object {
        val SCREENS = listOf(
            "screens/editor/PhotoEditorScreen.kt",
            "screens/duplicates/DuplicatesScreen.kt",
            "screens/viewer/PhotoViewerScreen.kt",
            "screens/collections/CollectionsScreen.kt",
            "App.kt",
        )

        /** A capitalised literal handed to a text-bearing parameter or drawing call. */
        val LITERAL_COPY = Regex(
            """(?:\bText\(|\bSheetHeading\(|\bToolButton\(|\b(?:contentDescription|label|title|text)\s*=\s*(?:if \([^)]*\) )?)"[A-Z]""",
        )

        val TOUCH_ONLY = Regex("""\b(?:tap|taps|tapping|tippe|tippen)\b""", RegexOption.IGNORE_CASE)
    }
}
