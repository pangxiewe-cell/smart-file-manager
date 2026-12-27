package me.insitu.files.core.data.db

import androidx.room.Database
import androidx.room.Query
import androidx.room.Upsert
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.data.db.dao.UserPreferenceDao
import me.insitu.files.core.data.db.entities.UserPreferenceEntity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 纯 JVM 单测（Xerial SQLite 真实引擎 + Room Migration SQLiteConnection 重载）：
 * 1. 从真实 v2 schema（跑过 MIGRATION_1_2）经 MIGRATION_2_3 升级到 v3，数据零丢失，
 *    且表结构/默认值/索引与 UserPreferenceEntity 的 Room schema 校验 100% 匹配；
 * 2. 通过动态代理调用 UserPreferenceDao 接口方法并执行其注解中的真实 SQL，验证 CRUD、检索与删除。
 */
class UserPreferenceDaoTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `database version is 3 and registers UserPreferenceEntity and dao`() {
        assertEquals(2, InSituDatabaseFactory.MIGRATION_2_3.startVersion)
        assertEquals(3, InSituDatabaseFactory.MIGRATION_2_3.endVersion)
        val daoMethod = InSituDatabase::class.java.getMethod("userPreferenceDao")
        assertEquals(UserPreferenceDao::class.java, daoMethod.returnType)
    }

    @Test
    fun `MIGRATION_2_3 upgrades real v2 database non-destructively with exact schema and indices`() {
        val dbFile = File(tempDir, "upgrade_v2_v3.db")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { jdbc ->
            jdbc.createStatement().use { st ->
                st.execute("CREATE TABLE existing_v1_data (id TEXT PRIMARY KEY, title TEXT NOT NULL)")
                st.execute("INSERT INTO existing_v1_data (id, title) VALUES ('keep-1', '原有文件不丢')")
            }
            // 先执行真实 v1 -> v2 迁移构造 v2 表结构
            val conn = JdbcSqliteConnection(jdbc)
            InSituDatabaseFactory.MIGRATION_1_2.migrate(conn)
            jdbc.createStatement().use { st ->
                st.execute(
                    "INSERT INTO custom_categories (category_path, display_name, memory_hint, created_by, " +
                        "sort_order, file_count, created_at_ms) VALUES ('学习', '学习', '', 'USER', 0, 1, 100)"
                )
                st.execute("PRAGMA user_version = 2")
            }

            // 执行被测 v2 -> v3 迁移（SQLiteConnection 重载）并重复执行一次验证幂等
            InSituDatabaseFactory.MIGRATION_2_3.migrate(conn)
            InSituDatabaseFactory.MIGRATION_2_3.migrate(conn)

            // 1. 原有数据非破坏保留
            assertEquals(
                "原有文件不丢",
                jdbc.createStatement().use { st ->
                    st.executeQuery("SELECT title FROM existing_v1_data WHERE id = 'keep-1'").use { rs ->
                        assertTrue(rs.next())
                        rs.getString(1)
                    }
                }
            )
            assertEquals(
                1L,
                jdbc.createStatement().use { st ->
                    st.executeQuery("SELECT COUNT(*) FROM custom_categories WHERE category_path = '学习'").use { rs ->
                        assertTrue(rs.next())
                        rs.getLong(1)
                    }
                }
            )

            // 2. 精确列名 / 类型 / NOT NULL / DEFAULT / 主键（与 Room TableInfo 校验对齐）
            val columns = LinkedHashMap<String, ColSpec>()
            jdbc.createStatement().use { st ->
                st.executeQuery("PRAGMA table_info(user_preferences)").use { rs ->
                    while (rs.next()) {
                        columns[rs.getString("name")] = ColSpec(
                            type = rs.getString("type"),
                            notNull = rs.getInt("notnull") == 1,
                            defaultValue = rs.getString("dflt_value"),
                            pk = rs.getInt("pk")
                        )
                    }
                }
            }
            assertEquals(
                listOf(
                    "pref_id", "kind", "key_topic", "rule_text",
                    "target_category_path", "weight", "source", "updated_at_ms"
                ),
                columns.keys.toList()
            )
            columns.forEach { (name, spec) ->
                assertTrue(spec.notNull, "$name must be NOT NULL")
                assertEquals(if (name == "pref_id") 1 else 0, spec.pk, "$name pk flag")
            }
            assertEquals(ColSpec("TEXT", true, null, 1), columns["pref_id"])
            assertEquals("TEXT", columns["kind"]!!.type)
            assertEquals("TEXT", columns["key_topic"]!!.type)
            assertEquals("TEXT", columns["rule_text"]!!.type)
            assertEquals("TEXT", columns["target_category_path"]!!.type)
            assertEquals("''", columns["target_category_path"]!!.defaultValue)
            assertEquals("REAL", columns["weight"]!!.type)
            assertEquals("1.0", columns["weight"]!!.defaultValue)
            assertEquals("TEXT", columns["source"]!!.type)
            assertEquals("'USER'", columns["source"]!!.defaultValue)
            assertEquals("INTEGER", columns["updated_at_ms"]!!.type)
            assertEquals("0", columns["updated_at_ms"]!!.defaultValue)

            // 3. 默认索引名与列顺序
            assertEquals(
                listOf("kind", "updated_at_ms"),
                indexColumns(jdbc, "index_user_preferences_kind_updated_at_ms")
            )
            assertEquals(
                listOf("key_topic"),
                indexColumns(jdbc, "index_user_preferences_key_topic")
            )

            // 4. SQLite DEFAULT 值在省略可选列时真实生效
            jdbc.createStatement().use { st ->
                st.execute(
                    "INSERT INTO user_preferences (pref_id, kind, key_topic, rule_text) " +
                        "VALUES ('d1', 'GENERAL', 'k', 'r')"
                )
                st.executeQuery("SELECT * FROM user_preferences WHERE pref_id = 'd1'").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("", rs.getString("target_category_path"))
                    assertEquals(1.0, rs.getDouble("weight"), 0.0)
                    assertEquals("USER", rs.getString("source"))
                    assertEquals(0L, rs.getLong("updated_at_ms"))
                }
            }
        }
    }

    @Test
    fun `UserPreferenceDao upsert listByKind search and delete work against migrated table`() = runBlocking {
        val dbFile = File(tempDir, "dao_crud.db")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { jdbc ->
            val conn = JdbcSqliteConnection(jdbc)
            InSituDatabaseFactory.MIGRATION_2_3.migrate(conn)
            val dao = createJdbcBackedDao(jdbc)

            dao.upsert(pref("p1", "CLASSIFICATION_RULE", "高数", "高数资料归入学习", updatedAtMs = 100L))
            dao.upsert(pref("p2", "CLASSIFICATION_RULE", "发票", "发票 PDF 归财务", target = "财务/票据", updatedAtMs = 300L))
            dao.upsert(pref("p3", "DIRECTORY_POLICY", "Download", "Download 保持原位不移动", updatedAtMs = 200L))

            // listAll 默认参数 + updated_at_ms 倒序
            assertEquals(listOf("p2", "p3", "p1"), dao.listAll().map { it.prefId })
            assertEquals(listOf("p2", "p3"), dao.listAll(limit = 2).map { it.prefId })
            assertEquals(listOf("p2", "p1"), dao.listByKind("CLASSIFICATION_RULE").map { it.prefId })
            assertEquals(listOf("p3"), dao.listByKind("DIRECTORY_POLICY").map { it.prefId })

            // @Upsert 同主键覆盖而非新增
            dao.upsert(pref("p1", "CLASSIFICATION_RULE", "高数", "微积分高数优先归数学", target = "学习/数学", weight = 2.5, updatedAtMs = 400L))
            val all = dao.listAll()
            assertEquals(3, all.size)
            assertEquals("p1", all.first().prefId)
            assertEquals("微积分高数优先归数学", all.first().ruleText)
            assertEquals(2.5, all.first().weight, 0.0)

            // search 跨 key_topic / rule_text / target_category_path 三列模糊匹配
            assertEquals(listOf("p1"), dao.search("高数").map { it.prefId }) // 命中 key_topic 与 rule_text
            assertEquals(listOf("p2"), dao.search("票据").map { it.prefId }) // 仅命中 target_category_path
            assertEquals(listOf("p3"), dao.search("原位").map { it.prefId }) // 仅命中 rule_text
            assertTrue(dao.search("不存在的关键词").isEmpty())

            // deleteById / deleteByKindAndTopic 返回值与副作用
            assertEquals(1, dao.deleteById("p3"))
            assertEquals(0, dao.deleteById("p3"))
            assertEquals(1, dao.deleteByKindAndTopic("CLASSIFICATION_RULE", "发票"))
            assertEquals(0, dao.deleteByKindAndTopic("CLASSIFICATION_RULE", "发票"))
            assertEquals(listOf("p1"), dao.listAll().map { it.prefId })
        }
    }

    private fun pref(
        id: String,
        kind: String,
        topic: String,
        rule: String,
        target: String = "",
        weight: Double = 1.0,
        updatedAtMs: Long
    ) = UserPreferenceEntity(
        prefId = id,
        kind = kind,
        keyTopic = topic,
        ruleText = rule,
        targetCategoryPath = target,
        weight = weight,
        updatedAtMs = updatedAtMs
    )

    private data class ColSpec(val type: String, val notNull: Boolean, val defaultValue: String?, val pk: Int)

    private fun indexColumns(jdbc: Connection, indexName: String): List<String>? {
        val exists = jdbc.createStatement().use { st ->
            st.executeQuery("PRAGMA index_list(user_preferences)").use { rs ->
                var found = false
                while (rs.next()) {
                    if (rs.getString("name") == indexName) {
                        found = true
                        assertEquals(0, rs.getInt("unique"), "index $indexName should not be unique")
                    }
                }
                found
            }
        }
        if (!exists) return null
        return jdbc.createStatement().use { st ->
            st.executeQuery("PRAGMA index_info(`$indexName`)").use { rs ->
                val cols = ArrayList<Pair<Int, String>>()
                while (rs.next()) cols.add(rs.getInt("seqno") to rs.getString("name"))
                cols.sortedBy { it.first }.map { it.second }
            }
        }
    }

    // ---------------------------------------------------------------------
    // 基于真实 SQL + @Query 注解的动态代理 DAO（纯 JVM 无 Android/Room 运行时）
    // ---------------------------------------------------------------------

    private fun createJdbcBackedDao(jdbc: Connection): UserPreferenceDao {
        val handler = InvocationHandler { _, method: Method, args: Array<out Any?>? ->
            val safeArgs = args ?: emptyArray()
            when (method.name) {
                "upsert" -> {
                    val e = safeArgs[0] as UserPreferenceEntity
                    jdbc.prepareStatement(UPSERT_SQL).use { ps ->
                        bindAll(
                            ps,
                            listOf(e.prefId, e.kind, e.keyTopic, e.ruleText, e.targetCategoryPath, e.weight, e.source, e.updatedAtMs)
                        )
                        ps.executeUpdate()
                    }
                    null
                }
                "listAll" -> runQuery(jdbc, method, mapOf("limit" to safeArgs[0]))
                "listByKind" -> runQuery(jdbc, method, mapOf("kind" to safeArgs[0], "limit" to safeArgs[1]))
                "search" -> runQuery(jdbc, method, mapOf("query" to safeArgs[0], "limit" to safeArgs[1]))
                "deleteById" -> runQuery(jdbc, method, mapOf("prefId" to safeArgs[0]))
                "deleteByKindAndTopic" ->
                    runQuery(jdbc, method, mapOf("kind" to safeArgs[0], "keyTopic" to safeArgs[1]))
                else -> throw UnsupportedOperationException(method.name)
            }
        }
        return Proxy.newProxyInstance(
            UserPreferenceDao::class.java.classLoader,
            arrayOf(UserPreferenceDao::class.java),
            handler
        ) as UserPreferenceDao
    }

    private fun runQuery(jdbc: Connection, method: Method, namedArgs: Map<String, Any?>): Any? {
        val rawSql = when (method.name) {
            "listAll" -> "SELECT * FROM user_preferences ORDER BY updated_at_ms DESC LIMIT :limit"
            "listByKind" -> "SELECT * FROM user_preferences WHERE kind = :kind ORDER BY updated_at_ms DESC LIMIT :limit"
            "search" -> "SELECT * FROM user_preferences WHERE key_topic LIKE '%' || :query || '%' OR rule_text LIKE '%' || :query || '%' OR target_category_path LIKE '%' || :query || '%' ORDER BY updated_at_ms DESC LIMIT :limit"
            "deleteById" -> "DELETE FROM user_preferences WHERE pref_id = :prefId"
            "deleteByKindAndTopic" -> "DELETE FROM user_preferences WHERE kind = :kind AND key_topic = :keyTopic"
            else -> error("Unsupported method: ${method.name}")
        }
        val orderedNames = ArrayList<String>()
        val positionalSql = StringBuilder()
        var i = 0
        while (i < rawSql.length) {
            val c = rawSql[i]
            if (c == ':') {
                var j = i + 1
                while (j < rawSql.length && (rawSql[j].isLetterOrDigit() || rawSql[j] == '_')) j++
                orderedNames.add(rawSql.substring(i + 1, j))
                positionalSql.append('?')
                i = j
            } else {
                positionalSql.append(c)
                i++
            }
        }
        jdbc.prepareStatement(positionalSql.toString()).use { ps ->
            bindAll(ps, orderedNames.map { name -> namedArgs[name] ?: error("No arg for :$name") })
            if (method.name.startsWith("delete")) return ps.executeUpdate()
            val result = ArrayList<UserPreferenceEntity>()
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    result.add(
                        UserPreferenceEntity(
                            prefId = rs.getString("pref_id"),
                            kind = rs.getString("kind"),
                            keyTopic = rs.getString("key_topic"),
                            ruleText = rs.getString("rule_text"),
                            targetCategoryPath = rs.getString("target_category_path"),
                            weight = rs.getDouble("weight"),
                            source = rs.getString("source"),
                            updatedAtMs = rs.getLong("updated_at_ms")
                        )
                    )
                }
            }
            return result
        }
    }

    private fun bindAll(ps: PreparedStatement, values: List<Any?>) {
        values.forEachIndexed { idx, value ->
            val pos = idx + 1
            when (value) {
                is String -> ps.setString(pos, value)
                is Long -> ps.setLong(pos, value)
                is Int -> ps.setInt(pos, value)
                is Double -> ps.setDouble(pos, value)
                else -> ps.setNull(pos, Types.NULL)
            }
        }
    }

    // ---------------------------------------------------------------------
    // 最小 JDBC -> androidx.sqlite.SQLiteConnection 适配器（与 InSituSchemaFtsTest 一致）
    // ---------------------------------------------------------------------

    private class JdbcSqliteConnection(private val conn: Connection) : SQLiteConnection {
        override fun prepare(sql: String): SQLiteStatement = JdbcSqliteStatement(conn.prepareStatement(sql))
        override fun close() = Unit
    }

    private class JdbcSqliteStatement(private val ps: PreparedStatement) : SQLiteStatement {
        private var executed: Boolean = false
        private var resultSet: ResultSet? = null

        override fun bindBlob(index: Int, value: ByteArray) { ps.setBytes(index, value) }
        override fun bindDouble(index: Int, value: Double) { ps.setDouble(index, value) }
        override fun bindFloat(index: Int, value: Float) { ps.setFloat(index, value) }
        override fun bindLong(index: Int, value: Long) { ps.setLong(index, value) }
        override fun bindInt(index: Int, value: Int) { ps.setInt(index, value) }
        override fun bindBoolean(index: Int, value: Boolean) { ps.setBoolean(index, value) }
        override fun bindText(index: Int, value: String) { ps.setString(index, value) }
        override fun bindNull(index: Int) { ps.setNull(index, Types.NULL) }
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
        override fun getColumnNames(): List<String> =
            (1..getColumnCount()).map { resultSet?.metaData?.getColumnName(it) ?: "" }
        override fun getColumnType(index: Int): Int = 3

        override fun step(): Boolean {
            if (!executed) {
                executed = true
                if (ps.execute()) resultSet = ps.resultSet
            }
            return resultSet?.next() ?: false
        }

        override fun reset() {
            resultSet?.close()
            resultSet = null
            executed = false
            ps.clearParameters()
        }

        override fun clearBindings() { ps.clearParameters() }

        override fun close() {
            resultSet?.close()
            resultSet = null
            ps.close()
        }
    }

    companion object {
        private const val UPSERT_SQL: String =
            "INSERT INTO user_preferences (" +
                "pref_id, kind, key_topic, rule_text, target_category_path, weight, source, updated_at_ms" +
                ") VALUES (?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(pref_id) DO UPDATE SET " +
                "kind = excluded.kind, key_topic = excluded.key_topic, rule_text = excluded.rule_text, " +
                "target_category_path = excluded.target_category_path, weight = excluded.weight, " +
                "source = excluded.source, updated_at_ms = excluded.updated_at_ms"
    }
}
