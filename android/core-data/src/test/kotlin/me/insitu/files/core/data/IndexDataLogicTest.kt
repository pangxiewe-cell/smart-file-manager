package me.insitu.files.core.data

import me.insitu.files.core.data.db.dao.FtsSourceRow
import me.insitu.files.core.data.repo.CollapseCandidate
import me.insitu.files.core.data.repo.CollapseLogic
import me.insitu.files.core.data.repo.FtsQuerySql
import me.insitu.files.core.data.repo.FtsRowBuilder
import me.insitu.files.core.data.repo.JsonArrays
import me.insitu.files.core.domain.search.CjkBigramTokenizer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 纯 JVM 单测：多副本折叠/代表行优先级/去重保护窗口、FTS 可见性、
 * 内容版本号推进、JSON 数组列编解码、FTS 行分词拼装与 MATCH 查询 SQL 拼装。
 * 不依赖 Android 运行时、Room 或 SQLite。
 */
class IndexDataLogicTest {

    // ---------------------------------------------------------------------
    // 多副本折叠
    // ---------------------------------------------------------------------

    private fun candidate(
        id: String,
        hash: String?,
        size: Long = 1_000L,
        mtime: Long,
        favorite: Boolean = false,
        inbox: Boolean = false,
        manual: Boolean = false
    ): CollapseCandidate = CollapseCandidate(
        fileId = id,
        contentHash = hash,
        sizeBytes = size,
        mtimeMs = mtime,
        isFavorite = favorite,
        isInboxCopy = inbox,
        manualOverride = manual
    )

    @Test
    fun `collapse groups by content hash and computes copy count wasted bytes and ordering`() {
        val groups = CollapseLogic.collapse(
            listOf(
                candidate("f-a1", "h1", 1_000L, 100L),
                candidate("f-a2", "h1", 1_000L, 300L, favorite = true),
                candidate("f-a3", "h1", 1_000L, 500L, manual = true),
                candidate("f-b1", "h2", 2_000L, 1_000L),
                candidate("f-b2", "h2", 2_000L, 900L, inbox = true),
                candidate("n1", null, 500L, 50L),
                candidate("n2", "", 600L, 60L)
            )
        )
        assertEquals(4, groups.size)

        val h2 = groups.first { it.groupKey == "hash:h2" }
        // 收件箱归档副本（f-b2）优先级高于更新的普通副本（f-b1）
        assertEquals("f-b2", h2.representative.fileId)
        assertEquals(2, h2.copyCount)
        assertEquals(2_000L, h2.wastedBytes)

        val h1 = groups.first { it.groupKey == "hash:h1" }
        // 收藏 > manual_override > mtime 新
        assertEquals("f-a2", h1.representative.fileId)
        assertEquals(3, h1.copyCount)
        assertEquals(2_000L, h1.wastedBytes)

        // 空 / null 哈希按 id 独立成组，绝不误并
        assertEquals("id:n1", groups.first { it.representative.fileId == "n1" }.groupKey)
        assertEquals("id:n2", groups.first { it.representative.fileId == "n2" }.groupKey)
        assertEquals(1, groups.first { it.groupKey == "id:n1" }.copyCount)
        assertEquals(0L, groups.first { it.groupKey == "id:n1" }.wastedBytes)
        assertEquals(1, groups.first { it.groupKey == "id:n2" }.copyCount)

        // 按代表行 mtime 降序、再按 groupKey 升序
        assertEquals(
            listOf("hash:h2", "hash:h1", "id:n2", "id:n1"),
            groups.map { it.groupKey }
        )
    }

    @Test
    fun `representative priority tie breakers follow favorite manual inbox mtime and file id`() {
        // 收藏压过 manual + inbox + 更新 mtime
        val favoriteWins = CollapseLogic.collapse(
            listOf(
                candidate("f-z", "hx", mtime = 100L, favorite = true),
                candidate("f-a", "hx", mtime = 999L, manual = true, inbox = true)
            )
        )
        assertEquals("f-z", favoriteWins.single().representative.fileId)

        // manual_override 压过 inbox 与更新 mtime
        val manualWins = CollapseLogic.collapse(
            listOf(
                candidate("f-new-inbox", "hy", mtime = 999L, inbox = true),
                candidate("f-old-manual", "hy", mtime = 1L, manual = true)
            )
        )
        assertEquals("f-old-manual", manualWins.single().representative.fileId)

        // 收件箱副本压过更新 mtime
        val inboxWins = CollapseLogic.collapse(
            listOf(
                candidate("f-new", "hz", mtime = 999L),
                candidate("f-old-inbox", "hz", mtime = 1L, inbox = true)
            )
        )
        assertEquals("f-old-inbox", inboxWins.single().representative.fileId)

        // mtime 相同按 file_id 字典序小者胜
        val idWins = CollapseLogic.collapse(
            listOf(
                candidate("f-b", "ht", mtime = 500L),
                candidate("f-a", "ht", mtime = 500L)
            )
        )
        assertEquals("f-a", idWins.single().representative.fileId)
    }

    @Test
    fun `group key and wasted bytes helpers handle boundary values`() {
        assertEquals("id:f1", CollapseLogic.groupKey("f1", null))
        assertEquals("id:f1", CollapseLogic.groupKey("f1", ""))
        assertEquals("id:f1", CollapseLogic.groupKey("f1", "   "))
        assertEquals("hash:abc123", CollapseLogic.groupKey("f1", "abc123"))

        assertEquals(0L, CollapseLogic.wastedBytes(0, 100L))
        assertEquals(0L, CollapseLogic.wastedBytes(1, 100L))
        assertEquals(300L, CollapseLogic.wastedBytes(4, 100L))
        assertEquals(0L, CollapseLogic.wastedBytes(3, 0L))
    }

    // ---------------------------------------------------------------------
    // FTS 可见性 / 去重保护 / 内容版本
    // ---------------------------------------------------------------------

    @Test
    fun `fts visibility excludes pending stability and non active states`() {
        assertTrue(CollapseLogic.isFtsVisible("active", "PARSED"))
        assertTrue(CollapseLogic.isFtsVisible("moved", "PENDING"))
        assertTrue(CollapseLogic.isFtsVisible("active", "FAILED"))
        assertFalse(CollapseLogic.isFtsVisible("active", "PENDING_STABILITY"))
        assertFalse(CollapseLogic.isFtsVisible("moved", "PENDING_STABILITY"))
        assertFalse(CollapseLogic.isFtsVisible("missing", "PARSED"))
        assertFalse(CollapseLogic.isFtsVisible("deleted", "PARSED"))
        assertFalse(CollapseLogic.isFtsVisible("pending_move", "PARSED"))
    }

    @Test
    fun `dedup selection enforces seven day window and protection flags`() {
        val now = 1_800_000_000_000L
        val window = CollapseLogic.RECENT_DEDUP_WINDOW_MS
        assertEquals(7L * 24L * 60L * 60L * 1000L, window)

        // 刚好满 7 天：可选中且无保护原因
        assertTrue(CollapseLogic.canSelectForDedup(false, false, false, now - window, now, false))
        assertNull(CollapseLogic.dedupProtectReason(false, false, false, now - window, now, false))

        // 差 1ms 不满 7 天：不可选中
        assertFalse(CollapseLogic.canSelectForDedup(false, false, false, now - window + 1L, now, false))
        val recentReason = CollapseLogic.dedupProtectReason(false, false, false, now - window + 1L, now, false)
        assertNotNull(recentReason)
        assertTrue(recentReason!!.contains("7 天"))

        // 各保护维度均禁止选中并给出对应原因
        assertFalse(CollapseLogic.canSelectForDedup(true, false, false, 0L, now, false))
        assertTrue(CollapseLogic.dedupProtectReason(true, false, false, 0L, now, false)!!.contains("收藏"))

        assertFalse(CollapseLogic.canSelectForDedup(false, true, false, 0L, now, false))
        assertTrue(CollapseLogic.dedupProtectReason(false, true, false, 0L, now, false)!!.contains("受保护"))

        assertFalse(CollapseLogic.canSelectForDedup(false, false, true, 0L, now, false))
        assertTrue(CollapseLogic.dedupProtectReason(false, false, true, 0L, now, false)!!.contains("敏感"))

        assertFalse(CollapseLogic.canSelectForDedup(false, false, false, 0L, now, true))
        assertTrue(CollapseLogic.dedupProtectReason(false, false, false, 0L, now, true)!!.contains("待确认"))

        // 原因优先级：受保护 > 敏感 > 收藏 > 活跃锁 > 近期
        assertEquals(
            CollapseLogic.dedupProtectReason(false, true, false, 0L, now, false),
            CollapseLogic.dedupProtectReason(true, true, true, now, now, true)
        )
    }

    @Test
    fun `next content version advances on hash change and never moves backwards`() {
        assertEquals(2L, CollapseLogic.nextContentVersion("h1", "h1", 2L, 1L))
        assertEquals(2L, CollapseLogic.nextContentVersion("h1", "h1", 2L, 2L))
        assertEquals(3L, CollapseLogic.nextContentVersion("h1", "h2", 2L, 1L))
        assertEquals(3L, CollapseLogic.nextContentVersion("h1", "h2", 2L, 3L))
        assertEquals(5L, CollapseLogic.nextContentVersion("h1", "h2", 2L, 5L))
        assertEquals(1L, CollapseLogic.nextContentVersion(null, "h1", 0L, 0L))
        assertEquals(4L, CollapseLogic.nextContentVersion("h1", null, 4L, 1L))
    }

    // ---------------------------------------------------------------------
    // JSON 数组列工具
    // ---------------------------------------------------------------------

    @Test
    fun `json arrays encode parse merge and join safely`() {
        assertEquals(emptyList<String>(), JsonArrays.parse(null))
        assertEquals(emptyList<String>(), JsonArrays.parse("   "))
        assertEquals(emptyList<String>(), JsonArrays.parse("not-json"))
        assertEquals(emptyList<String>(), JsonArrays.parse("{\"a\":1}"))
        assertEquals(listOf("甲", "乙"), JsonArrays.parse("[\"甲\", \"  \", \"乙\"]"))
        assertEquals(listOf("甲", "乙"), JsonArrays.parse("[\"甲\", {\"x\":1}, [\"y\"], \"乙\"]"))

        assertEquals("[\"甲\",\"乙\"]", JsonArrays.encode(listOf("甲", " ", "乙", "甲")))
        assertEquals("[]", JsonArrays.encode(emptyList()))

        assertEquals("[\"a\",\"b\",\"c\"]", JsonArrays.merge("[\"a\",\"b\"]", "[\"b\",\"c\"]"))
        assertEquals("[\"a\"]", JsonArrays.merge("[\"a\"]", "not-json"))
        assertEquals("[\"b\"]", JsonArrays.merge(null, "[\"b\"]"))

        assertEquals("财务 报告", JsonArrays.joinForIndex("[\"财务\",\"报告\"]"))
        assertEquals("", JsonArrays.joinForIndex(null))
        assertEquals("", JsonArrays.joinForIndex("not-json"))
    }

    // ---------------------------------------------------------------------
    // FTS 行分词拼装
    // ---------------------------------------------------------------------

    private fun sampleSourceRow(): FtsSourceRow = FtsSourceRow(
        fileId = "f-001",
        displayName = "年度报告2025.pdf",
        physicalPath = "/storage/emulated/0/Download/年度报告2025.pdf",
        alias = "年终总结",
        bodyText = "Hello World 合同模板",
        ocrText = "扫描件正文",
        aiRemark = "财务报告",
        aiTagsJson = "[\"财务\",\"报告\"]",
        userTagsJson = "[\"重要\",\"财务\",\"重要\"]",
        auxTagsJson = "[\"文档\"]",
        innerNames = "目录/说明.txt 附录.pdf",
        apkPackage = "com.example.app",
        apkLabel = "示例应用",
        apkVersionName = "1.2.3",
        sourceTag = "DOWNLOAD",
        primaryCategory = "DOCUMENT",
        subCategory = "PDF",
        hostAppDesc = "办公软件",
        fileState = "active",
        parseStatus = "PARSED"
    )

    @Test
    fun `fts row builder tokenizes every column through cjk bigram tokenizer`() {
        val row = sampleSourceRow()
        val tokens = FtsRowBuilder.build(row)

        assertEquals(row.fileId, tokens.fileId)
        assertEquals(CjkBigramTokenizer.tokenizeForIndex(row.displayName), tokens.title)
        assertEquals(CjkBigramTokenizer.tokenizeForIndex(row.alias), tokens.alias)
        assertEquals(CjkBigramTokenizer.tokenizeForIndex(row.physicalPath), tokens.pathText)
        assertEquals(CjkBigramTokenizer.tokenizeForIndex(row.bodyText), tokens.bodyText)
        assertEquals(CjkBigramTokenizer.tokenizeForIndex(row.ocrText), tokens.ocrText)
        assertEquals(CjkBigramTokenizer.tokenizeForIndex(row.aiRemark), tokens.aiRemark)
        assertEquals(CjkBigramTokenizer.tokenizeForIndex(row.innerNames), tokens.innerNames)

        // JSON 数组列先去重/转空格文本再分词
        assertEquals(CjkBigramTokenizer.tokenizeForIndex("财务 报告"), tokens.aiTags)
        assertEquals(CjkBigramTokenizer.tokenizeForIndex("重要 财务"), tokens.userTags)
        assertEquals(CjkBigramTokenizer.tokenizeForIndex("文档"), tokens.auxTags)

        // APK 元数据与来源/分类列
        assertEquals(CjkBigramTokenizer.tokenizeForIndex("com.example.app 示例应用 1.2.3"), tokens.apkMeta)
        assertEquals(
            CjkBigramTokenizer.tokenizeForIndex("DOWNLOAD DOCUMENT PDF 办公软件"),
            tokens.sourceText
        )

        // 中文 bigram 与英文/数字 token 均存在
        assertTrue(tokens.title.contains("年度"), "标题应包含 bigram「年度」: ${tokens.title}")
        assertTrue(tokens.title.contains("2025.pdf"), "标题应保留英文/数字 token: ${tokens.title}")
        assertTrue(tokens.bodyText.contains("hello"))
        assertTrue(tokens.bodyText.contains("world"))
        assertTrue(tokens.bodyText.contains("合同"))
    }

    @Test
    fun `fts row builder tolerates blank and null optional fields`() {
        val minimal = sampleSourceRow().copy(
            alias = "",
            bodyText = "",
            ocrText = "",
            aiRemark = "",
            aiTagsJson = "[]",
            userTagsJson = "",
            auxTagsJson = "not-json",
            innerNames = "",
            apkPackage = null,
            apkLabel = null,
            apkVersionName = null,
            subCategory = null,
            hostAppDesc = null
        )
        val tokens = FtsRowBuilder.build(minimal)

        assertEquals("", tokens.alias)
        assertEquals("", tokens.bodyText)
        assertEquals("", tokens.ocrText)
        assertEquals("", tokens.aiRemark)
        assertEquals("", tokens.aiTags)
        assertEquals("", tokens.userTags)
        assertEquals("", tokens.auxTags)
        assertEquals("", tokens.innerNames)
        assertEquals("", tokens.apkMeta)
        assertEquals(CjkBigramTokenizer.tokenizeForIndex("DOWNLOAD DOCUMENT"), tokens.sourceText)
    }

    // ---------------------------------------------------------------------
    // FTS MATCH 查询 SQL 拼装
    // ---------------------------------------------------------------------

    @Test
    fun `search spec builds cjk bigram phrase and english AND match expressions`() {
        val cjk = FtsQuerySql.buildSearchSpec("合同", limit = 20, offset = 0)
        assertNotNull(cjk)
        assertEquals("\"合同\"", cjk!!.matchExpr)
        assertEquals(FtsQuerySql.SEARCH_SQL, cjk.sql)
        assertEquals(cjk.matchExpr, cjk.args[0])
        assertEquals(20, cjk.args[1])
        assertEquals(0, cjk.args[2])

        val twoCjk = FtsQuerySql.buildSearchSpec("中文 检索", limit = 10, offset = 5)!!
        assertEquals("\"中文\" AND \"检索\"", twoCjk.matchExpr)

        val english = FtsQuerySql.buildSearchSpec("Annual Report 2025", limit = 10, offset = 0)!!
        assertEquals("\"annual\" AND \"report\" AND \"2025\"", english.matchExpr)
    }

    @Test
    fun `search spec supports negative terms and strips fts operators from raw input`() {
        val negative = FtsQuerySql.buildSearchSpec("报告 -草稿", limit = 10, offset = 0)!!
        assertEquals("\"报告\" NOT (\"草稿\")", negative.matchExpr)

        // 仅负向词或空查询不产生 MATCH 表达式
        assertNull(FtsQuerySql.buildSearchSpec("-draft", 10, 0))
        assertNull(FtsQuerySql.buildSearchSpec("   ", 10, 0))
        assertNull(FtsQuerySql.buildSearchSpec("", 10, 0))

        // 原始 FTS 运算符（* 与未闭合引号）不得直通 MATCH 表达式
        val injected = FtsQuerySql.buildSearchSpec("报告\" OR *", limit = 10, offset = 0)!!
        assertFalse(injected.matchExpr.contains("*"), "MATCH 表达式不得包含裸 * 运算符: ${injected.matchExpr}")
        assertFalse(injected.matchExpr.contains("\" OR"), "MATCH 表达式不得包含裸 OR 运算符: ${injected.matchExpr}")
        val quoteCount = injected.matchExpr.count { it == '"' }
        assertEquals(0, quoteCount % 2, "MATCH 表达式引号必须成对: ${injected.matchExpr}")
    }

    @Test
    fun `search spec selects collapsed sql and clamps negative paging values`() {
        val collapsed = FtsQuerySql.buildSearchSpec("合同", limit = 50, offset = 25, collapsed = true)!!
        assertEquals(FtsQuerySql.COLLAPSED_SEARCH_SQL, collapsed.sql)

        val clamped = FtsQuerySql.buildSearchSpec("合同", limit = -5, offset = -1)!!
        assertEquals(0, clamped.args[1])
        assertEquals(0, clamped.args[2])

        // 普通检索 SQL：MATCH 命中倒排索引、bm25 排序、snippet 摘要，且不含 LIKE 全表扫描
        val plainSql = FtsQuerySql.SEARCH_SQL
        assertTrue(plainSql.contains("files_fts MATCH ?"))
        assertTrue(plainSql.contains("bm25(files_fts"))
        assertTrue(plainSql.contains("snippet(files_fts"))
        assertTrue(plainSql.contains("JOIN files f"))
        assertFalse(plainSql.contains("LIKE", ignoreCase = true))

        // 折叠检索 SQL：窗口函数按 groupKey 选代表行，并聚合全库副本数
        val collapsedSql = FtsQuerySql.COLLAPSED_SEARCH_SQL
        assertTrue(collapsedSql.contains("files_fts MATCH ?"))
        assertTrue(collapsedSql.contains("bm25(files_fts"))
        assertTrue(collapsedSql.contains("ROW_NUMBER() OVER"))
        assertTrue(collapsedSql.contains("GROUP BY"))
        assertFalse(collapsedSql.contains("LIKE", ignoreCase = true))
    }
}
