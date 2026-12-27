package me.insitu.files.core.data.db

import java.sql.Connection
import java.sql.DriverManager
import me.insitu.files.core.data.db.dao.FileDao
import me.insitu.files.core.data.db.dao.VirtualCategoryWire
import me.insitu.files.core.domain.model.VirtualCategory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 真 SQLite 跨层分类聚合与按分类直查测试（纯 JVM，Xerial SQLite）：
 * 写入全部 8 大分类文件（数据库存储小写 wire），验证：
 * 1) ClassificationDao.aggregateByPrimaryCategory 的 SQL 聚合口径；
 * 2) FileDao.listVisibleByCategory 的分页直查 SQL 与可见性过滤；
 * 3) VirtualCategoryWire.fromWire 大小写不敏感映射与 8 大分类 100% 一致。
 */
class CategoryWireAggregationTest {

    private val aggregateSql =
        "SELECT vc.primary_category AS primaryCategory, COUNT(*) AS fileCount, " +
            "COALESCE(SUM(f.size_bytes), 0) AS totalBytes " +
            "FROM virtual_classifications vc JOIN files f ON f.file_id = vc.file_id " +
            "WHERE f.state IN ('active', 'moved') " +
            "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN') " +
            "GROUP BY vc.primary_category ORDER BY vc.primary_category ASC"

    // 与 FileDao.listVisibleByCategory 的 @Query 完全一致
    private val listVisibleByCategorySql =
        "SELECT f.* FROM files f " +
            "INNER JOIN virtual_classifications vc ON vc.file_id = f.file_id " +
            "WHERE f.state IN ('active', 'moved') " +
            "AND f.parse_status <> 'PENDING_STABILITY' " +
            "AND NOT EXISTS (SELECT 1 FROM recycle_bin rb WHERE rb.file_id = f.file_id AND rb.state = 'IN_BIN') " +
            "AND vc.primary_category = ? COLLATE NOCASE " +
            "ORDER BY f.mtime_ms DESC, f.file_id ASC LIMIT ? OFFSET ?"

    private data class FileSeed(
        val fileId: String,
        val displayName: String,
        val categoryWire: String,
        val sizeBytes: Long,
        val mtimeMs: Long,
        val state: String = "active",
        val parseStatus: String = "OK"
    )

    private data class AggregateRow(
        val primaryCategory: String,
        val fileCount: Int,
        val totalBytes: Long
    )

    @Test
    fun `all eight lowercase wire categories aggregate list and map consistently`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            createSchema(conn)
            val seeds = ArrayList<FileSeed>()
            var size = 100L
            var mtime = 1_000L
            for (category in VirtualCategory.entries) {
                val wire = category.wire.lowercase()
                seeds.add(
                    FileSeed(
                        fileId = "f_${wire}_main",
                        displayName = "${category.name.lowercase()}_sample.bin",
                        categoryWire = wire,
                        sizeBytes = size,
                        mtimeMs = mtime
                    )
                )
                size += 100L
                mtime += 100L
            }
            // IMAGE 额外增加一条 moved 状态可见文件，验证同一分类多条与 mtime 倒序分页。
            seeds.add(
                FileSeed(
                    fileId = "f_image_moved",
                    displayName = "moved_photo.jpg",
                    categoryWire = "image",
                    sizeBytes = 50L,
                    mtimeMs = 2_000L,
                    state = "moved"
                )
            )
            // 回收箱中与 missing 状态文件必须同时被聚合与列表排除。
            seeds.add(
                FileSeed(
                    fileId = "f_image_recycled",
                    displayName = "trashed.jpg",
                    categoryWire = "image",
                    sizeBytes = 9_999L,
                    mtimeMs = 9_000L
                )
            )
            seeds.add(
                FileSeed(
                    fileId = "f_video_missing",
                    displayName = "missing.mp4",
                    categoryWire = "video",
                    sizeBytes = 8_888L,
                    mtimeMs = 8_000L,
                    state = "missing"
                )
            )
            seeds.forEach { insertSeed(conn, it) }
            conn.prepareStatement("INSERT INTO recycle_bin (file_id, state) VALUES (?, ?)").use { ps ->
                ps.setString(1, "f_image_recycled")
                ps.setString(2, "IN_BIN")
                ps.executeUpdate()
            }

            // 1. 聚合结果覆盖全部 8 大分类，小写 wire 经 VirtualCategoryWire 还原 100% 命中。
            val aggregates = queryAggregates(conn)
            assertEquals(8, aggregates.size)
            assertEquals(
                VirtualCategory.entries.toSet(),
                aggregates.map { VirtualCategoryWire.fromWire(it.primaryCategory) }.toSet()
            )
            for (row in aggregates) {
                assertEquals(row.primaryCategory.lowercase(), row.primaryCategory, "DB 应存储小写 wire")
                val mapped = VirtualCategoryWire.fromWire(row.primaryCategory)
                assertNotNull(mapped)
                assertEquals(row.primaryCategory, mapped.wire.lowercase())
            }
            val aggregateById = aggregates.associateBy { VirtualCategoryWire.fromWire(it.primaryCategory) }
            for (category in VirtualCategory.entries) {
                val expectedCount = if (category == VirtualCategory.IMAGE) 2 else 1
                val row = aggregateById.getValue(category)
                assertEquals(expectedCount, row.fileCount, "aggregate count mismatch for $category")
            }
            assertEquals(2, aggregateById.getValue(VirtualCategory.IMAGE).fileCount)
            assertEquals(350L, aggregateById.getValue(VirtualCategory.IMAGE).totalBytes)
            assertEquals(1, aggregateById.getValue(VirtualCategory.VIDEO).fileCount)
            assertEquals(400L, aggregateById.getValue(VirtualCategory.VIDEO).totalBytes)

            // 2. 每个分类用大小写不同写法直查，结果与聚合计数 100% 一致。
            var totalVisibleCount = 0
            var totalVisibleBytes = 0L
            for (category in VirtualCategory.entries) {
                val expectedIds = seeds
                    .filter { it.categoryWire == category.wire.lowercase() && it.state in setOf("active", "moved") && it.fileId != "f_image_recycled" }
                    .sortedWith(compareByDescending<FileSeed> { it.mtimeMs }.thenBy { it.fileId })
                    .map { it.fileId }
                val lowerRows = queryVisibleByCategory(conn, category.wire.lowercase(), 100, 0)
                val upperRows = queryVisibleByCategory(conn, category.wire.uppercase(), 100, 0)
                val mixedRows = queryVisibleByCategory(conn, category.name.lowercase().replaceFirstChar { it.uppercase() }, 100, 0)
                assertEquals(expectedIds, lowerRows, "lowercase wire query mismatch for $category")
                assertEquals(expectedIds, upperRows, "uppercase wire query mismatch for $category")
                assertEquals(expectedIds, mixedRows, "mixed-case wire query mismatch for $category")
                assertEquals(
                    aggregateById.getValue(category).fileCount,
                    lowerRows.size,
                    "listVisibleByCategory count must equal aggregate count for $category"
                )
                val bytes = lowerRows.sumOf { id -> seeds.first { it.fileId == id }.sizeBytes }
                assertEquals(aggregateById.getValue(category).totalBytes, bytes)
                totalVisibleCount += lowerRows.size
                totalVisibleBytes += bytes
            }
            assertEquals(9, totalVisibleCount)
            assertEquals(aggregates.sumOf { it.fileCount }, totalVisibleCount)
            assertEquals(aggregates.sumOf { it.totalBytes }, totalVisibleBytes)

            // 3. 分页直查：IMAGE 两条按 mtime DESC 排序，limit/offset 精确切片。
            assertEquals(listOf("f_image_moved", "f_image_main"), queryVisibleByCategory(conn, "image", 10, 0))
            assertEquals(listOf("f_image_moved"), queryVisibleByCategory(conn, "image", 1, 0))
            assertEquals(listOf("f_image_main"), queryVisibleByCategory(conn, "image", 1, 1))
            assertTrue(queryVisibleByCategory(conn, "image", 10, 10).isEmpty())

            // 4. 回收箱 IN_BIN 与 missing 状态不泄露到列表或聚合。
            assertTrue(queryVisibleByCategory(conn, "image", 10, 0).none { it == "f_image_recycled" })
            assertTrue(queryVisibleByCategory(conn, "video", 10, 0).none { it == "f_video_missing" })
        }
    }

    @Test
    fun `pending stability files are hidden from category list while aggregate stays sql consistent`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            createSchema(conn)
            insertSeed(
                conn,
                FileSeed("f_ok", "ok.mp4", "video", 10L, 100L, parseStatus = "OK")
            )
            insertSeed(
                conn,
                FileSeed("f_pending", "pending.mp4", "video", 20L, 200L, parseStatus = "PENDING_STABILITY")
            )

            assertEquals(listOf("f_ok"), queryVisibleByCategory(conn, "video", 10, 0))
            val aggregate = queryAggregates(conn).single()
            assertEquals("video", aggregate.primaryCategory)
            assertEquals(2, aggregate.fileCount)
            assertEquals(30L, aggregate.totalBytes)
        }
    }

    @Test
    fun `virtual category wire maps case insensitively and falls back to other`() {
        for (category in VirtualCategory.entries) {
            assertEquals(category, VirtualCategoryWire.fromWire(category.wire))
            assertEquals(category, VirtualCategoryWire.fromWire(category.wire.lowercase()))
            assertEquals(category, VirtualCategoryWire.fromWire(category.name))
            assertEquals(category, VirtualCategoryWire.fromWire(category.name.lowercase()))
            assertEquals(category, VirtualCategoryWire.fromWire("  ${category.name.lowercase()}  "))
        }
        assertEquals(VirtualCategory.MOD_RESOURCE, VirtualCategoryWire.fromWire("mod_resource"))
        assertEquals(VirtualCategory.MOD_RESOURCE, VirtualCategoryWire.fromWire("Mod_Resource"))
        assertEquals(VirtualCategory.OTHER, VirtualCategoryWire.fromWire(null))
        assertEquals(VirtualCategory.OTHER, VirtualCategoryWire.fromWire(""))
        assertEquals(VirtualCategory.OTHER, VirtualCategoryWire.fromWire("   "))
        assertEquals(VirtualCategory.OTHER, VirtualCategoryWire.fromWire("UNKNOWN_CATEGORY"))

        // suspend 方法在 JVM 字节码中带有尾部 Continuation 参数，按名称断言即可。
        val hasCategoryQuery = FileDao::class.java.declaredMethods.any { it.name == "listVisibleByCategory" }
        assertTrue(hasCategoryQuery, "FileDao 应提供 listVisibleByCategory 分类直查方法")
    }

    private fun createSchema(conn: Connection) {
        conn.createStatement().use { st ->
            st.execute(
                "CREATE TABLE files (" +
                    "file_id TEXT PRIMARY KEY, physical_path TEXT, display_name TEXT, " +
                    "size_bytes INTEGER, mtime_ms INTEGER, state TEXT, parse_status TEXT)"
            )
            st.execute(
                "CREATE TABLE virtual_classifications (" +
                    "file_id TEXT PRIMARY KEY, primary_category TEXT, sub_category TEXT)"
            )
            st.execute("CREATE TABLE recycle_bin (file_id TEXT, state TEXT)")
        }
    }

    private fun insertSeed(conn: Connection, seed: FileSeed) {
        conn.prepareStatement(
            "INSERT INTO files (file_id, physical_path, display_name, size_bytes, mtime_ms, state, parse_status) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)"
        ).use { ps ->
            ps.setString(1, seed.fileId)
            ps.setString(2, "/storage/emulated/0/Download/${seed.displayName}")
            ps.setString(3, seed.displayName)
            ps.setLong(4, seed.sizeBytes)
            ps.setLong(5, seed.mtimeMs)
            ps.setString(6, seed.state)
            ps.setString(7, seed.parseStatus)
            ps.executeUpdate()
        }
        conn.prepareStatement(
            "INSERT INTO virtual_classifications (file_id, primary_category, sub_category) VALUES (?, ?, ?)"
        ).use { ps ->
            ps.setString(1, seed.fileId)
            ps.setString(2, seed.categoryWire)
            ps.setString(3, null)
            ps.executeUpdate()
        }
    }

    private fun queryAggregates(conn: Connection): List<AggregateRow> {
        val rows = ArrayList<AggregateRow>()
        conn.prepareStatement(aggregateSql).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    rows.add(
                        AggregateRow(
                            primaryCategory = rs.getString("primaryCategory"),
                            fileCount = rs.getInt("fileCount"),
                            totalBytes = rs.getLong("totalBytes")
                        )
                    )
                }
            }
        }
        return rows
    }

    private fun queryVisibleByCategory(conn: Connection, categoryWire: String, limit: Int, offset: Int): List<String> {
        val ids = ArrayList<String>()
        conn.prepareStatement(listVisibleByCategorySql).use { ps ->
            ps.setString(1, categoryWire)
            ps.setInt(2, limit)
            ps.setInt(3, offset)
            ps.executeQuery().use { rs ->
                while (rs.next()) ids.add(rs.getString("file_id"))
            }
        }
        return ids
    }
}
