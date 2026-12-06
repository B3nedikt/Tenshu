package org.tenshu.inference.proxy.fts

import kotlinx.coroutines.test.runTest
import org.tenshu.inference.proxy.ExtractorStamp
import org.tenshu.inference.proxy.TextIndexOutOfStep
import org.tenshu.inference.proxy.TextIndexState
import org.tenshu.inference.proxy.TextIndexWriteFailed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The durable text index against the **real** FTS5 each platform ships: `sqlite-bundled` on the
 * JVM, the vendored amalgamation on the iOS simulator (`drive-content-search.md` §21). One file,
 * compiled into both test sets; [IndexTestFiles] is all that differs.
 *
 * ⚠ What a query does here is FTS5's behaviour, not ours, so these cases are the record of it: a
 * change of tokenizer, of SQLite version or of the query construction that alters any of them is
 * a change to what a user's search finds.
 */
class Fts5TextIndexTest {

    private val plain = ExtractorStamp("plainText", 1)
    private val max = 160

    private fun path(): String = IndexTestFiles.newDirectory() + "/text-index.db"

    private fun onDisk(file: String, needle: String): Boolean = IndexTestFiles.bytes(file).contains(needle.encodeToByteArray())

    private fun ByteArray.contains(needle: ByteArray): Boolean =
        (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }

    private suspend fun Fts5TextIndex.add(contentId: String, text: String, filePath: String = "/$contentId.txt") {
        val generation = generation()
        assertTrue(put(generation, contentId, plain, text, "textLayer", truncated = false))
        assertTrue(link(generation, filePath, contentId))
    }

    private suspend fun Fts5TextIndex.find(vararg terms: String, limit: Int = 10): List<String> =
        search(terms.toList(), limit, 0, max).map { it.contentId }

    @Test
    fun aWordIsFoundAndTheBetterMatchComesFirst() = runTest {
        val index = Fts5TextIndex(path())
        // ⚠ The stronger match is added LAST: an index that returned rows in insertion order
        // would pass a test that seeded it first, and the ranking would be untested.
        index.add("a", "The invoice is attached. Nothing else of note in this long letter about the weather.")
        index.add("b", "Minutes of the meeting.")
        index.add("c", "Invoice. Invoice 2024-113. Please pay the invoice.")

        assertEquals(listOf("c", "a"), index.find("invoice"))
        val hits = index.search(listOf("invoice"), 10, 0, max)
        assertTrue(hits[0].score!! > hits[1].score!!, "bm25 order must survive the score mapping: $hits")
    }

    @Test
    fun everyTermMustBePresent() = runTest {
        val index = Fts5TextIndex(path())
        index.add("a", "invoice for the Berlin office")
        index.add("b", "invoice for the Lisbon office")

        assertEquals(listOf("b"), index.find("invoice", "lisbon"))
        assertEquals(emptyList(), index.find("invoice", "madrid"))
    }

    /** What the trigram tokenizer is chosen for: a match inside a word, and text with no spaces. */
    @Test
    fun aSubstringAndUnspacedTextAreFound() = runTest {
        val index = Fts5TextIndex(path())
        index.add("a", "Rechnungsnummer 2024-113")
        index.add("b", "東京都庁の会議資料です")

        assertEquals(listOf("a"), index.find("nungsnum"))
        assertEquals(listOf("a"), index.find("RECHNUNG"), "matching is case-insensitive")
        assertEquals(listOf("b"), index.find("会議資料"))
    }

    /**
     * ⚠⚠ A term under three characters is not in a trigram index — `MATCH` finds nothing for it
     * (`BundledSqliteFts5Test`) — and two-character words are ordinary in Japanese and Chinese. It
     * is answered by a scan, unranked.
     */
    @Test
    fun aTermTooShortForTheIndexIsFoundByAScanAndCarriesNoScore() = runTest {
        val index = Fts5TextIndex(path())
        index.add("a", "東京の天気")
        index.add("b", "大阪の天気")
        index.add("c", "An ox and a cart")

        assertEquals(listOf("a"), index.find("東京"))
        assertEquals(listOf("c"), index.find("OX"), "the scan folds ASCII case")
        val hit = index.search(listOf("東京"), 10, 0, max).single()
        assertNull(hit.score)
        assertTrue("東京" in hit.snippet)
    }

    @Test
    fun aShortTermNarrowsWhatTheIndexedTermsFound() = runTest {
        val index = Fts5TextIndex(path())
        index.add("a", "invoice no 7 for ox carts")
        index.add("b", "invoice no 8 for horses")

        assertEquals(listOf("a"), index.find("invoice", "ox"))
        assertEquals(listOf("a", "b"), index.find("invoice", "no").sorted())
    }

    /** ⚠⚠ Nothing in a query is FTS5 or LIKE syntax: it comes from a search box. */
    @Test
    fun queryCharactersAreTextNotSyntax() = runTest {
        val index = Fts5TextIndex(path())
        index.add("a", "say \"hello\" to them")
        index.add("b", "100% of a_b and NOT less; a OR b* (col:x) NEAR it")
        index.add("c", "nothing special here")

        assertEquals(listOf("a"), index.find("\"hello\""))
        assertEquals(listOf("b"), index.find("100%"))
        assertEquals(listOf("b"), index.find("a_b"))
        assertEquals(listOf("b"), index.find("col:x"))
        assertEquals(listOf("b"), index.find("b*"))
        // Operators as words: every one must be found literally, not applied.
        assertEquals(listOf("b"), index.find("NOT", "NEAR"))
        // Short terms holding LIKE's own wildcards.
        assertEquals(listOf("b"), index.find("0%"))
        assertEquals(listOf("b"), index.find("_b"))
        assertEquals(emptyList(), index.find("x%"), "a `%` must not match any character")
    }

    @Test
    fun theSnippetShowsTheMatchAndIsCapped() = runTest {
        val index = Fts5TextIndex(path())
        val filler = "lorem ipsum dolor sit amet ".repeat(200)
        index.add("a", filler + "the secret word is marmalade today " + filler)

        val hit = index.search(listOf("marmalade"), 10, 0, max).single()
        assertTrue("marmalade" in hit.snippet, hit.snippet)
        assertTrue(hit.snippet.length <= max, "snippet of ${hit.snippet.length} chars")
        assertFalse(hit.snippet.any { it == '\u0002' || it == '\u0003' }, "match markers leaked: ${hit.snippet}")
        assertTrue(index.search(listOf("marmalade"), 10, 0, 20).single().snippet.length <= 20)
        // The scan path is capped by the same argument.
        index.add("b", filler + " ox " + filler)
        assertTrue(index.search(listOf("ox"), 10, 0, 20).single().snippet.length <= 20)
    }

    @Test
    fun aSecondPutReplacesTheTextAndAMarkDropsIt() = runTest {
        val index = Fts5TextIndex(path())
        index.add("a", "the first draft mentions apricots")
        index.add("a", "the second draft mentions quinces")

        assertEquals(emptyList(), index.find("apricots"))
        assertEquals(listOf("a"), index.find("quinces"))
        assertEquals(1, index.indexedCount())

        val newer = ExtractorStamp("plainText", 2)
        assertTrue(index.markWithoutText(index.generation(), "a", newer))
        assertEquals(emptyList(), index.find("quinces"))
        assertEquals(0, index.indexedCount())
        assertEquals(newer, index.stampOf("a"), "a look that found no text is still a look")
    }

    @Test
    fun aLinkMovesWithARenameAndACopyAddsOne() = runTest {
        val index = Fts5TextIndex(path())
        index.add("a", "apricots", filePath = "/old.txt")
        val generation = index.generation()

        index.link(generation, "/copy.txt", "a")
        assertEquals(listOf("/copy.txt", "/old.txt"), index.pathsOf("a"))
        // The same path now carries other content.
        index.link(generation, "/old.txt", "b")
        assertEquals(listOf("/copy.txt"), index.pathsOf("a"))
        assertEquals(listOf("/copy.txt" to "a", "/old.txt" to "b"), index.links(10, 0))
        assertEquals(listOf("/old.txt" to "b"), index.links(10, 1))
    }

    /** ⚠⚠ How a deleted document's words leave the device: the text row goes, not a pointer to it. */
    @Test
    fun contentNoPathLinksToIsForgottenTextAndAll() = runTest {
        val file = path()
        val index = Fts5TextIndex(file)
        index.add("gone", "the word zanzibar appears only here")
        index.add("kept", "nothing remarkable")

        assertEquals(1, index.forgetPaths(listOf("/gone.txt", "/never-linked.txt")))
        assertEquals(1, index.forgetUnlinked())

        assertEquals(emptyList(), index.find("zanzibar"))
        assertNull(index.stampOf("gone"))
        assertEquals(listOf("kept"), index.find("remarkable"))
        index.close()
        assertFalse(
            onDisk(file, "zanzibar"),
            "the forgotten text is still in the database file",
        )
    }

    /**
     * ⚠⚠ The same for the INDEX, which is a second copy of the text in three-character pieces.
     * FTS5 leaves a deleted row's terms in its segments until a merge unless `secure-delete` is
     * set on the table — and the database's own `secure_delete` pragma does not reach them, which
     * is why the word-level check above cannot see this one. A single nine-byte term (three CJK
     * characters, so exactly one trigram, sorted after every ASCII term and so stored whole) is
     * what makes the residue findable.
     */
    @Test
    fun aForgottenDocumentsTermsLeaveTheIndexSegmentsToo() = runTest {
        val file = path()
        val index = Fts5TextIndex(file)
        val term = "鱻龘鬱"
        index.add("gone", term)
        index.add("kept", "nothing remarkable")
        fun present() = onDisk(file, term)
        index.close()
        assertTrue(present(), "precondition: the term is on disk while the document is indexed")

        index.forgetPaths(listOf("/gone.txt"))
        index.forgetUnlinked()
        index.close()

        assertFalse(present(), "the forgotten document's index term is still in the database file")
    }

    /**
     * `drive-content-search.md` CS5-D6: the text read from scans is named by its source and goes when
     * text in images is switched off — from the file, as a forgotten document's does — while its
     * links stay, so the next pass reads the document again.
     */
    @Test
    fun ocrTextIsNamedBySource_andForgottenFromTheFile_keepingItsLinks() = runTest {
        val file = path()
        val index = Fts5TextIndex(file)
        val term = "鱻龘鬱"
        val generation = index.generation()
        assertTrue(index.put(generation, "scan", plain, term, "ocr", truncated = false))
        assertTrue(index.link(generation, "/scan.pdf", "scan"))
        index.add("typed", "nothing remarkable")
        assertTrue(index.markWithoutText(generation, "blank", plain))

        assertEquals(listOf("scan"), index.contentIdsFrom("ocr"))
        assertEquals(1, index.forgetContents(listOf("scan", "scan", "absent")))

        assertEquals(emptyList(), index.contentIdsFrom("ocr"))
        assertNull(index.stampOf("scan"))
        assertEquals(listOf("/scan.pdf"), index.pathsOf("scan"))
        assertEquals(listOf("typed"), index.find("remarkable"))
        // ⚠⚠ The row stays, empty: once its last link goes, the reconcile must still find it.
        assertEquals(1, index.forgetPaths(listOf("/scan.pdf")))
        assertTrue("scan" in index.unlinkedContentIds(), "${index.unlinkedContentIds()}")
        assertEquals(1, index.indexedCount(), "the emptied row holds no text")
        index.close()
        assertFalse(onDisk(file, term), "the OCR text is still in the database file")
    }

    @Test
    fun whatIsStoredSurvivesAReopen() = runTest {
        val file = path()
        Fts5TextIndex(file).apply {
            add("a", "apricots in brandy")
            close()
        }
        val reopened = Fts5TextIndex(file)

        assertIs<TextIndexState.Ready>(reopened.state())
        assertEquals(listOf("a"), reopened.find("brandy"))
        assertEquals(plain, reopened.stampOf("a"))
        assertEquals(listOf("/a.txt"), reopened.pathsOf("a"))
    }

    /**
     * ⚠⚠ `clear` removes the FILE. Emptying the tables would leave the text in the file's free
     * pages, and the next process — in the next realm — would open a database that still holds it.
     */
    @Test
    fun aClearedIndexLeavesNoFileAndStaysClearedAcrossAReopen() = runTest {
        val file = path()
        val index = Fts5TextIndex(file)
        index.add("a", "the word zanzibar")

        index.clear()

        assertFalse(IndexTestFiles.exists(file), "the database file survived a clear")
        assertEquals(0, Fts5TextIndex(file).indexedCount())
        assertEquals(0, index.indexedCount(), "the cleared instance is usable, and empty")
        assertEquals(emptyList(), index.find("zanzibar"))
    }

    /**
     * The completed-pass marker (`drive-content-search.md` §17) is in the file: it survives a
     * reopen, does not put the index out of step, and goes with the file at a clear or a rebuild —
     * the realm wipe and the consent withdrawal both clear.
     */
    @Test
    fun theCompletedMarker_survivesAReopen_andGoesWithAClearOrARebuild() = runTest {
        val file = path()
        Fts5TextIndex(file).apply {
            assertFalse(passCompleted(), "a new index has been through no library")
            assertTrue(markPassCompleted(generation()))
            close()
        }
        val reopened = Fts5TextIndex(file)
        assertIs<TextIndexState.Ready>(reopened.state(), "the marker put the index out of step")
        assertTrue(reopened.passCompleted())

        reopened.clear()
        assertFalse(reopened.passCompleted(), "a clear kept the marker")
        assertFalse(Fts5TextIndex(file).passCompleted(), "a clear kept the marker in the file")

        assertTrue(reopened.markPassCompleted(reopened.generation()))
        reopened.rebuild()
        assertFalse(reopened.passCompleted(), "a rebuild kept the marker")
    }

    /** ⚠ A pass whose index was cleared under it does not mark the new one. */
    @Test
    fun aMarkNamingAnOlderGenerationIsRefused() = runTest {
        val index = Fts5TextIndex(path())
        val before = index.generation()
        index.clear()

        assertFalse(index.markPassCompleted(before))
        assertFalse(index.passCompleted())
    }

    /** ⚠⚠ A pass that started before a clear must not write after it (a realm reset mid-pass). */
    @Test
    fun aWriteNamingAnOlderGenerationIsRefused() = runTest {
        val index = Fts5TextIndex(path())
        val before = index.generation()
        index.clear()

        assertFalse(index.put(before, "a", plain, "text of the realm that is gone", "textLayer", false))
        assertFalse(index.link(before, "/a.txt", "a"))
        assertFalse(index.markWithoutText(before, "a", plain))
        assertEquals(0, index.indexedCount())
        assertEquals(emptyList(), index.links(10, 0))
        assertTrue(index.put(index.generation(), "a", plain, "new realm", "textLayer", false))
    }

    /** ⚠⚠ Text indexed under another tokenizer is not searched and not added to: out of step. */
    @Test
    fun anIndexBuiltWithAnotherTokenizerIsOutOfStepUntilRebuilt() = runTest {
        val file = path()
        Fts5TextIndex(file, tokenizer = "unicode61").apply {
            add("a", "apricots")
            close()
        }
        val index = Fts5TextIndex(file)

        assertIs<TextIndexState.OutOfStep>(index.state())
        assertFailsWith<TextIndexOutOfStep> { index.search(listOf("apricots"), 10, 0, max) }
        assertFailsWith<TextIndexOutOfStep> { index.indexedCount() }
        assertFalse(index.put(index.generation(), "b", plain, "quinces", "textLayer", false))

        val before = index.generation()
        index.rebuild()

        assertIs<TextIndexState.Ready>(index.state())
        assertTrue(index.generation() > before)
        assertEquals(0, index.indexedCount(), "a rebuild converts nothing")
        index.add("b", "quinces")
        assertEquals(listOf("b"), index.find("quinces"))
    }

    @Test
    fun anIndexOfAnotherFormatIsOutOfStep() = runTest {
        val file = path()
        Fts5TextIndex(file).apply {
            add("a", "apricots")
            close()
        }
        platformIndexSqlDriver.open(file).use { it.exec("UPDATE meta SET value = '999' WHERE key = 'format'") }

        assertIs<TextIndexState.OutOfStep>(Fts5TextIndex(file).state())
    }

    /** ⚠⚠ A file that will not open is out of step — never an empty index, never a crash. */
    @Test
    fun aFileThatIsNotADatabaseIsOutOfStepAndARebuildReplacesIt() = runTest {
        val file = path()
        IndexTestFiles.write(file, ByteArray(4096) { 0x5A })
        val index = Fts5TextIndex(file)

        assertIs<TextIndexState.OutOfStep>(index.state())
        assertFailsWith<TextIndexOutOfStep> { index.search(listOf("anything"), 10, 0, max) }

        index.rebuild()
        index.add("a", "apricots")
        assertEquals(listOf("a"), index.find("apricots"))
    }

    @Test
    fun resultsArePagedBestFirstWithoutRepeats() = runTest {
        val index = Fts5TextIndex(path())
        repeat(7) { i -> index.add("c$i", "marmalade ".repeat(i + 1)) }

        val first = index.search(listOf("marmalade"), 3, 0, max).map { it.contentId }
        val second = index.search(listOf("marmalade"), 3, 3, max).map { it.contentId }
        val third = index.search(listOf("marmalade"), 3, 6, max).map { it.contentId }

        assertEquals(7, (first + second + third).toSet().size)
        assertEquals(3, first.size)
        assertEquals(1, third.size)
    }

    /** The database is the index's own file: opening it creates nothing beside what SQLite needs. */
    @Test
    fun nothingIsOpenedUntilTheIndexIsUsed() = runTest {
        val file = path()
        val index = Fts5TextIndex(file)
        assertFalse(IndexTestFiles.exists(file), "constructing the index touched the disk")

        index.add("a", "apricots")
        assertTrue(IndexTestFiles.exists(file))
    }

    /**
     * ⚠⚠ A file that will not open for a reason unrelated to its contents is `Unavailable`, never
     * `OutOfStep` — the pass answers out-of-step with a rebuild, which deletes the index.
     */
    @Test
    fun anIndexThatCannotBeOpenedForNow_isUnavailable_andUsableAgainOnceItCan() = runTest {
        val blocker = IndexTestFiles.newDirectory() + "/not-a-directory"
        IndexTestFiles.write(blocker, "x".encodeToByteArray())
        // The parent "directory" is a file, so the database cannot be created or opened there.
        val index = Fts5TextIndex("$blocker/text-index.db")

        assertIs<TextIndexState.Unavailable>(index.state())
        assertFailsWith<TextIndexWriteFailed> { index.put(index.generation(), "a", plain, "apricots", "textLayer", false) }

        // The obstacle goes away; nothing was latched, so the same instance works.
        IndexTestFiles.delete(blocker)
        assertIs<TextIndexState.Ready>(index.state())
        assertTrue(index.put(index.generation(), "a", plain, "apricots", "textLayer", false))
    }

    /** A file that is not a database IS out of step: that verdict is about its contents. */
    @Test
    fun aFileThatIsNotADatabase_isOutOfStep() = runTest {
        val file = path()
        IndexTestFiles.write(file, "this is not an sqlite file, at some length, at all ".repeat(40).encodeToByteArray())

        assertIs<TextIndexState.OutOfStep>(Fts5TextIndex(file).state())
    }
}
