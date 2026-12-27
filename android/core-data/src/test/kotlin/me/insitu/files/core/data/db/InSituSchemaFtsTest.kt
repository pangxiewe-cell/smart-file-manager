package me.insitu.files.core.data.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import me.insitu.files.core.data.repo.FtsQuerySql
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 真实 SQLite + FTS5 引擎单测（纯 JVM，Xerial SQLite）：
 * 验证 [InSituSchema.ensureFtsObjects] 的 SQLiteConnection 重载能在真库上幂等创建
 * files_fts 虚拟表与两个兜底触发器，且 FTS5 写入 / MATCH 查询 / 触发器清理 / 事务提交回滚全通。
 */
class InSituSchemaFtsTest {

    // ---------------------------------------------------------------------
    // 测试用例
    // ---------------------------------------------------------------------

    @Test
    fun `ensureFtsObjects on sqlite connection creates fts5 table and triggers idempotently`() {
        openMemoryDatabase().use { conn ->
            createBaseTables(conn)
            val connection = JdbcSqliteConnection(conn)

            InSituSchema.ensureFtsObjects(connection)
            // 重复调用必须幂等（onCreate + onOpen 都会走到这里）
            InSituSchema.ensureFtsObjects(connection)

            assertEquals(1, queryInt(connection, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?", InSituSchema.FTS_TABLE_NAME))
            assertEquals(
                2,
                queryInt(
                    connection,
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' AND name IN ('trg_files_gc_blob', 'trg_files_fts_ad')"
                )
            )
            // 与 InSituDatabaseFactory.verifyFtsTableExists 使用的查询一致
            assertTrue(queryInt(connection, InSituDatabaseFactory.FTS_EXISTS_SQL, InSituSchema.FTS_TABLE_NAME) > 0)
            assertEquals(
                0,
                queryInt(connection, InSituDatabaseFactory.FTS_EXISTS_SQL, "not_exists_table")
            )
        }
    }

    @Test
    fun `fts5 insert match delete trigger and transaction rollback all work on real sqlite`() {
        openMemoryDatabase().use { conn ->
            createBaseTables(conn)
            val connection = JdbcSqliteConnection(conn)
            InSituSchema.ensureFtsObjects(connection)

            // 1. 插入主表行 + FTS 行
            execUpdate(
                connection,
                "INSERT INTO files (file_id, physical_path, display_name, size_bytes, mtime_ms, state, content_hash) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                "f-1", "/storage/emulated/0/Download/年度报告2026.pdf", "年度报告2026.pdf", "1024", "1000", "active", "h-1"
            )
            execUpdate(connection, "INSERT INTO content_blobs (content_hash, normalized_text) VALUES (?, ?)", "h-1", "正文")
            insertFtsRow(
                connection = connection,
                fileId = "f-1",
                title = "年度 报告 2026",
                bodyText = "hello contract",
                sourceText = "DOWNLOAD DOCUMENT"
            )
            assertEquals(1, queryInt(connection, "SELECT COUNT(*) FROM files_fts"))

            // 2. FTS5 真实 MATCH 查询（中文 token / 英文 token / 来源列）
            assertTrue(matchFileIds(connection, "\"年度\"").contains("f-1"))
            assertTrue(matchFileIds(connection, "\"contract\"").contains("f-1"))
            assertTrue(matchFileIds(connection, "\"download\"").contains("f-1"))
            assertFalse(matchFileIds(connection, "\"不存在\"").contains("f-1"))

            // 3. FtsQuerySql 生成的检索 SQL 可在真实表结构上执行
            val spec = FtsQuerySql.buildSearchSpec("年度", limit = 10, offset = 0, collapsed = false)!!
            val hits = ArrayList<String>()
            conn.prepareStatement(spec.sql).use { ps ->
                ps.setString(1, spec.args[0] as String)
                ps.setInt(2, spec.args[1] as Int)
                ps.setInt(3, spec.args[2] as Int)
                ps.executeQuery().use { rs ->
                    while (rs.next()) hits.add(rs.getString("fileId"))
                }
            }
            assertTrue(hits.contains("f-1"), "FTS5 SEARCH_SQL should hit inserted row, got $hits")

            // 4. 删除主表行：trg_files_fts_ad 同步清 FTS，trg_files_gc_blob 回收孤儿 blob
            execUpdate(connection, "DELETE FROM files WHERE file_id = ?", "f-1")
            assertEquals(0, queryInt(connection, "SELECT COUNT(*) FROM files_fts"))
            assertEquals(0, queryInt(connection, "SELECT COUNT(*) FROM content_blobs"))

            // 5. 显式 DELETE_BY_FILE_ID_SQL 同样生效
            insertFtsRow(connection, "f-2", "合同 模板", "body", "INBOX")
            assertEquals(1, queryInt(connection, "SELECT COUNT(*) FROM files_fts"))
            execUpdate(connection, FtsIndexStore.DELETE_BY_FILE_ID_SQL, "f-2")
            assertEquals(0, queryInt(connection, "SELECT COUNT(*) FROM files_fts"))

            // 6. 事务写入 + 回滚：回滚后 FTS 行不可见
            conn.autoCommit = false
            insertFtsRow(connection, "f-rollback", "回滚 测试", "body", "INBOX")
            conn.rollback()
            conn.autoCommit = true
            assertEquals(0, queryInt(connection, "SELECT COUNT(*) FROM files_fts WHERE file_id = 'f-rollback'"))

            // 7. 事务写入 + 提交：提交后可检索
            conn.autoCommit = false
            insertFtsRow(connection, "f-commit", "提交 测试", "body", "INBOX")
            conn.commit()
            conn.autoCommit = true
            assertTrue(matchFileIds(connection, "\"提交\"").contains("f-commit"))
        }
    }

    // ---------------------------------------------------------------------
    // SQL 辅助
    // ---------------------------------------------------------------------

    private fun openMemoryDatabase(): Connection = DriverManager.getConnection("jdbc:sqlite::memory:")

    private fun createBaseTables(conn: Connection) {
        conn.createStatement().use { st ->
            st.execute(
                "CREATE TABLE files (" +
                    "file_id TEXT PRIMARY KEY, physical_path TEXT, display_name TEXT, " +
                    "size_bytes INTEGER, mtime_ms INTEGER, state TEXT, content_hash TEXT)"
            )
            st.execute("CREATE TABLE content_blobs (content_hash TEXT PRIMARY KEY, normalized_text TEXT)")
            st.execute("CREATE TABLE recycle_bin (file_id TEXT, state TEXT)")
        }
    }

    private fun insertFtsRow(
        connection: SQLiteConnection,
        fileId: String,
        title: String,
        bodyText: String,
        sourceText: String
    ) {
        val statement = connection.prepare(FtsIndexStore.INSERT_SQL)
        try {
            statement.bindText(1, fileId)
            statement.bindText(2, title)
            statement.bindText(3, "")
            statement.bindText(4, "")
            statement.bindText(5, bodyText)
            statement.bindText(6, "")
            statement.bindText(7, "")
            statement.bindText(8, "")
            statement.bindText(9, "")
            statement.bindText(10, "")
            statement.bindText(11, "")
            statement.bindText(12, "")
            statement.bindText(13, sourceText)
            statement.step()
        } finally {
            statement.close()
        }
    }

    private fun matchFileIds(connection: SQLiteConnection, matchExpr: String): List<String> {
        val statement = connection.prepare("SELECT file_id FROM files_fts WHERE files_fts MATCH ?")
        try {
            statement.bindText(1, matchExpr)
            val ids = ArrayList<String>()
            while (statement.step()) {
                ids.add(statement.getText(0).orEmpty())
            }
            return ids
        } finally {
            statement.close()
        }
    }

    private fun queryInt(connection: SQLiteConnection, sql: String, vararg args: String): Int {
        val statement = connection.prepare(sql)
        try {
            for ((index, arg) in args.withIndex()) {
                statement.bindText(index + 1, arg)
            }
            return if (statement.step()) statement.getInt(0) else 0
        } finally {
            statement.close()
        }
    }

    private fun execUpdate(connection: SQLiteConnection, sql: String, vararg args: String) {
        val statement = connection.prepare(sql)
        try {
            for ((index, arg) in args.withIndex()) {
                statement.bindText(index + 1, arg)
            }
            statement.step()
        } finally {
            statement.close()
        }
    }

    // ---------------------------------------------------------------------
    // 最小 JDBC -> androidx.sqlite.SQLiteConnection 适配器（仅测试使用）
    // ---------------------------------------------------------------------

    private class JdbcSqliteConnection(private val conn: Connection) : SQLiteConnection {
        override fun prepare(sql: String): SQLiteStatement = JdbcSqliteStatement(conn.prepareStatement(sql))
        override fun close() {
            conn.close()
        }
    }

    private class JdbcSqliteStatement(private val ps: PreparedStatement) : SQLiteStatement {
        private var executed: Boolean = false
        private var resultSet: ResultSet? = null

        override fun bindBlob(index: Int, value: ByteArray) {
            ps.setBytes(index, value)
        }

        override fun bindDouble(index: Int, value: Double) {
            ps.setDouble(index, value)
        }

        override fun bindFloat(index: Int, value: Float) {
            ps.setFloat(index, value)
        }

        override fun bindLong(index: Int, value: Long) {
            ps.setLong(index, value)
        }

        override fun bindInt(index: Int, value: Int) {
            ps.setInt(index, value)
        }

        override fun bindBoolean(index: Int, value: Boolean) {
            ps.setBoolean(index, value)
        }

        override fun bindText(index: Int, value: String) {
            ps.setString(index, value)
        }

        override fun bindNull(index: Int) {
            ps.setNull(index, Types.NULL)
        }

        override fun getBlob(index: Int): ByteArray = resultSet?.getBytes(index + 1) ?: ByteArray(0)

        override fun getDouble(index: Int): Double = resultSet?.getDouble(index + 1) ?: 0.0

        override fun getFloat(index: Int): Float = resultSet?.getFloat(index + 1) ?: 0f

        override fun getLong(index: Int): Long = resultSet?.getLong(index + 1) ?: 0L

        override fun getInt(index: Int): Int = resultSet?.getInt(index + 1) ?: 0

        override fun getBoolean(index: Int): Boolean = resultSet?.getBoolean(index + 1) ?: false

        override fun getText(index: Int): String = resultSet?.getString(index + 1) ?: ""

        override fun isNull(index: Int): Boolean {
            val rs = resultSet ?: return true
            rs.getObject(index + 1)
            return rs.wasNull()
        }

        override fun getColumnCount(): Int = resultSet?.metaData?.columnCount ?: 0

        override fun getColumnName(index: Int): String = resultSet?.metaData?.getColumnName(index + 1) ?: ""

        override fun getColumnNames(): List<String> {
            val metaData = resultSet?.metaData ?: return emptyList()
            return (1..metaData.columnCount).map { metaData.getColumnName(it) }
        }

        override fun getColumnType(index: Int): Int {
            val value = resultSet?.getObject(index + 1) ?: return SQLITE_DATA_NULL
            return when (value) {
                is Long, is Int, is Short, is Byte -> SQLITE_DATA_INTEGER
                is Double, is Float -> SQLITE_DATA_FLOAT
                is ByteArray -> SQLITE_DATA_BLOB
                else -> SQLITE_DATA_TEXT
            }
        }

        override fun step(): Boolean {
            if (!executed) {
                executed = true
                val hasResultSet = ps.execute()
                if (hasResultSet) {
                    resultSet = ps.resultSet
                }
            }
            return resultSet?.next() ?: false
        }

        override fun reset() {
            resultSet?.close()
            resultSet = null
            executed = false
            ps.clearParameters()
        }

        override fun clearBindings() {
            ps.clearParameters()
        }

        override fun close() {
            resultSet?.close()
            ps.close()
        }

        companion object {
            private const val SQLITE_DATA_INTEGER = 1
            private const val SQLITE_DATA_FLOAT = 2
            private const val SQLITE_DATA_TEXT = 3
            private const val SQLITE_DATA_BLOB = 4
            private const val SQLITE_DATA_NULL = 5
        }
    }
}
