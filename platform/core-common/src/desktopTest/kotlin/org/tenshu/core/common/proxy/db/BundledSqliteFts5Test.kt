package org.tenshu.core.common.proxy.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Whether the SQLite that `androidx.sqlite:sqlite-bundled` ships is compiled with **FTS5**, and with
 * which tokenizers — the fact `drive-content-search.md` §4 rests its index on.
 *
 * ⚠⚠ **Evidence for the desktop JVM only.** The bundled driver loads a native library per platform:
 * this run exercises the host's (linux-x64 or macOS) build of it. It is *indicative* for Android,
 * whose AAR carries `.so` files compiled from the same source with, as far as anyone has checked, the
 * same options — and it says **nothing** about iOS, which links no `androidx.sqlite` artifact at all
 * and compiles its own vendored amalgamation (`src/nativeInterop/sqlite/`, flags in
 * `scripts/build-sqlite-apple.sh`).
 *
 * ⚠ Each case creates the table, inserts and **matches**: a build can accept `CREATE VIRTUAL TABLE`
 * for a module it resolves lazily, so only a returned row shows the tokenizer ran.
 */
class BundledSqliteFts5Test {

    private fun open(): SQLiteConnection =
        BundledSQLiteDriver().open(createTempDirectory("fts5-probe").resolve("probe.db").toString())

    private fun SQLiteConnection.matches(table: String, query: String): List<String> {
        val out = mutableListOf<String>()
        prepare("SELECT body FROM $table WHERE $table MATCH ?").use { statement ->
            statement.bindText(1, query)
            while (statement.step()) out += statement.getText(0)
        }
        return out
    }

    @Test
    fun fts5WithTheUnicode61TokenizerIndexesAndMatches() {
        val connection = open()
        try {
            connection.execSQL("CREATE VIRTUAL TABLE docs USING fts5(body, tokenize = 'unicode61')")
            connection.execSQL("INSERT INTO docs(body) VALUES ('Invoice 2024-113 for the Tōkyō office')")
            assertEquals(listOf("Invoice 2024-113 for the Tōkyō office"), connection.matches("docs", "invoice"))
            // unicode61 folds diacritics by default, and matches whole tokens only.
            assertEquals(1, connection.matches("docs", "tokyo").size)
            assertEquals(0, connection.matches("docs", "voic").size)
        } finally {
            connection.close()
        }
    }

    @Test
    fun fts5WithTheTrigramTokenizerIndexesAndMatchesSubstrings() {
        val connection = open()
        try {
            connection.execSQL("CREATE VIRTUAL TABLE docs USING fts5(body, tokenize = 'trigram')")
            connection.execSQL("INSERT INTO docs(body) VALUES ('Invoice 2024-113 for the 東京都庁 office')")
            // A substring inside a word, which unicode61 cannot find.
            assertEquals(1, connection.matches("docs", "voic").size)
            // Text with no word boundaries at all.
            assertEquals(1, connection.matches("docs", "\"東京都\"").size)
            // ⚠ Fewer than three characters is no trigram: the MATCH is legal and finds nothing.
            assertEquals(0, connection.matches("docs", "in").size)
        } finally {
            connection.close()
        }
    }

    /** What the driver's own SQLite says it is, so the PR records a version rather than a guess. */
    @Test
    fun theBundledLibraryReportsFts5AmongItsCompileOptions() {
        val connection = open()
        try {
            val options = mutableListOf<String>()
            connection.prepare("PRAGMA compile_options").use { statement ->
                while (statement.step()) options += statement.getText(0)
            }
            val version = connection.prepare("SELECT sqlite_version()").use { statement ->
                statement.step()
                statement.getText(0)
            }
            println("BundledSqliteFts5Test -> sqlite $version, fts options: ${options.filter { "FTS" in it }}")
            assertEquals(true, options.any { it == "ENABLE_FTS5" }, "ENABLE_FTS5 missing from $options")
        } finally {
            connection.close()
        }
    }
}
