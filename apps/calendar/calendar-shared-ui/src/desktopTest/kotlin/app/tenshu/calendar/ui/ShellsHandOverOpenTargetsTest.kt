package app.tenshu.calendar.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every Calendar shell hands the cross-app inbox to `App` (`control-cross-app-open.md` §5n).
 *
 * ⚠⚠ **The shell is where this broke, not the router.** The shared `App` routed correctly and its
 * test passed, while the desktop shell called `App()` with nothing: the target was delivered, the app came
 * forward, and nothing navigated, with every signal saying the open had worked. Timeline shipped the
 * same omission first (§5l.3). Nothing composes a shell in a test, so this reads its source.
 */
class ShellsHandOverOpenTargetsTest {

    @Test
    fun android() = assertHandsOverOpenTargets("../calendar-android/src/main/java/app/tenshu/calendar/android/MainActivity.kt")

    @Test
    fun desktop() = assertHandsOverOpenTargets("../calendar-desktop/src/jvmMain/kotlin/app/tenshu/calendar/Main.kt")

    /**
     * The arguments of the first `App(` *call* in [file], comments stripped.
     *
     * ⚠⚠ Comments are stripped because the defect hid in one: each of these shells carried a header
     * comment spelling out `App(openTargets = …)` above a call that passed nothing.
     */
    private fun appCallArguments(file: File): String {
        assertTrue(file.isFile, "${file.path} not found from ${File(".").absolutePath}")
        val source = withoutComments(file.readText())
        val call = Regex("""(?<!fun )\bApp\(""").find(source)
            ?: fail("${file.path} never calls App(")
        var depth = 0
        for (i in call.range.last until source.length) {
            when (source[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return source.substring(call.range.last + 1, i)
            }
        }
        fail("unbalanced App( call in ${file.path}")
    }

    private fun assertHandsOverOpenTargets(path: String) {
        val arguments = appCallArguments(File(path))
        // ⚠ `unhandledTargets`, never `targets`: a rebuilt root (a rotation, a Control wall lifting)
        // re-collects, and a replayed target would replace the back stack a second time.
        assertTrue(
            Regex("""\bopenTargets\s*=[^,]*\.unhandledTargets\b""").containsMatchIn(arguments),
            "$path calls App($arguments) without openTargets = <inbox>.unhandledTargets — a " +
                "cross-app open would be delivered and navigate nowhere",
        )
    }

    /**
     * [source] with its comments blanked. ⚠ String-aware, not a regex: Fit's file picker passes the
     * any-MIME string (star, slash, star), which a block-comment pattern reads as a comment opening
     * and so swallows `setContent` and the `App(` call with it.
     */
    private fun withoutComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        fun at(token: String) = source.startsWith(token, i)
        while (i < source.length) {
            when {
                at("//") -> while (i < source.length && source[i] != '\n') i++
                at("/*") -> {
                    var depth = 0
                    do {
                        if (at("/*")) { depth++; i += 2 } else if (at("*/")) { depth--; i += 2 } else i++
                    } while (depth > 0 && i < source.length)
                }
                at("\"\"\"") -> {
                    val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                    out.append(source, i, end); i = end
                }
                source[i] == '"' || source[i] == '\'' -> {
                    val quote = source[i]
                    out.append(source[i++])
                    while (i < source.length && source[i] != quote) {
                        if (source[i] == '\\') out.append(source[i++])
                        if (i < source.length) out.append(source[i++])
                    }
                    if (i < source.length) out.append(source[i++])
                }
                else -> out.append(source[i++])
            }
        }
        return out.toString()
    }
}
