package app.tenshu.control.inference

import org.tenshu.file.proxy.PlainTextExtractor
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextExtractors
import org.tenshu.file.proxy.jvm.PdfBoxTextExtractor
import org.tenshu.inference.proxy.AmountRules
import org.tenshu.inference.proxy.DocumentDates
import org.tenshu.inference.proxy.FoundAmount
import java.io.File
import kotlin.test.Test

/**
 * **Measures `AmountRules` on real documents** (`core-chain-aggregates.md` A3, "done when").
 *
 * ⚠⚠ **Opt-in, and private by construction.** It runs only when BOTH `TENSHU_AMOUNTS_CORPUS` (the
 * documents) and `TENSHU_AMOUNTS_OUT` (where the report goes) name folders, and never under CI. It
 * reads the documents with the same extractors the desktop document pass uses (PDF text layer, plain
 * text). ⚠ The report quotes every money-like line, so its folder is the caller's choice and never
 * the corpus: a corpus inside a synced folder (Drive, iCloud) would upload the dump. Without both
 * variables it does nothing and passes — it is a tool, not a test of the code, and the gate runs it
 * as a no-op. Symlinks are not followed.
 *
 * Writes two files into `TENSHU_AMOUNTS_OUT`:
 *  - `amounts-report.md` — per document, every line where a rule found an amount, and every line
 *    that LOOKS like money where none was found (the candidates for a missed amount).
 *  - `amounts-check.tsv` — one row per finding and per candidate, with an empty `verdict` column to
 *    mark by hand: `ok` / `wrong` for a finding, `missed` / `fine` for a candidate. Precision and
 *    recall are counted from it.
 *
 * Run: `TENSHU_AMOUNTS_CORPUS=/path/to/documents TENSHU_AMOUNTS_OUT=/path/to/private/folder
 * ./gradlew :control-shared-proxy:desktopTest --tests '*AmountRulesMeasurement*' --rerun`
 */
class AmountRulesMeasurement {

    private val extractors = TextExtractors(listOf(PdfBoxTextExtractor(), PlainTextExtractor()))

    @Test
    fun measure() {
        if (System.getenv("CI") != null) return
        val folder = System.getenv("TENSHU_AMOUNTS_CORPUS")?.takeIf { it.isNotBlank() }?.let(::File) ?: return
        val out = System.getenv("TENSHU_AMOUNTS_OUT")?.takeIf { it.isNotBlank() }?.let(::File) ?: return
        require(folder.isDirectory) { "TENSHU_AMOUNTS_CORPUS is not a folder: $folder" }
        require(out.isDirectory) { "TENSHU_AMOUNTS_OUT is not a folder: $out" }
        require(out.canonicalFile != folder.canonicalFile) { "TENSHU_AMOUNTS_OUT must not be the corpus folder" }

        val report = StringBuilder("# AmountRules on ${folder.name} — rules ${AmountRules.PRODUCER}\n\n")
        val tsv = StringBuilder("document\tkind\tline\tfound\tverdict\n")
        var documents = 0
        var unread = 0
        var found = 0
        var candidates = 0

        val files = folder.walkTopDown()
            .onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) && !it.name.startsWith(".") }
            .sortedBy { it.relativeTo(folder).path }
        for (file in files) {
            val name = file.relativeTo(folder).path
            val extractor = extractors.forName(file.name) ?: continue
            documents++
            // ⚠ The size before the read: a file past the reader's cap is refused, never loaded whole.
            val tooLarge = file.length() > extractor.maxBytes
            val bytes = if (tooLarge) ByteArray(0) else file.readBytes()
            val text = when (val extraction = extractor.extract(bytes, cutShort = tooLarge)) {
                is TextExtraction.Text -> extraction.text
                is TextExtraction.Failed -> null.also { report.append("## $name\n\n_not read: ${extraction.reason}_\n\n") }
                is TextExtraction.NotNow -> null.also { report.append("## $name\n\n_not read now: ${extraction.reason}_\n\n") }
            }
            if (text == null) {
                unread++
                continue
            }
            if (text.isBlank()) {
                unread++
                report.append("## $name\n\n_no text: a scan needs OCR_\n\n")
                continue
            }

            val amounts = AmountRules.find(text)
            val byLine = amounts.groupBy { lineNumberOf(text, it.position) }
            // The document's own date (§4.6), as an ISO day, or why none.
            val date = DocumentDates.find(text)?.let(::isoDay) ?: "none found"
            tsv.append("$name\tdate\t\t$date\t\n")
            report.append("## $name\n\nDate: **$date**\n\n| # | line | found |\n|---|---|---|\n")
            text.split('\n').forEachIndexed { index, line ->
                val here = byLine[index].orEmpty()
                val shown = line.trim().replace("|", "\\|")
                when {
                    here.isNotEmpty() -> {
                        val label = here.joinToString("; ", transform = ::describe)
                        report.append("| ${index + 1} | `$shown` | **$label** |\n")
                        here.forEach { amount -> tsv.append("$name\tfound\t${tsvSafe(line.trim())}\t${describe(amount)}\t\n") }
                        found += here.size
                    }
                    LOOKS_LIKE_MONEY.containsMatchIn(line) -> {
                        report.append("| ${index + 1} | `$shown` | _— (looks like money)_ |\n")
                        tsv.append("$name\tcandidate\t${tsvSafe(line.trim())}\t\t\n")
                        candidates++
                    }
                }
            }
            report.append("\n")
        }

        report.insert(
            report.indexOf("\n\n") + 2,
            "$documents documents, $unread without text, $found amounts found, $candidates lines that look like money " +
                "and gave none.\n\nMark `amounts-check.tsv`: `ok` / `wrong` for each finding, `missed` / `fine` for each candidate.\n\n",
        )
        File(out, "amounts-report.md").writeText(report.toString())
        File(out, "amounts-check.tsv").writeText(tsv.toString())
        println("AmountRulesMeasurement -> $documents documents, $found amounts, $candidates candidates; wrote ${out.path}/amounts-report.md")
    }

    /** An epoch day as `yyyy-mm-dd` (Hinnant's civil_from_days). */
    private fun isoDay(epochDay: Long): String {
        val z = epochDay + 719468
        val era = (if (z >= 0) z else z - 146096) / 146097
        val doe = z - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = if (mp < 10) mp + 3 else mp - 9
        val y = yoe + era * 400 + if (m <= 2) 1 else 0
        return "$y-${m.toString().padStart(2, '0')}-${d.toString().padStart(2, '0')}"
    }

    private fun lineNumberOf(text: String, position: Int): Int = text.substring(0, position).count { it == '\n' }

    private fun describe(amount: FoundAmount): String {
        val sign = if (amount.minor < 0) "-" else ""
        val abs = kotlin.math.abs(amount.minor)
        val value = "$sign${abs / 100}.${(abs % 100).toString().padStart(2, '0')}"
        return listOfNotNull(amount.currency ?: "???", value, amount.role).joinToString(" ")
    }

    private fun tsvSafe(text: String) = text.replace('\t', ' ')

    private companion object {
        /** A line a reader might call money: two decimals, or a currency sign or code. */
        val LOOKS_LIKE_MONEY = Regex("""\d[.,]\d{2}(?!\d)|[€£$]|\b(?:EUR|USD|GBP|CHF)\b""")
    }
}
