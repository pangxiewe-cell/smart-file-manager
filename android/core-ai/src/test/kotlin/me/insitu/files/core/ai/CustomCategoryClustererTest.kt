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

class CustomCategoryClustererTest {

    private lateinit var server: MockWebServer
    private val testKey = "test-placeholder-clusterer-key"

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
            paused = false,
            confirmedOutboundCount = 0
        )
        return AiGatewayImpl(
            privacyFirewall = PrivacyFirewall(),
            textDesensitizer = TextDesensitizer(),
            budgetLedger = BudgetLedger(),
            stateStore = InMemoryAiStateStore(cfg),
            config = cfg,
            keyProvider = { testKey }
        )
    }

    private fun okChatCompletion(content: String): String = """
        {"id":"chatcmpl-1","model":"test-model","choices":[{"index":0,"message":{"role":"assistant","content":${JsonPrimitive(content)}},"finish_reason":"stop"}],"usage":{"prompt_tokens":120,"completion_tokens":80,"total_tokens":200}}
    """.trimIndent()

    @Test
    fun `online proposal normalizes paths strips hallucinated ids and never sends sensitive files`() = runBlocking {
        val modelJson = """
            ```json
            {
              "categories": [
                {"categoryPath": "#学习//毕设/", "memoryHint": "毕业设计相关资料"},
                {"categoryPath": "///", "memoryHint": "空路径应丢弃"},
                {"categoryPath": "按性质归类/文档", "memoryHint": "禁用的基础类型分类应丢弃"}
              ],
              "assignments": [
                {"fileId": "f1", "categoryPath": "学习/毕设", "memoryNote": "开题报告", "reason": "毕设核心文档", "confidence": 0.92},
                {"fileId": "f1", "categoryPath": "生活/票据", "memoryNote": "", "reason": "低置信重复分配", "confidence": 0.40},
                {"fileId": "f1", "categoryPath": "图片", "memoryNote": "", "reason": "禁用基础类型应丢弃", "confidence": 0.99},
                {"fileId": "ghost-999", "categoryPath": "学习/毕设", "memoryNote": "", "reason": "编造的ID", "confidence": 0.99},
                {"fileId": "f-secret", "categoryPath": "私密分类", "memoryNote": "", "reason": "幻觉引用敏感文件", "confidence": 0.99}
              ],
              "relations": [
                {"srcFileId": "f1", "dstFileId": "f2", "reason": "毕设与报销同批参考"},
                {"srcFileId": "f1", "dstFileId": "ghost-999", "reason": "幻觉关联"}
              ]
            }
            ```
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(okChatCompletion(modelJson))
        )

        val secretToken = "SECRET_MARKER_ZQXWV_2026"
        val secretName = "绝密私人账本Alpha.txt"
        val files = listOf(
            ClusterFileSummary(
                fileId = "f1",
                displayName = "毕业设计开题报告.docx",
                extension = "docx",
                baseCategory = "DOCUMENT",
                sourceTag = "BaiduNetdisk",
                parentDirName = "毕设资料",
                snippet = "开题报告与文献综述"
            ),
            ClusterFileSummary(
                fileId = "f2",
                displayName = "差旅报销明细.xlsx",
                extension = "xlsx",
                baseCategory = "DOCUMENT",
                sourceTag = "WeChat",
                parentDirName = "票据"
            ),
            ClusterFileSummary(
                fileId = "f-secret",
                displayName = secretName,
                extension = "txt",
                baseCategory = "DOCUMENT",
                sourceTag = "Local",
                parentDirName = "私密目录",
                snippet = secretToken,
                sensitiveFlag = true
            )
        )

        val clusterer = CustomCategoryClusterer(gateway())
        val result = clusterer.proposeClusters(
            userIntent = "把毕设和票据整理成多级分类",
            existingCategories = emptyList(),
            files = files
        )

        assertTrue(result.fromOnlineModel, "expected online model result, got $result")
        assertEquals(listOf("学习/毕设"), result.categories.map { it.categoryPath })
        assertEquals("毕业设计相关资料", result.categories.first().memoryHint)
        assertEquals(listOf("f1"), result.assignments.map { it.fileId })
        assertEquals("学习/毕设", result.assignments.first().categoryPath)
        assertTrue(result.categories.none { isForbiddenBaseOrSourceCategory(it.categoryPath) })
        assertTrue(result.assignments.none { isForbiddenBaseOrSourceCategory(it.categoryPath) })
        assertEquals(result.assignments.size, result.assignments.map { it.fileId }.distinct().size)
        assertEquals(1, result.relations.size)
        assertEquals("f1", result.relations.first().srcFileId)
        assertEquals("f2", result.relations.first().dstFileId)

        assertEquals(1, server.requestCount)
        val httpBody = server.takeRequest().body.readUtf8()
        assertTrue(httpBody.contains("毕业设计开题报告.docx"))
        assertFalse(httpBody.contains("f-secret"), "sensitive fileId leaked into HTTP body")
        assertFalse(httpBody.contains(secretName), "sensitive displayName leaked into HTTP body")
        assertFalse(httpBody.contains(secretToken), "sensitive snippet leaked into HTTP body")
        assertFalse(httpBody.contains("私密目录"), "sensitive parentDirName leaked into HTTP body")
    }

    @Test
    fun `offline fallback clusters only real topic files with zero forbidden buckets and zero duplicate ids`() {
        val files = listOf(
            ClusterFileSummary("a1", "毕业论文v1.docx", "docx", "DOCUMENT", "BaiduNetdisk", "毕设论文"),
            ClusterFileSummary("a2", "毕业论文v2.docx", "docx", "DOCUMENT", "BaiduNetdisk", "毕设论文"),
            ClusterFileSummary("b1", "酒店住宿发票_01.pdf", "pdf", "DOCUMENT", "WeChat", "Download"),
            ClusterFileSummary("c1", "微信聊天记录导出.zip", "zip", "ARCHIVE", "WeChat", "Download"),
            ClusterFileSummary("c2", "IMG_20261220.jpg", "jpg", "IMAGE", "Local", "Camera")
        )
        val clusterer = CustomCategoryClusterer(gateway())
        val result = clusterer.proposeOfflineFallback(
            existingCategories = emptyList(),
            files = files
        )

        assertFalse(result.fromOnlineModel)
        assertTrue(result.categories.isNotEmpty())
        assertTrue(result.assignments.isNotEmpty())
        assertEquals(0, server.requestCount)

        val categoryPaths = result.categories.map { it.categoryPath }.toSet()
        assertTrue(categoryPaths.contains("学习资料/课程与论文"))
        assertTrue(categoryPaths.contains("办公票据/发票报销"))
        assertFalse(categoryPaths.contains("按性质归类/文档"))
        assertFalse(categoryPaths.contains("来源聚类/微信文档"))
        assertFalse(categoryPaths.contains("下载资料/综合下载"))

        for (category in result.categories) {
            assertEquals(CustomCategoryNode.normalizePath(category.categoryPath), category.categoryPath)
            assertTrue(category.categoryPath.isNotBlank())
            assertFalse(
                isForbiddenBaseOrSourceCategory(category.categoryPath),
                "forbidden base/source bucket: ${category.categoryPath}"
            )
        }
        assertEquals(
            setOf("a1", "a2", "b1"),
            result.assignments.map { it.fileId }.toSet(),
            "generic photos and source-only files must stay unassigned"
        )
        assertEquals(
            result.assignments.size,
            result.assignments.map { it.fileId }.distinct().size,
            "one fileId must not be assigned more than once"
        )
        for (assignment in result.assignments) {
            assertEquals(CustomCategoryNode.normalizePath(assignment.categoryPath), assignment.categoryPath)
            assertTrue(assignment.categoryPath in categoryPaths)
            assertFalse(isForbiddenBaseOrSourceCategory(assignment.categoryPath))
            assertTrue(files.any { it.fileId == assignment.fileId })
        }
    }
}
