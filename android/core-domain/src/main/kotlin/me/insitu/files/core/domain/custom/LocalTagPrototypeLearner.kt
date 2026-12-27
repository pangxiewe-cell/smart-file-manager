package me.insitu.files.core.domain.custom

import kotlin.math.min
import kotlin.math.sqrt

/**
 * 本地标签原型学习器（纯 Kotlin，零云端）：
 * - 用户每次接受/拒绝一次分类建议，就在该分类的轻量原型上增量更新词/扩展名/来源权重；
 * - 预测时按 65% 原型匹配 + 35% 文件关系图邻居标签传播打分，保守给出 Top-N 建议。
 */
object LocalTagPrototypeLearner {

    private const val MAX_KEYWORDS: Int = 80
    private const val MAX_EXTENSIONS: Int = 24
    private const val MAX_SOURCES: Int = 24
    private const val POSITIVE_DELTA: Double = 1.0
    private const val NEGATIVE_DELTA: Double = -0.6
    private const val PROTOTYPE_RATIO: Double = 0.65
    private const val GRAPH_RATIO: Double = 0.35
    private const val GRAPH_SATURATION: Double = 0.9
    private const val LEAF_SEGMENT_SEED_WEIGHT: Double = 1.6
    private const val PARENT_SEGMENT_SEED_WEIGHT: Double = 0.9
    private const val HINT_SEED_WEIGHT: Double = 1.8
    private const val SYNONYM_SEED_WEIGHT: Double = 1.5
    private val CJK_EN_SYNONYMS: List<Pair<List<String>, List<String>>> = listOf(
        listOf("截图", "截屏") to listOf("screenshot", "screenshots", "screen", "capture"),
        listOf("照片", "相册", "自拍") to listOf("img", "dcim", "camera", "photo", "jpg"),
        listOf("发票", "报销", "票据", "账单") to listOf("invoice", "receipt", "bill", "fapiao"),
        listOf("论文", "学习", "课件", "作业", "笔记") to listOf("paper", "thesis", "lecture", "homework", "notes", "study"),
        listOf("合同", "方案", "报告", "办公") to listOf("contract", "report", "proposal", "agreement"),
        listOf("简历") to listOf("resume", "cv"),
        listOf("音乐", "歌曲", "录音") to listOf("music", "audio", "song", "record", "recording"),
        listOf("视频", "电影") to listOf("video", "movie", "vid", "mp4"),
        listOf("游戏", "模组") to listOf("game", "mod", "mods", "mcpack")
    )
    private val ALNUM_SPLIT = Regex("[^a-z0-9]+")

    /** 增量学习一次反馈；权重按绝对值保留 Top-80 关键词，确保 JSON 持久化足够小。 */
    fun recordFeedback(
        existing: TagPrototype?,
        categoryPath: String,
        feature: RelationFileFeature,
        accepted: Boolean,
        nowMs: Long
    ): TagPrototype {
        val path = CustomCategoryNode.normalizePath(categoryPath)
        require(path.isNotEmpty()) { "categoryPath must not be blank" }
        val delta = if (accepted) POSITIVE_DELTA else NEGATIVE_DELTA

        val keywords = (existing?.keywordWeights ?: emptyMap()).toMutableMap()
        for (token in featureTokens(feature)) {
            keywords[token] = (keywords[token] ?: 0.0) + delta
        }
        val extensions = (existing?.extWeights ?: emptyMap()).toMutableMap()
        val ext = normalizeExtension(feature.extension)
        if (ext.isNotEmpty()) {
            extensions[ext] = (extensions[ext] ?: 0.0) + delta
        }
        val sources = (existing?.sourceWeights ?: emptyMap()).toMutableMap()
        val tag = normalizeSource(feature.sourceTag)
        if (tag.isNotEmpty()) {
            sources[tag] = (sources[tag] ?: 0.0) + delta
        }

        return TagPrototype(
            categoryPath = path,
            keywordWeights = pruneWeights(keywords, MAX_KEYWORDS),
            extWeights = pruneWeights(extensions, MAX_EXTENSIONS),
            sourceWeights = pruneWeights(sources, MAX_SOURCES),
            positiveCount = (existing?.positiveCount ?: 0) + if (accepted) 1 else 0,
            negativeCount = (existing?.negativeCount ?: 0) + if (accepted) 0 else 1,
            updatedAtMs = nowMs
        )
    }

    /**
     * 由用户新建分类的路径与记忆提示直接播种初始语义原型（无需先手动绑定文件）。
     * 叶级目录权重 1.6、父级目录权重 0.9、记忆提示关键词权重 1.8；已学习到的更高权重原样保留。
     */
    fun seedFromCategoryDefinition(
        existing: TagPrototype?,
        categoryPath: String,
        memoryHint: String,
        nowMs: Long
    ): TagPrototype {
        val path = CustomCategoryNode.normalizePath(categoryPath)
        require(path.isNotEmpty()) { "categoryPath must not be blank" }

        val seeds = HashMap<String, Double>()
        val segments = path.split('/').filter { it.isNotBlank() }
        segments.forEachIndexed { index, segment ->
            val weight = if (index == segments.lastIndex) LEAF_SEGMENT_SEED_WEIGHT else PARENT_SEGMENT_SEED_WEIGHT
            for (token in seedTokens(segment)) {
                seeds[token] = maxOf(seeds[token] ?: 0.0, weight)
            }
        }
        if (memoryHint.isNotBlank()) {
            for (token in seedTokens(memoryHint)) {
                seeds[token] = maxOf(seeds[token] ?: 0.0, HINT_SEED_WEIGHT)
            }
        }
        // CJK<->EN 同义桥接：中文分类名自动播种英文/系统文件名常用词，新分类即刻可匹配英文文件。
        for (segment in segments) {
            for ((triggers, synonyms) in CJK_EN_SYNONYMS) {
                if (triggers.any { trigger -> segment.contains(trigger) }) {
                    for (synonym in synonyms) {
                        seeds[synonym] = maxOf(seeds[synonym] ?: 0.0, SYNONYM_SEED_WEIGHT)
                    }
                }
            }
        }

        val merged = (existing?.keywordWeights ?: emptyMap()).toMutableMap()
        for ((token, weight) in seeds) {
            merged[token] = maxOf(merged[token] ?: 0.0, weight)
        }

        return TagPrototype(
            categoryPath = path,
            keywordWeights = pruneWeights(merged, MAX_KEYWORDS),
            extWeights = existing?.extWeights.orEmpty(),
            sourceWeights = existing?.sourceWeights.orEmpty(),
            positiveCount = maxOf(existing?.positiveCount ?: 0, 1),
            negativeCount = existing?.negativeCount ?: 0,
            updatedAtMs = nowMs
        )
    }

    /** 结合原型匹配与关系图标签传播，返回排序后的分类建议。 */
    fun predict(
        feature: RelationFileFeature,
        prototypes: List<TagPrototype>,
        relations: List<FileRelation>,
        neighborCategories: Map<String, Set<String>>,
        rejectedCategories: Set<String> = emptySet(),
        maxResults: Int = 3,
        minScore: Double = 0.30
    ): List<CustomCategorySuggestion> {
        if (maxResults <= 0 || feature.fileId.isBlank()) return emptyList()

        val acceptedByFile = feature.acceptedCategories
            .map { CustomCategoryNode.normalizePath(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        val blocked = rejectedCategories
            .map { CustomCategoryNode.normalizePath(it) }
            .filter { it.isNotEmpty() }
            .toSet() + acceptedByFile

        val prototypeByPath = prototypes.associateBy {
            CustomCategoryNode.normalizePath(it.categoryPath)
        }.filterKeys { it.isNotEmpty() && it !in blocked }

        // 1-hop 关系图加权投票：邻居已接受的分类按关系强度传播到当前文件
        val graphWeightByCategory = HashMap<String, Double>()
        val relatedByCategory = HashMap<String, MutableList<Pair<Double, String>>>()
        for (relation in relations) {
            val neighborId = when (feature.fileId) {
                relation.srcFileId -> relation.dstFileId
                relation.dstFileId -> relation.srcFileId
                else -> continue
            }
            if (neighborId.isBlank() || neighborId == feature.fileId) continue
            val labels = neighborCategories[neighborId].orEmpty()
            for (rawCategory in labels) {
                val category = CustomCategoryNode.normalizePath(rawCategory)
                if (category.isEmpty() || category in blocked) continue
                val prev = graphWeightByCategory[category] ?: 0.0
                graphWeightByCategory[category] = prev + relation.weight.coerceAtLeast(0.0)
                val neighbors = relatedByCategory.getOrPut(category) { ArrayList() }
                if (neighbors.none { it.second == neighborId }) {
                    neighbors.add(relation.weight.coerceAtLeast(0.0) to neighborId)
                }
            }
        }

        val candidateCategories = (prototypeByPath.keys + graphWeightByCategory.keys)
            .filter { it !in blocked }
            .sorted()

        val suggestions = ArrayList<CustomCategorySuggestion>()
        for (category in candidateCategories) {
            val proto = prototypeByPath[category]
            val protoScore = if (proto != null) prototypeScore(feature, proto) else 0.0
            val graphWeight = graphWeightByCategory[category] ?: 0.0
            val graphVote = min(1.0, graphWeight / GRAPH_SATURATION)
            val score = PROTOTYPE_RATIO * protoScore + GRAPH_RATIO * graphVote
            if (score < minScore) continue

            val related = relatedByCategory[category].orEmpty()
                .sortedWith(compareByDescending<Pair<Double, String>> { it.first }.thenBy { it.second })
                .map { it.second }
            suggestions.add(
                CustomCategorySuggestion(
                    fileId = feature.fileId,
                    categoryPath = category,
                    score = score,
                    reason = buildReason(feature, proto, graphWeight, related.size, category),
                    relatedFileIds = related
                )
            )
        }
        return suggestions
            .sortedWith(compareByDescending<CustomCategorySuggestion> { it.score }.thenBy { it.categoryPath })
            .take(maxResults)
    }

    private fun prototypeScore(feature: RelationFileFeature, proto: TagPrototype): Double {
        if (proto.keywordWeights.isEmpty() && proto.extWeights.isEmpty() && proto.sourceWeights.isEmpty()) {
            return 0.0
        }
        var keywordSum = 0.0
        for (token in featureTokens(feature)) {
            keywordSum += proto.keywordWeights[token] ?: 0.0
        }
        val ext = normalizeExtension(feature.extension)
        val extScore = proto.extWeights[ext] ?: 0.0
        val tag = normalizeSource(feature.sourceTag)
        val sourceScore = proto.sourceWeights[tag] ?: 0.0
        val norm = sqrt(
            proto.keywordWeights.values.sumOf { it * it } +
                proto.extWeights.values.sumOf { it * it } +
                proto.sourceWeights.values.sumOf { it * it }
        ).coerceAtLeast(1.0)
        val raw = (keywordSum + 0.5 * extScore + 0.3 * sourceScore) / norm
        return if (raw >= 0.0) raw / (raw + 1.0) else raw.coerceAtLeast(-1.0)
    }

    private fun buildReason(
        feature: RelationFileFeature,
        proto: TagPrototype?,
        graphWeight: Double,
        relatedCount: Int,
        categoryPath: String
    ): String {
        val parts = ArrayList<String>()
        if (proto != null) {
            val hits = featureTokens(feature)
                .mapNotNull { token -> proto.keywordWeights[token]?.takeIf { it > 0.0 }?.let { token to it } }
                .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
                .take(3)
                .map { it.first }
            if (hits.isNotEmpty()) parts.add("命中标签词「${hits.joinToString("」「")}」")
            val ext = normalizeExtension(feature.extension)
            if (ext.isNotEmpty() && (proto.extWeights[ext] ?: 0.0) > 0.0) parts.add("扩展名匹配")
            val tag = normalizeSource(feature.sourceTag)
            if (tag.isNotEmpty() && (proto.sourceWeights[tag] ?: 0.0) > 0.0) parts.add("同来源「$tag」")
        }
        if (graphWeight > 0.0 && relatedCount > 0) {
            parts.add("$relatedCount 个相邻文件已归入「$categoryPath」")
        }
        return parts.joinToString(" · ").ifEmpty { "本地原型匹配" }
    }

    private fun seedTokens(raw: String): Set<String> {
        val tokens = LinkedHashSet(FileRelationEngine.Tokenizer.tokenize(raw))
        for (part in raw.lowercase().split(ALNUM_SPLIT)) {
            val trimmed = part.trim('_')
            if (trimmed.length >= 2) tokens.add(trimmed)
        }
        return tokens
    }

    private fun featureTokens(feature: RelationFileFeature): Set<String> =
        FileRelationEngine.Tokenizer.tokenize("${feature.displayName} ${feature.parentDir} ${feature.snippet}")

    private fun normalizeExtension(raw: String): String = raw.trim().trimStart('.').lowercase()

    private fun normalizeSource(raw: String): String = raw.trim().uppercase()

    private fun pruneWeights(weights: Map<String, Double>, limit: Int): Map<String, Double> =
        weights.entries
            .asSequence()
            .filter { it.value != 0.0 }
            .sortedWith(compareByDescending<Map.Entry<String, Double>> { kotlin.math.abs(it.value) }.thenBy { it.key })
            .take(limit)
            .associate { it.key to it.value }
}
