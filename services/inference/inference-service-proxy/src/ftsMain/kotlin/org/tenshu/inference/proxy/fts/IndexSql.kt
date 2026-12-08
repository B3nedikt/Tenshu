package org.tenshu.inference.proxy.fts

import kotlinx.coroutines.CoroutineDispatcher

/**
 * The SQLite [Fts5TextIndex] needs, and nothing more (`drive-content-search.md` §21): the same
 * index runs on `androidx.sqlite` (JVM, Android) and on the iOS store's own build.
 *
 * ⚠⚠ Whichever SQLite answers must have **FTS5 with the trigram tokenizer** compiled in. On iOS
 * that is `scripts/build-sqlite-apple.sh`'s `SQLITE_ENABLE_FTS5`; a build without it makes every
 * index out of step at its first open, never a crash.
 */
interface IndexSqlDriver {

    /** Where the index's blocking SQLite calls run. */
    val dispatcher: CoroutineDispatcher

    /** Opens, creating if absent, the database at [path]. Throws when it cannot. */
    fun open(path: String): IndexSql

    /** Makes the directory [path] would be created in, if it is missing. */
    fun makeParentDirectories(path: String)

    /** Deletes [path]. `true` when nothing is there afterwards, absent before included. */
    fun delete(path: String): Boolean
}

/** One connection. */
interface IndexSql : AutoCloseable {
    fun prepare(sql: String): IndexStatement

    /** One statement that returns no rows. */
    fun exec(sql: String)
}

/** One prepared statement; columns and parameters as SQLite counts them (parameters from 1). */
interface IndexStatement : AutoCloseable {
    fun bindText(index: Int, value: String)
    fun bindLong(index: Int, value: Long)

    /** `true` while there is a row; `false` once the statement is done. */
    fun step(): Boolean
    fun getText(column: Int): String
    fun getLong(column: Int): Long
    fun getDouble(column: Int): Double
    fun reset()
}
