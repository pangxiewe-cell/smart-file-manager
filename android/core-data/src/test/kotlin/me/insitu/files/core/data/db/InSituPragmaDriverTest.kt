package me.insitu.files.core.data.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Types
import java.util.concurrent.CopyOnWriteArrayList
import me.insitu.files.core.data.diag.InSituDiagLog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * TASK-07F 回归单测（纯 JVM + 真实 Xerial SQLite + FTS5）：
 * 1. InSituPragmaDriver 指向尚未创建的嵌套父目录时可自动 mkdirs 并首开成功；
 * 2. open() 只执行会话级安全 PRAGMA，绝不对每个连接重复执行 journal_mode=WAL；
 * 3. 单条 PRAGMA 失败不会导致 open() 抛异常（规避 Room Pool slot 泄漏锁死）；
 * 4. schemaCallback.onOpen(connection) 幂等创建 files_fts 且单条写连接 PRAGMA 失败可容错。
 */
class InSituPragmaDriverTest {

    @TempDir
    lateinit var tempDir: File

    @BeforeEach
    fun setUpDiagLog() {
        InSituDiagLog.init(tempDir)
        InSituDiagLog.clear()
    }

    @Test
    fun `open creates missing nested parent directory and applies only safe session pragmas`() {
        val dbFile = File(tempDir, "nested/deeper/insitu.db")
        assertFalse(dbFile.parentFile!!.exists(), "嵌套父目录初始不应存在")

        val recording = RecordingDriver()
        val connection = InSituPragmaDriver(recording).open(dbFile.absolutePath)
        try {
            assertTrue(dbFile.parentFile!!.isDirectory, "open() 必须自动创建父目录")
            assertTrue(dbFile.isFile, "SQLite 数据库文件应已创建")

            val executed = recording.preparedSql.toList()
            assertTrue(executed.any { it.contains("busy_timeout=5000") })
            assertTrue(executed.any { it.contains("foreign_keys=ON") })
            assertTrue(executed.any { it.contains("cache_size=-32768") })
            assertTrue(executed.any { it.contains("temp_store=FILE") })
            assertFalse(
                executed.any { it.contains("journal_mode", ignoreCase = true) },
                "open() 严禁对每个连接执行 PRAGMA journal_mode"
            )
            assertFalse(
                executed.any { it.contains("synchronous", ignoreCase = true) },
                "synchronous 应移入写连接回调"
            )
            assertFalse(
                executed.any { it.contains("wal_autocheckpoint", ignoreCase = true) },
                "wal_autocheckpoint 应移入写连接回调"
            )

            val messages = InSituDiagLog.entries.value.map { it.message }
            assertTrue(messages.any { it.contains("SQLite open ok") }, "诊断日志应记录 SQLite open ok")
        } finally {
            connection.close()
        }
    }

    @Test
    fun `failing session pragma does not fail open and connection remains usable`() {
        val dbFile = File(tempDir, "nested/fail_pragma/insitu.db")
        val recording = RecordingDriver(failOnPragma = "temp_store")

        val connection = InSituPragmaDriver(recording).open(dbFile.absolutePath)
        try {
            execUpdate(connection, "CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT)")
            execUpdate(connection, "INSERT INTO t (id, name) VALUES (1, 'ok')")
            assertEquals(1, queryInt(connection, "SELECT COUNT(*) FROM t"))

            val logs = InSituDiagLog.entries.value
            assertTrue(
                logs.any { it.level == InSituDiagLog.LEVEL_WARN && it.message.contains("session PRAGMA skipped") },
                "单条 PRAGMA 失败应仅记录 WARN，不得抛回连接池"
            )
            assertTrue(logs.any { it.message.contains("SQLite open ok") })
        } finally {
            connection.close()
        }
    }

    @Test
    fun `schema callback onOpen creates files fts and tolerates failing writer pragma`() {
        val dbFile = File(tempDir, "callback/insitu.db")
        dbFile.parentFile?.mkdirs()
        val recording = RecordingDriver(failOnPragma = "synchronous")

        val connection = InSituPragmaDriver(recording).open(dbFile.absolutePath)
        try {
            createMinimalBaseTables(connection)

            // 模拟 Room 在唯一写连接上的 onCreate/onOpen 回调（重复调用验证幂等）
            InSituDatabaseFactory.schemaCallback.onOpen(connection)
            InSituDatabaseFactory.schemaCallback.onOpen(connection)

            assertTrue(
                queryInt(connection, InSituDatabaseFactory.FTS_EXISTS_SQL, InSituSchema.FTS_TABLE_NAME) > 0,
                "files_fts 虚拟表应已创建"
            )
            assertTrue(
                recording.preparedSql.any { it.contains("synchronous=NORMAL") },
                "写连接回调应尝试设置 synchronous=NORMAL"
            )
            assertTrue(
                recording.preparedSql.any { it.contains("wal_autocheckpoint=1000") },
                "写连接回调应设置 wal_autocheckpoint=1000"
            )

            // files_fts 可正常读写
            execUpdate(
                connection,
                "INSERT INTO files (file_id, physical_path, display_name, size_bytes, mtime_ms, state, content_hash) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                "f-1", "/storage/emulated/0/Download/报告2026.pdf", "报告2026.pdf", "1024", "1000", "active", "h-1"
            )
            val insert = connection.prepare(
                "INSERT INTO files_fts (file_id, title, body_text) VALUES (?, ?, ?)"
            )
            try {
                insert.bindText(1, "f-1")
                insert.bindText(2, "报告 2026")
                insert.bindText(3, "hello contract")
                insert.step()
            } finally {
                insert.close()
            }
            assertEquals(1, queryInt(connection, "SELECT COUNT(*) FROM files_fts"))

            val search = connection.prepare("SELECT file_id FROM files_fts WHERE files_fts MATCH ?")
            try {
                search.bindText(1, "\"contract\"")
                assertTrue(search.step())
                assertEquals("f-1", search.getText(0))
            } finally {
                search.close()
            }

            val logs = InSituDiagLog.entries.value
            assertTrue(logs.any { it.message.contains("ensureFtsObjects ok") }, "应记录 ensureFtsObjects ok")
            assertTrue(logs.any { it.level == InSituDiagLog.LEVEL_WARN && it.message.contains("writer PRAGMA skipped") })
        } finally {
            connection.close()
        }
    }

    // ---------------------------------------------------------------------
    // 测试辅助
    // ---------------------------------------------------------------------

    private fun createMinimalBaseTables(connection: SQLiteConnection) {
        execUpdate(
            connection,
            "CREATE TABLE files (" +
                "file_id TEXT PRIMARY KEY, physical_path TEXT, display_name TEXT, " +
                "size_bytes INTEGER, mtime_ms INTEGER, state TEXT, content_hash TEXT)"
        )
        execUpdate(connection, "CREATE TABLE content_blobs (content_hash TEXT PRIMARY KEY, normalized_text TEXT)")
        execUpdate(connection, "CREATE TABLE recycle_bin (file_id TEXT, state TEXT)")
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

    private class RecordingDriver(
        private val failOnPragma: String? = null
    ) : SQLiteDriver {
        val preparedSql: MutableList<String> = CopyOnWriteArrayList()

        override fun open(fileName: String): SQLiteConnection {
            val conn = DriverManager.getConnection("jdbc:sqlite:$fileName")
            return RecordingConnection(conn, this, failOnPragma)
        }
    }

    private class RecordingConnection(
        private val conn: Connection,
        private val owner: RecordingDriver,
        private val failOnPragma: String?
    ) : SQLiteConnection {
        override fun prepare(sql: String): SQLiteStatement {
            owner.preparedSql.add(sql)
            if (failOnPragma != null &&
                sql.trimStart().startsWith("PRAGMA", ignoreCase = true) &&
                sql.contains(failOnPragma, ignoreCase = true)
            ) {
                throw SQLException("simulated pragma failure: $sql")
            }
            return JdbcSqliteStatement(conn.prepareStatement(sql))
        }

        override fun close() {
            conn.close()
        }
    }

    private class JdbcSqliteStatement(private val ps: PreparedStatement) : SQLiteStatement {
        private var executed: Boolean = false
        private var resultSet: ResultSet? = null

        override fun bindBlob(index: Int, value: ByteArray) = ps.setBytes(index, value)
        override fun bindDouble(index: Int, value: Double) = ps.setDouble(index, value)
        override fun bindFloat(index: Int, value: Float) = ps.setFloat(index, value)
        override fun bindLong(index: Int, value: Long) = ps.setLong(index, value)
        override fun bindInt(index: Int, value: Int) = ps.setInt(index, value)
        override fun bindBoolean(index: Int, value: Boolean) = ps.setBoolean(index, value)
        override fun bindText(index: Int, value: String) = ps.setString(index, value)
        override fun bindNull(index: Int) = ps.setNull(index, Types.NULL)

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

        override fun clearBindings() = ps.clearParameters()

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
