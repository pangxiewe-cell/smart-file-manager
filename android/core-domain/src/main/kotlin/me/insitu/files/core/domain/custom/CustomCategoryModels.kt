package me.insitu.files.core.domain.custom

/**
 * 自定义多级分类、文件关系图与端侧原型学习的纯 Kotlin 领域模型。
 * 严禁引入 android.* / androidx.* 依赖，便于纯 JVM 单测与跨层复用。
 */
data class CustomCategoryNode(
    val categoryPath: String,
    val parentPath: String?,
    val displayName: String,
    val memoryHint: String = "",
    val createdBy: String = CREATED_BY_USER,
    val sortOrder: Int = 0,
    val fileCount: Int = 0,
    val createdAtMs: Long = 0L
) {
    companion object {
        const val CREATED_BY_USER: String = "USER"

        /**
         * 规范化多级分类路径：去掉首尾 `#` / `/`，统一分隔符，剔除空白段。
         * 例如 `"#学习//毕设/"` -> `"学习/毕设"`，`"///"` -> `""`。
         */
        fun normalizePath(raw: String): String {
            return raw.trim()
                .replace('\\', '/')
                .split('/')
                .map { segment -> segment.trim().trimStart('#').trim() }
                .filter { it.isNotEmpty() }
                .joinToString("/")
        }

        /** 由原始路径构造节点；规范化后为空时返回 null。 */
        fun fromRawPath(
            raw: String,
            memoryHint: String = "",
            createdBy: String = CREATED_BY_USER,
            sortOrder: Int = 0,
            fileCount: Int = 0,
            createdAtMs: Long = 0L
        ): CustomCategoryNode? {
            val path = normalizePath(raw)
            if (path.isEmpty()) return null
            val slash = path.lastIndexOf('/')
            return CustomCategoryNode(
                categoryPath = path,
                parentPath = if (slash >= 0) path.substring(0, slash) else null,
                displayName = if (slash >= 0) path.substring(slash + 1) else path,
                memoryHint = memoryHint,
                createdBy = createdBy,
                sortOrder = sortOrder,
                fileCount = fileCount,
                createdAtMs = createdAtMs
            )
        }
    }
}

data class FileCustomCategoryBinding(
    val fileId: String,
    val categoryPath: String,
    val source: String,
    val confidence: Double,
    val memoryNote: String = "",
    val status: String = STATUS_ACCEPTED,
    val updatedAtMs: Long = 0L
) {
    companion object {
        const val STATUS_ACCEPTED: String = "ACCEPTED"
        const val STATUS_REJECTED: String = "REJECTED"
        const val STATUS_SUGGESTED: String = "SUGGESTED"
    }
}

data class FileRelation(
    val srcFileId: String,
    val dstFileId: String,
    val relationType: String,
    val weight: Double,
    val reason: String
) {
    companion object {
        const val TYPE_CO_ORIGIN: String = "CO_ORIGIN"
        const val TYPE_KEYWORD_SIMILAR: String = "KEYWORD_SIMILAR"
        const val TYPE_LINEAGE: String = "LINEAGE"
        const val TYPE_SHARED_CATEGORY: String = "SHARED_CATEGORY"
    }
}

data class RelationFileFeature(
    val fileId: String,
    val displayName: String,
    val parentDir: String,
    val extension: String,
    val sourceTag: String,
    val mtimeMs: Long,
    val snippet: String = "",
    val acceptedCategories: Set<String> = emptySet()
)

data class TagPrototype(
    val categoryPath: String,
    val keywordWeights: Map<String, Double> = emptyMap(),
    val extWeights: Map<String, Double> = emptyMap(),
    val sourceWeights: Map<String, Double> = emptyMap(),
    val positiveCount: Int = 0,
    val negativeCount: Int = 0,
    val updatedAtMs: Long = 0L
)

data class CustomCategorySuggestion(
    val fileId: String,
    val categoryPath: String,
    val score: Double,
    val reason: String,
    val relatedFileIds: List<String> = emptyList()
)
