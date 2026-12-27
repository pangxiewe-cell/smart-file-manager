package me.insitu.files.core.ai

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.insitu.files.core.domain.ai.AiGateway
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiRequest
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.domain.ai.RequestOrigin
import me.insitu.files.core.domain.custom.CustomCategoryNode
import me.insitu.files.core.domain.model.AiRole
import java.util.UUID

data class UserCategoryRule(
    val categoryPath: String,
    val displayName: String,
    val memoryHint: String,
    val allowedCategories: Set<String>,
    val allowedExtensions: Set<String>,
    val strongKeywords: Set<String>,
    val pathKeywords: Set<String>,
    val negativeKeywords: Set<String>,
    val minScore: Double = 2.5
)

data class IndexCandidateRow(
    val fileId: String,
    val displayName: String,
    val physicalPath: String,
    val extension: String,
    val primaryCategory: String,
    val snippet: String = ""
)

data class PrecisionMatch(
    val fileId: String,
    val categoryPath: String,
    val score: Double,
    val reason: String
)

data class LlmRuleBoostResult(
    val rules: List<UserCategoryRule>,
    val calledOnlineModel: Boolean,
    val modelName: String? = null,
    val errorReason: String? = null
) : List<UserCategoryRule> by rules

data class LlmSemanticBatchResult(
    val matches: List<PrecisionMatch>,
    val calledOnlineModel: Boolean,
    val modelName: String? = null,
    val errorReason: String? = null
)

/**
 * 高精准用户自定义分类规则引擎（纯本地确定性规则 + 可选 1 次在线 LLM 规则扩词）。
 *
 * 核心原则：
 * 1. 模态门禁优先：阅读/文档等规则在文件模态层直接硬隔离图片、视频、音频、安装包与模组资源，杜绝跨模态污染；
 * 2. 强相关才命中：默认 minScore = 2.5（通用主题 2.6），单个同义词或摘要弱命中不足以跨线；
 * 3. 绝不自造分类：规则仅来源于用户已有自定义文件夹的 categoryPath / displayName / memoryHint。
 */
object PrecisionCategoryRuleEngine {

    private const val CAT_DOCUMENT = "DOCUMENT"
    private const val CAT_ARCHIVE = "ARCHIVE"
    private const val CAT_OTHER = "OTHER"
    private const val CAT_IMAGE = "IMAGE"
    private const val CAT_VIDEO = "VIDEO"
    private const val CAT_AUDIO = "AUDIO"
    private const val CAT_APK = "APK"
    private const val CAT_MOD_RESOURCE = "MOD_RESOURCE"

    private val ALL_NON_MOD_CATEGORIES = setOf(
        CAT_DOCUMENT, CAT_ARCHIVE, CAT_OTHER, CAT_IMAGE, CAT_VIDEO, CAT_AUDIO, CAT_APK
    )

    private val READING_EXTENSIONS = setOf(
        "txt", "epub", "mobi", "azw3", "pdf", "fb2", "chm", "doc", "docx", "md", "rtf",
        "cbr", "cbz", "umd", "zip", "rar", "7z"
    )
    private val HIGH_SIGNAL_READING_EXTS = setOf("epub", "mobi", "azw3", "fb2", "chm", "umd")

    private val READING_NEGATIVE_KEYWORDS = setOf(
        "screenshot", "screenrecord", "img_", "dcim", "camera", "mmexport", "wx_camera",
        "crash", "logcat", "debug", "截图", "截屏"
    )

    private val DOCUMENT_EXTENSIONS = setOf(
        "pdf", "doc", "docx", "txt", "md", "rtf", "xls", "xlsx", "ppt", "pptx", "csv",
        "ofd", "wps", "et", "dps", "epub", "chm", "zip", "rar", "7z", "jpg", "jpeg", "png", "webp"
    )
    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "svg")
    private val AUDIO_EXTENSIONS = setOf("mp3", "flac", "wav", "aac", "m4a", "ogg", "opus", "wma", "amr")
    private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "avi", "mov", "webm", "flv", "wmv", "m4v", "3gp", "ts")
    private val APK_EXTENSIONS = setOf("apk", "xapk", "apks", "apkm", "obb", "zip", "rar", "7z")

    private val NON_DOC_MEDIA_EXTS = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "svg",
        "mp4", "mkv", "avi", "mov", "webm", "flv", "wmv", "mp3", "flac", "wav", "aac", "ogg", "apk"
    )

    private val SCREENSHOT_STRONG_KEYWORDS = setOf(
        "screenshot", "screen", "截屏", "截图", "screenshots", "capture"
    )

    private val READING_TRIGGERS = listOf(
        "阅读", "小说", "电子书", "书籍", "网文", "名著", "书库", "book", "novel", "ebook", "read"
    )
    private val DOCUMENT_TRIGGERS = listOf(
        "论文", "学习", "课件", "作业", "笔记", "文档", "合同", "方案", "报告", "发票", "报销",
        "票据", "简历", "资料", "教材", "考研", "复习"
    )
    private val SCREENSHOT_TRIGGERS = listOf("截图", "截屏", "screenshot")
    private val PHOTO_TRIGGERS = listOf("照片", "相册", "壁纸", "摄影", "自拍", "表情", "图片", "photo", "wallpaper", "sticker")
    private val AUDIO_TRIGGERS = listOf("音乐", "歌曲", "录音", "播客", "音频", "语音", "music", "podcast", "audio")
    private val VIDEO_TRIGGERS = listOf("视频", "电影", "剧集", "番剧", "录屏", "短片", "video", "movie")
    private val APK_TRIGGERS = listOf("安装包", "应用", "软件", "游戏", "模组", "apk")

    /** 非叶子父目录中的泛化模态词不单独作为 +2.6 目录强词，避免「阅读笔记」误入「阅读/小说」。 */
    private val GENERIC_PARENT_STOP_TERMS = setOf(
        "阅读", "书籍", "电子书", "文档", "资料", "文件", "图片", "照片", "相册", "截图", "截屏",
        "视频", "电影", "音乐", "音频", "录音", "安装包", "应用", "软件", "模组", "学习", "分类",
        "文件夹", "其他", "收藏", "我的", "个人", "book", "books", "ebook", "read", "reading",
        "doc", "docs", "document", "documents", "image", "images", "photo", "photos", "picture",
        "video", "videos", "audio", "music", "file", "files", "folder", "data", "misc", "new"
    )

    private val TERM_SPLIT_REGEX = Regex(
        "[\\s/\\\\、，,；;。．.:：\\-—_()（）\\[\\]【】{}「」『』《》<>\"'“”‘’!！?？|·#@*+=~]+"
    )
    private val THINK_BLOCK_REGEX = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
    private val LENIENT_JSON = Json { ignoreUnknownKeys = true; isLenient = true }

    // ------------------------------------------------------------------
    // 1. 确定性规则编译
    // ------------------------------------------------------------------

    fun compileDeterministicRule(
        node: CustomCategoryNode,
        userPrefs: List<String> = emptyList()
    ): UserCategoryRule {
        val path = CustomCategoryNode.normalizePath(node.categoryPath)
        val segments = path.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        val leaf = segments.lastOrNull().orEmpty().ifBlank { node.displayName.trim() }
        val displayName = node.displayName.trim().ifBlank { leaf }
        val memoryHint = node.memoryHint.trim()
        val hintLower = memoryHint.lowercase()
        val combinedLower = "$path $leaf $displayName $memoryHint".lowercase()

        val hintTerms = splitTerms(memoryHint)
        val leafTerm = leaf.lowercase().takeIf { it.length >= 2 }
        val prefTerms = userPrefs.asSequence()
            .filter { pref ->
                pref.contains(path, ignoreCase = true) ||
                    (leaf.length >= 2 && pref.contains(leaf, ignoreCase = true)) ||
                    pref.contains("-> $path", ignoreCase = true)
            }
            .flatMap { splitTerms(it).asSequence() }
            .filter { it !in GENERIC_PARENT_STOP_TERMS && it !in setOf("memoryhint", "categorypath") }
            .distinct()
            .take(12)
            .toList()

        val segmentTermsLower = segments.map { it.lowercase() }.filter { it.length >= 2 }
        val baseKeywords = (hintTerms + listOfNotNull(leafTerm) + prefTerms).toMutableSet()

        return when {
            containsAny(combinedLower, SCREENSHOT_TRIGGERS) -> UserCategoryRule(
                categoryPath = path,
                displayName = displayName,
                memoryHint = memoryHint,
                allowedCategories = setOf(CAT_IMAGE),
                allowedExtensions = IMAGE_EXTENSIONS,
                strongKeywords = (baseKeywords + SCREENSHOT_STRONG_KEYWORDS).toSet(),
                pathKeywords = segmentTermsLower.toSet(),
                negativeKeywords = emptySet(),
                minScore = 2.5
            )

            containsAny(combinedLower, READING_TRIGGERS) -> {
                val allowImagesInHint = listOf("截图", "图片", "照片", "漫画图").any { hintLower.contains(it) }
                val categories = buildSet {
                    add(CAT_DOCUMENT)
                    add(CAT_ARCHIVE)
                    add(CAT_OTHER)
                    if (allowImagesInHint) add(CAT_IMAGE)
                }
                val negatives = buildSet {
                    addAll(READING_NEGATIVE_KEYWORDS)
                    if (allowImagesInHint) {
                        remove("img_")
                        remove("dcim")
                        remove("camera")
                        remove("screenshot")
                        remove("截图")
                        remove("截屏")
                    }
                }.filterNot { it in hintLower }.toSet()
                UserCategoryRule(
                    categoryPath = path,
                    displayName = displayName,
                    memoryHint = memoryHint,
                    allowedCategories = categories,
                    allowedExtensions = READING_EXTENSIONS,
                    strongKeywords = baseKeywords.toSet(),
                    pathKeywords = segmentTermsLower.toSet(),
                    negativeKeywords = negatives,
                    minScore = 2.5
                )
            }

            containsAny(combinedLower, DOCUMENT_TRIGGERS) -> {
                val invoiceOrTicket = listOf("发票", "票据", "证照", "报销").any { combinedLower.contains(it) }
                val allowImages = invoiceOrTicket || listOf("截图", "图片", "拍照", "扫描").any { hintLower.contains(it) }
                val categories = buildSet {
                    add(CAT_DOCUMENT)
                    add(CAT_ARCHIVE)
                    if (allowImages) add(CAT_IMAGE)
                }
                val negatives = buildSet {
                    add("screenrecord")
                    if (!allowImages) {
                        add("screenshot")
                        add("截屏")
                    }
                }.filterNot { it in hintLower }.toSet()
                UserCategoryRule(
                    categoryPath = path,
                    displayName = displayName,
                    memoryHint = memoryHint,
                    allowedCategories = categories,
                    allowedExtensions = DOCUMENT_EXTENSIONS,
                    strongKeywords = baseKeywords.toSet(),
                    pathKeywords = segmentTermsLower.toSet(),
                    negativeKeywords = negatives,
                    minScore = 2.5
                )
            }

            containsAny(combinedLower, PHOTO_TRIGGERS) -> {
                val allowScreenshots = hintLower.contains("截图") || hintLower.contains("截屏") ||
                    hintLower.contains("screenshot")
                UserCategoryRule(
                    categoryPath = path,
                    displayName = displayName,
                    memoryHint = memoryHint,
                    allowedCategories = setOf(CAT_IMAGE),
                    allowedExtensions = IMAGE_EXTENSIONS,
                    strongKeywords = baseKeywords.toSet(),
                    pathKeywords = segmentTermsLower.toSet(),
                    negativeKeywords = if (allowScreenshots) emptySet() else setOf("screenshot", "截图", "截屏"),
                    minScore = 2.5
                )
            }

            containsAny(combinedLower, AUDIO_TRIGGERS) -> UserCategoryRule(
                categoryPath = path,
                displayName = displayName,
                memoryHint = memoryHint,
                allowedCategories = setOf(CAT_AUDIO),
                allowedExtensions = AUDIO_EXTENSIONS,
                strongKeywords = baseKeywords.toSet(),
                pathKeywords = segmentTermsLower.toSet(),
                negativeKeywords = emptySet(),
                minScore = 2.5
            )

            containsAny(combinedLower, VIDEO_TRIGGERS) -> UserCategoryRule(
                categoryPath = path,
                displayName = displayName,
                memoryHint = memoryHint,
                allowedCategories = setOf(CAT_VIDEO),
                allowedExtensions = VIDEO_EXTENSIONS,
                strongKeywords = baseKeywords.toSet(),
                pathKeywords = segmentTermsLower.toSet(),
                negativeKeywords = emptySet(),
                minScore = 2.5
            )

            containsAny(combinedLower, APK_TRIGGERS) || containsStandaloneWord(combinedLower, "mod") -> UserCategoryRule(
                categoryPath = path,
                displayName = displayName,
                memoryHint = memoryHint,
                allowedCategories = setOf(CAT_APK, CAT_MOD_RESOURCE, CAT_ARCHIVE),
                allowedExtensions = APK_EXTENSIONS,
                strongKeywords = baseKeywords.toSet(),
                pathKeywords = segmentTermsLower.toSet(),
                negativeKeywords = emptySet(),
                minScore = 2.5
            )

            else -> UserCategoryRule(
                categoryPath = path,
                displayName = displayName,
                memoryHint = memoryHint,
                allowedCategories = ALL_NON_MOD_CATEGORIES,
                allowedExtensions = emptySet(),
                strongKeywords = (baseKeywords + segmentTermsLower).toSet(),
                pathKeywords = segmentTermsLower.toSet(),
                negativeKeywords = emptySet(),
                minScore = 2.6
            )
        }
    }

    // ------------------------------------------------------------------
    // 2. 可选 1-Call 在线 LLM 规则扩词（仅发送文件夹定义与偏好，绝不发送文件清单）
    // ------------------------------------------------------------------

    suspend fun enhanceRulesWithLlm(
        gateway: AiGateway,
        nodes: List<CustomCategoryNode>,
        userPrefs: List<String> = emptyList()
    ): LlmRuleBoostResult {
        val baseRules = nodes.map { compileDeterministicRule(it, userPrefs) }
        if (nodes.isEmpty()) return LlmRuleBoostResult(rules = baseRules, calledOnlineModel = false)

        val systemPrompt = """
            你是「原位 InSitu」的本地文件自定义分类关键词规划师。用户已建立自己的虚拟文件夹与记忆备注，你需要为每个文件夹补充强相关检索关键词。
            只返回严格 JSON（不要用 Markdown 代码块，不要输出任何解释或思考过程），结构如下：
            {"rules":[{"categoryPath":"原样路径","strongKeywords":["同义词或主题强词"],"negativeKeywords":["需排除的词"],"allowedExtensions":["扩展名不含点"],"allowedCategories":["DOCUMENT"]}]}
            硬性要求：
            1. categoryPath 必须与输入逐字一致，不得新增文件夹，不得遗漏输入文件夹。
            2. 每个文件夹 strongKeywords 给 4~12 个高置信中文/英文同义词、别名或典型主题词，宁缺毋滥，不要泛化词（如「文件」「其他」「下载」）。
            3. 严格尊重模态：阅读/小说/书籍类文件夹只面向电子书与文档（允许 txt/epub/mobi/pdf 等，绝不建议 IMAGE/VIDEO/AUDIO/APK）；截图/照片类只面向 IMAGE。
            4. negativeKeywords 只放明确的干扰词（如截图类负词 screenshot、日志类 logcat/debug），严禁把该文件夹自身关键词放进 negativeKeywords。
            5. allowedCategories 只能从 DOCUMENT, ARCHIVE, IMAGE, VIDEO, AUDIO, APK, OTHER 中选取，且不得超出该文件夹原本的模态范围。
        """.trimIndent()

        val userPrompt = buildString {
            appendLine("【用户自定义文件夹定义】")
            nodes.take(60).forEach { node ->
                appendLine("- categoryPath=${node.categoryPath} | 名称=${node.displayName} | memoryHint=${node.memoryHint.take(120)}")
            }
            if (userPrefs.isNotEmpty()) {
                appendLine("【用户补充偏好】")
                userPrefs.take(10).forEach { pref -> appendLine("- ${pref.take(90)}") }
            }
        }

        val request = AiRequest(
            requestId = "rule-boost-${UUID.randomUUID()}",
            role = AiRole.CHAT,
            messages = listOf(AiMessage("system", systemPrompt), AiMessage("user", userPrompt)),
            fileContexts = emptyList(),
            tools = emptyList(),
            maxOutputTokens = 1800,
            temperature = 0.1,
            origin = RequestOrigin.USER_MANUAL,
            purpose = "custom_category_rule_boost"
        )

        val result = try {
            executeOnline(gateway, request)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return LlmRuleBoostResult(
                rules = baseRules,
                calledOnlineModel = false,
                errorReason = exceptionReason(t)
            )
        }
        if (result !is AiResult.Success) {
            return LlmRuleBoostResult(
                rules = baseRules,
                calledOnlineModel = false,
                errorReason = failureReason(result)
            )
        }
        return LlmRuleBoostResult(
            rules = mergeLlmEnhancements(baseRules, result.content),
            calledOnlineModel = true,
            modelName = result.model.ifBlank { null }
        )
    }

    // ------------------------------------------------------------------
    // 2B. Stage 2 在线大模型语义文件归类（严格复用已有分类 + 模态/负词硬门禁复核）
    // ------------------------------------------------------------------

    suspend fun classifyAmbiguousBatchWithLlm(
        gateway: AiGateway,
        rules: List<UserCategoryRule>,
        candidates: List<IndexCandidateRow>
    ): LlmSemanticBatchResult {
        val batch = candidates.asSequence()
            .filter { row -> rules.any { rule -> isModalityEligible(row, rule) } }
            .distinctBy { it.fileId }
            .take(35)
            .toList()
        if (rules.isEmpty() || batch.isEmpty()) {
            return LlmSemanticBatchResult(matches = emptyList(), calledOnlineModel = false)
        }

        val systemPrompt = """
            你是「原位 InSitu」的文件语义分类器。请把候选文件归入用户已建立的虚拟文件夹。
            硬性规则：
            1. 只能使用给定文件夹列表中的 categoryPath 原样字符串，严禁创造或猜测任何新文件夹路径。
            2. 只有当文件名、父目录、扩展名与摘要内容对某个文件夹的名称及 memoryHint 达到至少 80% 强语义匹配时才归入；不确定或无关的文件一律跳过，宁可少归也绝不硬塞。
            3. 严格尊重文件夹模态（如小说/阅读只收电子书与文档，绝不收截图或照片）。
            4. 只输出严格紧凑 JSON，不要 Markdown 代码块或任何额外文字：{"assignments":[{"fileId":"...","categoryPath":"...","reason":"简短理由"}]}；若没有符合条件的文件则输出 {"assignments":[]}。
        """.trimIndent()

        val userPrompt = buildString {
            appendLine("【用户已有自定义文件夹】")
            rules.take(40).forEach { rule ->
                appendLine(
                    "- categoryPath=${rule.categoryPath} | 名称=${rule.displayName} | " +
                        "memoryHint=${rule.memoryHint.take(120)} | 允许扩展名=${rule.allowedExtensions.take(16).joinToString(",")}"
                )
            }
            appendLine("【候选文件】")
            batch.forEach { row ->
                val cleanName = row.displayName.replace('\n', ' ').replace('\r', ' ')
                val parentDir = row.physicalPath.replace('\\', '/').substringBeforeLast('/')
                    .replace('\n', ' ').replace('\r', ' ')
                val snippet = row.snippet.take(80).replace('\n', ' ').replace('\r', ' ')
                appendLine(
                    "- fileId=${row.fileId} | displayName=$cleanName | parentDir=$parentDir | " +
                        "extension=${row.extension} | snippet=$snippet"
                )
            }
        }

        val request = AiRequest(
            requestId = "semantic-batch-${UUID.randomUUID()}",
            role = AiRole.CHAT,
            messages = listOf(AiMessage("system", systemPrompt), AiMessage("user", userPrompt)),
            fileContexts = emptyList(),
            tools = emptyList(),
            maxOutputTokens = 2800,
            temperature = 0.1,
            timeoutMs = 120_000L,
            origin = RequestOrigin.USER_MANUAL,
            purpose = "custom_category_semantic_batch"
        )

        val result = try {
            executeOnline(gateway, request)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return LlmSemanticBatchResult(
                matches = emptyList(),
                calledOnlineModel = false,
                errorReason = exceptionReason(t)
            )
        }
        if (result !is AiResult.Success) {
            return LlmSemanticBatchResult(
                matches = emptyList(),
                calledOnlineModel = false,
                errorReason = failureReason(result)
            )
        }

        val rulesByPath = rules.associateBy { it.categoryPath }
        val candidatesById = batch.associateBy { it.fileId }
        val seenFileIds = HashSet<String>()
        val matches = ArrayList<PrecisionMatch>()
        val parsedAssignments = parseAssignmentObjects(result.content)
        for (entry in parsedAssignments) {
            val fileId = (entry["fileId"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val rawPath = (entry["categoryPath"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val reasonText = (entry["reason"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (fileId.isEmpty() || rawPath.isEmpty() || !seenFileIds.add(fileId)) continue
            val row = candidatesById[fileId] ?: continue
            val rule = rulesByPath[rawPath] ?: rulesByPath[CustomCategoryNode.normalizePath(rawPath)] ?: continue
            if (!isModalityEligible(row, rule)) continue
            matches.add(
                PrecisionMatch(
                    fileId = row.fileId,
                    categoryPath = rule.categoryPath,
                    score = 6.0,
                    reason = ("大模型语义：" + reasonText.ifBlank { "主题强相关" }).take(100)
                )
            )
        }
        val parseError = if (parsedAssignments.isEmpty() && !result.content.contains("\"assignments\"")) {
            "LLM_RESPONSE_PARSE_FAILED"
        } else {
            null
        }
        return LlmSemanticBatchResult(
            matches = matches,
            calledOnlineModel = true,
            modelName = result.model.ifBlank { null },
            errorReason = parseError
        )
    }

    private suspend fun executeOnline(gateway: AiGateway, request: AiRequest): AiResult =
        if (gateway is AiGatewayImpl) {
            gateway.executeUserInitiated(request, skipPreview = true)
        } else {
            gateway.execute(request)
        }

    private fun exceptionReason(t: Throwable): String =
        "${t.javaClass.simpleName}: ${t.message.orEmpty()}".take(160)

    private fun failureReason(result: AiResult): String = when (result) {
        is AiResult.Failed -> "${result.errorCode}: ${result.userMessage}".take(160)
        is AiResult.BlockedLocalOnly -> "PRIVACY_BLOCKED: ${result.reason}".take(160)
        is AiResult.BudgetBlocked -> "BUDGET_BLOCKED: ${result.scope}/${result.periodType}".take(160)
        is AiResult.PreviewRequired -> "PREVIEW_REQUIRED"
        is AiResult.Success -> "UNKNOWN"
    }

    internal fun mergeLlmEnhancements(
        baseRules: List<UserCategoryRule>,
        rawContent: String
    ): List<UserCategoryRule> {
        val root = parseJsonRoot(rawContent) ?: return baseRules
        val entries: List<JsonObject> = when (root) {
            is JsonArray -> root.mapNotNull { it as? JsonObject }
            is JsonObject -> {
                val arr = (root["rules"] as? JsonArray)
                    ?: (root["items"] as? JsonArray)
                    ?: (root["categories"] as? JsonArray)
                if (arr != null) {
                    arr.mapNotNull { it as? JsonObject }
                } else {
                    root.entries.mapNotNull { (key, value) ->
                        (value as? JsonObject)?.let { obj ->
                            if (obj["categoryPath"] != null) obj
                            else JsonObject(obj + ("categoryPath" to JsonPrimitive(key)))
                        }
                    }
                }
            }
            else -> emptyList()
        }
        if (entries.isEmpty()) return baseRules

        val byPath = baseRules.associateBy { it.categoryPath }
        val additionsByPath = HashMap<String, JsonObject>()
        for (entry in entries) {
            val rawPath = (entry["categoryPath"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val normalized = CustomCategoryNode.normalizePath(rawPath)
            val matched = byPath[normalized]
                ?: byPath.values.firstOrNull {
                    rawPath.isNotEmpty() && (it.displayName == rawPath || rawPath.endsWith("/${it.displayName}"))
                }
            if (matched != null) additionsByPath[matched.categoryPath] = entry
        }
        if (additionsByPath.isEmpty()) return baseRules

        val validCategories = setOf(CAT_DOCUMENT, CAT_ARCHIVE, CAT_IMAGE, CAT_VIDEO, CAT_AUDIO, CAT_APK, CAT_OTHER, CAT_MOD_RESOURCE)
        return baseRules.map { base ->
            val llm = additionsByPath[base.categoryPath] ?: return@map base
            val isReadingRule = isReadingRule(base)
            val isStrictModality = base.allowedCategories != ALL_NON_MOD_CATEGORIES

            // 模态门禁绝不放宽：仅允许交集收窄，绝不引入基线未允许的模态。
            val llmCategories = readStringSet(llm["allowedCategories"]).map { it.uppercase() }.toSet()
            val mergedCategories = if (llmCategories.isEmpty()) {
                base.allowedCategories
            } else {
                (llmCategories intersect base.allowedCategories).ifEmpty { base.allowedCategories }
            }.let { cats ->
                if (isStrictModality) base.allowedCategories else cats
            }

            val llmExts = readStringSet(llm["allowedExtensions"])
                .map { it.lowercase().trim().trimStart('.') }
                .filter { it.length in 1..8 && it.all { ch -> ch.isLetterOrDigit() } }
                .filterNot { ext -> CAT_IMAGE !in base.allowedCategories && ext in NON_DOC_MEDIA_EXTS }
            val mergedExts = if (isReadingRule) {
                base.allowedExtensions
            } else {
                (base.allowedExtensions + llmExts).toSet()
            }

            val strongGuard = (splitTerms(base.memoryHint) + listOf(base.categoryPath.substringAfterLast('/').lowercase()))
                .toSet()
            val ownTerms = (base.strongKeywords + base.pathKeywords + strongGuard).map { it.lowercase() }.toSet()
            val cleanLlmStrong = readStringSet(llm["strongKeywords"])
                .map { it.lowercase().trim() }
                .filter { it.length in 2..24 && it.any { ch -> ch.isLetter() } }
                .filterNot { term -> ownTerms.any { own -> own.isNotEmpty() && (own == term || term in own) } }
            val mergedStrong = (base.strongKeywords + cleanLlmStrong).take(40).toSet()

            val cleanLlmNeg = readStringSet(llm["negativeKeywords"])
                .map { it.lowercase().trim() }
                .filter { it.length in 2..24 }
                .filterNot { neg ->
                    neg in base.memoryHint.lowercase() ||
                        base.strongKeywords.any { kw -> kw.lowercase().let { it in neg || neg in it } } ||
                        base.pathKeywords.any { kw -> kw.isNotEmpty() && (kw in neg || neg in kw) }
                }
            val mergedNeg = (base.negativeKeywords + cleanLlmNeg).toSet()

            base.copy(
                allowedCategories = mergedCategories.filter { it in validCategories }.toSet()
                    .ifEmpty { base.allowedCategories },
                allowedExtensions = mergedExts,
                strongKeywords = mergedStrong,
                negativeKeywords = mergedNeg
            )
        }
    }

    private fun parseJsonRoot(rawContent: String): JsonElement? {
        val cleaned = stripThink(rawContent).trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        runCatching { LENIENT_JSON.parseToJsonElement(cleaned) }.getOrNull()?.let { return it }
        val objStart = cleaned.indexOf('{')
        val objEnd = cleaned.lastIndexOf('}')
        if (objStart >= 0 && objEnd > objStart) {
            runCatching {
                LENIENT_JSON.parseToJsonElement(cleaned.substring(objStart, objEnd + 1))
            }.getOrNull()?.let { return it }
        }
        val arrStart = cleaned.indexOf('[')
        val arrEnd = cleaned.lastIndexOf(']')
        if (arrStart >= 0 && arrEnd > arrStart) {
            return runCatching { LENIENT_JSON.parseToJsonElement(cleaned.substring(arrStart, arrEnd + 1)) }.getOrNull()
        }
        return null
    }

    private fun stripThink(rawContent: String): String {
        val closedStripped = rawContent.replace(THINK_BLOCK_REGEX, "")
        val openIdx = closedStripped.indexOf("<think>", ignoreCase = true)
        return if (openIdx >= 0) closedStripped.substring(0, openIdx) else closedStripped
    }

    /** 优先标准解析；输出被 max_tokens 截断时，抢救已闭合的完整 assignment 对象。 */
    private fun parseAssignmentObjects(rawContent: String): List<JsonObject> {
        val root = parseJsonRoot(rawContent)
        if (root != null) {
            when (root) {
                is JsonObject -> {
                    val arr = root["assignments"] as? JsonArray
                    if (arr != null) return arr.mapNotNull { it as? JsonObject }
                    if (root["fileId"] != null && root["categoryPath"] != null) return listOf(root)
                    return emptyList()
                }
                is JsonArray -> return root.mapNotNull { it as? JsonObject }
                else -> return emptyList()
            }
        }

        val cleaned = stripThink(rawContent)
        val keyIndex = cleaned.indexOf("\"assignments\"")
        val arrStart = if (keyIndex >= 0) cleaned.indexOf('[', keyIndex) else cleaned.indexOf('[')
        val from = if (arrStart >= 0) arrStart else 0
        val salvaged = ArrayList<JsonObject>()
        var depth = 0
        var inString = false
        var escaped = false
        var objStart = -1
        for (i in from until cleaned.length) {
            val ch = cleaned[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) objStart = i
                    depth++
                }
                '}' -> if (depth > 0) {
                    depth--
                    if (depth == 0 && objStart >= 0) {
                        val obj = runCatching {
                            LENIENT_JSON.parseToJsonElement(cleaned.substring(objStart, i + 1)) as? JsonObject
                        }.getOrNull()
                        if (obj != null && obj["fileId"] != null && obj["categoryPath"] != null) {
                            salvaged.add(obj)
                        }
                        objStart = -1
                    }
                }
            }
        }
        return salvaged
    }

    private fun readStringSet(element: JsonElement?): Set<String> {
        if (element !is JsonArray) return emptySet()
        return element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }.toSet()
    }

    // ------------------------------------------------------------------
    // 3. 严格文件匹配器
    // ------------------------------------------------------------------

    fun matchFile(file: IndexCandidateRow, rules: List<UserCategoryRule>): PrecisionMatch? {
        if (file.fileId.isBlank() || rules.isEmpty()) return null
        val primary = file.primaryCategory.trim().uppercase().ifBlank { CAT_OTHER }
        if (primary == CAT_MOD_RESOURCE) return null

        val nameLower = file.displayName.lowercase()
        val pathLower = file.physicalPath.replace('\\', '/').lowercase()
        val parentDirs = pathLower.substringBeforeLast('/', "")
        val ext = normalizeExt(file.extension, file.displayName)
        val snippetLower = file.snippet.take(SNIPPET_MATCH_CHARS).lowercase()

        var best: PrecisionMatch? = null
        for (rule in rules) {
            // 1)+2) 模态门禁与负向关键词门禁
            if (!isModalityEligible(file, rule)) continue

            // 3) 多源加权强相关打分
            val hintTerms = splitTerms(rule.memoryHint)
            val leaf = rule.categoryPath.substringAfterLast('/').trim().lowercase()
            val displayLower = rule.displayName.trim().lowercase()
            val folderTerms = buildSet {
                rule.pathKeywords.forEach { kw ->
                    val k = kw.trim().lowercase()
                    if (k.length >= 2 && (k == leaf || k == displayLower || k !in GENERIC_PARENT_STOP_TERMS)) add(k)
                }
                if (leaf.length >= 2) add(leaf)
                if (displayLower.length >= 2) add(displayLower)
            } - hintTerms.toSet()

            val synonymTerms = rule.strongKeywords
                .map { it.trim().lowercase() }
                .filter { it.length >= 2 }
                .toSet() - hintTerms.toSet() - folderTerms

            val hintHitWeights = ArrayList<Double>()
            val hintHits = ArrayList<String>()
            for (term in hintTerms) {
                val w = fieldWeight(term, nameLower, ext, parentDirs, snippetLower)
                if (w > 0.0) {
                    hintHitWeights.add(w)
                    hintHits.add(term)
                }
            }
            hintHitWeights.sortDescending()
            val hintScore = if (hintHitWeights.isEmpty()) {
                0.0
            } else {
                3.0 * hintHitWeights.first() + hintHitWeights.drop(1).sumOf { 1.2 * it }
            }

            var folderScore = 0.0
            val folderHits = ArrayList<String>()
            for (term in folderTerms) {
                val w = fieldWeight(term, nameLower, ext, parentDirs, snippetLower)
                if (w > 0.0) {
                    folderHits.add(term)
                    if (w > folderScore) folderScore = w
                }
            }
            folderScore = if (folderScore > 0.0) 2.6 * folderScore else 0.0

            val formatScore = if (isReadingRule(rule) && ext in HIGH_SIGNAL_READING_EXTS) 3.5 else 0.0

            var screenshotScore = 0.0
            if (isScreenshotRule(rule) &&
                (pathLower.contains("/screenshots/") || nameLower.startsWith("screenshot"))
            ) {
                screenshotScore = 3.5
            }

            var synonymBestWeight = 0.0
            var synonymHitTerm = ""
            for (term in synonymTerms) {
                val w = fieldWeight(term, nameLower, ext, parentDirs, snippetLower)
                if (w > synonymBestWeight) {
                    synonymBestWeight = w
                    synonymHitTerm = term
                }
            }
            val synonymScore = if (synonymBestWeight > 0.0) 2.0 * synonymBestWeight else 0.0

            val totalScore = hintScore + folderScore + formatScore + screenshotScore + synonymScore
            if (totalScore < rule.minScore) continue

            val reasons = ArrayList<String>(4)
            if (hintHits.isNotEmpty()) reasons.add("命中备注词：" + hintHits.take(3).joinToString("、"))
            if (folderHits.isNotEmpty()) reasons.add("命中分类词：" + folderHits.distinct().take(2).joinToString("、"))
            if (formatScore > 0.0) reasons.add("电子书格式强匹配")
            if (screenshotScore > 0.0) reasons.add("截图命名/目录特征")
            if (synonymScore > 0.0 && reasons.size < 3 && synonymHitTerm.isNotBlank()) {
                reasons.add("相关特征：$synonymHitTerm")
            }
            val reason = reasons.joinToString("；").ifBlank { "强相关规则匹配" }.take(100)

            if (best == null || totalScore > best.score) {
                best = PrecisionMatch(
                    fileId = file.fileId,
                    categoryPath = rule.categoryPath,
                    score = totalScore,
                    reason = reason
                )
            }
        }
        return best
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    /**
     * 硬模态门禁 + 负向关键词门禁：供规则匹配、模糊候选入池与 LLM 结果复核共用。
     * 允许 OTHER 兜底的电子书按扩展名放行，但任何非允许扩展名（如 png/jpg 进小说）一律拒绝。
     */
    fun isModalityEligible(file: IndexCandidateRow, rule: UserCategoryRule): Boolean {
        if (file.fileId.isBlank()) return false
        val primary = file.primaryCategory.trim().uppercase().ifBlank { CAT_OTHER }
        if (primary == CAT_MOD_RESOURCE) return false
        val ext = normalizeExt(file.extension, file.displayName)
        if (rule.allowedCategories.isNotEmpty() && primary !in rule.allowedCategories) {
            if (!(primary == CAT_OTHER && ext.isNotEmpty() && ext in rule.allowedExtensions)) return false
        }
        if (rule.allowedExtensions.isNotEmpty() && ext.isNotEmpty() && ext !in rule.allowedExtensions) return false
        val nameExt = file.displayName.substringAfterLast('.', "").trim().lowercase()
        if (rule.allowedExtensions.isNotEmpty() && nameExt in NON_DOC_MEDIA_EXTS && nameExt !in rule.allowedExtensions) {
            return false
        }

        val nameLower = file.displayName.lowercase()
        val pathLower = file.physicalPath.replace('\\', '/').lowercase()
        val hintLower = rule.memoryHint.lowercase()
        return rule.negativeKeywords.none { neg ->
            neg.isNotBlank() && (nameLower.contains(neg) || pathLower.contains(neg)) && !hintLower.contains(neg)
        }
    }

    private fun isReadingRule(rule: UserCategoryRule): Boolean =
        rule.allowedCategories.containsAll(setOf(CAT_DOCUMENT, CAT_ARCHIVE, CAT_OTHER)) &&
            CAT_IMAGE !in rule.allowedCategories &&
            CAT_VIDEO !in rule.allowedCategories &&
            CAT_AUDIO !in rule.allowedCategories &&
            "epub" in rule.allowedExtensions &&
            "mobi" in rule.allowedExtensions

    private fun isScreenshotRule(rule: UserCategoryRule): Boolean =
        rule.allowedCategories == setOf(CAT_IMAGE) &&
            ("screenshot" in rule.strongKeywords.map { it.lowercase() }.toSet() ||
                rule.categoryPath.contains("截图") || rule.categoryPath.contains("截屏"))

    private fun fieldWeight(
        term: String,
        nameLower: String,
        ext: String,
        parentDirs: String,
        snippetLower: String
    ): Double = when {
        term.isEmpty() -> 0.0
        nameLower.contains(term) || (ext.isNotEmpty() && term == ext) -> 1.0
        parentDirs.contains(term) -> 0.85
        snippetLower.isNotEmpty() && snippetLower.contains(term) -> 0.75
        else -> 0.0
    }

    private fun splitTerms(text: String): List<String> =
        text.lowercase().split(TERM_SPLIT_REGEX)
            .map { it.trim().trimStart('.') }
            .filter { token ->
                token.length >= 2 && token.any { ch -> ch.isLetter() } &&
                    token !in setOf("txt格式", "格式", "相关", "主要", "以及")
            }
            .distinct()

    private fun normalizeExt(extension: String, displayName: String): String {
        val raw = extension.trim().trimStart('.').lowercase()
        return raw.ifBlank { displayName.substringAfterLast('.', "").lowercase() }
    }

    private fun containsAny(text: String, needles: List<String>): Boolean = needles.any { text.contains(it) }

    private fun containsStandaloneWord(text: String, word: String): Boolean =
        Regex("(^|[^a-z0-9])${Regex.escape(word)}([^a-z0-9]|$)").containsMatchIn(text)

    private const val SNIPPET_MATCH_CHARS: Int = 500
}
