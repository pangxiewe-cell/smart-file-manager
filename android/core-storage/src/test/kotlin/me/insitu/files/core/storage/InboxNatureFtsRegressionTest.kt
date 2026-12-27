package me.insitu.files.core.storage

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.data.db.FtsIndexStore
import me.insitu.files.core.data.db.InSituSchema
import me.insitu.files.core.data.db.dao.FtsSourceRow
import me.insitu.files.core.data.repo.CollapseLogic
import me.insitu.files.core.data.repo.FtsQuerySql
import me.insitu.files.core.data.repo.FtsRowBuilder
import me.insitu.files.core.data.repo.JsonArrays
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.FileIndexBundle
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.storage.InboxIngestRequest
import me.insitu.files.core.domain.storage.InboxIngestResult
import me.insitu.files.core.storage.inbox.L0InboxWriterImpl
import me.insitu.files.core.storage.scan.FileNatureAnalyzer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 回归测试（真实 SQLite FTS5 引擎，纯 JVM）：
 * 中文文件名入箱 → 收件箱可见（isInboxCopy / L0 sourceId 对齐）→ 按文件内容正确归入性质类别 → FTS5 中英文与扩展名检索命中。
 */
class InboxNatureFtsRegressionTest {

    @TempDir
    lateinit var tempDir: File

    /** 在 FakeIndexRepository 内存快照之上，将每次 upsert 同步镜像进真实 SQLite FTS5（对齐 IndexStore 同事务语义）。 */
    private class SqliteMirroringIndexRepository(
        private val conn: Connection
    ) : FakeIndexRepository() {
        override suspend fun upsertFileBundle(bundle: FileIndexBundle) {
            super.upsertFileBundle(bundle)
            val file = bundle.file
            conn.prepareStatement(
                "INSERT OR REPLACE INTO files (file_id, physical_path, display_name, size_bytes, mtime_ms, state) VALUES (?, ?, ?, ?, ?, ?)"
            ).use { ps ->
                ps.setString(1, file.fileId)
                ps.setString(2, file.physicalPath)
                ps.setString(3, file.displayName)
                ps.setLong(4, file.sizeBytes)
                ps.setLong(5, file.mtimeMs)
                ps.setString(6, file.state)
                ps.executeUpdate()
            }
            conn.prepareStatement(
                "INSERT OR REPLACE INTO virtual_classifications (file_id, primary_category) VALUES (?, ?)"
            ).use { ps ->
                ps.setString(1, file.fileId)
                ps.setString(2, bundle.classification.primaryCategory.wire)
                ps.executeUpdate()
            }
            conn.prepareStatement(FtsIndexStore.DELETE_BY_FILE_ID_SQL).use { ps ->
                ps.setString(1, file.fileId)
                ps.executeUpdate()
            }
            val parseStatus = file.parseStatus.name
            if (!CollapseLogic.isFtsVisible(file.state, parseStatus)) return

            val tokens = FtsRowBuilder.build(
                FtsSourceRow(
                    fileId = file.fileId,
                    displayName = file.displayName,
                    physicalPath = file.physicalPath,
                    alias = "",
                    bodyText = "",
                    ocrText = "",
                    aiRemark = "",
                    aiTagsJson = "[]",
                    userTagsJson = "[]",
                    auxTagsJson = JsonArrays.encode(bundle.classification.auxTags),
                    innerNames = bundle.archiveEntries.joinToString(" ") { it.innerName },
                    apkPackage = null,
                    apkLabel = null,
                    apkVersionName = null,
                    sourceTag = file.sourceTag,
                    primaryCategory = bundle.classification.primaryCategory.wire,
                    subCategory = bundle.classification.subCategory,
                    hostAppDesc = bundle.classification.hostAppDesc,
                    fileState = file.state,
                    parseStatus = parseStatus
                )
            )
            conn.prepareStatement(FtsIndexStore.INSERT_SQL).use { ps ->
                val values = listOf(
                    tokens.fileId, tokens.title, tokens.alias, tokens.pathText, tokens.bodyText,
                    tokens.ocrText, tokens.aiRemark, tokens.aiTags, tokens.userTags, tokens.auxTags,
                    tokens.innerNames, tokens.apkMeta, tokens.sourceText
                )
                for ((index, value) in values.withIndex()) ps.setString(index + 1, value)
                ps.executeUpdate()
            }
        }
    }

    @Test
    fun `chinese inbox ingest is visible in inbox classified by content and hit by fts5`() = runBlocking {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "CREATE TABLE files (" +
                        "file_id TEXT PRIMARY KEY, physical_path TEXT, display_name TEXT, " +
                        "size_bytes INTEGER, mtime_ms INTEGER, state TEXT)"
                )
                st.execute("CREATE TABLE recycle_bin (file_id TEXT, state TEXT)")
                st.execute("CREATE TABLE virtual_classifications (file_id TEXT PRIMARY KEY, primary_category TEXT)")
                st.execute(InSituSchema.FTS_CREATE_SQL)
            }
            val repo = SqliteMirroringIndexRepository(conn)
            val inboxDir = File(tempDir, "收件箱")
            val writer = L0InboxWriterImpl(
                inboxDir = inboxDir,
                indexRepository = repo,
                freeSpaceProvider = { 256L * 1024L * 1024L },
                natureAnalyzer = FileNatureAnalyzer()
            )

            val pdfBytes = ("%PDF-1.7\n%âãÏÓ\n1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\n" +
                "endobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n").toByteArray(Charsets.ISO_8859_1)
            val sourceCn = File(tempDir, "qq_download_temp.bin").apply { writeBytes(pdfBytes) }
            val sourceEn = File(tempDir, "browser_blob.bin").apply { writeBytes(pdfBytes) }

            // 来源文件名刻意与最终显示名无关，证明分类与搜索不依赖来源目录或原始扩展名提示。
            val resultCn = writer.ingestIntoInbox(
                InboxIngestRequest("中文测试报告.pdf", "application/pdf", pdfBytes.size.toLong(), "QQ") {
                    sourceCn.inputStream()
                }
            )
            assertTrue(resultCn is InboxIngestResult.Success, "Chinese inbox ingest should succeed: $resultCn")
            val successCn = resultCn as InboxIngestResult.Success

            val resultEn = writer.ingestIntoInbox(
                InboxIngestRequest("Quarterly Report 2026.pdf", "application/pdf", pdfBytes.size.toLong(), "BROWSER") {
                    sourceEn.inputStream()
                }
            )
            assertTrue(resultEn is InboxIngestResult.Success, "ASCII inbox ingest should succeed: $resultEn")

            // 1. 物理副本落盘于收件箱，源文件不被改动
            val landedCn = File(successCn.finalPath)
            assertTrue(landedCn.isFile)
            assertEquals(inboxDir.canonicalPath, landedCn.canonicalFile.parent)
            assertEquals("中文测试报告.pdf", landedCn.name)
            assertTrue(sourceCn.isFile)
            assertEquals(landedCn.length(), sourceCn.length())

            // 2. 收件箱可见（与 M1AppCoordinator `entities.count { it.isInboxCopy }` 过滤口径一致）
            val inboxItems = repo.snapshotAll().filter { it.isInboxCopy }
            assertEquals(2, inboxItems.size)
            val cnRecord = inboxItems.firstOrNull { it.fileId == successCn.fileId }
            assertNotNull(cnRecord, "Ingested Chinese file must appear in inbox list")
            cnRecord!!
            assertEquals(ChannelType.L0, cnRecord.channel)
            assertEquals(
                me.insitu.files.core.data.repo.DefaultScanSources.L0_INBOX_SOURCE_ID,
                L0InboxWriterImpl.L0_INBOX_SOURCE_ID
            )
            assertEquals(cnRecord.sourceId, L0InboxWriterImpl.L0_INBOX_SOURCE_ID)
            assertTrue(cnRecord.sourceTag.equals("inbox", ignoreCase = true))

            // 3. 文件性质自动分类：PDF Magic Bytes -> DOCUMENT，并持久化到 virtual_classifications
            assertTrue(CollapseLogic.isFtsVisible(cnRecord.state, cnRecord.parseStatus.name))
            val cnBundle = repo.bundlesById[cnRecord.fileId]
            assertNotNull(cnBundle)
            assertEquals(PrimaryCategory.DOCUMENT, cnBundle!!.classification.primaryCategory)
            conn.prepareStatement("SELECT primary_category FROM virtual_classifications WHERE file_id = ?").use { ps ->
                ps.setString(1, cnRecord.fileId)
                ps.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    assertEquals(PrimaryCategory.DOCUMENT.wire, rs.getString(1))
                }
            }

            // 4. FTS5 真实检索：中文双字词 / 多字短语 / 子短语 / 单字 / 扩展名 / 来源标签 均命中
            val cnQueries = listOf("中文", "测试", "报告", "测试报告", "试报", "测", "pdf", "INBOX")
            for (q in cnQueries) {
                assertTrue(searchFts(conn, q).contains(cnRecord.fileId), "FTS5 query '$q' must hit Chinese inbox PDF")
            }
            assertFalse(searchFts(conn, "游戏").contains(cnRecord.fileId), "Unrelated keyword must not hit the PDF")

            val enRecord = repo.snapshotAll().first { it.displayName == "Quarterly Report 2026.pdf" }
            for (q in listOf("Quarterly", "report", "Quarterly Report")) {
                assertTrue(searchFts(conn, q).contains(enRecord.fileId), "FTS5 query '$q' must hit ASCII filename")
            }

            // 5. 非整词子串（如 'arterl'）由 searchVisibleByNameOrPath 的 LIKE 通道兜底命中
            conn.prepareStatement(
                "SELECT file_id FROM files f WHERE f.state IN ('active', 'moved') " +
                    "AND f.display_name LIKE '%' || ? || '%' ORDER BY f.mtime_ms DESC LIMIT ?"
            ).use { ps ->
                ps.setString(1, "arterl")
                ps.setInt(2, 50)
                ps.executeQuery().use { rs ->
                    assertTrue(rs.next(), "LIKE fallback must match partial ASCII filename substring")
                    assertEquals(enRecord.fileId, rs.getString(1))
                }
            }
        }
    }

    private fun searchFts(conn: Connection, query: String): List<String> {
        val spec = FtsQuerySql.buildSearchSpec(query, limit = 50, offset = 0, collapsed = false)
            ?: return emptyList()
        assertEquals(FtsQuerySql.SEARCH_SQL, spec.sql)
        val ids = ArrayList<String>()
        conn.prepareStatement(spec.sql).use { ps ->
            for ((index, arg) in spec.args.withIndex()) {
                when (arg) {
                    is String -> ps.setString(index + 1, arg)
                    is Int -> ps.setInt(index + 1, arg)
                    is Long -> ps.setLong(index + 1, arg)
                    else -> throw IllegalArgumentException("Unsupported FTS arg: $arg")
                }
            }
            ps.executeQuery().use { rs ->
                while (rs.next()) ids.add(rs.getString("fileId"))
            }
        }
        return ids
    }
}
