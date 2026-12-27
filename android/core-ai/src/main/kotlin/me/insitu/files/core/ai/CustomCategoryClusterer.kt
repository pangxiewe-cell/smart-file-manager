package me.insitu.files.core.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.insitu.files.core.domain.ai.AiMessage
import me.insitu.files.core.domain.ai.AiRequest
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.domain.ai.FilePrivacyContext
import me.insitu.files.core.domain.ai.RequestOrigin
import me.insitu.files.core.domain.custom.CustomCategoryNode
import me.insitu.files.core.domain.custom.FileRelationEngine
import me.insitu.files.core.domain.model.AiRole
import java.util.UUID

data class ClusterFileSummary(
    val fileId: String,
    val displayName: String,
    val extension: String,
    val baseCategory: String,
    val sourceTag: String,
    val parentDirName: String,
    val snippet: String = "",
    val sensitiveFlag: Boolean = false,
    val richMetadata: String = ""
)

data class ProposedCustomCategory(
    val categoryPath: String,
    val memoryHint: String
)

data class ProposedFileAssignment(
    val fileId: String,
    val categoryPath: String,
    val memoryNote: String,
    val reason: String,
    val confidence: Double
)

data class ProposedSemanticRelation(
    val srcFileId: String,
    val dstFileId: String,
    val reason: String
)

data class ClusterProposalResult(
    val categories: List<ProposedCustomCategory>,
    val assignments: List<ProposedFileAssignment>,
    val relations: List<ProposedSemanticRelation>,
    val fromOnlineModel: Boolean,
    val previewToken: String? = null,
    val errorMessage: String? = null
)

private val FORBIDDEN_BASE_OR_SOURCE_SEGMENTS = setOf(
    // 基础文件类型与泛化来源（中文）
    "图片", "照片", "相册", "截图", "视频", "音频", "音视频", "文档", "压缩包", "安装包", "软件",
    "其他", "其他文件", "下载", "缓存", "备份", "文件", "按性质归类", "来源聚类",
    "微信图片", "微信文档", "qq下载", "下载资料", "综合下载", "基础性质", "手机相册",
    // 泛化媒体 / 文件类型 / 目录名（英文）
    "image", "images", "img", "imgs", "photo", "photos", "pic", "pics",
    "picture", "pictures", "video", "videos", "audio", "audios", "voice", "voices",
    "sound", "sounds", "music", "movie", "movies", "doc", "docs", "pdf",
    "apk", "apks", "zip", "archive", "archives", "thumb", "thumbs",
    "thumbnail", "thumbnails", "avatar", "avatars", "sticker", "stickers", "emoji",
    "cache", "caches", "temp", "tmp", "log", "logs", "backup", "backups",
    "save", "saved", "recv", "received", "export", "exports", "share", "shared",
    "file", "files", "folder", "data", "media", "res", "assets", "bin", "lib",
    "src", "out", "build", "dist", "misc", "other", "others", "default",
    "public", "private", "new", "old", "test", "recordings", "documents",
    // 应用 / 渠道 / 设备厂商 / 系统目录
    "weibo", "douyin", "bilibili", "bili", "zhihu", "xiaohongshu", "xhs", "dingtalk", "feishu",
    "wechat", "weixin", "qq", "qqfile_recv", "qq_images", "micromsg", "tencent",
    "miui", "oppo", "vivo", "huawei", "samsung", "honor", "xiaomi", "quark",
    "baidunetdisk", "aliyun", "pan", "cloud", "browser", "bluetooth",
    "screenshots", "screenrecorder", "dcim", "camera", "download", "downloads",
    "alipay", "taobao", "tmall", "jd", "pdd", "pinduoduo", "xianyu", "meituan", "eleme",
    "kuaishou", "toutiao", "cloudmusic", "kuwo", "kugou", "ximalaya", "123pan", "thunder",
    "xunlei", "115", "微博", "抖音", "小红书", "知乎", "钉钉", "飞书", "微信", "支付宝",
    "淘宝", "天猫", "闲鱼", "京东", "拼多多", "美团", "饿了么", "哔哩哔哩", "夸克", "百度网盘",
    "阿里云盘", "迅雷", "百度云", "快手", "今日头条", "网易云"
)

private val GENERIC_CATEGORY_STOP_GRAMS = setOf(
    "文件", "资料", "目录", "分类", "相关", "其他", "默认", "通用", "整理", "归档", "收藏"
)

private val PURE_HEX_OR_UUID = Regex("^[0-9a-f]+(?:[-_][0-9a-f]+)*$")
private val THINK_TAG_REGEX = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)
private val TRAILING_COMMA_REGEX = Regex(",\\s*([}\\]])")
private val FLAT_JSON_OBJECT_REGEX = Regex("\\{[^{}]*\\}")

/**
 * 分类路径是否属于被策略禁止的基础类型/来源桶：
 * - 用户显式自建的路径及其父子路径永不禁用；
 * - ALLOW_ALL_SOURCES 下仅拦截空路径；
 * - THEME_ONLY 下拦截基础文件类型与常见 App/来源目录段。
 */
fun isForbiddenBaseOrSourceCategory(
    path: String,
    policy: DirectoryCategoryPolicy = DirectoryCategoryPolicy.THEME_ONLY,
    userCreatedPaths: Set<String> = emptySet()
): Boolean {
    val normalized = CustomCategoryNode.normalizePath(path)
    if (normalized.isEmpty()) return true
    if (userCreatedPaths.isNotEmpty()) {
        val userPaths = userCreatedPaths.map { CustomCategoryNode.normalizePath(it) }
            .filter { it.isNotEmpty() }
        if (userPaths.any { u ->
                normalized == u || normalized.startsWith("$u/") || u.startsWith("$normalized/")
            }
        ) {
            return false
        }
    }
    if (policy == DirectoryCategoryPolicy.ALLOW_ALL_SOURCES) return false
    return normalized.split('/').any { segment ->
        segment.lowercase() in FORBIDDEN_BASE_OR_SOURCE_SEGMENTS
    }
}

/** 仅允许含明确主题/项目语义的目录名参与主题判断（不影响策略层豁免）。 */
fun isMeaningfulDir(dir: String): Boolean {
    val trimmed = dir.trim()
    if (trimmed.length < 2 || trimmed.startsWith('.') || trimmed.startsWith("com.")) return false
    if (isForbiddenBaseOrSourceCategory(trimmed)) return false
    val lower = trimmed.lowercase()
    if (lower in FORBIDDEN_BASE_OR_SOURCE_SEGMENTS) return false
    if (trimmed.none { it.isLetter() } || PURE_HEX_OR_UUID.matches(lower)) return false
    if (trimmed.count { it in '\u4E00'..'\u9FFF' } >= 2) return true
    return trimmed.length >= 4
}

/**
 * 意图引导的自定义多级分类聚类器（逻辑视图整理，绝不修改任何物理路径）。
 * - 用户已建自定义分类绝对优先，目录策略由 DirectoryCategoryPolicy 显式控制；
 * - 外发前强制剔除所有 sensitiveFlag == true 的文件，并限制单批最多 maxFiles 个文件；
 * - 统一走 AiGatewayImpl 的暂停、隐私防火墙、预算账本与 D5 外发预演四重门禁；
 * - 未配置 Key、离线、预算熔断或模型失败时自动降级为纯本地启发式聚类。
 */
class CustomCategoryClusterer(
    private val gateway: AiGatewayImpl
) {

    private data class Bucket(
        val categoryPath: String,
        val memoryHint: String,
        val reason: String
    )

    suspend fun proposeClusters(
        userIntent: String,
        existingCategories: List<CustomCategoryNode>,
        files: List<ClusterFileSummary>,
        maxFiles: Int = 60,
        policy: DirectoryCategoryPolicy = DirectoryCategoryPolicy.THEME_ONLY,
        userPreferences: List<String> = emptyList()
    ): ClusterProposalResult {
        val nonSensitive = files.asSequence()
            .filter { !it.sensitiveFlag }
            .take(maxFiles.coerceAtLeast(1))
            .toList()
        if (nonSensitive.isEmpty()) {
            return ClusterProposalResult(
                categories = emptyList(),
                assignments = emptyList(),
                relations = emptyList(),
                fromOnlineModel = false,
                errorMessage = "没有可用于聚类的非敏感文件（敏感文件已严格留在本地）。"
            )
        }

        val userPaths = existingCategories.map { CustomCategoryNode.normalizePath(it.categoryPath) }
            .filter { it.isNotEmpty() }.toSet()
        val request = buildRequest(userIntent, existingCategories, nonSensitive, policy, userPreferences)
        val aiResult = try {
            gateway.execute(request)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return offlineWithError(
                files, "模型调用异常，已降级本地聚类：${e.message.orEmpty().take(80)}",
                existingCategories, policy, userPreferences
            )
        }

        return when (aiResult) {
            is AiResult.PreviewRequired -> ClusterProposalResult(
                categories = emptyList(),
                assignments = emptyList(),
                relations = emptyList(),
                fromOnlineModel = false,
                previewToken = aiResult.previewToken,
                errorMessage = "首次/强制外发需确认预演（previewToken=${aiResult.previewToken.take(8)}…），确认后重试即可。"
            )
            is AiResult.BlockedLocalOnly ->
                offlineWithError(
                    files, "隐私防火墙已拦截外发（${aiResult.reason.take(60)}），已使用本地聚类。",
                    existingCategories, policy, userPreferences
                )
            is AiResult.BudgetBlocked ->
                offlineWithError(
                    files, "Token 预算额度已触发熔断，已自动降级为本地聚类。",
                    existingCategories, policy, userPreferences
                )
            is AiResult.Failed ->
                offlineWithError(
                    files, "${aiResult.userMessage}（已降级本地聚类）",
                    existingCategories, policy, userPreferences
                )
            is AiResult.Success -> {
                val parsed = parseProposal(aiResult.content, nonSensitive, policy, userPaths)
                if (parsed == null) {
                    offlineWithError(
                        files, "模型返回格式无法解析为合法聚类 JSON，已降级本地聚类。",
                        existingCategories, policy, userPreferences
                    )
                } else {
                    parsed
                }
            }
        }
    }

    fun proposeOfflineFallback(
        existingCategories: List<CustomCategoryNode>,
        files: List<ClusterFileSummary>,
        policy: DirectoryCategoryPolicy = DirectoryCategoryPolicy.THEME_ONLY,
        userPreferences: List<String> = emptyList()
    ): ClusterProposalResult {
        if (files.isEmpty()) {
            return ClusterProposalResult(emptyList(), emptyList(), emptyList(), fromOnlineModel = false)
        }
        val userPaths = existingCategories.map { CustomCategoryNode.normalizePath(it.categoryPath) }
            .filter { it.isNotEmpty() }.toSet()
        val stems = files.associate { it.fileId to filenameStem(it.displayName) }
        val stemCounts = stems.values.filter { it.length >= 2 }.groupingBy { it }.eachCount()

        val assignments = mutableListOf<ProposedFileAssignment>()
        val assignedByCategory = LinkedHashMap<String, MutableList<String>>()
        val bucketMeta = LinkedHashMap<String, Pair<ProposedCustomCategory, String>>()
        val remainingFiles = ArrayList<ClusterFileSummary>()

        // 第一优先级：匹配用户已建自定义分类（含 memoryHint 与关联偏好规则）
        for (file in files) {
            val matched = bestExistingCategory(file, existingCategories, userPreferences)
            if (matched != null) {
                val path = CustomCategoryNode.normalizePath(matched.categoryPath)
                assignments.add(
                    ProposedFileAssignment(
                        fileId = file.fileId,
                        categoryPath = path,
                        memoryNote = file.parentDirName.takeIf { it.isNotBlank() }?.let { "常位于 $it" } ?: "",
                        reason = "匹配您的自定义分类「${matched.displayName}」",
                        confidence = 0.86
                    )
                )
                assignedByCategory.getOrPut(path) { mutableListOf() }.add(file.fileId)
            } else {
                remainingFiles.add(file)
            }
        }

        // 第二优先级：仅对未命中已有分类的文件提取明确主题、共享主干或允许的来源目录桶
        for (file in remainingFiles) {
            val hasSharedStem = stemCounts.getOrDefault(stems[file.fileId], 0) >= 2 &&
                isMeaningfulSharedStem(stems[file.fileId].orEmpty())
            val bucket = classifyOffline(file, hasSharedStem, policy) ?: continue
            val normalizedPath = CustomCategoryNode.normalizePath(bucket.categoryPath)
            if (normalizedPath.isEmpty() ||
                isForbiddenBaseOrSourceCategory(normalizedPath, policy, userPaths)
            ) {
                continue
            }
            bucketMeta.getOrPut(normalizedPath) {
                ProposedCustomCategory(normalizedPath, bucket.memoryHint) to bucket.reason
            }
            assignedByCategory.getOrPut(normalizedPath) { mutableListOf() }.add(file.fileId)
            assignments.add(
                ProposedFileAssignment(
                    fileId = file.fileId,
                    categoryPath = normalizedPath,
                    memoryNote = file.parentDirName.takeIf { it.isNotBlank() }?.let { "常位于 $it" } ?: "",
                    reason = bucket.reason,
                    confidence = 0.78
                )
            )
        }

        val categories = bucketMeta.values.map { it.first }
        val relations = mutableListOf<ProposedSemanticRelation>()
        for ((categoryPath, ids) in assignedByCategory) {
            for (i in 0 until minOf(ids.size - 1, 4)) {
                if (relations.size >= 20) break
                relations.add(
                    ProposedSemanticRelation(
                        srcFileId = ids[i],
                        dstFileId = ids[i + 1],
                        reason = "同属本地聚类分类「$categoryPath」"
                    )
                )
            }
            if (relations.size >= 20) break
        }

        return ClusterProposalResult(
            categories = categories,
            assignments = assignments,
            relations = relations,
            fromOnlineModel = false
        )
    }

    private fun bestExistingCategory(
        file: ClusterFileSummary,
        existingCategories: List<CustomCategoryNode>,
        userPreferences: List<String>
    ): CustomCategoryNode? {
        val fileText = "${file.displayName} ${file.parentDirName} ${file.snippet} ${file.richMetadata}".lowercase()
        var best: CustomCategoryNode? = null
        var bestScore = 0.0
        for (cat in existingCategories) {
            val normalized = CustomCategoryNode.normalizePath(cat.categoryPath)
            if (normalized.isEmpty()) continue
            val prefs = userPreferences.filter { line ->
                line.isNotBlank() && (
                    line.contains(cat.categoryPath, ignoreCase = true) ||
                        (cat.displayName.isNotBlank() && line.contains(cat.displayName, ignoreCase = true)) ||
                        line.contains(normalized, ignoreCase = true)
                    )
            }
            val keywordSource = buildString {
                append(cat.categoryPath).append(' ').append(cat.memoryHint)
                if (prefs.isNotEmpty()) append(' ').append(prefs.joinToString(" "))
            }
            val tokens = FileRelationEngine.Tokenizer.tokenize(keywordSource)
            val strongTokens = tokens.filter { token ->
                token.length >= 2 && token.none { ch -> isCjkChar(ch) }
            }.toMutableSet()
            val leaf = cat.displayName.trim().lowercase()
            if (leaf.length >= 3) strongTokens.add(leaf)
            for (segment in normalized.split('/')) {
                val seg = segment.trim().lowercase()
                if (seg.length >= 3) strongTokens.add(seg)
            }

            val twoGrams = tokens.filter { token ->
                token.length == 2 && token.all { ch -> isCjkChar(ch) } &&
                    token !in GENERIC_CATEGORY_STOP_GRAMS
            }.toSet()

            val strongHits = strongTokens.count { it in fileText }
            val gramHits = twoGrams.count { it in fileText }
            if (strongHits < 1 && gramHits < 2) continue
            val score = strongHits * 4.0 + gramHits * 1.0
            if (best == null || score > bestScore) {
                best = cat
                bestScore = score
            }
        }
        return best
    }

    private fun isCjkChar(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF'

    private fun offlineWithError(
        files: List<ClusterFileSummary>,
        message: String,
        existingCategories: List<CustomCategoryNode>,
        policy: DirectoryCategoryPolicy,
        userPreferences: List<String>
    ): ClusterProposalResult =
        proposeOfflineFallback(existingCategories, files, policy, userPreferences).copy(errorMessage = message)

    /** 仅按真实主题/用途/项目信号聚类；无明确信号的文件仅在 ALLOW_ALL_SOURCES 下进入来源目录桶。 */
    private fun classifyOffline(
        file: ClusterFileSummary,
        sharedStem: Boolean,
        policy: DirectoryCategoryPolicy
    ): Bucket? {
        val name = file.displayName.lowercase()
        val dir = file.parentDirName.trim()
        val topicSignal = "$name $dir ${file.richMetadata.lowercase()}"

        val topicBucket: Bucket? = when {
            listOf("发票", "报销", "票据", "收据", "账单", "行程单", "invoice", "receipt")
                .any { it in topicSignal } ->
                Bucket("办公票据/发票报销", "发票、报销单、收据与电子账单", "文件名包含票据/报销特征")
            listOf("论文", "课件", "作业", "复习", "笔记", "试题", "教材", "考研", "课程", "lecture", "paper", "homework", "notes")
                .any { it in topicSignal } ->
                Bucket("学习资料/课程与论文", "课程资料、课件、论文与复习笔记", "文件名包含学习/课程特征")
            listOf("合同", "协议", "方案", "报告", "总结", "周报", "会议", "简历", "contract", "report", "resume", "proposal")
                .any { it in topicSignal } ->
                Bucket("工作文档/合同与方案", "合同、协议、方案与工作报告", "文件名包含工作文档特征")
            listOf("机票", "酒店", "攻略", "旅游", "行程", "门票", "签证", "travel")
                .any { it in topicSignal } ->
                Bucket("生活出行/票证与攻略", "机票酒店、行程与出行攻略", "文件名包含出行/票证特征")
            listOf("证明", "证书", "执照", "成绩单", "录取", "offer")
                .any { it in topicSignal } ->
                Bucket("个人证照/重要留存", "证照、成绩单与录取留存", "文件名包含证照/留存特征")
            listOf("素材", "模板", "设计", "字体", "源码", "工程", "模型")
                .any { it in topicSignal } ->
                Bucket("兴趣创作/素材与项目", "设计素材、模板与项目源码", "文件名包含创作/项目特征")
            else -> null
        }
        if (topicBucket != null) return topicBucket

        if (sharedStem) {
            return Bucket("系列资料/${filenameStem(file.displayName)}", "名称相近的系列资料", "与其他文件共享主题名称")
        }
        if (policy == DirectoryCategoryPolicy.ALLOW_ALL_SOURCES && dir.length >= 2 && !dir.startsWith(".")) {
            return Bucket("来源目录/$dir", "来自「$dir」目录的来源集合", "按用户允许的来源目录归类")
        }
        return null
    }

    private fun isMeaningfulSharedStem(stem: String): Boolean {
        val value = stem.trim()
        if (value.length < 2 || value.first().isDigit()) return false
        val lower = value.lowercase()
        val genericPrefixes = listOf(
            "img", "vid", "pxl", "mmexport", "wx_camera", "screenshot",
            "qq", "photo", "file", "doc", "scan", "tmp"
        )
        return genericPrefixes.none { lower.startsWith(it) }
    }

    private fun filenameStem(displayName: String): String {
        val base = displayName.substringBeforeLast('.', displayName)
        return base
            .replace(Regex("[(（\\[【]\\d+[)）\\]】]"), " ")
            .replace(Regex("\\d{4}[-_.年]\\d{1,2}.*$"), " ")
            .replace(Regex("[\\s_\\-—–·]+\\d+$"), " ")
            .trim(' ', '_', '-', '.', '（', '(')
            .take(16)
    }

    private fun buildRequest(
        userIntent: String,
        existingCategories: List<CustomCategoryNode>,
        batch: List<ClusterFileSummary>,
        policy: DirectoryCategoryPolicy,
        userPreferences: List<String>
    ): AiRequest {
        val policyRule = if (policy == DirectoryCategoryPolicy.ALLOW_ALL_SOURCES) {
            "2. 【来源目录策略 ALLOW_ALL_SOURCES】允许在有助于整理时按来源或 App 目录归类（例如 来源/支付宝、来源/网盘下载），也可结合主题命名；避免纯格式后缀式命名。"
        } else {
            "2. 【主题纯净策略 THEME_ONLY】严禁输出基础文件类型分类、App 目录名或泛化来源分类（如 图片、照片、相册、截图、视频、音频、音视频、文档、下载、缓存、备份、文件、其他、image、images、photo、video、audio、doc、pdf、apk、zip、archive、cache、temp、backup、file、files、data、media、download、downloads、camera、screenshots、dcim、qq、wechat、micromsg、alipay、bili、bilibili、taobao、baidunetdisk、quark 等，以及由其拼接的「专题目录/alipay」式分类）；只允许产出含明确主题/用途/项目语义的自定义分类，且每级目录名不得为泛化媒体、App 或来源名。"
        }

        val systemPrompt = """
            你是「原位 InSitu」的自定义虚拟分类规划师。用户希望通过一句话意图把文件整理到自定义多级分类树中（逻辑分类，绝不移动物理文件）。
            请只返回严格 JSON（不要使用 Markdown 代码块，不要输出多余解释），结构如下：
            {
              "categories": [{"categoryPath": "学习/毕设", "memoryHint": "该类记忆提示"}],
              "assignments": [{"fileId": "输入中的fileId", "categoryPath": "学习/毕设", "memoryNote": "可选文件记忆备注", "reason": "归类理由", "confidence": 0.85}],
              "relations": [{"srcFileId": "输入中的fileId", "dstFileId": "输入中的另一个fileId", "reason": "关联理由"}]
            }
            规则（优先级从高到低）：
            1. 【用户已建自定义分类绝对优先】只要文件符合下方任一已有自定义分类（参考其路径与记忆提示）或命中用户长期偏好规则，必须把该文件归入该已有分类的原样 categoryPath（逐字一致，严禁改写、加前后缀或另造同义新分类）！
            $policyRule
            3. categoryPath 使用 / 分隔多级中文路径（例如 学习/毕设、生活/票据），层级 1~3 级，必须按主题、用途、项目或记忆点命名。
            4. 每个 fileId 最多分配 1 个最贴切的主自定义分类，严禁同一文件被重复分配到多个分类；无明确信号的文件可不分配。
            5. assignments 中的 fileId 必须且只能来自下方给定的文件列表，严禁编造或改写 fileId。
            6. relations 为可选语义关联（srcFileId 与 dstFileId 均须来自输入列表且不同），最多 10 条。
            7. 新建分类数量控制在 2~8 个，避免一个文件一个分类的碎片化；已有分类数量不计入该上限。
            8. 所有 reason 字段必须控制在 15 个字以内，memoryNote 尽量省略或不超过 10 个字，优先保证 JSON 完整闭合，严禁输出任何思考过程。
        """.trimIndent()

        val existingText = if (existingCategories.isEmpty()) {
            "（暂无）"
        } else {
            existingCategories.take(40).joinToString("\n") {
                "- ${it.categoryPath}（提示：${it.memoryHint}；已有 ${it.fileCount} 项）"
            }
        }
        val preferencesText = if (userPreferences.isEmpty()) {
            "（暂无）"
        } else {
            userPreferences.take(30).joinToString("\n") { "- $it" }
        }
        // 单次外发只送紧凑批次（≤35 个），保证模型输出短小完整 JSON，剩余文件由本地种子传播覆盖。
        val promptBatch = batch.take(minOf(batch.size, 35))
        val fileLines = promptBatch.joinToString("\n") { f ->
            buildString {
                append("- fileId=${f.fileId} | 名称=${f.displayName} | 扩展名=${f.extension}")
                append(" | 基础分类=${f.baseCategory} | 来源=${f.sourceTag} | 所在目录=${f.parentDirName}")
                if (f.snippet.isNotBlank()) append(" | 摘要=${f.snippet.take(80)}")
                if (f.richMetadata.isNotBlank()) append(" | 富元数据=${f.richMetadata.take(120)}")
            }
        }
        val userPrompt = buildString {
            appendLine("【用户整理意图】")
            appendLine(userIntent.trim().ifBlank { "按主题自动整理这批文件" })
            appendLine("【用户长期偏好规则（命中即优先归入指定分类）】")
            appendLine(preferencesText)
            appendLine("【已有自定义分类（最高优先级复用，避免重复造分类）】")
            appendLine(existingText)
            appendLine("【候选文件列表（共 ${promptBatch.size} 个）】")
            appendLine(fileLines)
        }

        val fileContexts = promptBatch.map { f ->
            FilePrivacyContext(
                fileId = f.fileId,
                physicalPath = f.parentDirName,
                displayName = f.displayName,
                extension = f.extension,
                userTags = emptyList(),
                preMarkedSensitive = false,
                textSample = null
            )
        }
        return AiRequest(
            requestId = "cluster-${UUID.randomUUID()}",
            role = AiRole.CHAT,
            messages = listOf(AiMessage("system", systemPrompt), AiMessage("user", userPrompt)),
            fileContexts = fileContexts,
            tools = emptyList(),
            maxOutputTokens = 3600,
            temperature = 0.2,
            origin = RequestOrigin.USER_MANUAL,
            purpose = "custom_category_clustering"
        )
    }

    /** 解析 D5 外发预演确认后的真实模型返回，并严格校验候选 fileId 与分类路径。 */
    fun parseProposalFromText(
        rawText: String,
        candidates: List<ClusterFileSummary>,
        policy: DirectoryCategoryPolicy = DirectoryCategoryPolicy.THEME_ONLY,
        userCreatedPaths: Set<String> = emptySet()
    ): ClusterProposalResult = parseProposal(rawText, candidates, policy, userCreatedPaths)
        ?: ClusterProposalResult(
            categories = emptyList(),
            assignments = emptyList(),
            relations = emptyList(),
            fromOnlineModel = false,
            errorMessage = "模型返回格式无法解析为合法聚类 JSON，已保留原分类。"
        )

    private fun parseProposal(
        rawContent: String,
        batch: List<ClusterFileSummary>,
        policy: DirectoryCategoryPolicy = DirectoryCategoryPolicy.THEME_ONLY,
        userCreatedPaths: Set<String> = emptySet()
    ): ClusterProposalResult? {
        // 1) 剥离推理模型 <think>…</think> 思维链与 Markdown 代码围栏
        var cleaned = rawContent.replace(THINK_TAG_REGEX, "").trim()
        val thinkOpen = cleaned.indexOf("<think>", ignoreCase = true)
        if (thinkOpen >= 0) {
            cleaned = cleaned.substring(0, thinkOpen).trim()
        }
        cleaned = cleaned
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        // 2) 清理对象/数组闭合前的尾逗号（可连续嵌套）
        var prev: String
        do {
            prev = cleaned
            cleaned = cleaned.replace(TRAILING_COMMA_REGEX, "$1")
        } while (cleaned != prev)

        val root = runCatching { Json.parseToJsonElement(cleaned) as? JsonObject }.getOrNull()
            ?: runCatching {
                val start = cleaned.indexOf('{')
                val end = cleaned.lastIndexOf('}')
                if (start >= 0 && end > start) {
                    Json.parseToJsonElement(cleaned.substring(start, end + 1)) as? JsonObject
                } else {
                    null
                }
            }.getOrNull()

        val categoryObjs = ArrayList<JsonObject>()
        val assignmentObjs = ArrayList<JsonObject>()
        val relationObjs = ArrayList<JsonObject>()

        if (root != null) {
            (root["categories"] as? JsonArray)?.forEach { el -> (el as? JsonObject)?.let(categoryObjs::add) }
            (root["assignments"] as? JsonArray)?.forEach { el -> (el as? JsonObject)?.let(assignmentObjs::add) }
            (root["relations"] as? JsonArray)?.forEach { el -> (el as? JsonObject)?.let(relationObjs::add) }
        } else {
            // 3) 截断 JSON 抢救：扫描所有完整闭合的扁平 {...} 对象，提取已完成分类与分配
            for (match in FLAT_JSON_OBJECT_REGEX.findAll(cleaned)) {
                val objText = match.value.replace(TRAILING_COMMA_REGEX, "$1")
                val obj = runCatching { Json.parseToJsonElement(objText) as? JsonObject }.getOrNull() ?: continue
                when {
                    obj.str("fileId", "file_id") != null -> assignmentObjs.add(obj)
                    obj.str("categoryPath", "category_path") != null -> categoryObjs.add(obj)
                    obj.str("srcFileId", "src_file_id") != null && obj.str("dstFileId", "dst_file_id") != null ->
                        relationObjs.add(obj)
                }
            }
            if (categoryObjs.isEmpty() && assignmentObjs.isEmpty() && relationObjs.isEmpty()) return null
        }

        val validIds = batch.map { it.fileId }.toSet()
        val normalizedUserPaths = userCreatedPaths.map { CustomCategoryNode.normalizePath(it) }
            .filter { it.isNotEmpty() }.toSet()
        val categoriesMap = LinkedHashMap<String, ProposedCustomCategory>()

        for (obj in categoryObjs) {
            val rawPath = obj.str("categoryPath", "category_path") ?: continue
            val path = CustomCategoryNode.normalizePath(rawPath)
            if (path.isEmpty() || isForbiddenBaseOrSourceCategory(path, policy, normalizedUserPaths)) {
                continue
            }
            categoriesMap.putIfAbsent(path, ProposedCustomCategory(path, obj.str("memoryHint", "memory_hint").orEmpty().take(120)))
        }

        // 每个 fileId 仅保留置信度最高的单一主分类，杜绝重复分配。
        val bestByFileId = LinkedHashMap<String, ProposedFileAssignment>()
        for (obj in assignmentObjs) {
            val fileId = obj.str("fileId", "file_id")?.trim() ?: continue
            if (fileId !in validIds) continue
            val path = CustomCategoryNode.normalizePath(obj.str("categoryPath", "category_path").orEmpty())
            if (path.isEmpty() || isForbiddenBaseOrSourceCategory(path, policy, normalizedUserPaths)) {
                continue
            }
            val candidate = ProposedFileAssignment(
                fileId = fileId,
                categoryPath = path,
                memoryNote = obj.str("memoryNote", "memory_note").orEmpty().take(200),
                reason = obj.str("reason").orEmpty().take(200),
                confidence = (obj["confidence"] as? JsonPrimitive)?.doubleOrNull?.coerceIn(0.0, 1.0) ?: 0.7
            )
            val existing = bestByFileId[fileId]
            if (existing == null || candidate.confidence > existing.confidence) {
                bestByFileId[fileId] = candidate
            }
        }
        for (assignment in bestByFileId.values) {
            categoriesMap.putIfAbsent(assignment.categoryPath, ProposedCustomCategory(assignment.categoryPath, ""))
        }
        val assignments = bestByFileId.values.toList()

        val relations = mutableListOf<ProposedSemanticRelation>()
        val seenPairs = mutableSetOf<String>()
        for (obj in relationObjs) {
            val src = obj.str("srcFileId", "src_file_id")?.trim() ?: continue
            val dst = obj.str("dstFileId", "dst_file_id")?.trim() ?: continue
            if (src !in validIds || dst !in validIds || src == dst) continue
            val key = if (src < dst) "$src->$dst" else "$dst->$src"
            if (!seenPairs.add(key)) continue
            relations.add(ProposedSemanticRelation(src, dst, obj.str("reason").orEmpty().take(160)))
        }

        return ClusterProposalResult(
            categories = categoriesMap.values.toList(),
            assignments = assignments,
            relations = relations,
            fromOnlineModel = true
        )
    }

    private fun JsonObject.str(vararg keys: String): String? {
        for (key in keys) {
            val primitive = this[key] as? JsonPrimitive ?: continue
            val value = primitive.contentOrNull
            if (!value.isNullOrBlank()) return value
        }
        return null
    }
}
