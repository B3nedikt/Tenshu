package app.tenshu.ui.resources

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * House style for `:ui-core`'s user-facing copy, the strings every app shows: no dashes as
 * punctuation. An em dash (or the spaced en dash German typography uses for the same job) reads as
 * machine-written, so prose says it with a full stop, a comma, a colon or parentheses instead. A
 * string that is ONLY dashes and spaces is a placeholder glyph and is allowed. Comments are not
 * copy and are not checked. Drive and Control hold their catalogues to the same rule in their own
 * `CopyStyleTest`; the iOS twins of these strings (`tenshu-sdk-ios-core`'s `stripText` and
 * `ErrorCopySurface`) follow them.
 */
class CopyStyleTest {

    // Gradle runs desktopTest with the module directory as the working directory.
    private val resources = File("src/commonMain/composeResources")

    @Test
    fun noComposeStringUsesADashAsPunctuation() {
        val files = resources.listFiles { f -> f.isDirectory && f.name.startsWith("values") }
            ?.map { File(it, "strings.xml") }?.filter { it.isFile }.orEmpty()
        assertTrue(files.size >= 2, "Found only $files under ${resources.absolutePath}; update this test if they moved")

        val entry = Regex("""<(string|item)\b([^>]*)>(.*?)</\1>""", RegexOption.DOT_MATCHES_ALL)
        val offenders = files.flatMap { file ->
            val xml = file.readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
            entry.findAll(xml).map { it.groupValues[2].trim() to it.groupValues[3] }
                .filter { (_, text) -> "—" in text || " – " in text }
                .filterNot { (_, text) -> text.all { it.isWhitespace() || it == '—' || it == '–' } }
                .map { (attrs, text) -> "${file.parentFile.name} $attrs: $text" }
                .toList()
        }
        assertEquals(emptyList(), offenders, "Rewrite these without a dash as punctuation")
    }
}
