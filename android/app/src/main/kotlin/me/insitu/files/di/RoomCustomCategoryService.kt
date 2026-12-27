package me.insitu.files.di

import androidx.room.useReaderConnection
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.insitu.files.core.ai.AiGatewayImpl
import me.insitu.files.core.ai.AiStateStore
import me.insitu.files.core.ai.ClusterFileSummary
import me.insitu.files.core.ai.ClusterProposalResult
import me.insitu.files.core.ai.CustomCategoryClusterer
import me.insitu.files.core.ai.CustomCategoryToolPort
import me.insitu.files.core.ai.DirectoryCategoryPolicy
import me.insitu.files.core.ai.IndexCandidateRow
import me.insitu.files.core.ai.PrecisionCategoryRuleEngine
import me.insitu.files.core.ai.PrecisionMatch
import me.insitu.files.core.ai.ProposedCustomCategory
import me.insitu.files.core.ai.ProposedFileAssignment
import me.insitu.files.core.ai.UserCategoryRule
import me.insitu.files.core.ai.isForbiddenBaseOrSourceCategory
import me.insitu.files.core.ai.isMeaningfulDir
import me.insitu.files.core.domain.ai.AiResult
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.entities.CustomCategoryEntity
import me.insitu.files.core.data.db.entities.FileCustomCategoryEntity
import me.insitu.files.core.data.db.entities.FileEntity
import me.insitu.files.core.data.db.entities.FileRelationEntity
import me.insitu.files.core.data.db.entities.TagPrototypeEntity
import me.insitu.files.core.data.db.entities.VirtualClassificationEntity
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.domain.custom.CustomCategoryNode
import me.insitu.files.core.domain.custom.CustomCategorySuggestion
import me.insitu.files.core.domain.custom.FileCustomCategoryBinding
import me.insitu.files.core.domain.custom.FileRelationEngine
import me.insitu.files.core.domain.custom.LocalTagPrototypeLearner
import me.insitu.files.core.domain.custom.RelationFileFeature
import me.insitu.files.core.domain.custom.TagPrototype
import me.insitu.files.core.domain.model.VirtualCategory
import me.insitu.files.core.parser.RichFileMetadataExtractor

/** 关联文件轻量摘要（供「相关文件」卡片/列表直接渲染）。 */
data class RelatedFileBrief(
    val fileId: String,
    val displayName: String,
    val physicalPath: String,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val relationType: String,
    val weight: Double,
    val reason: String
)

/** 全机精准自定义分类执行报告。 */
data class PrecisionIndexReport(
    val targetFolders: Int,
    val scannedFiles: Int,
    val matchedFiles: Int,
    val usedOnlineRuleBoost: Boolean,
    val message: String
)

/**
 * 自定义多级虚拟分类应用服务：Room 持久化 + 端侧原型学习 + 关系图 + 意图聚类。
 * 全程只读写逻辑分类/绑定/关系表，绝不触碰任何物理文件路径。
 */
@Singleton
class RoomCustomCategoryService @Inject constructor(
    private val db: InSituDatabase,
    private val relationEngine: FileRelationEngine,
    private val prototypeLearner: LocalTagPrototypeLearner,
    private val clusterer: CustomCategoryClusterer,
    private val aiStateStore: AiStateStore,
    private val aiGateway: AiGatewayImpl,
    private val richMetadataExtractor: RichFileMetadataExtractor
) : CustomCategoryToolPort {

    private val writeMutex = Mutex()
    private val dao get() = db.customCategoryDao()
    private var lastClusteringCandidates: List<ClusterFileSummary> = emptyList()
    private var lastClusteringPreviewToken: String? = null

    // ------------------------------------------------------------------
    // CustomCategoryToolPort（对话 Agent 工具）
    // ------------------------------------------------------------------

    override suspend fun createCategory(categoryPath: String, memoryHint: String): Boolean {
        return createCategory(
            rawPath = categoryPath,
            memoryHint = memoryHint,
            createdBy = CustomCategoryNode.CREATED_BY_USER
        ) != null
    }

    override suspend fun assignFiles(fileIds: List<String>, categoryPath: String): Int {
        var assigned = 0
        for (fileId in fileIds.distinct().filter { it.isNotBlank() }) {
            if (assignFileToCategory(fileId, categoryPath, memoryNote = "", source = SOURCE_USER)) {
                assigned++
            }
        }
        return assigned
    }

    override suspend fun listCategories(): List<CustomCategoryNode> = listAllCategories()

    override suspend fun findRelatedFiles(fileId: String): List<String> =
        listRelatedFiles(fileId, limit = 8).map { it.fileId }

    // ------------------------------------------------------------------
    // 分类树与绑定查询（供 M1AppCoordinator / M2AiCoordinator 调用）
    // ------------------------------------------------------------------

    /** 返回全部分类节点，fileCount 为该节点及子树下去重后的活跃 ACCEPTED 文件数。 */
    suspend fun listAllCategories(): List<CustomCategoryNode> = withContext(Dispatchers.IO) {
        val entities = dao.listAllCategories()
        if (entities.isEmpty()) return@withContext emptyList()
        val directIds = HashMap<String, MutableSet<String>>(entities.size)
        db.useReaderConnection { transactor ->
            transactor.usePrepared(
                "SELECT fcc.category_path, fcc.file_id FROM file_custom_categories fcc " +
                    "INNER JOIN files f ON f.file_id = fcc.file_id " +
                    "WHERE fcc.status = 'ACCEPTED' AND f.state IN ('active', 'moved')"
            ) { stmt ->
                while (stmt.step()) {
                    val path = stmt.getText(0).orEmpty()
                    val fileId = stmt.getText(1).orEmpty()
                    if (path.isEmpty() || fileId.isEmpty()) continue
                    directIds.getOrPut(path) { HashSet() }.add(fileId)
                }
            }
        }
        entities.map { entity ->
            val prefix = entity.categoryPath + "/"
            val subtreeIds = LinkedHashSet<String>()
            for ((path, ids) in directIds) {
                if (path == entity.categoryPath || path.startsWith(prefix)) subtreeIds.addAll(ids)
            }
            entity.toDomain(fileCount = subtreeIds.size)
        }
    }

    /** 创建分类并自动补齐缺失的父级路径（如 学习/毕设 自动补 学习）。 */
    suspend fun createCategory(
        rawPath: String,
        memoryHint: String,
        createdBy: String = CustomCategoryNode.CREATED_BY_USER
    ): CustomCategoryNode? {
        val path = CustomCategoryNode.normalizePath(rawPath)
        if (path.isEmpty()) return null
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                upsertCategoryTreeLocked(path, memoryHint, createdBy.ifBlank { SOURCE_USER })
            }
        }
        return listAllCategories().firstOrNull { it.categoryPath == path }
    }

    suspend fun deleteCategory(categoryPath: String) = withContext(Dispatchers.IO) {
        val path = CustomCategoryNode.normalizePath(categoryPath)
        if (path.isEmpty()) return@withContext
        writeMutex.withLock {
            dao.deleteCategoryAndBindings(path)
        }
    }

    /** 写入 ACCEPTED 绑定并立即以正反馈（+1.0）训练该分类的本地原型。 */
    suspend fun assignFileToCategory(
        fileId: String,
        rawPath: String,
        memoryNote: String = "",
        source: String = SOURCE_USER
    ): Boolean = withContext(Dispatchers.IO) {
        val path = CustomCategoryNode.normalizePath(rawPath)
        if (fileId.isBlank() || path.isEmpty()) return@withContext false
        val now = System.currentTimeMillis()
        writeMutex.withLock {
            upsertCategoryTreeLocked(path, memoryHint = "", createdBy = source.ifBlank { SOURCE_USER })
            dao.upsertBinding(
                FileCustomCategoryEntity(
                    fileId = fileId,
                    categoryPath = path,
                    source = source.ifBlank { SOURCE_USER },
                    confidence = 1.0,
                    memoryNote = memoryNote,
                    status = FileCustomCategoryBinding.STATUS_ACCEPTED,
                    updatedAtMs = now
                )
            )
            deleteSuggestedBindingsForFileLocked(fileId, keepPath = path)
            trainPrototypeLocked(fileId, path, accepted = true, nowMs = now)
        }
        true
    }

    suspend fun acceptSuggestion(fileId: String, categoryPath: String) {
        val path = CustomCategoryNode.normalizePath(categoryPath)
        if (fileId.isBlank() || path.isEmpty()) return
        val existing = withContext(Dispatchers.IO) { dao.getBinding(fileId, path) }
        assignFileToCategory(
            fileId = fileId,
            rawPath = path,
            memoryNote = existing?.memoryNote.orEmpty(),
            source = existing?.source?.takeIf { it.isNotBlank() } ?: SOURCE_USER
        )
    }

    /** 记录 REJECTED 状态（阻止后续重复推荐同对组合）并以负反馈（-0.6）更新原型。 */
    suspend fun rejectSuggestion(fileId: String, categoryPath: String) = withContext(Dispatchers.IO) {
        val path = CustomCategoryNode.normalizePath(categoryPath)
        if (fileId.isBlank() || path.isEmpty()) return@withContext
        val now = System.currentTimeMillis()
        writeMutex.withLock {
            val existing = dao.getBinding(fileId, path)
            dao.upsertBinding(
                FileCustomCategoryEntity(
                    fileId = fileId,
                    categoryPath = path,
                    source = existing?.source?.takeIf { it.isNotBlank() } ?: SOURCE_USER,
                    confidence = 0.0,
                    memoryNote = existing?.memoryNote.orEmpty(),
                    status = FileCustomCategoryBinding.STATUS_REJECTED,
                    updatedAtMs = now
                )
            )
            deleteSuggestedBindingsForFileLocked(fileId, keepPath = path)
            trainPrototypeLocked(fileId, path, accepted = false, nowMs = now)
        }
    }

    /** 一键批量采纳当前全部 SUGGESTED 绑定，逐项正反馈训练本地原型。 */
    suspend fun acceptAllSuggestions(): Int = applyAllSuggestions(accepted = true)

    /** 一键批量忽略当前全部 SUGGESTED 绑定，逐项负反馈训练本地原型。 */
    suspend fun rejectAllSuggestions(): Int = applyAllSuggestions(accepted = false)

    private suspend fun applyAllSuggestions(accepted: Boolean): Int = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val status = if (accepted) {
            FileCustomCategoryBinding.STATUS_ACCEPTED
        } else {
            FileCustomCategoryBinding.STATUS_REJECTED
        }
        var count = 0
        writeMutex.withLock {
            val suggested = listAllBindingRows().filter {
                it.status == FileCustomCategoryBinding.STATUS_SUGGESTED &&
                    it.fileId.isNotBlank() && it.categoryPath.isNotEmpty()
            }
            for (row in suggested) {
                val existing = dao.getBinding(row.fileId, row.categoryPath)
                dao.upsertBinding(
                    FileCustomCategoryEntity(
                        fileId = row.fileId,
                        categoryPath = row.categoryPath,
                        source = existing?.source?.takeIf { it.isNotBlank() } ?: SOURCE_USER,
                        confidence = if (accepted) 1.0 else 0.0,
                        memoryNote = existing?.memoryNote.orEmpty(),
                        status = status,
                        updatedAtMs = now
                    )
                )
                trainPrototypeLocked(row.fileId, row.categoryPath, accepted = accepted, nowMs = now)
                count++
            }
        }
        if (accepted) {
            try {
                propagateSeedsLocally(
                    seedAssignments = emptyList(),
                    policy = currentDirectoryPolicy(),
                    userCreatedPaths = loadUserCreatedPaths(),
                    maxTargets = 1_000
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "post-accept local propagation failed", t)
            }
        }
        count
    }

    suspend fun listFileIdsInCategory(
        categoryPath: String,
        includeDescendants: Boolean = true
    ): List<String> = withContext(Dispatchers.IO) {
        val path = CustomCategoryNode.normalizePath(categoryPath)
        if (path.isEmpty()) return@withContext emptyList()
        loadCategoryFileIds(path, includeDescendants)
    }

    suspend fun listAcceptedCategoriesForFile(fileId: String): List<String> = withContext(Dispatchers.IO) {
        if (fileId.isBlank()) return@withContext emptyList()
        dao.listAcceptedCategoryPathsForFile(fileId)
    }

    suspend fun listRelatedFiles(fileId: String, limit: Int = 3): List<RelatedFileBrief> =
        withContext(Dispatchers.IO) {
            val safeLimit = limit.coerceIn(0, 50)
            if (fileId.isBlank() || safeLimit == 0) return@withContext emptyList()
            val relations = dao.listRelationsForFile(fileId)
            val picked = ArrayList<FileRelationEntity>()
            val seenNeighbors = HashSet<String>()
            for (rel in relations) {
                val otherId = if (rel.srcFileId == fileId) rel.dstFileId else rel.srcFileId
                if (otherId.isBlank() || otherId == fileId || !seenNeighbors.add(otherId)) continue
                picked.add(rel)
                if (picked.size >= safeLimit) break
            }
            if (picked.isEmpty()) return@withContext emptyList()
            val otherIds = picked.map { if (it.srcFileId == fileId) it.dstFileId else it.srcFileId }
            val filesById = db.fileDao().listByIds(otherIds)
                .filter { (it.state == FILE_STATE_ACTIVE || it.state == FILE_STATE_MOVED) && !it.sensitiveFlag }
                .associateBy { it.fileId }
            picked.mapNotNull { rel ->
                val otherId = if (rel.srcFileId == fileId) rel.dstFileId else rel.srcFileId
                val file = filesById[otherId] ?: return@mapNotNull null
                RelatedFileBrief(
                    fileId = file.fileId,
                    displayName = file.displayName,
                    physicalPath = file.physicalPath,
                    sizeBytes = file.sizeBytes,
                    mtimeMs = file.mtimeMs,
                    relationType = rel.relationType,
                    weight = rel.weight,
                    reason = rel.reason
                )
            }
        }

    suspend fun listPendingSuggestions(limit: Int = 50): List<CustomCategorySuggestion> =
        withContext(Dispatchers.IO) {
            val safeLimit = limit.coerceIn(0, 200)
            if (safeLimit == 0) return@withContext emptyList()
            db.useReaderConnection { transactor ->
                transactor.usePrepared(
                    "SELECT file_id, category_path, confidence, memory_note FROM file_custom_categories " +
                        "WHERE status = ? ORDER BY confidence DESC, updated_at_ms DESC LIMIT ?"
                ) { stmt ->
                    stmt.bindText(1, FileCustomCategoryBinding.STATUS_SUGGESTED)
                    stmt.bindLong(2, safeLimit.toLong())
                    val result = ArrayList<CustomCategorySuggestion>()
                    while (stmt.step()) {
                        val fid = stmt.getText(0).orEmpty()
                        val path = stmt.getText(1).orEmpty()
                        if (fid.isEmpty() || path.isEmpty()) continue
                        result.add(
                            CustomCategorySuggestion(
                                fileId = fid,
                                categoryPath = path,
                                score = stmt.getDouble(2),
                                reason = stmt.getText(3).orEmpty().ifBlank { "本地原型匹配" }
                            )
                        )
                    }
                    result
                }
            }
        }

    // ------------------------------------------------------------------
    // 关系图重建 + 本地原型建议 / 意图聚类
    // ------------------------------------------------------------------

    /**
     * 重建文件关系图并清理历史遗留 SUGGESTED 推荐，不再生成弱 LOCAL_PROTO 推荐绑定。
     */
    suspend fun rebuildRelationsAndLocalSuggestions(maxFiles: Int = 400) = withContext(Dispatchers.IO) {
        val limit = maxFiles.coerceIn(1, 2000)
        pruneForbiddenAutoCategories(currentDirectoryPolicy(), loadUserCreatedPaths())
        val candidates = loadRecentNonSoftwareCandidates(limit)
        writeMutex.withLock {
            val staleSuggested = listAllBindingRows().filter {
                it.status == FileCustomCategoryBinding.STATUS_SUGGESTED
            }
            for (row in staleSuggested) {
                dao.deleteBinding(row.fileId, row.categoryPath)
            }
            var relationCount = 0
            if (candidates.isNotEmpty()) {
                val features = buildRelationFeatures(candidates.map { it.entity })
                val relations = relationEngine.buildRelations(features)
                for (chunk in relations.chunked(WRITE_CHUNK_SIZE)) {
                    dao.upsertRelations(chunk.map { it.toEntity() })
                }
                relationCount = relations.size
            }
            InSituDiagLog.info(
                InSituDiagLog.TAG_APP,
                "relations rebuilt without proto spam: files=${candidates.size}, relations=$relationCount, purgedSuggestions=${staleSuggested.size}"
            )
        }
    }

    /** 意图引导聚类：委托给全机精准自定义分类规则引擎，只复用用户已有分类并直接落盘 ACCEPTED。 */
    suspend fun runIntentClustering(userIntent: String, maxFiles: Int = 60): ClusterProposalResult =
        withContext(Dispatchers.IO) {
            val outcome = executePrecisionIndexing(
                targetCategoryPath = null,
                extraIntent = userIntent,
                collectAssignments = true
            )
            val report = outcome.report
            if (report.targetFolders == 0) {
                return@withContext ClusterProposalResult(
                    categories = emptyList(),
                    assignments = emptyList(),
                    relations = emptyList(),
                    fromOnlineModel = false,
                    errorMessage = report.message
                )
            }
            lastClusteringCandidates = emptyList()
            lastClusteringPreviewToken = null
            val hintsByPath = dao.listAllCategories().associate { it.categoryPath to it.memoryHint }
            val matchedPaths = outcome.assignments.map { it.categoryPath }.distinct().sorted()
            val proposedCategories = matchedPaths.map { path ->
                ProposedCustomCategory(path, hintsByPath[path].orEmpty())
            }
            ClusterProposalResult(
                categories = proposedCategories,
                assignments = outcome.assignments,
                relations = emptyList(),
                fromOnlineModel = report.usedOnlineRuleBoost,
                errorMessage = if (outcome.assignments.isEmpty()) report.message else null
            )
        }

    /**
     * 全机高精度自定义分类索引：
     * - 仅使用用户已有自定义分类（可选限定 targetCategoryPath 子树），绝不自造新文件夹；
     * - 清理目标文件夹下旧的 SUGGESTED 与非手动（source != USER）绑定（保留用户手动与 REJECTED），立即清除误归入截图；
     * - 100% 分页扫描 SQLite 全部 active/moved 非敏感非保护非模组文件（无 2000 上限）；
     * - 强相关命中直接写 STATUS_ACCEPTED（source = USER_INTENT_AUTO），绝不产生 SUGGESTED 推荐噪音。
     */
    suspend fun runPrecisionUserCategoryIndexing(
        targetCategoryPath: String? = null,
        extraIntent: String? = null
    ): PrecisionIndexReport = executePrecisionIndexing(
        targetCategoryPath = targetCategoryPath,
        extraIntent = extraIntent,
        collectAssignments = false
    ).report

    /** 分享收件箱轻量建议：仅按确定性规则匹配用户已有自定义分类，返回最佳 categoryPath。 */
    suspend fun suggestBestCategoryForSharedFile(
        displayName: String,
        extension: String,
        primaryCategory: String
    ): String? = withContext(Dispatchers.IO) {
        if (displayName.isBlank()) return@withContext null
        val entities = dao.listAllCategories()
        if (entities.isEmpty()) return@withContext null
        val prefs = loadUserPreferenceLines()
        val rules = entities.map {
            PrecisionCategoryRuleEngine.compileDeterministicRule(it.toDomain(fileCount = 0), prefs)
        }
        val candidate = IndexCandidateRow(
            fileId = "share-inbox-candidate",
            displayName = displayName,
            physicalPath = displayName,
            extension = extension,
            primaryCategory = primaryCategory
        )
        PrecisionCategoryRuleEngine.matchFile(candidate, rules)?.categoryPath
    }

    private data class PrecisionRunOutcome(
        val report: PrecisionIndexReport,
        val assignments: List<ProposedFileAssignment>
    )

    private class IndexedFileRow(
        val row: IndexCandidateRow,
        val contentHash: String
    )

    private data class AmbiguousCandidate(
        val item: IndexedFileRow,
        val priority: Int
    )

    private suspend fun executePrecisionIndexing(
        targetCategoryPath: String?,
        extraIntent: String?,
        collectAssignments: Boolean
    ): PrecisionRunOutcome = withContext(Dispatchers.IO) {
        val allEntities = dao.listAllCategories()
        val targetNorm = targetCategoryPath
            ?.let { CustomCategoryNode.normalizePath(it) }
            ?.takeIf { it.isNotEmpty() }
        val selectedEntities = if (targetNorm != null) {
            val prefix = "$targetNorm/"
            allEntities.filter { it.categoryPath == targetNorm || it.categoryPath.startsWith(prefix) }
        } else {
            allEntities
        }
        if (selectedEntities.isEmpty()) {
            return@withContext PrecisionRunOutcome(
                report = PrecisionIndexReport(
                    targetFolders = 0,
                    scannedFiles = 0,
                    matchedFiles = 0,
                    usedOnlineRuleBoost = false,
                    message = "请先点击「+ 新建分类」建立自定义文件夹并填写记忆备注，再执行智能归类。"
                ),
                assignments = emptyList()
            )
        }

        // 先强制同步最新落盘配置到网关，避免网关缓存空 activeProvider 导致 hasUsableApiKey 后判定失效。
        val cfg = try {
            aiStateStore.loadConfig().also { aiGateway.updateConfig(it) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            InSituDiagLog.warn(InSituDiagLog.TAG_APP, "reload ai config before precision index failed", t)
            aiGateway.currentConfig()
        }
        val hasOnlineKey = hasUsableApiKey()

        val targetNodes = selectedEntities.map { it.toDomain(fileCount = 0) }
        val basePrefs = loadUserPreferenceLines()
        val effectivePrefs = if (!extraIntent.isNullOrBlank()) basePrefs + extraIntent.trim() else basePrefs
        val baseRules = targetNodes.map {
            PrecisionCategoryRuleEngine.compileDeterministicRule(it, effectivePrefs)
        }

        var rules = baseRules
        var llmCalled = false
        var usedModel: String? = null
        var llmError: String? = null

        // Stage 1：在线 LLM 规则扩词（用户主动点击，跳过 D5 预演直接调用）
        if (hasOnlineKey) {
            val boost = try {
                PrecisionCategoryRuleEngine.enhanceRulesWithLlm(aiGateway, targetNodes, effectivePrefs)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "llm rule boost failed, fallback to local rules", t)
                null
            }
            if (boost != null) {
                if (boost.rules.isNotEmpty()) rules = boost.rules
                if (boost.calledOnlineModel) {
                    llmCalled = true
                    usedModel = boost.modelName ?: usedModel
                } else if (!boost.errorReason.isNullOrBlank()) {
                    llmError = boost.errorReason
                }
            } else {
                llmError = "RULE_BOOST_EXCEPTION"
            }
        }

        val rulesByPath = rules.associateBy { it.categoryPath }
        val targetPaths = rulesByPath.keys.toSet()
        val now = System.currentTimeMillis()

        writeMutex.withLock {
            // 清理目标分类下的 SUGGESTED 与非手动绑定（保留 USER 手动绑定与 REJECTED 负反馈）
            val toDelete = ArrayList<Pair<String, String>>()
            db.useReaderConnection { transactor ->
                transactor.usePrepared(
                    "SELECT file_id, category_path, status, source FROM file_custom_categories"
                ) { stmt ->
                    while (stmt.step()) {
                        val fid = stmt.getText(0).orEmpty()
                        val path = stmt.getText(1).orEmpty()
                        val status = stmt.getText(2).orEmpty()
                        val source = stmt.getText(3).orEmpty()
                        if (fid.isEmpty() || path !in targetPaths) continue
                        if (status == FileCustomCategoryBinding.STATUS_REJECTED) continue
                        if (status == FileCustomCategoryBinding.STATUS_SUGGESTED || source != SOURCE_USER) {
                            toDelete.add(fid to path)
                        }
                    }
                }
            }
            for ((fid, path) in toDelete) {
                dao.deleteBinding(fid, path)
            }
        }

        // Stage 2：全机分页扫描全部 active/moved 非敏感非保护非模组文件，无文件数上限。
        // 扫描与后续 LLM 网络请求均不持有 writeMutex，避免阻塞用户手动归类操作。
        var scannedFiles = 0
        val ruleMatchesByFile = LinkedHashMap<String, PrecisionMatch>()
        val ambiguousPool = ArrayList<AmbiguousCandidate>(AMBIGUOUS_POOL_LIMIT)
        val scanSql = "SELECT f.file_id, f.display_name, f.physical_path, f.extension, f.content_hash, " +
            "COALESCE(vc.primary_category, 'OTHER') FROM files f " +
            "LEFT JOIN virtual_classifications vc ON f.file_id = vc.file_id " +
            "WHERE f.state IN ('active','moved') AND f.sensitive_flag = 0 AND f.protected_flag = 0 " +
            "AND COALESCE(vc.primary_category, 'OTHER') != 'MOD_RESOURCE' " +
            "ORDER BY f.file_id ASC LIMIT $READ_PAGE_SIZE OFFSET ?"

        var offset = 0
        while (true) {
            val page = ArrayList<IndexedFileRow>(READ_PAGE_SIZE)
            db.useReaderConnection { transactor ->
                transactor.usePrepared(scanSql) { stmt ->
                    stmt.bindLong(1, offset.toLong())
                    while (stmt.step()) {
                        val fid = stmt.getText(0).orEmpty()
                        if (fid.isEmpty()) continue
                        val name = stmt.getText(1).orEmpty()
                        val physicalPath = stmt.getText(2).orEmpty()
                        val ext = stmt.getText(3).orEmpty().trim().trimStart('.').lowercase()
                            .ifBlank { name.substringAfterLast('.', "").lowercase() }
                        val hash = stmt.getText(4).orEmpty()
                        val primaryCat = stmt.getText(5).orEmpty().ifBlank { VirtualCategory.OTHER.wire }
                        page.add(
                            IndexedFileRow(
                                row = IndexCandidateRow(
                                    fileId = fid,
                                    displayName = name,
                                    physicalPath = physicalPath,
                                    extension = ext,
                                    primaryCategory = primaryCat
                                ),
                                contentHash = hash
                            )
                        )
                    }
                }
            }
            if (page.isEmpty()) break
            scannedFiles += page.size

            // 第一轮纯文件名/路径/格式匹配；未命中文档再按需补正文摘要二次匹配
            val pageMatches = HashMap<String, PrecisionMatch>()
            val needSnippet = ArrayList<IndexedFileRow>()
            for (item in page) {
                val match = PrecisionCategoryRuleEngine.matchFile(item.row, rules)
                if (match != null) {
                    pageMatches[item.row.fileId] = match
                } else if (item.contentHash.isNotBlank() &&
                    item.row.primaryCategory.uppercase() == VirtualCategory.DOCUMENT.wire
                ) {
                    needSnippet.add(item)
                }
            }

            if (needSnippet.isNotEmpty()) {
                val snippets = loadSnippetsByHashes(needSnippet.map { it.contentHash }.distinct())
                for (item in needSnippet) {
                    val snippet = snippets[item.contentHash].orEmpty()
                    if (snippet.isBlank()) continue
                    val match = PrecisionCategoryRuleEngine.matchFile(
                        item.row.copy(snippet = snippet.take(SNIPPET_MAX_CHARS)),
                        rules
                    )
                    if (match != null) pageMatches[item.row.fileId] = match
                }
            }

            for (item in page) {
                val match = pageMatches[item.row.fileId]
                if (match != null) {
                    ruleMatchesByFile.putIfAbsent(match.fileId, match)
                } else {
                    offerAmbiguousCandidate(ambiguousPool, item, rules)
                }
            }

            offset += page.size
            if (page.size < READ_PAGE_SIZE) break
        }

        // Stage 3：对全机筛出的最多 70 个模态合格模糊候选，分最多 2 批（每批 35）送在线大模型语义归类
        val poolHashes = ambiguousPool.map { it.item.contentHash }.filter { it.isNotBlank() }.distinct()
        val poolSnippets = if (hasOnlineKey && poolHashes.isNotEmpty()) {
            loadSnippetsByHashes(poolHashes)
        } else {
            emptyMap()
        }
        val ambiguousRows = ambiguousPool
            .sortedByDescending { it.priority }
            .map { candidate ->
                candidate.item.row.copy(
                    snippet = poolSnippets[candidate.item.contentHash].orEmpty().take(SNIPPET_MAX_CHARS)
                )
            }

        val llmMatchesByFile = LinkedHashMap<String, PrecisionMatch>()
        if (hasOnlineKey && ambiguousRows.isNotEmpty()) {
            for (chunk in ambiguousRows.chunked(LLM_SEMANTIC_BATCH_SIZE).take(MAX_LLM_SEMANTIC_CHUNKS)) {
                val semantic = try {
                    PrecisionCategoryRuleEngine.classifyAmbiguousBatchWithLlm(aiGateway, rules, chunk)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    InSituDiagLog.warn(InSituDiagLog.TAG_APP, "llm semantic batch failed", t)
                    null
                }
                if (semantic != null) {
                    if (semantic.calledOnlineModel) {
                        llmCalled = true
                        if (!semantic.modelName.isNullOrBlank()) usedModel = semantic.modelName
                    }
                    if (!semantic.errorReason.isNullOrBlank()) llmError = semantic.errorReason
                    for (match in semantic.matches) {
                        if (match.fileId !in ruleMatchesByFile) {
                            llmMatchesByFile.putIfAbsent(match.fileId, match)
                        }
                    }
                } else {
                    llmError = "SEMANTIC_BATCH_EXCEPTION"
                }
            }
        }

        // 统一落盘 STATUS_ACCEPTED（source = USER_INTENT_AUTO），手动绑定与 REJECTED 永不覆盖
        val (ruleMatches, llmMatches) = writeMutex.withLock {
            val protectedPairs = loadProtectedBindingPairs()
            val validRule = ruleMatchesByFile.values.filter {
                it.categoryPath in targetPaths && bindingKey(it.fileId, it.categoryPath) !in protectedPairs
            }
            val ruleFileIds = validRule.mapTo(HashSet()) { it.fileId }
            val validLlm = llmMatchesByFile.values.filter {
                it.fileId !in ruleFileIds && it.categoryPath in targetPaths &&
                    bindingKey(it.fileId, it.categoryPath) !in protectedPairs
            }
            val entities = (validRule + validLlm).map { it.toEntity(rulesByPath, now) }
            for (chunk in entities.chunked(WRITE_CHUNK_SIZE)) {
                dao.upsertBindings(chunk)
            }
            validRule to validLlm
        }

        val totalMatched = (ruleMatches.map { it.fileId } + llmMatches.map { it.fileId }).toSet().size
        val reportedAssignments = if (collectAssignments) {
            (ruleMatches + llmMatches).map { match ->
                val entity = match.toEntity(rulesByPath, now)
                ProposedFileAssignment(
                    fileId = entity.fileId,
                    categoryPath = entity.categoryPath,
                    memoryNote = entity.memoryNote,
                    reason = entity.memoryNote,
                    confidence = entity.confidence
                )
            }
        } else {
            emptyList()
        }

        val message = when {
            llmCalled -> "已调用在线模型（${usedModel ?: "BYOK"}）扫遍全机 $scannedFiles 个文件：" +
                "精准归入 $totalMatched 个文件（规则 ${ruleMatches.size} + 大模型语义 ${llmMatches.size}）"
            hasOnlineKey -> "在线模型调用未成功（${llmError ?: "UNKNOWN"}），" +
                "已用本地精准规则扫遍全机 $scannedFiles 个文件，归入 ${ruleMatches.size} 个文件"
            else -> "未绑定在线模型，已用本地精准规则扫遍全机 $scannedFiles 个文件，归入 ${ruleMatches.size} 个文件"
        }
        InSituDiagLog.info(
            InSituDiagLog.TAG_APP,
            "precision index done: folders=${targetNodes.size}, scanned=$scannedFiles, " +
                "ruleHits=${ruleMatches.size}, llmHits=${llmMatches.size}, " +
                "llmCalled=$llmCalled, model=$usedModel, llmError=$llmError"
        )
        PrecisionRunOutcome(
            report = PrecisionIndexReport(
                targetFolders = rules.size,
                scannedFiles = scannedFiles,
                matchedFiles = totalMatched,
                usedOnlineRuleBoost = llmCalled,
                message = message
            ),
            assignments = reportedAssignments
        )
    }

    private fun offerAmbiguousCandidate(
        pool: MutableList<AmbiguousCandidate>,
        item: IndexedFileRow,
        rules: List<UserCategoryRule>
    ) {
        val eligibleRules = rules.filter { PrecisionCategoryRuleEngine.isModalityEligible(item.row, it) }
        if (eligibleRules.isEmpty()) return
        val priority = ambiguousPriority(item.row)
        if (pool.size < AMBIGUOUS_POOL_LIMIT) {
            pool.add(AmbiguousCandidate(item, priority))
            return
        }
        var minIndex = 0
        for (index in 1 until pool.size) {
            if (pool[index].priority < pool[minIndex].priority) minIndex = index
        }
        if (priority > pool[minIndex].priority) {
            pool[minIndex] = AmbiguousCandidate(item, priority)
        }
    }

    private fun ambiguousPriority(row: IndexCandidateRow): Int {
        val pathLower = row.physicalPath.replace('\\', '/').lowercase()
        val baseName = row.displayName.substringBeforeLast('.')
        var score = 0
        if (SYSTEM_NOISE_PATH_MARKERS.none { pathLower.contains(it) }) score += 6 else score -= 10
        if (baseName.length >= 3 && !HEX_LIKE_NAME_REGEX.containsMatchIn(baseName)) score += 4
        if (baseName.any { it.code in 0x4E00..0x9FFF }) score += 3
        if (CAMERA_NAME_PREFIXES.none { row.displayName.startsWith(it, ignoreCase = true) }) score += 2
        if (row.snippet.isNotBlank()) score += 2
        return score
    }

    private suspend fun loadProtectedBindingPairs(): HashSet<String> {
        val protectedPairs = HashSet<String>()
        db.useReaderConnection { transactor ->
            transactor.usePrepared(
                "SELECT file_id, category_path FROM file_custom_categories WHERE status = ? OR source = ?"
            ) { stmt ->
                stmt.bindText(1, FileCustomCategoryBinding.STATUS_REJECTED)
                stmt.bindText(2, SOURCE_USER)
                while (stmt.step()) {
                    val fid = stmt.getText(0).orEmpty()
                    val path = stmt.getText(1).orEmpty()
                    if (fid.isNotEmpty() && path.isNotEmpty()) protectedPairs.add(bindingKey(fid, path))
                }
            }
        }
        return protectedPairs
    }

    private fun PrecisionMatch.toEntity(
        rulesByPath: Map<String, UserCategoryRule>,
        now: Long
    ): FileCustomCategoryEntity {
        val confidence = (score / 8.0).coerceIn(0.5, 1.0)
        return FileCustomCategoryEntity(
            fileId = fileId,
            categoryPath = categoryPath,
            source = SOURCE_USER_INTENT_AUTO,
            confidence = confidence,
            memoryNote = reason.ifBlank { rulesByPath[categoryPath]?.memoryHint.orEmpty() },
            status = FileCustomCategoryBinding.STATUS_ACCEPTED,
            updatedAtMs = now
        )
    }

    private suspend fun loadSnippetsByHashes(hashes: List<String>): Map<String, String> {
        if (hashes.isEmpty()) return emptyMap()
        val result = HashMap<String, String>(hashes.size)
        db.useReaderConnection { transactor ->
            for (chunk in hashes.chunked(SQL_IN_CHUNK_SIZE)) {
                val placeholders = chunk.joinToString(",") { "?" }
                transactor.usePrepared(
                    "SELECT content_hash, normalized_text FROM content_blobs WHERE content_hash IN ($placeholders)"
                ) { stmt ->
                    chunk.forEachIndexed { idx, hash -> stmt.bindText(idx + 1, hash) }
                    while (stmt.step()) {
                        val hash = stmt.getText(0).orEmpty()
                        val text = stmt.getText(1).orEmpty()
                        if (hash.isNotEmpty() && text.isNotBlank()) result[hash] = text
                    }
                }
            }
        }
        return result
    }

    /** D5 外发预演确认后，解析该预演对应的真实模型返回并持久化同一批分类与建议。 */
    suspend fun confirmIntentClusteringPreview(previewToken: String): ClusterProposalResult =
        withContext(Dispatchers.IO) {
            val candidates = lastClusteringCandidates
            if (candidates.isEmpty() || lastClusteringPreviewToken != previewToken) {
                return@withContext ClusterProposalResult(
                    categories = emptyList(),
                    assignments = emptyList(),
                    relations = emptyList(),
                    fromOnlineModel = false,
                    errorMessage = "外发预演已失效，请重新发起智能归类。"
                )
            }
            val policy = currentDirectoryPolicy()
            val userCreatedPaths = loadUserCreatedPaths()
            lastClusteringPreviewToken = null
            lastClusteringCandidates = emptyList()
            when (val aiResult = aiGateway.confirmPreview(previewToken)) {
                is AiResult.Success -> {
                    val parsed = clusterer.parseProposalFromText(aiResult.content, candidates, policy, userCreatedPaths)
                    if (parsed.categories.isEmpty() && parsed.assignments.isEmpty()) {
                        val fallback = clusterer.proposeOfflineFallback(
                            existingCategories = listAllCategories(),
                            files = candidates,
                            policy = policy,
                            userPreferences = loadUserPreferenceLines()
                        )
                        val (persistedCategories, persistedAssignments) =
                            persistClusterProposal(fallback, policy, userCreatedPaths)
                        val propagated = try {
                            propagateSeedsLocally(persistedAssignments, policy, userCreatedPaths)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            InSituDiagLog.warn(InSituDiagLog.TAG_APP, "local seed propagation failed", t)
                            emptyList()
                        }
                        val total = persistedAssignments.size + propagated.size
                        fallback.copy(
                            categories = persistedCategories,
                            assignments = persistedAssignments + propagated,
                            errorMessage = "模型返回格式不完整，已自动切换本地智能归类：共推荐 ${total} 个文件"
                        )
                    } else {
                        val (persistedCategories, persistedAssignments) =
                            persistClusterProposal(parsed, policy, userCreatedPaths)
                        val propagated = try {
                            propagateSeedsLocally(persistedAssignments, policy, userCreatedPaths)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            InSituDiagLog.warn(InSituDiagLog.TAG_APP, "local seed propagation failed", t)
                            emptyList()
                        }
                        parsed.copy(
                            categories = persistedCategories,
                            assignments = persistedAssignments + propagated
                        )
                    }
                }
                is AiResult.BlockedLocalOnly -> ClusterProposalResult(
                    emptyList(), emptyList(), emptyList(), fromOnlineModel = false,
                    errorMessage = "隐私防火墙已拦截外发（${aiResult.reason.take(60)}），请调整候选后重试。"
                )
                is AiResult.BudgetBlocked -> ClusterProposalResult(
                    emptyList(), emptyList(), emptyList(), fromOnlineModel = false,
                    errorMessage = "Token 预算额度已触发熔断，请稍后重试。"
                )
                is AiResult.Failed -> ClusterProposalResult(
                    emptyList(), emptyList(), emptyList(), fromOnlineModel = false,
                    errorMessage = aiResult.userMessage
                )
                is AiResult.PreviewRequired -> ClusterProposalResult(
                    emptyList(), emptyList(), emptyList(), fromOnlineModel = false,
                    errorMessage = "首次/强制外发需确认预演，请重新发起智能归类。"
                )
            }
        }

    /** 持久化聚类提案，返回实际写入的分类与绑定（被策略过滤的条目不会进入返回值）。 */
    private suspend fun persistClusterProposal(
        result: ClusterProposalResult,
        policy: DirectoryCategoryPolicy,
        userCreatedPaths: Set<String>
    ): Pair<List<ProposedCustomCategory>, List<ProposedFileAssignment>> = withContext(Dispatchers.IO) {
        val createdBy = if (result.fromOnlineModel) SOURCE_AI else SOURCE_LOCAL
        val bindingSource = if (result.fromOnlineModel) "AI_CLUSTER" else "LOCAL_CLUSTER"
        val persistedCategories = LinkedHashMap<String, ProposedCustomCategory>()
        val persistedAssignments = ArrayList<ProposedFileAssignment>()
        writeMutex.withLock {
            pruneForbiddenAutoCategoriesLocked(policy, userCreatedPaths)
            for (category in result.categories) {
                val path = CustomCategoryNode.normalizePath(category.categoryPath)
                if (path.isEmpty() || isForbiddenBaseOrSourceCategory(path, policy, userCreatedPaths)) continue
                upsertCategoryTreeLocked(path, category.memoryHint, createdBy)
                persistedCategories.putIfAbsent(path, ProposedCustomCategory(path, category.memoryHint))
            }
            val now = System.currentTimeMillis()
            val writtenFiles = HashSet<String>()
            for (assignment in result.assignments) {
                val path = CustomCategoryNode.normalizePath(assignment.categoryPath)
                if (path.isEmpty() || isForbiddenBaseOrSourceCategory(path, policy, userCreatedPaths) ||
                    assignment.fileId.isBlank()
                ) continue
                if (!writtenFiles.add(assignment.fileId)) continue
                upsertCategoryTreeLocked(path, memoryHint = "", createdBy = createdBy)
                persistedCategories.putIfAbsent(path, ProposedCustomCategory(path, ""))
                deleteSuggestedBindingsForFileLocked(assignment.fileId)
                val existingBinding = dao.getBinding(assignment.fileId, path)
                if (existingBinding?.status == FileCustomCategoryBinding.STATUS_ACCEPTED ||
                    existingBinding?.status == FileCustomCategoryBinding.STATUS_REJECTED
                ) {
                    continue
                }
                dao.upsertBinding(
                    FileCustomCategoryEntity(
                        fileId = assignment.fileId,
                        categoryPath = path,
                        source = bindingSource,
                        confidence = assignment.confidence.coerceIn(0.0, 1.0),
                        memoryNote = assignment.reason.ifBlank { assignment.memoryNote },
                        status = FileCustomCategoryBinding.STATUS_SUGGESTED,
                        updatedAtMs = now
                    )
                )
                persistedAssignments.add(assignment.copy(categoryPath = path))
            }
            val semanticEdges = result.relations.mapNotNull { rel ->
                if (rel.srcFileId.isBlank() || rel.dstFileId.isBlank() || rel.srcFileId == rel.dstFileId) {
                    null
                } else {
                    FileRelationEntity(
                        srcFileId = minOf(rel.srcFileId, rel.dstFileId),
                        dstFileId = maxOf(rel.srcFileId, rel.dstFileId),
                        relationType = RELATION_SEMANTIC_CLUSTER,
                        weight = 0.65,
                        reason = rel.reason
                    )
                }
            }.distinctBy { it.srcFileId to it.dstFileId }
            for (chunk in semanticEdges.chunked(WRITE_CHUNK_SIZE)) {
                dao.upsertRelations(chunk)
            }
        }
        persistedCategories.values.toList() to persistedAssignments
    }

    /** 零 Token 全机传播：以语义原型 + 关系图把聚类种子扩散到尚未绑定的用户文件。 */
    private suspend fun propagateSeedsLocally(
        seedAssignments: List<ProposedFileAssignment>,
        policy: DirectoryCategoryPolicy,
        userCreatedPaths: Set<String>,
        maxTargets: Int = 2000
    ): List<ProposedFileAssignment> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val prototypesByPath = LinkedHashMap<String, TagPrototype>()
        for (entity in dao.listAllPrototypes()) {
            val proto = entity.toDomain() ?: continue
            val path = CustomCategoryNode.normalizePath(proto.categoryPath)
            if (path.isNotEmpty()) prototypesByPath[path] = proto.copy(categoryPath = path)
        }
        // 用户自建分类（含刚更新的 memoryHint）立即参与全机匹配。
        for (cat in dao.listAllCategories()) {
            if (!cat.createdBy.equals(CustomCategoryNode.CREATED_BY_USER, ignoreCase = true)) continue
            val path = CustomCategoryNode.normalizePath(cat.categoryPath)
            if (path.isEmpty()) continue
            prototypesByPath[path] = prototypeLearner.seedFromCategoryDefinition(
                existing = prototypesByPath[path],
                categoryPath = path,
                memoryHint = cat.memoryHint,
                nowMs = now
            )
        }
        val seedFiles = ArrayList<FileEntity>()
        for (assignment in seedAssignments) {
            val path = CustomCategoryNode.normalizePath(assignment.categoryPath)
            if (path.isEmpty() || isForbiddenBaseOrSourceCategory(path, policy, userCreatedPaths)) continue
            val file = db.fileDao().getById(assignment.fileId) ?: continue
            seedFiles.add(file)
            prototypesByPath[path] = prototypeLearner.recordFeedback(
                existing = prototypesByPath[path],
                categoryPath = path,
                feature = file.toRelationFeature(emptySet(), snippet = ""),
                accepted = true,
                nowMs = now
            )
        }
        val prototypes = prototypesByPath.values.filter {
            !isForbiddenBaseOrSourceCategory(it.categoryPath, policy, userCreatedPaths)
        }
        if (prototypes.isEmpty()) return@withContext emptyList()

        val bindingRows = listAllBindingRows()
        val boundFileIds = bindingRows.mapTo(HashSet()) { it.fileId } +
            seedAssignments.mapTo(HashSet()) { it.fileId }
        val targetFiles = loadRecentNonSoftwareCandidates(maxTargets.coerceIn(1, 2_000))
            .map { it.entity }
            .filter { it.fileId !in boundFileIds }
        if (targetFiles.isEmpty()) return@withContext emptyList()

        val features = buildRelationFeatures(targetFiles)
        val seedFeatureFiles = seedFiles.take(MAX_SEED_GRAPH_FILES)
        val graphFeatures = features + seedFeatureFiles.map { it.toRelationFeature(emptySet(), snippet = "") }
        val relations = ArrayList<me.insitu.files.core.domain.custom.FileRelation>()
        for (chunk in graphFeatures.chunked(LOCAL_GRAPH_CHUNK_SIZE)) {
            relations.addAll(relationEngine.buildRelations(chunk))
        }
        if (relations.isNotEmpty()) {
            for (chunk in relations.chunked(WRITE_CHUNK_SIZE)) {
                dao.upsertRelations(chunk.map { it.toEntity() })
            }
        }

        val neighborCategories = HashMap<String, Set<String>>()
        for (feature in features) neighborCategories[feature.fileId] = feature.acceptedCategories
        for (assignment in seedAssignments) {
            val path = CustomCategoryNode.normalizePath(assignment.categoryPath)
            if (path.isNotEmpty() && !isForbiddenBaseOrSourceCategory(path, policy, userCreatedPaths)) {
                neighborCategories[assignment.fileId] = setOf(path)
            }
        }
        val rejectedByFile = HashMap<String, MutableSet<String>>()
        for (row in bindingRows) {
            if (row.status == FileCustomCategoryBinding.STATUS_REJECTED) {
                rejectedByFile.getOrPut(row.fileId) { HashSet() }.add(row.categoryPath)
            }
        }

        val suggestions = ArrayList<FileCustomCategoryEntity>()
        val propagated = ArrayList<ProposedFileAssignment>()
        val seenFileIds = HashSet<String>()
        for (feature in features) {
            if (!seenFileIds.add(feature.fileId)) continue
            val best = prototypeLearner.predict(
                feature = feature,
                prototypes = prototypes,
                relations = relations,
                neighborCategories = neighborCategories,
                rejectedCategories = rejectedByFile[feature.fileId].orEmpty(),
                maxResults = 1,
                minScore = LOCAL_PROPAGATION_MIN_SCORE
            ).firstOrNull {
                !isForbiddenBaseOrSourceCategory(it.categoryPath, policy, userCreatedPaths)
            } ?: continue
            suggestions.add(
                FileCustomCategoryEntity(
                    fileId = best.fileId,
                    categoryPath = best.categoryPath,
                    source = SOURCE_LOCAL_PROPAGATED,
                    confidence = best.score,
                    memoryNote = best.reason,
                    status = FileCustomCategoryBinding.STATUS_SUGGESTED,
                    updatedAtMs = now
                )
            )
            propagated.add(
                ProposedFileAssignment(
                    fileId = best.fileId,
                    categoryPath = best.categoryPath,
                    memoryNote = best.reason,
                    reason = best.reason,
                    confidence = best.score
                )
            )
        }
        for (chunk in suggestions.chunked(WRITE_CHUNK_SIZE)) {
            dao.upsertBindings(chunk)
        }
        InSituDiagLog.info(
            InSituDiagLog.TAG_APP,
            "local seed propagation done: targets=${features.size}, relations=${relations.size}, suggestions=${propagated.size}"
        )
        propagated
    }

    private suspend fun pruneForbiddenAutoCategories(
        policy: DirectoryCategoryPolicy,
        userCreatedPaths: Set<String>
    ) = withContext(Dispatchers.IO) {
        writeMutex.withLock { pruneForbiddenAutoCategoriesLocked(policy, userCreatedPaths) }
    }

    /** 清理旧的非法自动分类（如「专题目录/image」），仅在其树下 0 ACCEPTED 文件时执行，绝不触碰用户自建分类。 */
    private suspend fun pruneForbiddenAutoCategoriesLocked(
        policy: DirectoryCategoryPolicy,
        userCreatedPaths: Set<String>
    ) {
        val acceptedPaths = loadAcceptedPathsByFile().values.flatten().toSet()
        val forbidden = dao.listAllCategories().filter { cat ->
            cat.createdBy.uppercase() != CustomCategoryNode.CREATED_BY_USER &&
                isForbiddenBaseOrSourceCategory(cat.categoryPath, policy, userCreatedPaths) &&
                acceptedPaths.none { it == cat.categoryPath || it.startsWith("${cat.categoryPath}/") }
        }
        for (cat in forbidden) {
            dao.deleteCategoryAndBindings(cat.categoryPath)
        }
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private suspend fun upsertCategoryTreeLocked(normalizedLeaf: String, memoryHint: String, createdBy: String) {
        val segments = normalizedLeaf.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return
        val existing = dao.listAllCategories().associateBy { it.categoryPath }
        val prototypes = dao.listAllPrototypes().associateBy { it.categoryPath }
        val now = System.currentTimeMillis()
        val toUpsert = ArrayList<CustomCategoryEntity>()
        for (index in segments.indices) {
            val prefix = segments.subList(0, index + 1).joinToString("/")
            val isLeaf = index == segments.lastIndex
            val prev = existing[prefix]
            val effectiveHint = if (isLeaf) memoryHint else ""
            when {
                prev == null -> {
                    val node = CustomCategoryNode.fromRawPath(
                        raw = prefix,
                        memoryHint = effectiveHint,
                        createdBy = createdBy,
                        createdAtMs = now
                    )
                    if (node != null) {
                        toUpsert.add(node.toEntity())
                        val seeded = prototypeLearner.seedFromCategoryDefinition(
                            existing = prototypes[prefix]?.toDomain(),
                            categoryPath = prefix,
                            memoryHint = effectiveHint,
                            nowMs = now
                        )
                        dao.upsertPrototype(seeded.toEntity())
                    }
                }
                isLeaf && memoryHint.isNotBlank() && prev.memoryHint != memoryHint -> {
                    toUpsert.add(prev.copy(memoryHint = memoryHint))
                    val seeded = prototypeLearner.seedFromCategoryDefinition(
                        existing = prototypes[prefix]?.toDomain(),
                        categoryPath = prefix,
                        memoryHint = memoryHint,
                        nowMs = now
                    )
                    dao.upsertPrototype(seeded.toEntity())
                }
            }
        }
        if (toUpsert.isNotEmpty()) dao.upsertCategories(toUpsert)
    }

    private suspend fun trainPrototypeLocked(fileId: String, categoryPath: String, accepted: Boolean, nowMs: Long) {
        val entity = db.fileDao().getById(fileId) ?: return
        val existing = dao.listAllPrototypes()
            .firstOrNull { it.categoryPath == categoryPath }
            ?.toDomain()
        val updated = prototypeLearner.recordFeedback(
            existing = existing,
            categoryPath = categoryPath,
            feature = entity.toRelationFeature(emptySet(), snippet = ""),
            accepted = accepted,
            nowMs = nowMs
        )
        dao.upsertPrototype(updated.toEntity())
    }

    private suspend fun loadCategoryFileIds(categoryPath: String, includeDescendants: Boolean): List<String> {
        val paths = if (includeDescendants) {
            val prefix = "$categoryPath/"
            (dao.listAllCategories().map { it.categoryPath }.filter { it == categoryPath || it.startsWith(prefix) } +
                categoryPath).distinct()
        } else {
            listOf(categoryPath)
        }
        val ids = LinkedHashSet<String>()
        for (path in paths) {
            var offset = 0
            while (true) {
                val page = dao.listFilesInCategory(path, READ_PAGE_SIZE, offset)
                ids.addAll(page.map { it.fileId })
                if (page.size < READ_PAGE_SIZE) break
                offset += READ_PAGE_SIZE
            }
        }
        return ids.toList()
    }

    private suspend fun loadRecentNonSoftwareCandidates(
        limit: Int,
        stratified: Boolean = false
    ): List<CandidateFile> {
        val safeLimit = limit.coerceAtLeast(1)
        val pool = db.fileDao().listFtsVisible((safeLimit * 3).coerceAtMost(MAX_SCAN_POOL), 0)
        if (pool.isEmpty()) return emptyList()
        val classifications = pool.map { it.fileId }.chunked(500)
            .flatMap { db.classificationDao().listByFileIds(it) }
            .associateBy { it.fileId }
        val eligible = pool.asSequence()
            .filter { isNonSoftwareUserFile(it, classifications[it.fileId], allowApk = stratified) }
            .map { CandidateFile(it, classifications[it.fileId]?.primaryCategory.orEmpty()) }
            .toList()
        return if (stratified) stratifyCandidates(eligible, safeLimit) else eligible.take(safeLimit)
    }

    /** 分层抽样：避免 mtime DESC 只取到相机相册，确保文档 / 压缩包 / 专题目录 / 非相机媒体都有代表。 */
    private fun stratifyCandidates(pool: List<CandidateFile>, limit: Int): List<CandidateFile> {
        val scale = (limit / 60.0).coerceIn(0.1, 1.0)
        val document = pool.filter {
            it.primaryCategory.equals(VirtualCategory.DOCUMENT.wire, ignoreCase = true)
        }.take((25 * scale).toInt().coerceAtLeast(1))
        val archiveOrApk = pool.filter {
            val cat = it.primaryCategory.uppercase()
            cat == VirtualCategory.ARCHIVE.wire || cat == VirtualCategory.APK.wire
        }.take((10 * scale).toInt().coerceAtLeast(1))
        val meaningfulDir = pool.filter { isMeaningfulDir(parentDirName(it.entity)) }
            .take((15 * scale).toInt().coerceAtLeast(1))
        val nonCameraMedia = pool.filter { candidate ->
            val cat = candidate.primaryCategory.uppercase()
            val name = candidate.entity.displayName
            cat in setOf(VirtualCategory.AUDIO.wire, VirtualCategory.VIDEO.wire, VirtualCategory.IMAGE.wire) &&
                CAMERA_NAME_PREFIXES.none { name.startsWith(it, ignoreCase = true) }
        }.take((10 * scale).toInt().coerceAtLeast(1))
        val buckets = listOf(document, archiveOrApk, meaningfulDir, nonCameraMedia)
        val seen = HashSet<String>()
        val ordered = ArrayList<CandidateFile>(limit)
        var index = 0
        while (ordered.size < limit) {
            var added = false
            for (bucket in buckets) {
                if (index >= bucket.size) continue
                if (seen.add(bucket[index].entity.fileId)) {
                    ordered.add(bucket[index])
                    added = true
                    if (ordered.size >= limit) break
                }
            }
            if (!added) break
            index++
        }
        if (ordered.size < limit) {
            for (item in pool) {
                if (ordered.size >= limit) break
                if (seen.add(item.entity.fileId)) ordered.add(item)
            }
        }
        return ordered
    }

    private fun parentDirName(file: FileEntity): String =
        file.physicalPath.substringBeforeLast('/', "").substringAfterLast('/', "")

    private fun isNonSoftwareUserFile(
        file: FileEntity,
        classification: VirtualClassificationEntity?,
        allowApk: Boolean = false
    ): Boolean {
        if (file.sensitiveFlag) return false
        if (file.protectedFlag) return false
        val primary = classification?.primaryCategory?.trim()?.uppercase().orEmpty()
        if (primary == VirtualCategory.MOD_RESOURCE.wire) return false
        if (!allowApk && primary == VirtualCategory.APK.wire) return false
        val resourceType = classification?.resourceType.orEmpty()
        if (!allowApk && resourceType.isNotBlank() && !resourceType.equals("unknown", ignoreCase = true)) return false
        return true
    }

    private suspend fun buildRelationFeatures(files: List<FileEntity>): List<RelationFileFeature> {
        val acceptedByFile = loadAcceptedPathsByFile()
        val snippets = loadSnippetsByFileId(files)
        return files.map { file ->
            file.toRelationFeature(acceptedByFile[file.fileId].orEmpty(), snippets[file.fileId].orEmpty())
        }
    }

    private fun FileEntity.toRelationFeature(categories: Set<String>, snippet: String): RelationFileFeature =
        RelationFileFeature(
            fileId = fileId,
            displayName = displayName,
            parentDir = physicalPath.substringBeforeLast('/', ""),
            extension = normalizedExtension(this),
            sourceTag = sourceTag,
            mtimeMs = mtimeMs,
            snippet = snippet,
            acceptedCategories = categories
        )

    private suspend fun loadAcceptedPathsByFile(): Map<String, Set<String>> {
        val map = HashMap<String, MutableSet<String>>()
        db.useReaderConnection { transactor ->
            transactor.usePrepared("SELECT file_id, category_path FROM file_custom_categories WHERE status = ?") { stmt ->
                stmt.bindText(1, FileCustomCategoryBinding.STATUS_ACCEPTED)
                while (stmt.step()) {
                    val fid = stmt.getText(0).orEmpty()
                    val path = stmt.getText(1).orEmpty()
                    if (fid.isNotEmpty() && path.isNotEmpty()) {
                        map.getOrPut(fid) { HashSet() }.add(path)
                    }
                }
            }
        }
        return map
    }

    private suspend fun loadSnippetsByFileId(files: List<FileEntity>): Map<String, String> {
        val result = HashMap<String, String>()
        for (file in files) {
            val hash = file.contentHash ?: continue
            val text = try {
                db.contentBlobDao().getByHash(hash)?.normalizedText
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                null
            }?.take(SNIPPET_MAX_CHARS)
            if (!text.isNullOrBlank()) result[file.fileId] = text
        }
        return result
    }

    private suspend fun listAllBindingRows(): List<BindingRow> = db.useReaderConnection { transactor ->
        transactor.usePrepared("SELECT file_id, category_path, status FROM file_custom_categories") { stmt ->
            val rows = ArrayList<BindingRow>()
            while (stmt.step()) {
                rows.add(
                    BindingRow(
                        fileId = stmt.getText(0).orEmpty(),
                        categoryPath = stmt.getText(1).orEmpty(),
                        status = stmt.getText(2).orEmpty()
                    )
                )
            }
            rows
        }
    }

    private suspend fun currentDirectoryPolicy(): DirectoryCategoryPolicy = try {
        aiStateStore.loadConfig().directoryCategoryPolicy
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        DirectoryCategoryPolicy.THEME_ONLY
    }

    private suspend fun loadUserPreferenceLines(): List<String> = try {
        db.userPreferenceDao().listAll(40).map {
            "[${it.keyTopic}] ${it.ruleText}" +
                if (it.targetCategoryPath.isNotBlank()) " -> ${it.targetCategoryPath}" else ""
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        emptyList()
    }

    private suspend fun loadUserCreatedPaths(): Set<String> = try {
        dao.listAllCategories()
            .filter { it.createdBy.equals(CustomCategoryNode.CREATED_BY_USER, ignoreCase = true) }
            .map { it.categoryPath }
            .toSet()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        emptySet()
    }

    private suspend fun hasUsableApiKey(): Boolean {
        val config = try {
            aiStateStore.loadConfig()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return false
        }
        if (config.paused || config.userGlobalLocalOnly) return false
        val providerId = config.activeProvider?.id?.takeIf { it.isNotBlank() } ?: return false
        val key = try {
            aiStateStore.readApiKey(providerId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            null
        } ?: return false
        return try {
            key.isNotEmpty() && key.any { !it.isWhitespace() }
        } finally {
            key.fill('\u0000')
        }
    }

    private fun normalizedExtension(file: FileEntity): String =
        file.extension.trim().trimStart('.').ifBlank { file.displayName.substringAfterLast('.', "") }.lowercase()

    private fun bindingKey(fileId: String, categoryPath: String): String = "$fileId\u0000$categoryPath"

    /** 清理同一 fileId 的旧 SUGGESTED 绑定，确保每个文件至多一条待确认推荐。 */
    private suspend fun deleteSuggestedBindingsForFileLocked(fileId: String, keepPath: String? = null) {
        if (fileId.isBlank()) return
        for (row in dao.listCategoriesForFile(fileId)) {
            if (row.status == FileCustomCategoryBinding.STATUS_SUGGESTED && row.categoryPath != keepPath) {
                dao.deleteBinding(fileId, row.categoryPath)
            }
        }
    }

    private data class CandidateFile(val entity: FileEntity, val primaryCategory: String)

    private data class BindingRow(val fileId: String, val categoryPath: String, val status: String)

    private fun CustomCategoryEntity.toDomain(fileCount: Int): CustomCategoryNode = CustomCategoryNode(
        categoryPath = categoryPath,
        parentPath = parentPath,
        displayName = displayName,
        memoryHint = memoryHint,
        createdBy = createdBy,
        sortOrder = sortOrder,
        fileCount = fileCount,
        createdAtMs = createdAtMs
    )

    private fun CustomCategoryNode.toEntity(): CustomCategoryEntity = CustomCategoryEntity(
        categoryPath = categoryPath,
        parentPath = parentPath,
        displayName = displayName,
        memoryHint = memoryHint,
        createdBy = createdBy,
        sortOrder = sortOrder,
        fileCount = fileCount,
        createdAtMs = createdAtMs
    )

    private fun me.insitu.files.core.domain.custom.FileRelation.toEntity(): FileRelationEntity =
        FileRelationEntity(
            srcFileId = srcFileId,
            dstFileId = dstFileId,
            relationType = relationType,
            weight = weight,
            reason = reason
        )

    private fun TagPrototypeEntity.toDomain(): TagPrototype? = try {
        TagPrototype(
            categoryPath = categoryPath,
            keywordWeights = json.decodeFromString<Map<String, Double>>(keywordWeightsJson),
            extWeights = json.decodeFromString<Map<String, Double>>(extWeightsJson),
            sourceWeights = json.decodeFromString<Map<String, Double>>(sourceWeightsJson),
            positiveCount = positiveCount,
            negativeCount = negativeCount,
            updatedAtMs = updatedAtMs
        )
    } catch (t: Throwable) {
        null
    }

    private fun TagPrototype.toEntity(): TagPrototypeEntity = TagPrototypeEntity(
        categoryPath = categoryPath,
        keywordWeightsJson = runCatching { json.encodeToString(keywordWeights) }.getOrDefault("{}"),
        extWeightsJson = runCatching { json.encodeToString(extWeights) }.getOrDefault("{}"),
        sourceWeightsJson = runCatching { json.encodeToString(sourceWeights) }.getOrDefault("{}"),
        positiveCount = positiveCount,
        negativeCount = negativeCount,
        updatedAtMs = updatedAtMs
    )

    companion object {
        private const val SOURCE_USER: String = "USER"
        private const val SOURCE_USER_INTENT_AUTO: String = "USER_INTENT_AUTO"
        private const val SOURCE_LOCAL_PROTO: String = "LOCAL_PROTO"
        private const val SOURCE_LOCAL_PROPAGATED: String = "LOCAL_PROPAGATED"
        private const val SOURCE_LOCAL: String = "LOCAL"
        private const val SOURCE_AI: String = "AI"
        private const val LOCAL_GRAPH_CHUNK_SIZE: Int = 400
        private const val MAX_SEED_GRAPH_FILES: Int = 60
        private const val LOCAL_PROPAGATION_MIN_SCORE: Double = 0.24
        private const val FILE_STATE_ACTIVE: String = "active"
        private const val FILE_STATE_MOVED: String = "moved"
        private const val RELATION_SEMANTIC_CLUSTER: String = "SEMANTIC_CLUSTER"
        private const val READ_PAGE_SIZE: Int = 1_000
        private const val WRITE_CHUNK_SIZE: Int = 200
        private const val SNIPPET_MAX_CHARS: Int = 400
        private const val SQL_IN_CHUNK_SIZE: Int = 400
        private const val MAX_SCAN_POOL: Int = 4_000
        private const val AMBIGUOUS_POOL_LIMIT: Int = 70
        private const val LLM_SEMANTIC_BATCH_SIZE: Int = 35
        private const val MAX_LLM_SEMANTIC_CHUNKS: Int = 2
        private val HEX_LIKE_NAME_REGEX = Regex("^[0-9a-fA-F]{12,}$")
        private val SYSTEM_NOISE_PATH_MARKERS = listOf(
            "/android/", "/cache/", "/logs/", "/logcat/", ".thumbnails", "/."
        )
        private val CAMERA_NAME_PREFIXES = listOf("IMG_", "Screenshot_", "mmexport", "VID_")
        private val json = Json { ignoreUnknownKeys = true }
    }
}
