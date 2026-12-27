package me.insitu.files.core.domain.custom

import kotlin.math.abs
import kotlin.math.min

/**
 * 文件关系图引擎（纯 Kotlin）：基于倒排索引的轻量 4 信号关联，
 * 复杂度 O(N * avgPostings * K)，避免在 5000 文件规模上退化为 O(N^2)。
 *
 * 信号：
 * - CO_ORIGIN（0.35）：同目录，或同非泛化来源标签且 mtime 相差 2 小时内；
 * - KEYWORD_SIMILAR（<= 0.70）：文件名 + 父目录 + 摘要的 token Jaccard 相似度；
 * - LINEAGE（0.75）：规范化文件名主干一致（去除版本/副本/终稿标记）；
 * - SHARED_CATEGORY（0.45）：共享已接受的自定义分类。
 */
object FileRelationEngine {

    object Tokenizer {
        private val STOP_EXTENSIONS: Set<String> = setOf(
            "pdf", "doc", "docx", "txt", "md", "xls", "xlsx", "ppt", "pptx", "csv",
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "svg",
            "mp3", "mp4", "avi", "mkv", "mov", "wav", "flac",
            "zip", "rar", "7z", "tar", "gz", "apk", "exe", "dmg", "iso", "torrent",
            "crdownload", "part", "tmp", "aria2", "xltd", "bt", "qb"
        )
        private val ASCII_WORD = Regex("[a-z][a-z0-9_]{1,}")
        private val HAN_RUN = Regex("[\\u4e00-\\u9fff\\u3400-\\u4dbf\\uF900-\\uFAFF]+")
        private val VERSION_TAIL = Regex("(?i)([ _\\-]?(v\\d+(\\.\\d+)*|final|copy|副本|复件|终稿|最终版|定稿|新建)+)$")
        private val NUMBERED_COPY = Regex("[ _\\-]*\\(\\d+\\)")
        private val TRAILING_PUNCT = Regex("[ _\\-]+$")
        private val EXT_SPLIT = Regex("\\.[^.]+$")

        /** ASCII 词 + 中文 2-gram；过滤停用扩展名与纯数字噪声。 */
        fun tokenize(raw: String): Set<String> {
            if (raw.isBlank()) return emptySet()
            val lower = raw.lowercase()
            val tokens = LinkedHashSet<String>()
            for (match in ASCII_WORD.findAll(lower)) {
                val word = match.value.trim('_')
                if (word.length >= 2 && word !in STOP_EXTENSIONS && !word.all { it.isDigit() }) {
                    tokens.add(word)
                }
            }
            for (match in HAN_RUN.findAll(lower)) {
                val chars = match.value.toList()
                if (chars.size == 1) {
                    tokens.add(chars[0].toString())
                } else {
                    for (i in 0 until chars.size - 1) {
                        tokens.add("${chars[i]}${chars[i + 1]}")
                    }
                }
            }
            return tokens
        }

        /** 剥离扩展名与版本/副本/终稿后缀，得到用于同名版本关联的文件主干。 */
        fun normalizeStem(displayName: String): String {
            var stem = EXT_SPLIT.replace(displayName.trim(), "").lowercase()
            repeat(4) {
                val before = stem
                stem = VERSION_TAIL.replace(stem, "")
                stem = NUMBERED_COPY.replace(stem, "")
                if (stem == before) return@repeat
            }
            stem = TRAILING_PUNCT.replace(stem, "").trim()
            return stem
        }
    }

    private const val TWO_HOURS_MS: Long = 2L * 60L * 60L * 1000L
    private const val MAX_POSTINGS_PER_TOKEN: Int = 48
    private const val MAX_CANDIDATES_PER_FILE: Int = 64
    private const val MAX_TOKENS_PER_FILE: Int = 64
    private const val MAX_NEIGHBORS_PER_BUCKET: Int = 16
    private const val MAX_CATEGORY_NEIGHBORS: Int = 16

    private val GENERIC_SOURCE_TAGS: Set<String> = setOf("", "OTHER", "CUSTOM", "INBOX", "L1", "UNKNOWN", "LOCAL")

    private class Signal(val type: String, val weight: Double, val reason: String)

    private class PairAccumulator {
        val signals = HashMap<String, Signal>(4)

        fun add(type: String, weight: Double, reason: String) {
            val prev = signals[type]
            if (prev == null || weight > prev.weight) {
                signals[type] = Signal(type, weight, reason)
            }
        }
    }

    fun buildRelations(
        files: List<RelationFileFeature>,
        maxEdgesPerFile: Int = 6,
        minWeight: Double = 0.28
    ): List<FileRelation> {
        val n = files.size
        if (n < 2 || maxEdgesPerFile <= 0) return emptyList()

        val tokenSets = ArrayList<Set<String>>(n)
        val tokenPostings = HashMap<String, MutableList<Int>>()
        val parentDirBuckets = HashMap<String, MutableList<Int>>()
        val sourceTagBuckets = HashMap<String, MutableList<Int>>()
        val stemBuckets = HashMap<String, MutableList<Int>>()
        val categoryBuckets = HashMap<String, MutableList<Int>>()
        val pairMap = HashMap<Long, PairAccumulator>()

        fun pairKey(a: Int, b: Int): Long = a.toLong() * n + b

        /** 倒排桶内仅比较时间邻近的有限个节点，防止单桶巨大时退化为 O(N^2)。 */
        fun forEachBucketPair(
            bucket: List<Int>,
            maxNeighbors: Int,
            filter: (a: Int, b: Int) -> Boolean,
            block: (a: Int, b: Int) -> Unit
        ) {
            if (bucket.size < 2) return
            val sorted = bucket.sortedWith(compareBy<Int> { files[it].mtimeMs }.thenBy { it })
            for (i in sorted.indices) {
                val aRaw = sorted[i]
                val end = min(sorted.size, i + 1 + maxNeighbors)
                for (j in i + 1 until end) {
                    val bRaw = sorted[j]
                    val a = min(aRaw, bRaw)
                    val b = maxOf(aRaw, bRaw)
                    if (!filter(a, b)) continue
                    pairMap.getOrPut(pairKey(a, b)) { PairAccumulator() }.let { block(a, b) }
                }
            }
        }

        for (i in 0 until n) {
            val f = files[i]
            val tokens = Tokenizer.tokenize("${f.displayName} ${f.parentDir} ${f.snippet}")
            tokenSets.add(tokens)
            if (tokens.size <= MAX_TOKENS_PER_FILE) {
                for (token in tokens) {
                    val postings = tokenPostings.getOrPut(token) { ArrayList() }
                    if (postings.size < MAX_POSTINGS_PER_TOKEN) postings.add(i)
                }
            }
            if (f.parentDir.isNotBlank()) {
                parentDirBuckets.getOrPut(f.parentDir.lowercase()) { ArrayList() }.add(i)
            }
            val tag = f.sourceTag.trim().uppercase()
            if (tag !in GENERIC_SOURCE_TAGS) {
                sourceTagBuckets.getOrPut(tag) { ArrayList() }.add(i)
            }
            val stem = Tokenizer.normalizeStem(f.displayName)
            if (stem.length >= 2) {
                stemBuckets.getOrPut(stem) { ArrayList() }.add(i)
            }
            for (category in f.acceptedCategories) {
                val normalized = CustomCategoryNode.normalizePath(category)
                if (normalized.isNotEmpty()) {
                    categoryBuckets.getOrPut(normalized) { ArrayList() }.add(i)
                }
            }
        }

        // a) CO_ORIGIN: 同父目录或同非泛化来源标签（2 小时内）
        for (bucket in parentDirBuckets.values) {
            forEachBucketPair(bucket, MAX_NEIGHBORS_PER_BUCKET, { _, _ -> true }) { a, b ->
                pairMap.getValue(pairKey(a, b)).add(
                    FileRelation.TYPE_CO_ORIGIN, 0.35, "同目录来源"
                )
            }
        }
        for (bucket in sourceTagBuckets.values) {
            forEachBucketPair(
                bucket,
                MAX_NEIGHBORS_PER_BUCKET,
                filter = { a, b -> abs(files[a].mtimeMs - files[b].mtimeMs) <= TWO_HOURS_MS }
            ) { a, b ->
                pairMap.getValue(pairKey(a, b)).add(
                    FileRelation.TYPE_CO_ORIGIN, 0.35, "同批次来源"
                )
            }
        }

        // b) KEYWORD_SIMILAR: 基于倒排 token 的 Jaccard 相似度，上限 0.70
        for (postings in tokenPostings.values) {
            if (postings.size < 2) continue
            forEachBucketPair(postings, postings.size, { _, _ -> true }) { a, b ->
                val left = tokenSets[a]
                val right = tokenSets[b]
                if (left.isEmpty() || right.isEmpty()) return@forEachBucketPair
                var intersection = 0
                val smaller = if (left.size <= right.size) left else right
                val larger = if (left.size <= right.size) right else left
                for (t in smaller) if (t in larger) intersection++
                val union = left.size + right.size - intersection
                if (union <= 0 || intersection <= 0) return@forEachBucketPair
                val sim = intersection.toDouble() / union.toDouble()
                pairMap.getValue(pairKey(a, b)).add(
                    FileRelation.TYPE_KEYWORD_SIMILAR,
                    (0.35 + 0.35 * sim).coerceAtMost(0.70),
                    "同主题关键词匹配"
                )
            }
        }

        // c) LINEAGE: 同名版本关联 0.75
        for (bucket in stemBuckets.values) {
            forEachBucketPair(bucket, MAX_CANDIDATES_PER_FILE, { _, _ -> true }) { a, b ->
                pairMap.getValue(pairKey(a, b)).add(
                    FileRelation.TYPE_LINEAGE, 0.75, "同名版本关联"
                )
            }
        }

        // d) SHARED_CATEGORY: 共享自定义分类 0.45
        for (bucket in categoryBuckets.values) {
            forEachBucketPair(bucket, MAX_CATEGORY_NEIGHBORS, { _, _ -> true }) { a, b ->
                val shared = files[a].acceptedCategories
                    .map { CustomCategoryNode.normalizePath(it) }
                    .filter { it in files[b].acceptedCategories }
                    .sorted()
                if (shared.isEmpty()) return@forEachBucketPair
                pairMap.getValue(pairKey(a, b)).add(
                    FileRelation.TYPE_SHARED_CATEGORY, 0.45, "共享分类「${shared.first()}」"
                )
            }
        }

        val candidates = ArrayList<FileRelation>(pairMap.size)
        for ((key, acc) in pairMap) {
            if (acc.signals.isEmpty()) continue
            val dominant = acc.signals.values.maxWith(
                compareBy<Signal> { it.weight }.thenBy { priority(it.type) }
            )
            val weight = (dominant.weight + 0.08 * (acc.signals.size - 1)).coerceAtMost(1.0)
            if (weight < minWeight) continue
            val a = (key / n).toInt()
            val b = (key % n).toInt()
            val reason = acc.signals.values
                .sortedWith(compareByDescending<Signal> { it.weight }.thenBy { priority(it.type) })
                .map { it.reason }
                .distinct()
                .joinToString(" · ")
            candidates.add(
                FileRelation(
                    srcFileId = minOf(files[a].fileId, files[b].fileId),
                    dstFileId = maxOf(files[a].fileId, files[b].fileId),
                    relationType = dominant.type,
                    weight = weight,
                    reason = reason
                )
            )
        }

        // 全局按权重贪心选取，严格保证每个文件的关系边数 <= maxEdgesPerFile
        val indexById = files.withIndex().associate { it.value.fileId to it.index }
        val degrees = IntArray(n)
        val selected = ArrayList<FileRelation>()
        candidates.sortWith(
            compareByDescending<FileRelation> { it.weight }
                .thenBy { it.srcFileId }
                .thenBy { it.dstFileId }
        )
        for (relation in candidates) {
            val a = indexById[relation.srcFileId] ?: continue
            val b = indexById[relation.dstFileId] ?: continue
            if (degrees[a] >= maxEdgesPerFile || degrees[b] >= maxEdgesPerFile) continue
            selected.add(relation)
            degrees[a]++
            degrees[b]++
        }
        return selected
    }

    private fun priority(type: String): Int = when (type) {
        FileRelation.TYPE_LINEAGE -> 4
        FileRelation.TYPE_SHARED_CATEGORY -> 3
        FileRelation.TYPE_KEYWORD_SIMILAR -> 2
        FileRelation.TYPE_CO_ORIGIN -> 1
        else -> 0
    }
}
