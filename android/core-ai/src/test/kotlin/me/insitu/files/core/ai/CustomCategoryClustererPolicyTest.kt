package me.insitu.files.core.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.insitu.files.core.domain.custom.CustomCategoryNode
import me.insitu.files.core.domain.model.AiRole
import me.insitu.files.core.domain.privacy.PrivacyFirewall
import me.insitu.files.core.domain.privacy.TextDesensitizer
import me.insitu.files.core.domain.budget.BudgetLedger
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class CustomCategoryClustererPolicyTest {

    private lateinit var server: MockWebServer

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    private fun gateway(): AiGatewayImpl {
        val provider = AiProviderConfig(
            id = "test-provider",
            displayName = "Test Provider",
            baseUrl = server.url("/v1").toString().trimEnd('/'),
            model = "test-model",
            purposeRole = AiRole.CHAT,
            isLocalPrivate = false,
            timeoutSeconds = 5
        )
        val cfg = AiRuntimeConfig(
            activeProvider = provider,
            providers = listOf(provider),
            previewMode = OutboundPreviewMode.OFF,
            paused = false
        )
        return AiGatewayImpl(
            privacyFirewall = PrivacyFirewall(),
            textDesensitizer = TextDesensitizer(),
            budgetLedger = BudgetLedger(),
            stateStore = InMemoryAiStateStore(cfg),
            config = cfg,
            keyProvider = { "test-placeholder-key" }
        )
    }

    @Test
    fun `runtime config exposes policy defaults`() {
        val cfg = AiRuntimeConfig()
        assertEquals(DirectoryCategoryPolicy.THEME_ONLY, cfg.directoryCategoryPolicy)
        assertEquals(AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS, cfg.assistantAuthorityTier)
        assertEquals(AssistantWorkMode.WORK, cfg.assistantWorkMode)
        assertFalse(cfg.skipOutboundPreview)
    }

    @Test
    fun `offline fallback matches existing user categories first with high confidence`() {
        val existing = listOf(
            CustomCategoryNode.fromRawPath(
                "财务/票据报销",
                memoryHint = "发票 报销单 电子票据",
                fileCount = 5
            )!!
        )
        val files = listOf(
            ClusterFileSummary("f-match", "电子票据报销凭证_12月.pdf", "pdf", "DOCUMENT", "OTHER", "Download"),
            ClusterFileSummary("f-other", "猫咪日常随拍.jpg", "jpg", "IMAGE", "OTHER", "Camera")
        )
        val result = CustomCategoryClusterer(gateway()).proposeOfflineFallback(existing, files)

        assertEquals(1, result.assignments.size)
        val assignment = result.assignments.single()
        assertEquals("f-match", assignment.fileId)
        assertEquals("财务/票据报销", assignment.categoryPath)
        assertEquals(0.86, assignment.confidence, 0.0001)
        assertEquals("匹配您的自定义分类「票据报销」", assignment.reason)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `user preferences steer files into existing category`() {
        val existing = listOf(CustomCategoryNode.fromRawPath("图片/旅行精选")!!)
        val files = listOf(
            ClusterFileSummary("p1", "风景照片_云南.jpg", "jpg", "IMAGE", "OTHER", "DCIM")
        )
        val clusterer = CustomCategoryClusterer(gateway())
        assertTrue(clusterer.proposeOfflineFallback(existing, files).assignments.isEmpty())

        val withPref = clusterer.proposeOfflineFallback(
            existingCategories = existing,
            files = files,
            policy = DirectoryCategoryPolicy.THEME_ONLY,
            userPreferences = listOf("把风景照片优先归到 图片/旅行精选")
        )
        assertEquals("图片/旅行精选", withPref.assignments.single().categoryPath)
        assertEquals(0.86, withPref.assignments.single().confidence, 0.0001)
    }

    @Test
    fun `THEME_ONLY never leaks app dirs while ALLOW_ALL_SOURCES buckets by source`() {
        val appDirs = listOf("alipay", "bili", "taobao", "qq", "wechat")
        val files = appDirs.mapIndexed { idx, dir ->
            ClusterFileSummary("f$idx", "IMG_2026120${idx + 1}.jpg", "jpg", "IMAGE", "OTHER", dir)
        }
        val clusterer = CustomCategoryClusterer(gateway())

        val themeOnly = clusterer.proposeOfflineFallback(emptyList(), files)
        assertTrue(themeOnly.categories.isEmpty(), "unexpected THEME_ONLY categories: ${themeOnly.categories}")
        assertTrue(themeOnly.assignments.isEmpty(), "unexpected THEME_ONLY assignments: ${themeOnly.assignments}")
        assertTrue(themeOnly.categories.none { it.categoryPath.contains("专题目录") })

        assertTrue(isForbiddenBaseOrSourceCategory("专题目录/alipay"))
        assertTrue(isForbiddenBaseOrSourceCategory("专题目录/bili"))
        assertFalse(
            isForbiddenBaseOrSourceCategory(
                "专题目录/alipay",
                DirectoryCategoryPolicy.THEME_ONLY,
                userCreatedPaths = setOf("专题目录/alipay")
            )
        )
        assertTrue(
            isForbiddenBaseOrSourceCategory("专题目录/alipay", DirectoryCategoryPolicy.ALLOW_ALL_SOURCES).not()
        )
        assertTrue(isForbiddenBaseOrSourceCategory("", DirectoryCategoryPolicy.ALLOW_ALL_SOURCES))
        assertFalse(
            isForbiddenBaseOrSourceCategory(
                "图片/宝宝成长",
                DirectoryCategoryPolicy.THEME_ONLY,
                userCreatedPaths = setOf("图片/宝宝成长")
            )
        )

        val allowSources = clusterer.proposeOfflineFallback(
            existingCategories = emptyList(),
            files = files,
            policy = DirectoryCategoryPolicy.ALLOW_ALL_SOURCES
        )
        val paths = allowSources.categories.map { it.categoryPath }.toSet()
        for (dir in appDirs) {
            assertTrue("来源目录/$dir" in paths, "missing 来源目录/$dir in $paths")
        }
        assertEquals(files.size, allowSources.assignments.size)
        assertEquals(files.size, allowSources.assignments.map { it.fileId }.distinct().size)
    }

    @Test
    fun `parseProposalFromText never drops explicit user categories and passes rich prompt context`() = runBlocking {
        val modelJson = """
            {
              "categories": [
                {"categoryPath": "图片/旅行精选", "memoryHint": "用户自建精选"},
                {"categoryPath": "来源目录/alipay", "memoryHint": "模型尝试来源桶"}
              ],
              "assignments": [
                {"fileId": "f1", "categoryPath": "图片/旅行精选", "reason": "复用用户分类", "confidence": 0.95}
              ]
            }
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {"id":"c1","model":"test-model","choices":[{"index":0,"message":{"role":"assistant","content":${JsonPrimitive(modelJson)}},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":10,"total_tokens":20}}
                    """.trimIndent()
                )
        )

        val userPath = "图片/旅行精选"
        val existing = listOf(CustomCategoryNode.fromRawPath(userPath, memoryHint = "亲子旅行回忆", fileCount = 4)!!)
        val file = ClusterFileSummary(
            fileId = "f1",
            displayName = "雪山.jpg",
            extension = "jpg",
            baseCategory = "IMAGE",
            sourceTag = "Local",
            parentDirName = "Camera",
            richMetadata = "拍摄地点=云南玉龙雪山; 镜头=35mm"
        )
        val userPaths = setOf(userPath)
        val clusterer = CustomCategoryClusterer(gateway())

        val dropped = clusterer.parseProposalFromText(modelJson, listOf(file))
        assertTrue(dropped.categories.none { it.categoryPath == userPath })

        val result = clusterer.proposeClusters(
            userIntent = "归入已有分类",
            existingCategories = existing,
            files = listOf(file),
            policy = DirectoryCategoryPolicy.THEME_ONLY,
            userPreferences = listOf("雪山照片优先归入 $userPath")
        )
        assertTrue(result.fromOnlineModel, "expected online result, got $result")
        assertTrue(result.categories.any { it.categoryPath == userPath })
        assertTrue(result.assignments.any { it.categoryPath == userPath })
        assertFalse(result.categories.any { it.categoryPath == "来源目录/alipay" })
        assertTrue(userPaths.isNotEmpty())

        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("亲子旅行回忆"), "memoryHint missing in prompt body")
        assertTrue(body.contains("已有 4 项"), "fileCount hint missing in prompt body")
        assertTrue(body.contains("云南玉龙雪山"), "richMetadata missing in prompt body")
        assertTrue(body.contains("用户已建自定义分类绝对优先"), "rule #1 missing in prompt body")
        assertTrue(body.contains("雪山照片优先归入"), "userPreferences missing in prompt body")
    }

    @Test
    fun `parseProposalFromText strips think tags and markdown fences with trailing commas`() {
        val raw = """
            <think>用户想把文件归类，我需要先分析…… {"fileId": "fake"} </think>
            ```json
            {
              "categories": [
                {"categoryPath": "学习/毕设", "memoryHint": "毕业论文资料",},
              ],
              "assignments": [
                {"fileId": "f1", "categoryPath": "学习/毕设", "reason": "论文题目命中", "confidence": 0.9,},
              ],
            }
            ```
        """.trimIndent()
        val files = listOf(
            ClusterFileSummary("f1", "毕设开题报告.pdf", "pdf", "DOCUMENT", "OTHER", "Download"),
            ClusterFileSummary("fake", "其他.pdf", "pdf", "DOCUMENT", "OTHER", "Download")
        )
        val result = CustomCategoryClusterer(gateway()).parseProposalFromText(
            rawText = raw,
            candidates = files,
            policy = DirectoryCategoryPolicy.THEME_ONLY
        )
        assertEquals(1, result.assignments.size)
        assertEquals("f1", result.assignments.single().fileId)
        assertEquals("学习/毕设", result.assignments.single().categoryPath)
        assertEquals(0.9, result.assignments.single().confidence, 0.0001)
        assertTrue(result.categories.any { it.categoryPath == "学习/毕设" })
        assertEquals(null, result.errorMessage)
    }

    @Test
    fun `parseProposalFromText salvages completed objects from truncated JSON`() {
        val truncated = """
            ```json
            {"categories": [{"categoryPath": "学习/毕设", "memoryHint": "毕业设计"}, {"categoryPath": "生活/票据", "memoryHint": "发票"}],
             "assignments": [
               {"fileId": "f1", "categoryPath": "学习/毕设", "reason": "毕设文档", "confidence": 0.92},
               {"file_id": "f2", "category_path": "生活/票据", "reason": "发票", "confidence": 0.81},
               {"fileId": "f3", "categoryPath": "学习/毕设", "reason": "未写完的理
        """.trimIndent()
        val files = listOf(
            ClusterFileSummary("f1", "thesis_draft.docx", "docx", "DOCUMENT", "OTHER", "Download"),
            ClusterFileSummary("f2", "invoice_12.pdf", "pdf", "DOCUMENT", "OTHER", "Download"),
            ClusterFileSummary("f3", "notes.txt", "txt", "DOCUMENT", "OTHER", "Download")
        )
        val result = CustomCategoryClusterer(gateway()).parseProposalFromText(
            rawText = truncated,
            candidates = files,
            policy = DirectoryCategoryPolicy.THEME_ONLY
        )
        assertEquals(setOf("f1", "f2"), result.assignments.map { it.fileId }.toSet())
        assertEquals(2, result.assignments.size)
        assertEquals("生活/票据", result.assignments.first { it.fileId == "f2" }.categoryPath)
        assertTrue(result.categories.any { it.categoryPath == "学习/毕设" })
        assertTrue(result.categories.any { it.categoryPath == "生活/票据" })
    }
}
