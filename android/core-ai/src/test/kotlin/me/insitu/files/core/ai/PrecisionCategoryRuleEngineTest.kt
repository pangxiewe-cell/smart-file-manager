package me.insitu.files.core.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import me.insitu.files.core.domain.ai.AiGateway
import me.insitu.files.core.domain.ai.AiRequest
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.domain.custom.CustomCategoryNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PrecisionCategoryRuleEngineTest {

    private class FakeGateway(private val outcome: AiResult) : AiGateway {
        var lastRequest: AiRequest? = null
        override suspend fun execute(request: AiRequest): AiResult {
            lastRequest = request
            return outcome
        }
        override fun stream(request: AiRequest): Flow<me.insitu.files.core.domain.ai.AiStreamEvent> = emptyFlow()
        override suspend fun confirmPreview(previewToken: String): AiResult = outcome
        override suspend fun cancelPreview(previewToken: String): AiResult = outcome
    }

    private fun node(path: String, hint: String = "") = CustomCategoryNode(
        categoryPath = path,
        parentPath = path.substringBeforeLast('/', "").takeIf { it != path },
        displayName = path.substringAfterLast('/'),
        memoryHint = hint
    )

    private fun row(
        name: String,
        ext: String,
        category: String,
        path: String = "/storage/emulated/0/Download/$name",
        snippet: String = "",
        id: String = name
    ) = IndexCandidateRow(
        fileId = id,
        displayName = name,
        physicalPath = path,
        extension = ext,
        primaryCategory = category,
        snippet = snippet
    )

    @Test
    fun `reading novel rule accepts books and hard rejects cross modality and logs`() {
        val rule = PrecisionCategoryRuleEngine.compileDeterministicRule(
            node("阅读/小说", "小说、电子书、玄幻、txt、epub")
        )
        val rules = listOf(rule)

        assertEquals("DOCUMENT", rule.allowedCategories.firstOrNull { it == "DOCUMENT" })
        assertTrue("IMAGE" !in rule.allowedCategories)
        assertTrue("MOD_RESOURCE" !in rule.allowedCategories)

        assertNotNull(PrecisionCategoryRuleEngine.matchFile(row("三体.epub", "epub", "DOCUMENT"), rules))
        assertNotNull(PrecisionCategoryRuleEngine.matchFile(row("凡人修仙传.txt", "txt", "DOCUMENT"), rules))
        assertNotNull(PrecisionCategoryRuleEngine.matchFile(row("小说合集.pdf", "pdf", "DOCUMENT"), rules))
        // 玄幻关键词在正文或目录中的命中同样生效
        assertNotNull(
            PrecisionCategoryRuleEngine.matchFile(
                row("斗破苍穹.epub", "epub", "OTHER"), rules
            )
        )

        val rejectedNames = listOf(
            Triple("Screenshot_20261227.png", "png", "IMAGE"),
            Triple("IMG_2026.jpg", "jpg", "IMAGE"),
            Triple("mmexport123.jpg", "jpg", "IMAGE"),
            Triple("debug_log.txt", "txt", "DOCUMENT")
        )
        for ((name, ext, cat) in rejectedNames) {
            assertNull(
                PrecisionCategoryRuleEngine.matchFile(row(name, ext, cat), rules),
                "must reject $name"
            )
        }
        // 即便上游分类把截图误标为 OTHER 或 DOCUMENT，负向关键词与扩展名门禁依然 100% 拦截
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("Screenshot_20261227.png", "png", "OTHER"), rules))
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("mmexport123.jpg", "jpg", "OTHER"), rules))
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("IMG_2026.jpg", "jpg", "OTHER"), rules))
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("crash_logcat.txt", "txt", "DOCUMENT"), rules))
    }

    @Test
    fun `reading parent generic term does not pull non novel reading notes into novel folder`() {
        val rules = listOf(
            PrecisionCategoryRuleEngine.compileDeterministicRule(node("阅读/小说", "小说、电子书"))
        )
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("阅读笔记.pdf", "pdf", "DOCUMENT"), rules))
    }

    @Test
    fun `screenshot rule matches screenshot name and directory and rejects books and camera images`() {
        val rules = listOf(PrecisionCategoryRuleEngine.compileDeterministicRule(node("截图", "截图、截屏")))

        assertNotNull(PrecisionCategoryRuleEngine.matchFile(row("Screenshot_2026.png", "png", "IMAGE"), rules))
        assertNotNull(
            PrecisionCategoryRuleEngine.matchFile(
                row(
                    name = "abc.jpg",
                    ext = "jpg",
                    category = "IMAGE",
                    path = "/storage/emulated/0/Pictures/Screenshots/abc.jpg"
                ),
                rules
            )
        )
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("三体.epub", "epub", "DOCUMENT"), rules))
        assertNull(
            PrecisionCategoryRuleEngine.matchFile(
                row(
                    name = "IMG_camera.jpg",
                    ext = "jpg",
                    category = "IMAGE",
                    path = "/storage/emulated/0/DCIM/Camera/IMG_camera.jpg"
                ),
                rules
            )
        )
    }

    @Test
    fun `custom topic folder requires strong explicit keyword relevance`() {
        val rules = listOf(
            PrecisionCategoryRuleEngine.compileDeterministicRule(node("装修/清单", "瓷砖、橱柜、报价单"))
        )
        assertEquals(2.6, rules.single().minScore)

        assertNotNull(
            PrecisionCategoryRuleEngine.matchFile(row("橱柜报价单.xlsx", "xlsx", "DOCUMENT"), rules)
        )
        assertNotNull(
            PrecisionCategoryRuleEngine.matchFile(row("瓷砖选购笔记.pdf", "pdf", "DOCUMENT"), rules)
        )
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("三体.epub", "epub", "DOCUMENT"), rules))
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("Screenshot_2026.png", "png", "IMAGE"), rules))
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("周报模板.docx", "docx", "DOCUMENT"), rules))
    }

    @Test
    fun `photo and document modality gates exclude unwanted images and allow explicit invoice photos`() {
        val photoRules = listOf(
            PrecisionCategoryRuleEngine.compileDeterministicRule(node("旅行照片", "风景"))
        )
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("旅行照片_Screenshot.png", "png", "IMAGE"), photoRules))
        assertNotNull(PrecisionCategoryRuleEngine.matchFile(row("旅行风景.jpg", "jpg", "IMAGE"), photoRules))

        val invoiceRules = listOf(
            PrecisionCategoryRuleEngine.compileDeterministicRule(node("生活/发票报销", "发票、报销、电子票"))
        )
        assertNotNull(PrecisionCategoryRuleEngine.matchFile(row("12月发票.pdf", "pdf", "DOCUMENT"), invoiceRules))
        assertNotNull(PrecisionCategoryRuleEngine.matchFile(row("IMG_发票_2026.jpg", "jpg", "IMAGE"), invoiceRules))
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("风景自拍.jpg", "jpg", "IMAGE"), invoiceRules))
    }

    @Test
    fun `best single highest scoring rule wins when multiple rules could match`() {
        val rules = listOf(
            PrecisionCategoryRuleEngine.compileDeterministicRule(node("阅读/小说", "小说、电子书")),
            PrecisionCategoryRuleEngine.compileDeterministicRule(node("项目/三体", "三体、刘慈欣、黑暗森林"))
        )
        val novelMatch = PrecisionCategoryRuleEngine.matchFile(row("三体小说.epub", "epub", "DOCUMENT"), rules)
        assertNotNull(novelMatch)
        assertEquals("阅读/小说", novelMatch!!.categoryPath)
        val topicMatch = PrecisionCategoryRuleEngine.matchFile(row("三体.txt", "txt", "DOCUMENT"), rules)
        assertNotNull(topicMatch)
        assertEquals("项目/三体", topicMatch!!.categoryPath)
    }

    @Test
    fun `llm merge never loosens strict reading modality gate and filters self blocking negatives`() = runBlocking {
        val nodes = listOf(node("阅读/小说", "小说、玄幻"), node("装修", "瓷砖、橱柜"))
        val llmJson = """
            {
              "rules": [
                {
                  "categoryPath": "阅读/小说",
                  "strongKeywords": ["武侠", "仙侠"],
                  "negativeKeywords": ["小说", "玄幻"],
                  "allowedExtensions": ["epub", "png"],
                  "allowedCategories": ["DOCUMENT", "ARCHIVE", "OTHER", "IMAGE"]
                },
                {
                  "categoryPath": "装修",
                  "strongKeywords": ["软装", "硬装"],
                  "negativeKeywords": ["瓷砖"],
                  "allowedExtensions": [],
                  "allowedCategories": ["DOCUMENT", "IMAGE"]
                }
              ]
            }
        """.trimIndent()
        val fake = FakeGateway(
            AiResult.Success(
                content = llmJson,
                toolCalls = emptyList(),
                model = "test",
                inputTokens = 10,
                outputTokens = 20,
                isEstimatedUsage = false,
                costEstMicros = null,
                cacheHit = false,
                latencyMs = 10,
                auditId = "audit-1"
            )
        )
        val enhanced = PrecisionCategoryRuleEngine.enhanceRulesWithLlm(fake, nodes)
        val reading = enhanced.first { it.categoryPath == "阅读/小说" }
        val deco = enhanced.first { it.categoryPath == "装修" }

        assertTrue("IMAGE" !in reading.allowedCategories)
        assertTrue("png" !in reading.allowedExtensions)
        assertTrue("武侠" in reading.strongKeywords)
        assertTrue("小说" !in reading.negativeKeywords)
        assertTrue("玄幻" !in reading.negativeKeywords)
        assertTrue("软装" in deco.strongKeywords)
        assertTrue("瓷砖" !in deco.negativeKeywords)

        // 扩词后仙侠关键词命中阅读分类，但截图依然进不来
        val rules = enhanced
        assertNotNull(PrecisionCategoryRuleEngine.matchFile(row("仙侠世界.epub", "epub", "DOCUMENT"), rules))
        assertNull(PrecisionCategoryRuleEngine.matchFile(row("Screenshot_仙侠.png", "png", "IMAGE"), rules))
    }

    @Test
    fun `llm failure or preview requirement falls back seamlessly to deterministic rules`() = runBlocking {
        val nodes = listOf(node("阅读/小说", "小说、电子书"))
        val base = nodes.map { PrecisionCategoryRuleEngine.compileDeterministicRule(it) }
        val failed = FakeGateway(
            AiResult.Failed(
                errorCode = "NETWORK", httpStatus = null, retryable = true, retryAfterMs = null,
                userMessage = "offline", auditId = ""
            )
        )
        assertEquals(base, PrecisionCategoryRuleEngine.enhanceRulesWithLlm(failed, nodes))

        val preview = FakeGateway(
            AiResult.PreviewRequired(
                previewToken = "tok", targetHost = "host", providerName = "p", model = "m",
                redactedMessages = emptyList(), estimatedTokens = 1, estimatedCostMicros = null,
                desensitizeCounts = emptyMap(), expiresAtMs = 1L
            )
        )
        assertEquals(base, PrecisionCategoryRuleEngine.enhanceRulesWithLlm(preview, nodes))
    }
}
