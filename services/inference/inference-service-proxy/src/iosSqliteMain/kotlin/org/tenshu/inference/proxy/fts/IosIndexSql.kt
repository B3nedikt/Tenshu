@file:OptIn(ExperimentalForeignApi::class)

package org.tenshu.inference.proxy.fts

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import org.tenshu.core.common.proxy.db.sqlite.SqliteConnection
import org.tenshu.core.common.proxy.db.sqlite.SqliteStatement
import platform.Foundation.NSFileManager

/**
 * [IndexSqlDriver] over the vendored SQLite the iOS store links (`:core-common` `iosSqliteMain`),
 * built with FTS5 (`scripts/build-sqlite-apple.sh`, `drive-content-search.md` §21).
 *
 * ⚠ It opens through [SqliteConnection.open], so the store's version gate applies here too: a
 * second SQLite in the link refuses the index as it refuses the store.
 */
object IosIndexSqlDriver : IndexSqlDriver {
    override val dispatcher: CoroutineDispatcher get() = Dispatchers.IO

    override fun open(path: String): IndexSql = IosIndexSql(SqliteConnection.open(path))

    override fun makeParentDirectories(path: String) {
        val parent = path.substringBeforeLast('/', missingDelimiterValue = "")
        if (parent.isEmpty()) return
        NSFileManager.defaultManager.createDirectoryAtPath(parent, withIntermediateDirectories = true, attributes = null, error = null)
    }

    override fun delete(path: String): Boolean {
        val files = NSFileManager.defaultManager
        if (!files.fileExistsAtPath(path)) return true
        files.removeItemAtPath(path, error = null)
        return !files.fileExistsAtPath(path)
    }
}

/** This platform's [IndexSqlDriver]: what [Fts5TextIndex] uses unless told otherwise. */
internal val platformIndexSqlDriver: IndexSqlDriver get() = IosIndexSqlDriver

private class IosIndexSql(private val connection: SqliteConnection) : IndexSql {
    override fun prepare(sql: String): IndexStatement = IosIndexStatement(connection.prepare(sql))
    override fun exec(sql: String) = connection.exec(sql)
    override fun close() = connection.close()
}

private class IosIndexStatement(private val statement: SqliteStatement) : IndexStatement {
    override fun bindText(index: Int, value: String) = statement.bindText(index, value)
    override fun bindLong(index: Int, value: Long) = statement.bindLong(index, value)
    override fun step(): Boolean = statement.step()
    override fun getText(column: Int): String = statement.getText(column)
    override fun getLong(column: Int): Long = statement.getLong(column)
    override fun getDouble(column: Int): Double = statement.getDouble(column)
    override fun reset() = statement.reset()
    override fun close() = statement.close()
}
