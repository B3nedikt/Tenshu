package org.tenshu.inference.proxy.fts

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.io.File

/**
 * [IndexSqlDriver] over `androidx.sqlite:sqlite-bundled`, on the JVM and Android, whose build has
 * FTS5 and the trigram tokenizer (`BundledSqliteFts5Test` in `:core-common`).
 */
object AndroidxIndexSqlDriver : IndexSqlDriver {
    override val dispatcher: CoroutineDispatcher get() = Dispatchers.IO

    override fun open(path: String): IndexSql = AndroidxIndexSql(BundledSQLiteDriver().open(path))

    override fun makeParentDirectories(path: String) {
        File(path).absoluteFile.parentFile?.mkdirs()
    }

    override fun delete(path: String): Boolean {
        val file = File(path)
        return !file.exists() || file.delete() || !file.exists()
    }
}

/** This platform's [IndexSqlDriver]: what [Fts5TextIndex] uses unless told otherwise. */
internal val platformIndexSqlDriver: IndexSqlDriver get() = AndroidxIndexSqlDriver

private class AndroidxIndexSql(private val connection: SQLiteConnection) : IndexSql {
    override fun prepare(sql: String): IndexStatement = AndroidxIndexStatement(connection.prepare(sql))
    override fun exec(sql: String) = connection.execSQL(sql)
    override fun close() = connection.close()
}

private class AndroidxIndexStatement(private val statement: SQLiteStatement) : IndexStatement {
    override fun bindText(index: Int, value: String) = statement.bindText(index, value)
    override fun bindLong(index: Int, value: Long) = statement.bindLong(index, value)
    override fun step(): Boolean = statement.step()
    override fun getText(column: Int): String = statement.getText(column)
    override fun getLong(column: Int): Long = statement.getLong(column)
    override fun getDouble(column: Int): Double = statement.getDouble(column)
    override fun reset() = statement.reset()
    override fun close() = statement.close()
}
