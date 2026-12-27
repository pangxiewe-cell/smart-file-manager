package me.insitu.files.core.domain.custom

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Wave 2A：多级自定义分类、文件关系图 4 信号与端侧原型学习器纯 JVM 单测。 */
class CustomCategoryLearnerTest {

    // ---------------------------------------------------------------------
    // 1. 多级路径规范化
    // ---------------------------------------------------------------------

    @Test
    fun `normalizePath handles multilevel paths and strips leading markers and blank segments`() {
        assertEquals("学习/毕设", CustomCategoryNode.normalizePath("学习/毕设"))
        assertEquals("学习/毕设", CustomCategoryNode.normalizePath("#学习/毕设"))
        assertEquals("学习/毕设", CustomCategoryNode.normalizePath("/学习//毕设/"))
        assertEquals("学习/毕设", CustomCategoryNode.normalizePath("  #学习 / / #毕设  "))
        assertEquals("学习/毕设", CustomCategoryNode.normalizePath("学习\\毕设"))
        assertEquals("", CustomCategoryNode.normalizePath("///"))
        assertEquals("", CustomCategoryNode.normalizePath("  #  /  "))

        val node = CustomCategoryNode.fromRawPath("#学习//毕设/", memoryHint = "毕业论文相关")
        assertNotNull(node)
        assertEquals("学习/毕设", node!!.categoryPath)
        assertEquals("学习", node.parentPath)
        assertEquals("毕设", node.displayName)
        assertEquals("毕业论文相关", node.memoryHint)
        assertEquals(CustomCategoryNode.CREATED_BY_USER, node.createdBy)

        val root = CustomCategoryNode.fromRawPath("/学习/")
        assertNotNull(root)
        assertNull(root!!.parentPath)
        assertEquals("学习", root.displayName)
    }

    // ---------------------------------------------------------------------
    // 2. 文件关系图 4 信号
    // ---------------------------------------------------------------------

    @Test
    fun `buildRelations detects all four signals with readable chinese reasons`() {
        val files = listOf(
            // 0 & 1: CO_ORIGIN via same non-generic sourceTag within 2 hours
            feature("f0", "年度报告.pdf", "/dirA", "pdf", "BAIDU_NETDISK", 1_000L),
            feature("f1", "开支表格.xlsx", "/dirB", "xlsx", "BAIDU_NETDISK", 1_000L + 3_600_000L),
            // 2 & 3: KEYWORD_SIMILAR only
            feature("f2", "机器学习笔记.pdf", "/dirC", "pdf", "OTHER", 1_000L),
            feature("f3", "深度学习笔记.docx", "/dirD", "docx", "OTHER", 1_000L),
            // 4 & 5: LINEAGE (version/copy markers stripped)
            feature("f4", "毕设论文_v1.pdf", "/dirE", "pdf", "CUSTOM", 1_000L),
            feature("f5", "毕设论文(1)_终稿.pdf", "/dirF", "pdf", "CUSTOM", 1_000L),
            // 6 & 7: SHARED_CATEGORY
            feature("f6", "开题报告.pdf", "/dirG", "pdf", "OTHER", 1_000L, accepted = "学习/毕设"),
            feature("f7", "答辩材料.pptx", "/dirH", "pptx", "OTHER", 1_000L, accepted = "学习/毕设")
        )
        val relations = FileRelationEngine.buildRelations(files, maxEdgesPerFile = 6)
        val pair = { a: String, b: String ->
            val src = minOf(a, b)
            val dst = maxOf(a, b)
            relations.firstOrNull { it.srcFileId == src && it.dstFileId == dst }
        }

        val coOrigin = pair("f0", "f1")
        assertNotNull(coOrigin)
        assertEquals(FileRelation.TYPE_CO_ORIGIN, coOrigin!!.relationType)
        assertTrue(coOrigin.reason.contains("同批次来源"), coOrigin.reason)

        val keyword = pair("f2", "f3")
        assertNotNull(keyword)
        assertEquals(FileRelation.TYPE_KEYWORD_SIMILAR, keyword!!.relationType)
        assertTrue(keyword.reason.contains("同主题关键词匹配"), keyword.reason)
        assertTrue(keyword.weight <= 0.78, "keyword combined weight should stay bounded, got ${keyword.weight}")

        val lineage = pair("f4", "f5")
        assertNotNull(lineage)
        assertEquals(FileRelation.TYPE_LINEAGE, lineage!!.relationType)
        assertTrue(lineage.weight >= 0.75, lineage.weight.toString())
        assertTrue(lineage.reason.contains("同名版本关联"), lineage.reason)

        val shared = pair("f6", "f7")
        assertNotNull(shared)
        assertEquals(FileRelation.TYPE_SHARED_CATEGORY, shared!!.relationType)
        assertTrue(shared.reason.contains("共享分类「学习/毕设」"), shared.reason)

        // 超过 2 小时的同来源不再构成 CO_ORIGIN
        val farApart = listOf(
            feature("a", "年度报告.pdf", "/dirA", "pdf", "BAIDU_NETDISK", 1_000L),
            feature("b", "开支表格.xlsx", "/dirB", "xlsx", "BAIDU_NETDISK", 1_000L + 3L * 3_600_000L)
        )
        assertTrue(FileRelationEngine.buildRelations(farApart).isEmpty())
    }

    @Test
    fun `buildRelations respects maxEdgesPerFile and stays linear on 5000 files`() {
        val many = (0 until 5_000).map { i ->
            feature(
                fileId = "f$i",
                displayName = "文档${i}_item$i.pdf",
                parentDir = "/dir/$i",
                extension = "pdf",
                sourceTag = "OTHER",
                mtimeMs = 1_000L + i
            )
        }
        val start = System.nanoTime()
        val relations = FileRelationEngine.buildRelations(many, maxEdgesPerFile = 2)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertTrue(elapsedMs < 5_000L, "inverted index should handle 5000 files quickly, took ${elapsedMs}ms")
        val degree = HashMap<String, Int>()
        for (r in relations) {
            degree[r.srcFileId] = (degree[r.srcFileId] ?: 0) + 1
            degree[r.dstFileId] = (degree[r.dstFileId] ?: 0) + 1
        }
        assertTrue(degree.values.all { it <= 2 }, "maxEdgesPerFile=2 must be enforced for every file")
    }

    // ---------------------------------------------------------------------
    // 3. 正向学习 / 4. 负向拒绝抑制 / 5. 图邻居传播
    // ---------------------------------------------------------------------

    @Test
    fun `recordFeedback learns positive prototype and predicts similar file`() {
        val seed = feature(
            fileId = "f-seed",
            displayName = "毕设论文_v1.pdf",
            parentDir = "/毕业设计",
            extension = "pdf",
            sourceTag = "DOWNLOAD",
            mtimeMs = 1_000L,
            snippet = "关于深度学习的论文"
        )
        val proto = LocalTagPrototypeLearner.recordFeedback(
            existing = null,
            categoryPath = "#学习/毕设",
            feature = seed,
            accepted = true,
            nowMs = 2_000L
        )
        assertEquals("学习/毕设", proto.categoryPath)
        assertEquals(1, proto.positiveCount)
        assertEquals(0, proto.negativeCount)
        assertTrue(proto.keywordWeights["毕设"] ?: 0.0 > 0.0)
        assertTrue(proto.extWeights["pdf"] ?: 0.0 > 0.0)
        assertTrue(proto.sourceWeights["DOWNLOAD"] ?: 0.0 > 0.0)
        assertTrue(proto.keywordWeights.size <= 80)

        val candidate = feature(
            fileId = "f-candidate",
            displayName = "毕设论文_终稿.pdf",
            parentDir = "/毕业设计",
            extension = "pdf",
            sourceTag = "DOWNLOAD",
            mtimeMs = 3_000L,
            snippet = "关于深度学习的论文"
        )
        val suggestions = LocalTagPrototypeLearner.predict(
            feature = candidate,
            prototypes = listOf(proto),
            relations = emptyList(),
            neighborCategories = emptyMap()
        )
        assertEquals(1, suggestions.size)
        assertEquals("学习/毕设", suggestions.first().categoryPath)
        assertTrue(suggestions.first().score >= 0.30)
        assertTrue(suggestions.first().reason.contains("命中标签词"), suggestions.first().reason)
    }

    @Test
    fun `negative feedback and rejectedCategories suppress suggestions`() {
        val seed = feature(
            fileId = "f-seed",
            displayName = "毕设论文_v1.pdf",
            parentDir = "/毕业设计",
            extension = "pdf",
            sourceTag = "DOWNLOAD",
            mtimeMs = 1_000L,
            snippet = "关于深度学习的论文"
        )
        val learned = LocalTagPrototypeLearner.recordFeedback(null, "学习/毕设", seed, true, 2_000L)
        val onceRejected = LocalTagPrototypeLearner.recordFeedback(learned, "学习/毕设", seed, false, 3_000L)
        val rejected = LocalTagPrototypeLearner.recordFeedback(onceRejected, "学习/毕设", seed, false, 4_000L)
        assertEquals(1, rejected.positiveCount)
        assertEquals(2, rejected.negativeCount)
        assertTrue(rejected.keywordWeights["毕设"] ?: 0.0 < 0.0)

        // 负权原型使相似文件评分被压低到阈值以下
        val similar = seed.copy(fileId = "f-similar", displayName = "毕设论文_终稿.pdf")
        assertTrue(
            LocalTagPrototypeLearner.predict(
                feature = similar,
                prototypes = listOf(rejected),
                relations = emptyList(),
                neighborCategories = emptyMap()
            ).isEmpty()
        )
        // 显式拒绝集合直接屏蔽该分类（即使原型与图都在推荐）
        assertTrue(
            LocalTagPrototypeLearner.predict(
                feature = similar,
                prototypes = listOf(learned),
                relations = emptyList(),
                neighborCategories = emptyMap(),
                rejectedCategories = setOf("学习/毕设")
            ).isEmpty()
        )
        // 已接受分类不重复推荐
        assertTrue(
            LocalTagPrototypeLearner.predict(
                feature = similar.copy(acceptedCategories = setOf("学习/毕设")),
                prototypes = listOf(learned),
                relations = emptyList(),
                neighborCategories = emptyMap()
            ).isEmpty()
        )
    }

    @Test
    fun `graph neighbor label propagation yields category suggestion with related file ids`() {
        val target = feature("f-target", "未知命名.bin", "/dirZ", "bin", "OTHER", 1_000L)
        val relations = listOf(
            FileRelation("f-n2", "f-target", FileRelation.TYPE_LINEAGE, 0.75, "同名版本关联"),
            FileRelation("f-target", "f-n1", FileRelation.TYPE_SHARED_CATEGORY, 0.45, "共享分类")
        )
        val neighborCategories = mapOf(
            "f-n1" to setOf("学习/毕设"),
            "f-n2" to setOf("学习/毕设", "工作/合同")
        )
        val suggestions = LocalTagPrototypeLearner.predict(
            feature = target,
            prototypes = emptyList(),
            relations = relations,
            neighborCategories = neighborCategories
        )
        assertEquals(1, suggestions.size)
        val top = suggestions.first()
        assertEquals("学习/毕设", top.categoryPath)
        assertTrue(top.score >= 0.30, top.score.toString())
        assertEquals(listOf("f-n2", "f-n1"), top.relatedFileIds)
        assertTrue(top.reason.contains("2 个相邻文件已归入「学习/毕设」"), top.reason)
        assertFalse(top.reason.isEmpty())
    }

    @Test
    fun `seedFromCategoryDefinition predicts brand-new category and preserves higher learned weights`() {
        val seeded = LocalTagPrototypeLearner.seedFromCategoryDefinition(
            existing = null,
            categoryPath = "#学习/考研英语",
            memoryHint = "英语真题 词汇",
            nowMs = 1_000L
        )
        assertEquals("学习/考研英语", seeded.categoryPath)
        assertEquals(1, seeded.positiveCount)
        assertEquals(1.6, seeded.keywordWeights["考研"] ?: 0.0, 0.0001)
        assertEquals(0.9, seeded.keywordWeights["学习"] ?: 0.0, 0.0001)
        assertEquals(1.8, seeded.keywordWeights["真题"] ?: 0.0, 0.0001)

        val candidate = feature(
            fileId = "f-new",
            displayName = "2027考研英语真题.pdf",
            parentDir = "/Download",
            extension = "pdf",
            sourceTag = "OTHER",
            mtimeMs = 1_500L,
            snippet = "考研英语真题与词汇表"
        )
        val suggestions = LocalTagPrototypeLearner.predict(
            feature = candidate,
            prototypes = listOf(seeded),
            relations = emptyList(),
            neighborCategories = emptyMap()
        )
        assertEquals(1, suggestions.size)
        assertEquals("学习/考研英语", suggestions.first().categoryPath)

        val learned = TagPrototype(
            categoryPath = "学习/考研英语",
            keywordWeights = mapOf("真题" to 6.0, "旧词" to 2.5),
            extWeights = mapOf("pdf" to 2.0),
            sourceWeights = mapOf("OTHER" to 1.0),
            positiveCount = 4,
            negativeCount = 1,
            updatedAtMs = 500L
        )
        val reseeded = LocalTagPrototypeLearner.seedFromCategoryDefinition(
            existing = learned,
            categoryPath = "学习/考研英语",
            memoryHint = "英语真题",
            nowMs = 2_000L
        )
        assertEquals(6.0, reseeded.keywordWeights["真题"] ?: 0.0, 0.0001)
        assertEquals(2.5, reseeded.keywordWeights["旧词"] ?: 0.0, 0.0001)
        assertEquals(1.6, reseeded.keywordWeights["考研"] ?: 0.0, 0.0001)
        assertEquals(4, reseeded.positiveCount)
        assertEquals(1, reseeded.negativeCount)
        assertEquals(mapOf("pdf" to 2.0), reseeded.extWeights)
        assertEquals(2_000L, reseeded.updatedAtMs)
    }

    private fun feature(
        fileId: String,
        displayName: String,
        parentDir: String,
        extension: String,
        sourceTag: String,
        mtimeMs: Long,
        snippet: String = "",
        accepted: String? = null
    ): RelationFileFeature = RelationFileFeature(
        fileId = fileId,
        displayName = displayName,
        parentDir = parentDir,
        extension = extension,
        sourceTag = sourceTag,
        mtimeMs = mtimeMs,
        snippet = snippet,
        acceptedCategories = if (accepted == null) emptySet() else setOf(accepted)
    )
}
