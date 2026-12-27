package me.insitu.files.di

import android.content.Context
import android.os.StatFs
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.insitu.files.core.ai.AgentSkillExecutor
import me.insitu.files.core.ai.AgentToolOutcome
import me.insitu.files.core.ai.AssistantAuthorityTier
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.dao.VirtualCategoryWire
import me.insitu.files.core.data.db.entities.FileEntity
import me.insitu.files.core.data.db.entities.UserPreferenceEntity
import me.insitu.files.core.domain.ai.AiToolDefinition
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.exec.PendingActionCreateRequest
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingItemDraft
import me.insitu.files.core.domain.exec.SafeFileExecutor
import me.insitu.files.core.parser.RichFileMetadataExtractor
import me.insitu.files.ui.AppStorageSnapshot
import me.insitu.files.ui.AppStorageStatsReader

/**
 * :app 侧真实技能执行器：为 AgentHarness 提供全部 20 个本地文件技能（检索/详情/关联/重复残留/
 * 存储看板/自定义分类/偏好记忆/收藏/扫描）以及 5 个物理写操作（两阶段 PendingActionPreview）。
 *
 * 安全铁律：
 * - L1 只读工具绝不触碰写路径；
 * - L2 逻辑自治工具只改应用内逻辑分类/偏好/收藏，物理写操作仅产出待确认预览；
 * - L3 全权限自动确认下，物理写操作仍先 createPendingAction 再 confirmAndExecute，
 *   且 delete_files 永远走 RECYCLE（回收箱，可撤销），绝不使用 PURGE_RECYCLE。
 */
@Singleton
class AppAgentSkillExecutor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: InSituDatabase,
    private val customCategoryService: RoomCustomCategoryService,
    private val safeFileExecutor: SafeFileExecutor,
    private val richMetadataExtractor: RichFileMetadataExtractor,
    private val appStorageStatsReader: AppStorageStatsReader
) : AgentSkillExecutor {

    /** 由 M2AiCoordinator.start() 接线：触发本地扫描（full=true 为全量重扫）。 */
    var onTriggerScan: ((Boolean) -> Unit)? = null

    /** 由 M2AiCoordinator.start() 接线：逻辑分类/偏好/收藏/物理操作成功后的 UI 状态刷新。 */
    var onMutatedState: (() -> Unit)? = null

    private val json = Json { ignoreUnknownKeys = true }

    override fun allToolDefinitions(): List<AiToolDefinition> = TOOL_DEFINITIONS

    override fun requiredTierFor(toolName: String): AssistantAuthorityTier = when (toolName) {
        "search_files",
        "inspect_file_detail",
        "find_related_files",
        "find_duplicates_and_residuals",
        "get_storage_dashboard",
        "list_custom_categories",
        "list_user_preferences" -> AssistantAuthorityTier.L1_READ_ONLY

        "create_or_update_category",
        "delete_custom_category",
        "assign_files_to_category",
        "run_smart_clustering",
        "toggle_favorite",
        "trigger_scan",
        "save_user_preference",
        "delete_user_preference",
        "move_file",
        "rename_file",
        "delete_files",
        "extract_archive",
        "restore_recycle_item" -> AssistantAuthorityTier.L2_LOGICAL_AUTONOMOUS

        else -> AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM
    }

    override suspend fun executeTool(
        toolName: String,
        argsJson: String,
        authorityTier: AssistantAuthorityTier,
        conversationId: String
    ): AgentToolOutcome = withContext(Dispatchers.IO) {
        val requiredTier = requiredTierFor(toolName)
        if (requiredTier.ordinal > authorityTier.ordinal) {
            val summary = "当前档位 ${authorityTier.name} 无权执行 $toolName（需要 ${requiredTier.name}），未执行任何操作。"
            return@withContext AgentToolOutcome(
                ok = false,
                summaryForUser = summary,
                payloadForModel = buildJsonObject {
                    put("ok", false)
                    put("blockedByTier", true)
                    put("tool", toolName)
                    put("currentTier", authorityTier.name)
                    put("requiredTier", requiredTier.name)
                    put("message", summary)
                }.toString(),
                blockedByTier = true
            )
        }

        val args = parseArgs(argsJson)
        try {
            when (toolName) {
                "search_files" -> searchFiles(args)
                "inspect_file_detail" -> inspectFileDetail(args)
                "find_related_files" -> findRelatedFiles(args)
                "find_duplicates_and_residuals" -> findDuplicatesAndResiduals(args)
                "get_storage_dashboard" -> getStorageDashboard()
                "list_custom_categories" -> listCustomCategories()
                "list_user_preferences" -> listUserPreferences()

                "create_or_update_category" -> createOrUpdateCategory(args)
                "delete_custom_category" -> deleteCustomCategory(args)
                "assign_files_to_category" -> assignFilesToCategory(args)
                "run_smart_clustering" -> runSmartClustering(args)
                "toggle_favorite" -> toggleFavorite(args)
                "trigger_scan" -> triggerScan(args)
                "save_user_preference" -> saveUserPreference(args)
                "delete_user_preference" -> deleteUserPreference(args)

                "move_file",
                "rename_file",
                "delete_files",
                "extract_archive",
                "restore_recycle_item" -> executePhysicalTool(toolName, args, authorityTier, conversationId)

                else -> failure("未支持的工具：$toolName", "UNKNOWN_TOOL")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            failure(
                summary = "工具 $toolName 执行异常：${e.message.orEmpty().take(120)}",
                error = "TOOL_EXECUTION_EXCEPTION"
            )
        }
    }

    // ------------------------------------------------------------------
    // L1_READ_ONLY tools
    // ------------------------------------------------------------------

    private suspend fun searchFiles(args: JsonObject): AgentToolOutcome {
        val query = args.str("query")
        val category = args.str("category")
        val extension = args.str("extension").trimStart('.').lowercase(Locale.ROOT)
        val limit = args.int("limit", 10).coerceIn(1, 30)
        val poolLimit = (limit * 3).coerceIn(limit, 90)

        val baseRows = when {
            query.isNotEmpty() -> db.fileDao().searchVisibleByNameOrPath(query, poolLimit)
            category.isNotEmpty() -> db.fileDao().listVisibleByCategory(category, poolLimit, 0)
            else -> db.fileDao().listFtsVisible(poolLimit, 0)
        }
        val classifications = if (baseRows.isEmpty()) {
            emptyMap()
        } else {
            runCatching {
                db.classificationDao().listByFileIds(baseRows.map { it.fileId }).associateBy { it.fileId }
            }.getOrDefault(emptyMap())
        }
        val filtered = baseRows.asSequence()
            .filter { !it.sensitiveFlag }
            .filter { extension.isEmpty() || extensionOf(it) == extension }
            .filter { entity ->
                if (category.isEmpty()) return@filter true
                val primary = classifications[entity.fileId]?.primaryCategory.orEmpty()
                primary.equals(category, ignoreCase = true) ||
                    VirtualCategoryWire.fromWire(primary).wire.equals(category, ignoreCase = true)
            }
            .take(limit)
            .toList()

        val filesJson = buildJsonArray {
            for (entity in filtered) {
                val primary = classifications[entity.fileId]?.primaryCategory
                    ?: VirtualCategoryWire.fromWire(null).wire
                add(
                    buildJsonObject {
                        put("file_id", entity.fileId)
                        put("name", entity.displayName)
                        put("path", entity.physicalPath)
                        put("size_bytes", entity.sizeBytes)
                        put("category", primary)
                        put("extension", extensionOf(entity))
                        put("source_tag", entity.sourceTag)
                        put("mtime_ms", entity.mtimeMs)
                    }
                )
            }
        }
        val payload = buildJsonObject {
            put("ok", true)
            put("count", filtered.size)
            put("files", filesJson)
        }.toString()
        val summary = if (filtered.isEmpty()) {
            "未找到匹配的非敏感文件，可放宽关键词/分类/扩展名，或先触发本地扫描。"
        } else {
            "找到 ${filtered.size} 个匹配文件（已排除高敏文件）。"
        }
        return AgentToolOutcome(
            ok = true,
            summaryForUser = summary,
            payloadForModel = payload,
            citedFileIds = filtered.map { it.fileId }
        )
    }

    private suspend fun inspectFileDetail(args: JsonObject): AgentToolOutcome {
        val fileId = args.str("file_id")
        if (fileId.isEmpty()) return failure("查看详情未执行：缺少 file_id", "MISSING_FILE_ID")
        val entity = db.fileDao().getById(fileId)
            ?: return failure("未找到文件：$fileId", "FILE_NOT_FOUND")
        if (entity.sensitiveFlag) {
            return AgentToolOutcome(
                ok = false,
                summaryForUser = "该文件标记为高敏文件，详情仅保留在本地，不向模型外发。",
                payloadForModel = buildJsonObject {
                    put("ok", false)
                    put("error", "SENSITIVE_LOCAL_ONLY")
                    put("file_id", fileId)
                }.toString()
            )
        }
        val existingSnippet = entity.contentHash?.let { hash ->
            runCatching { db.contentBlobDao().getByHash(hash)?.normalizedText }.getOrNull()
        }.orEmpty().take(160)
        val richMetadata = runCatching {
            richMetadataExtractor.extract(
                file = File(entity.physicalPath),
                displayName = entity.displayName,
                extension = entity.extension,
                existingSnippet = existingSnippet
            )
        }.getOrNull()
        val classification = runCatching { db.classificationDao().getByFileId(fileId) }.getOrNull()
        val acceptedCategories = runCatching {
            customCategoryService.listAcceptedCategoriesForFile(fileId)
        }.getOrDefault(emptyList())
        val related = runCatching {
            customCategoryService.listRelatedFiles(fileId, 5)
        }.getOrDefault(emptyList())

        val payload = buildJsonObject {
            put("ok", true)
            put("file_id", entity.fileId)
            put("name", entity.displayName)
            put("path", entity.physicalPath)
            put("extension", entity.extension)
            put("mime_type", entity.mimeType.orEmpty())
            put("size_bytes", entity.sizeBytes)
            put("mtime_ms", entity.mtimeMs)
            put("state", entity.state)
            put("channel", entity.channel)
            put("source_tag", entity.sourceTag)
            put("is_favorite", entity.isFavorite)
            put("protected_flag", entity.protectedFlag)
            put("protect_reason", entity.protectReason.orEmpty())
            put("primary_category", classification?.primaryCategory.orEmpty())
            put("sub_category", classification?.subCategory.orEmpty())
            put("resource_type", classification?.resourceType.orEmpty())
            put("metadata_summary", richMetadata?.summaryText.orEmpty())
            put(
                "metadata_dimensions",
                buildJsonObject {
                    richMetadata?.dimensions?.forEach { (key, value) -> put(key, value) }
                }
            )
            put(
                "accepted_custom_categories",
                buildJsonArray { acceptedCategories.forEach { add(JsonPrimitive(it)) } }
            )
            put(
                "related_files",
                buildJsonArray {
                    related.take(5).forEach { brief ->
                        add(
                            buildJsonObject {
                                put("file_id", brief.fileId)
                                put("name", brief.displayName)
                                put("path", brief.physicalPath)
                                put("size_bytes", brief.sizeBytes)
                                put("relation_type", brief.relationType)
                                put("weight", brief.weight)
                                put("reason", brief.reason)
                            }
                        )
                    }
                }
            )
        }.toString()
        return AgentToolOutcome(
            ok = true,
            summaryForUser = "已读取「${entity.displayName}」的完整元数据与关联信息。",
            payloadForModel = payload,
            citedFileIds = (listOf(fileId) + related.map { it.fileId }).distinct()
        )
    }

    private suspend fun findRelatedFiles(args: JsonObject): AgentToolOutcome {
        val fileId = args.str("file_id")
        if (fileId.isEmpty()) return failure("关联查询未执行：缺少 file_id", "MISSING_FILE_ID")
        val related = customCategoryService.listRelatedFiles(fileId, 8)
        val payload = buildJsonObject {
            put("ok", true)
            put("file_id", fileId)
            put("count", related.size)
            put(
                "related_files",
                buildJsonArray {
                    related.forEach { brief ->
                        add(
                            buildJsonObject {
                                put("file_id", brief.fileId)
                                put("name", brief.displayName)
                                put("path", brief.physicalPath)
                                put("size_bytes", brief.sizeBytes)
                                put("relation_type", brief.relationType)
                                put("weight", brief.weight)
                                put("reason", brief.reason)
                            }
                        )
                    }
                }
            )
        }.toString()
        val summary = if (related.isEmpty()) {
            "暂未找到与该文件相关联的其他文件。"
        } else {
            "找到 ${related.size} 个关联文件。"
        }
        return AgentToolOutcome(
            ok = true,
            summaryForUser = summary,
            payloadForModel = payload,
            citedFileIds = related.map { it.fileId }
        )
    }

    private suspend fun findDuplicatesAndResiduals(args: JsonObject): AgentToolOutcome {
        val limit = args.int("limit", 20).coerceIn(1, 50)
        val visible = db.fileDao().listFtsVisible(500, 0)
            .filter { !it.sensitiveFlag && !it.contentHash.isNullOrBlank() }
        val duplicateGroups = visible
            .groupBy { it.contentHash.orEmpty() }
            .filterValues { it.size > 1 }
            .entries
            .take(limit)
        val residualCandidates = runCatching { db.residualCandidateDao().list(30, 0) }
            .getOrDefault(emptyList())

        val duplicatesJson = buildJsonArray {
            for ((hash, files) in duplicateGroups) {
                add(
                    buildJsonObject {
                        put("content_hash", hash)
                        put("count", files.size)
                        put("size_bytes", files.first().sizeBytes)
                        put(
                            "files",
                            buildJsonArray {
                                files.take(8).forEach { file ->
                                    add(
                                        buildJsonObject {
                                            put("file_id", file.fileId)
                                            put("name", file.displayName)
                                            put("path", file.physicalPath)
                                            put("size_bytes", file.sizeBytes)
                                        }
                                    )
                                }
                            }
                        )
                    }
                )
            }
        }
        val residualsJson = buildJsonArray {
            for (row in residualCandidates) {
                add(
                    buildJsonObject {
                        put("candidate_id", row.candidateId)
                        put("path", row.path)
                        put("package_name", row.packageName)
                        put("app_label", row.appLabel.orEmpty())
                        put("confidence", row.confidence)
                        put("size_bytes", row.sizeBytes)
                        put("file_count", row.fileCount)
                        put("has_user_assets", row.hasUserAssets)
                        put("protected_flag", row.protectedFlag)
                    }
                )
            }
        }
        val payload = buildJsonObject {
            put("ok", true)
            put("duplicate_group_count", duplicateGroups.size)
            put("duplicate_groups", duplicatesJson)
            put("residual_candidate_count", residualCandidates.size)
            put("residual_candidates", residualsJson)
        }.toString()
        return AgentToolOutcome(
            ok = true,
            summaryForUser = "发现 ${duplicateGroups.size} 组重复文件、${residualCandidates.size} 条卸载残留线索（仅供核对与建议）。",
            payloadForModel = payload,
            citedFileIds = duplicateGroups.flatMap { it.value.map { f -> f.fileId } }.distinct().take(30)
        )
    }

    private suspend fun getStorageDashboard(): AgentToolOutcome {
        val stat = runCatching { StatFs(context.filesDir.absolutePath) }.getOrNull()
        val totalBytes = stat?.totalBytes ?: 0L
        val freeBytes = stat?.availableBytes ?: 0L
        val usedBytes = (totalBytes - freeBytes).coerceAtLeast(0L)
        val aggregates = runCatching { db.classificationDao().aggregateByPrimaryCategory() }
            .getOrDefault(emptyList())
        val snapshot = runCatching { appStorageStatsReader.readSnapshot(10) }
            .getOrNull() ?: AppStorageSnapshot(false, 0L, emptyList())

        val payload = buildJsonObject {
            put("ok", true)
            put(
                "device_storage",
                buildJsonObject {
                    put("total_bytes", totalBytes)
                    put("used_bytes", usedBytes)
                    put("free_bytes", freeBytes)
                }
            )
            put(
                "indexed_categories",
                buildJsonArray {
                    for (row in aggregates) {
                        add(
                            buildJsonObject {
                                put("category", row.primaryCategory)
                                put("file_count", row.fileCount)
                                put("total_bytes", row.totalBytes)
                            }
                        )
                    }
                }
            )
            put(
                "app_storage",
                buildJsonObject {
                    put("has_usage_access", snapshot.hasUsageAccess)
                    put("apps_total_bytes", snapshot.appsTotalBytes)
                    put(
                        "top_apps",
                        buildJsonArray {
                            for (app in snapshot.topApps.take(10)) {
                                add(
                                    buildJsonObject {
                                        put("package_name", app.packageName)
                                        put("app_name", app.appName)
                                        put("total_bytes", app.totalBytes)
                                        put("app_bytes", app.appBytes)
                                        put("data_bytes", app.dataBytes)
                                        put("cache_bytes", app.cacheBytes)
                                    }
                                )
                            }
                        }
                    )
                }
            )
        }.toString()

        val indexedCount = aggregates.sumOf { it.fileCount }
        val summary = buildString {
            append("整机存储：总 ${formatBytes(totalBytes)}，已用 ${formatBytes(usedBytes)}，可用 ${formatBytes(freeBytes)}；")
            append("已索引 $indexedCount 个文件（仅统计已索引范围）")
            if (snapshot.hasUsageAccess) {
                append("；已读取应用占用 Top ${snapshot.topApps.size}（合计 ${formatBytes(snapshot.appsTotalBytes)}）")
            } else {
                append("；未授予「使用情况访问」权限，应用占用未读取")
            }
            append("。")
        }
        return AgentToolOutcome(
            ok = true,
            summaryForUser = summary,
            payloadForModel = payload
        )
    }

    private suspend fun listCustomCategories(): AgentToolOutcome {
        val nodes = customCategoryService.listAllCategories()
        val payload = buildJsonObject {
            put("ok", true)
            put("count", nodes.size)
            put(
                "categories",
                buildJsonArray {
                    for (node in nodes) {
                        add(
                            buildJsonObject {
                                put("category_path", node.categoryPath)
                                put("parent_path", node.parentPath)
                                put("display_name", node.displayName)
                                put("memory_hint", node.memoryHint)
                                put("created_by", node.createdBy)
                                put("file_count", node.fileCount)
                            }
                        )
                    }
                }
            )
        }.toString()
        val summary = if (nodes.isEmpty()) "暂无自定义逻辑分类。" else "共 ${nodes.size} 个自定义逻辑分类。"
        return AgentToolOutcome(
            ok = true,
            summaryForUser = summary,
            payloadForModel = payload
        )
    }

    private suspend fun listUserPreferences(): AgentToolOutcome {
        val prefs = db.userPreferenceDao().listAll(40)
        val payload = buildJsonObject {
            put("ok", true)
            put("count", prefs.size)
            put(
                "preferences",
                buildJsonArray {
                    for (pref in prefs) {
                        add(
                            buildJsonObject {
                                put("pref_id", pref.prefId)
                                put("kind", pref.kind)
                                put("key_topic", pref.keyTopic)
                                put("rule_text", pref.ruleText)
                                put("target_category_path", pref.targetCategoryPath)
                                put("updated_at_ms", pref.updatedAtMs)
                            }
                        )
                    }
                }
            )
        }.toString()
        val summary = if (prefs.isEmpty()) "暂无已保存的长期偏好。" else "共 ${prefs.size} 条长期偏好记忆。"
        return AgentToolOutcome(
            ok = true,
            summaryForUser = summary,
            payloadForModel = payload
        )
    }

    // ------------------------------------------------------------------
    // L2_LOGICAL_AUTONOMOUS tools（逻辑分类 / 收藏 / 扫描 / 偏好）
    // ------------------------------------------------------------------

    private suspend fun createOrUpdateCategory(args: JsonObject): AgentToolOutcome {
        val path = args.str("category_path")
        val hint = args.str("memory_hint")
        if (path.isEmpty()) return failure("创建分类未执行：缺少 category_path", "MISSING_CATEGORY_PATH")
        val node = customCategoryService.createCategory(rawPath = path, memoryHint = hint)
            ?: return failure("创建逻辑分类未成功：路径格式无效（$path）", "INVALID_CATEGORY_PATH")
        onMutatedState?.invoke()
        val payload = buildJsonObject {
            put("ok", true)
            put("category_path", node.categoryPath)
            put("display_name", node.displayName)
            put("memory_hint", node.memoryHint)
        }.toString()
        return AgentToolOutcome(
            ok = true,
            summaryForUser = "已创建/更新逻辑分类「${node.categoryPath}」（仅应用内逻辑视图，物理位置不变）。",
            payloadForModel = payload
        )
    }

    private suspend fun deleteCustomCategory(args: JsonObject): AgentToolOutcome {
        val path = args.str("category_path")
        if (path.isEmpty()) return failure("删除分类未执行：缺少 category_path", "MISSING_CATEGORY_PATH")
        customCategoryService.deleteCategory(path)
        onMutatedState?.invoke()
        val payload = buildJsonObject {
            put("ok", true)
            put("category_path", path)
        }.toString()
        return AgentToolOutcome(
            ok = true,
            summaryForUser = "已删除逻辑分类「$path」（仅移除分类节点与绑定，未触碰磁盘文件）。",
            payloadForModel = payload
        )
    }

    private suspend fun assignFilesToCategory(args: JsonObject): AgentToolOutcome {
        val ids = args.strList("file_ids").distinct()
        val path = args.str("category_path")
        val memoryNote = args.str("memory_note")
        if (ids.isEmpty() || path.isEmpty()) {
            return failure("归类未执行：缺少 file_ids 或 category_path", "MISSING_ASSIGN_ARGS")
        }
        val assigned = if (memoryNote.isBlank()) {
            customCategoryService.assignFiles(ids, path)
        } else {
            ids.count { id ->
                runCatching {
                    customCategoryService.assignFileToCategory(
                        fileId = id,
                        rawPath = path,
                        memoryNote = memoryNote
                    )
                }.getOrDefault(false)
            }
        }
        if (assigned <= 0) {
            return failure("未能将文件归入逻辑分类「$path」。", "ASSIGN_FAILED")
        }
        onMutatedState?.invoke()
        val payload = buildJsonObject {
            put("ok", true)
            put("category_path", path)
            put("assigned", assigned)
            put("file_ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
        }.toString()
        return AgentToolOutcome(
            ok = true,
            summaryForUser = "已将 $assigned 个文件归入逻辑分类「$path」（文件物理位置不变）。",
            payloadForModel = payload,
            citedFileIds = ids
        )
    }

    private suspend fun runSmartClustering(args: JsonObject): AgentToolOutcome {
        val intent = args.str("user_intent").ifBlank { "智能整理近期文件" }
        val result = customCategoryService.runIntentClustering(intent)
        val previewToken = result.previewToken
        if (previewToken != null) {
            val message = result.errorMessage ?: "首次/强制外发需要先确认预演，请稍后重试。"
            return AgentToolOutcome(
                ok = false,
                summaryForUser = "智能聚类需要先确认外发预演，尚未写入任何分类：$message",
                payloadForModel = buildJsonObject {
                    put("ok", false)
                    put("error", "PREVIEW_REQUIRED")
                    put("preview_token", previewToken)
                    put("message", message)
                }.toString()
            )
        }
        if (result.categories.isNotEmpty() || result.assignments.isNotEmpty()) {
            onMutatedState?.invoke()
        }
        val payload = buildJsonObject {
            put("ok", true)
            put("from_online_model", result.fromOnlineModel)
            put("category_count", result.categories.size)
            put(
                "categories",
                buildJsonArray {
                    result.categories.forEach { cat ->
                        add(
                            buildJsonObject {
                                put("category_path", cat.categoryPath)
                                put("memory_hint", cat.memoryHint)
                            }
                        )
                    }
                }
            )
            put("assignment_count", result.assignments.size)
            put(
                "assignments",
                buildJsonArray {
                    result.assignments.forEach { item ->
                        add(
                            buildJsonObject {
                                put("file_id", item.fileId)
                                put("category_path", item.categoryPath)
                                put("memory_note", item.memoryNote)
                                put("reason", item.reason)
                                put("confidence", item.confidence)
                            }
                        )
                    }
                }
            )
            put("relation_count", result.relations.size)
            put("error_message", result.errorMessage.orEmpty())
        }.toString()
        val baseSummary = "智能聚类完成：生成 ${result.categories.size} 个分类、${result.assignments.size} 条归类建议" +
            "（${if (result.fromOnlineModel) "模型生成" else "本地启发式"}）。"
        val summary = if (result.errorMessage.isNullOrBlank()) {
            baseSummary
        } else {
            "${result.errorMessage}；$baseSummary"
        }
        return AgentToolOutcome(
            ok = true,
            summaryForUser = summary,
            payloadForModel = payload,
            citedFileIds = result.assignments.map { it.fileId }.distinct()
        )
    }

    private suspend fun toggleFavorite(args: JsonObject): AgentToolOutcome {
        val ids = args.strList("file_ids").distinct()
        val favorite = args.bool("favorite", true)
        if (ids.isEmpty()) return failure("收藏操作未执行：缺少 file_ids", "MISSING_FILE_IDS")
        var updated = 0
        for (id in ids) {
            updated += runCatching { db.fileDao().setFavorite(id, favorite) }.getOrDefault(0)
        }
        if (updated <= 0) return failure("未找到可更新收藏状态的文件。", "FAVORITE_UPDATE_FAILED")
        onMutatedState?.invoke()
        val payload = buildJsonObject {
            put("ok", true)
            put("updated", updated)
            put("favorite", favorite)
            put("file_ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
        }.toString()
        val summary = if (favorite) "已收藏 $updated 个文件。" else "已取消收藏 $updated 个文件。"
        return AgentToolOutcome(
            ok = true,
            summaryForUser = summary,
            payloadForModel = payload,
            citedFileIds = ids
        )
    }

    private suspend fun triggerScan(args: JsonObject): AgentToolOutcome {
        val fullScan = args.bool("full_scan", false)
        val callback = onTriggerScan
            ?: return failure("扫描触发器尚未就绪，请稍后重试或前往首页手动扫描。", "SCAN_TRIGGER_UNAVAILABLE")
        callback.invoke(fullScan)
        val payload = buildJsonObject {
            put("ok", true)
            put("full_scan", fullScan)
            put("triggered", true)
        }.toString()
        val modeLabel = if (fullScan) "全量" else "增量"
        return AgentToolOutcome(
            ok = true,
            summaryForUser = "已触发${modeLabel}本地扫描（仅读取元数据与摘要，不改动物理文件）。",
            payloadForModel = payload
        )
    }

    private suspend fun saveUserPreference(args: JsonObject): AgentToolOutcome {
        val ruleText = args.str("rule_text").ifBlank { args.str("preference") }
        val keyTopic = args.str("key_topic").ifBlank { ruleText.take(24) }
        val targetCategoryPath = args.str("target_category_path")
        val rawKind = args.str("kind").uppercase(Locale.ROOT)
        val kind = if (rawKind in PREFERENCE_KINDS) rawKind else "GENERAL"
        if (ruleText.isBlank() && keyTopic.isBlank()) {
            return failure("保存偏好未执行：缺少 rule_text 或 key_topic", "MISSING_PREFERENCE_TEXT")
        }
        val dao = db.userPreferenceDao()
        val existing = runCatching { dao.listAll(200) }.getOrDefault(emptyList())
            .firstOrNull { it.kind == kind && it.keyTopic == keyTopic }
        val now = System.currentTimeMillis()
        val entity = UserPreferenceEntity(
            prefId = existing?.prefId ?: "pref_${UUID.randomUUID()}",
            kind = kind,
            keyTopic = keyTopic,
            ruleText = ruleText.ifBlank { keyTopic },
            targetCategoryPath = targetCategoryPath,
            weight = existing?.weight ?: 1.0,
            source = "AI",
            updatedAtMs = now
        )
        dao.upsert(entity)
        onMutatedState?.invoke()
        val payload = buildJsonObject {
            put("ok", true)
            put("pref_id", entity.prefId)
            put("kind", entity.kind)
            put("key_topic", entity.keyTopic)
            put("rule_text", entity.ruleText)
            put("target_category_path", entity.targetCategoryPath)
        }.toString()
        val verb = if (existing != null) "已更新" else "已记住"
        return AgentToolOutcome(
            ok = true,
            summaryForUser = "${verb}长期偏好「$keyTopic」：${entity.ruleText}",
            payloadForModel = payload
        )
    }

    private suspend fun deleteUserPreference(args: JsonObject): AgentToolOutcome {
        val prefId = args.str("pref_id")
        val keyTopic = args.str("key_topic")
        val kind = args.str("kind").uppercase(Locale.ROOT)
        if (prefId.isEmpty() && keyTopic.isEmpty()) {
            return failure("删除偏好未执行：缺少 pref_id 或 key_topic", "MISSING_PREFERENCE_KEY")
        }
        val dao = db.userPreferenceDao()
        var deleted = 0
        if (prefId.isNotEmpty()) {
            deleted += runCatching { dao.deleteById(prefId) }.getOrDefault(0)
        }
        if (deleted == 0 && keyTopic.isNotEmpty()) {
            if (kind.isNotEmpty()) {
                deleted += runCatching { dao.deleteByKindAndTopic(kind, keyTopic) }.getOrDefault(0)
            }
            if (deleted == 0) {
                val matches = runCatching { dao.listAll(200) }.getOrDefault(emptyList())
                    .filter { it.keyTopic == keyTopic || it.keyTopic.contains(keyTopic) || it.ruleText.contains(keyTopic) }
                for (match in matches) {
                    deleted += runCatching { dao.deleteById(match.prefId) }.getOrDefault(0)
                }
            }
        }
        if (deleted <= 0) return failure("未找到匹配的偏好记忆。", "PREFERENCE_NOT_FOUND")
        onMutatedState?.invoke()
        val payload = buildJsonObject {
            put("ok", true)
            put("deleted", deleted)
        }.toString()
        return AgentToolOutcome(
            ok = true,
            summaryForUser = "已删除 $deleted 条长期偏好记忆。",
            payloadForModel = payload
        )
    }

    // ------------------------------------------------------------------
    // 物理文件工具：L2 生成待确认预览；L3 自动确认执行（delete 仍走回收箱）
    // ------------------------------------------------------------------

    private suspend fun executePhysicalTool(
        toolName: String,
        args: JsonObject,
        authorityTier: AssistantAuthorityTier,
        conversationId: String
    ): AgentToolOutcome {
        val actionType: PendingActionType
        val drafts: List<PendingItemDraft>
        val citedIds: List<String>

        when (toolName) {
            "move_file" -> {
                val ids = args.strList("file_ids").ifEmpty { listOfNotNull(args.str("file_id").takeIf { it.isNotEmpty() }) }
                val targetDir = args.str("target_dir").trimEnd('/')
                if (ids.isEmpty() || targetDir.isEmpty()) {
                    return failure("移动未执行：缺少 file_ids 或 target_dir", "MISSING_MOVE_ARGS")
                }
                val entities = ids.distinct().mapNotNull { db.fileDao().getById(it) }
                if (entities.isEmpty()) return failure("未找到可移动的本地索引文件。", "FILE_NOT_FOUND")
                actionType = PendingActionType.MOVE
                drafts = entities.map { entity -> draftOf(entity, "$targetDir/${entity.displayName}") }
                citedIds = entities.map { it.fileId }
            }

            "rename_file" -> {
                val fileId = args.str("file_id")
                val newName = args.str("new_name")
                if (fileId.isEmpty() || newName.isEmpty()) {
                    return failure("重命名未执行：缺少 file_id 或 new_name", "MISSING_RENAME_ARGS")
                }
                if (newName.contains('/') || newName.contains('\\')) {
                    return failure("新文件名不能包含路径分隔符。", "INVALID_NEW_NAME")
                }
                val entity = db.fileDao().getById(fileId)
                    ?: return failure("未找到文件：$fileId", "FILE_NOT_FOUND")
                val parent = entity.physicalPath.substringBeforeLast('/', "")
                val targetPath = if (parent.isEmpty()) newName else "$parent/$newName"
                actionType = PendingActionType.RENAME
                drafts = listOf(draftOf(entity, targetPath))
                citedIds = listOf(entity.fileId)
            }

            "delete_files" -> {
                val ids = args.strList("file_ids").ifEmpty { listOfNotNull(args.str("file_id").takeIf { it.isNotEmpty() }) }
                if (ids.isEmpty()) return failure("移入回收箱未执行：缺少 file_ids", "MISSING_FILE_IDS")
                val entities = ids.distinct().mapNotNull { db.fileDao().getById(it) }
                if (entities.isEmpty()) return failure("未找到可移入回收箱的本地索引文件。", "FILE_NOT_FOUND")
                // 始终使用 RECYCLE 进入应用内安全回收箱（可还原），绝不使用 PURGE_RECYCLE。
                actionType = PendingActionType.RECYCLE
                drafts = entities.map { entity -> draftOf(entity, targetPath = null) }
                citedIds = entities.map { it.fileId }
            }

            "extract_archive" -> {
                val fileId = args.str("file_id")
                val targetDir = args.str("target_dir").trimEnd('/')
                if (fileId.isEmpty() || targetDir.isEmpty()) {
                    return failure("解压未执行：缺少 file_id 或 target_dir", "MISSING_EXTRACT_ARGS")
                }
                val entity = db.fileDao().getById(fileId)
                    ?: return failure("未找到压缩包：$fileId", "FILE_NOT_FOUND")
                actionType = PendingActionType.EXTRACT_ZIP
                drafts = listOf(draftOf(entity, targetDir))
                citedIds = listOf(entity.fileId)
            }

            "restore_recycle_item" -> {
                val recycleId = args.str("recycle_id")
                val fileId = args.str("file_id")
                val entry = when {
                    recycleId.isNotEmpty() -> db.recycleBinDao().getById(recycleId)
                    fileId.isNotEmpty() -> runCatching {
                        db.recycleBinDao().listInBin(100, 0).firstOrNull { it.fileId == fileId }
                    }.getOrNull()
                    else -> null
                } ?: return failure("未找到对应的回收箱条目。", "RECYCLE_ITEM_NOT_FOUND")
                if (entry.state != "IN_BIN") {
                    return failure("回收箱条目当前状态为 ${entry.state}，无法还原。", "RECYCLE_ITEM_NOT_RESTORABLE")
                }
                actionType = PendingActionType.RESTORE
                drafts = listOf(
                    PendingItemDraft(
                        fileId = entry.fileId,
                        sourcePath = entry.trashPath,
                        targetPath = entry.originalPath,
                        conflictStrategy = ConflictStrategy.AUTO_RENAME,
                        sizeBytes = entry.sizeBytes,
                        mtimeMs = 0L,
                        contentHash = entry.contentHash,
                        quickXxhash64 = null,
                        protectLocked = false
                    )
                )
                citedIds = listOfNotNull(entry.fileId)
            }

            else -> return failure("不支持的物理操作：$toolName", "UNSUPPORTED_PHYSICAL_TOOL")
        }

        val request = PendingActionCreateRequest(
            actionType = actionType,
            creator = ActionCreator.AI_CHAT,
            items = drafts,
            idempotencyKey = "agent-$toolName-$conversationId-${UUID.randomUUID()}",
            note = "AI 助手生成的待确认操作提案"
        )
        val preview = safeFileExecutor.createPendingAction(request)

        if (authorityTier == AssistantAuthorityTier.L3_FULL_ACCESS_AUTO_CONFIRM) {
            val outcome = safeFileExecutor.confirmAndExecute(preview.actionId)
            if (outcome.executedCount > 0) onMutatedState?.invoke()
            val ok = outcome.executedCount > 0 && outcome.failedCount == 0
            val undoHint = when {
                actionType == PendingActionType.RECYCLE ->
                    "已移入应用内安全回收箱，保留期内可随时还原（未做物理抹除）。"
                outcome.undoable -> "可在应用内撤销本次操作。"
                actionType == PendingActionType.RESTORE ->
                    "已从回收箱还原至原路径（重名自动改名，不覆盖现有文件）。"
                else -> ""
            }
            val summary = if (ok) {
                "已执行「${actionTitle(actionType)}」：成功 ${outcome.executedCount} 项，跳过 ${outcome.skippedCount} 项。$undoHint"
            } else {
                "「${actionTitle(actionType)}」执行未完全成功：成功 ${outcome.executedCount}，失败 ${outcome.failedCount}，跳过 ${outcome.skippedCount}。${outcome.message}"
            }
            return AgentToolOutcome(
                ok = ok,
                summaryForUser = summary,
                payloadForModel = buildJsonObject {
                    put("ok", ok)
                    put("executed", true)
                    put("action_id", outcome.actionId)
                    put("action_type", actionType.wire)
                    put("executed_count", outcome.executedCount)
                    put("failed_count", outcome.failedCount)
                    put("skipped_count", outcome.skippedCount)
                    put("final_state", outcome.finalState)
                    put("undoable", outcome.undoable)
                    put("message", outcome.message)
                    put("undo_hint", undoHint)
                }.toString(),
                citedFileIds = citedIds
            )
        }

        val executable = preview.canExecute
        val summary = if (executable) {
            "已生成待确认操作提案（${actionTitle(actionType)}，共 ${preview.totalCount} 项），请在预览卡片中确认后才会执行；当前尚未修改任何文件。"
        } else {
            "已生成待确认操作提案，但当前不可执行：${preview.disableReason ?: "存在受保护或锁定文件"}"
        }
        return AgentToolOutcome(
            ok = executable,
            summaryForUser = summary,
            payloadForModel = buildJsonObject {
                put("ok", executable)
                put("pending_confirmation", true)
                put("action_id", preview.actionId)
                put("action_type", actionType.wire)
                put("state", preview.state)
                put("total_count", preview.totalCount)
                put("total_bytes", preview.totalBytes)
                put("can_execute", preview.canExecute)
                put("disable_reason", preview.disableReason.orEmpty())
            }.toString(),
            citedFileIds = citedIds,
            pendingPreview = preview
        )
    }

    private fun draftOf(entity: FileEntity, targetPath: String?): PendingItemDraft = PendingItemDraft(
        fileId = entity.fileId,
        sourcePath = entity.physicalPath,
        targetPath = targetPath,
        conflictStrategy = ConflictStrategy.AUTO_RENAME,
        sizeBytes = entity.sizeBytes,
        mtimeMs = entity.mtimeMs,
        contentHash = entity.contentHash,
        quickXxhash64 = entity.quickXxhash64,
        protectLocked = entity.protectedFlag
    )

    private fun actionTitle(type: PendingActionType): String = when (type) {
        PendingActionType.MOVE -> "移动文件"
        PendingActionType.RENAME -> "重命名文件"
        PendingActionType.RECYCLE -> "移入安全回收箱"
        PendingActionType.EXTRACT_ZIP -> "解压 ZIP"
        PendingActionType.RESTORE -> "从回收箱还原"
        else -> type.wire
    }

    private fun parseArgs(argsJson: String): JsonObject =
        runCatching { json.parseToJsonElement(argsJson.ifBlank { "{}" }) as? JsonObject }
            .getOrNull() ?: JsonObject(emptyMap())

    private fun failure(summary: String, error: String): AgentToolOutcome = AgentToolOutcome(
        ok = false,
        summaryForUser = summary,
        payloadForModel = buildJsonObject {
            put("ok", false)
            put("error", error)
            put("message", summary)
        }.toString()
    )

    private fun extensionOf(entity: FileEntity): String =
        entity.extension.trim().trimStart('.').lowercase(Locale.ROOT)
            .ifBlank { entity.displayName.substringAfterLast('.', "").lowercase(Locale.ROOT) }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var index = 0
        while (value >= 1024.0 && index < units.lastIndex) {
            value /= 1024.0
            index++
        }
        return String.format(Locale.ROOT, "%.1f %s", value, units[index])
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.bool(key: String, default: Boolean): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: default

    private fun JsonObject.int(key: String, default: Int): Int =
        (this[key] as? JsonPrimitive)?.intOrNull ?: default

    private fun JsonObject.strList(key: String): List<String> =
        (this[key] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            .filter { it.isNotEmpty() }

    companion object {
        private val PREFERENCE_KINDS = setOf(
            "CLASSIFICATION_RULE",
            "DIRECTORY_POLICY",
            "NAMING_STYLE",
            "GENERAL"
        )

        private val TOOL_DEFINITIONS: List<AiToolDefinition> = listOf(
            AiToolDefinition(
                name = "search_files",
                description = "检索或浏览本地已索引文件列表（只读，自动排除高敏文件）；query 留空可直接列出最新文件，返回真实 file_id。",
                parametersJsonSchema = """{"type":"object","properties":{"query":{"type":"string","description":"文件名或路径关键词，可留空以列出最新文件"},"category":{"type":"string","description":"虚拟分类，如 image/document/archive/apk/video/audio/other"},"extension":{"type":"string","description":"扩展名过滤，如 pdf、zip、apk"},"limit":{"type":"integer","description":"返回条数上限，默认 10，最大 30"}}}"""
            ),
            AiToolDefinition(
                name = "inspect_file_detail",
                description = "读取单个文件的完整结构化元数据、摘要、已归属自定义分类与关联文件。",
                parametersJsonSchema = """{"type":"object","properties":{"file_id":{"type":"string","description":"目标文件 ID"}},"required":["file_id"]}"""
            ),
            AiToolDefinition(
                name = "find_related_files",
                description = "查询与指定文件存在同主题/同来源/相似关联的其他文件。",
                parametersJsonSchema = """{"type":"object","properties":{"file_id":{"type":"string","description":"源文件 ID"}},"required":["file_id"]}"""
            ),
            AiToolDefinition(
                name = "find_duplicates_and_residuals",
                description = "查找重复内容副本与软件卸载残留线索（仅供核对与建议，不直接删除）。",
                parametersJsonSchema = """{"type":"object","properties":{"limit":{"type":"integer","description":"重复组上限，默认 20"}}}"""
            ),
            AiToolDefinition(
                name = "get_storage_dashboard",
                description = "读取设备总容量/已用/可用空间、已索引分类占用统计与应用占用 Top 10。",
                parametersJsonSchema = """{"type":"object","properties":{}}"""
            ),
            AiToolDefinition(
                name = "list_custom_categories",
                description = "列出全部自定义逻辑分类节点及其文件数量与记忆提示。",
                parametersJsonSchema = """{"type":"object","properties":{}}"""
            ),
            AiToolDefinition(
                name = "list_user_preferences",
                description = "列出当前已保存的全部用户长期偏好规则。",
                parametersJsonSchema = """{"type":"object","properties":{}}"""
            ),
            AiToolDefinition(
                name = "create_or_update_category",
                description = "创建或更新多级自定义逻辑分类（如 学习/考研）与记忆提示，不改动物理文件。",
                parametersJsonSchema = """{"type":"object","properties":{"category_path":{"type":"string","description":"多级分类路径，用 / 分隔"},"memory_hint":{"type":"string","description":"可选的分类记忆提示"}},"required":["category_path"]}"""
            ),
            AiToolDefinition(
                name = "delete_custom_category",
                description = "删除自定义逻辑分类节点及其绑定，绝不触碰磁盘文件。",
                parametersJsonSchema = """{"type":"object","properties":{"category_path":{"type":"string","description":"要删除的分类路径"}},"required":["category_path"]}"""
            ),
            AiToolDefinition(
                name = "assign_files_to_category",
                description = "把指定文件逻辑归入自定义分类（不改变文件物理路径）。",
                parametersJsonSchema = """{"type":"object","properties":{"file_ids":{"type":"array","items":{"type":"string"},"description":"目标文件 ID 列表"},"category_path":{"type":"string","description":"目标分类路径"},"memory_note":{"type":"string","description":"可选归类记忆备注"}},"required":["file_ids","category_path"]}"""
            ),
            AiToolDefinition(
                name = "run_smart_clustering",
                description = "按用户意图对近期文件执行智能聚类，产出逻辑分类与归类建议（不改物理路径）。",
                parametersJsonSchema = """{"type":"object","properties":{"user_intent":{"type":"string","description":"用户的整理意图，如 按项目整理学习资料"}},"required":["user_intent"]}"""
            ),
            AiToolDefinition(
                name = "toggle_favorite",
                description = "批量收藏或取消收藏指定文件。",
                parametersJsonSchema = """{"type":"object","properties":{"file_ids":{"type":"array","items":{"type":"string"},"description":"文件 ID 列表"},"favorite":{"type":"boolean","description":"true 收藏，false 取消收藏"}},"required":["file_ids","favorite"]}"""
            ),
            AiToolDefinition(
                name = "trigger_scan",
                description = "触发本地目录扫描与增量索引更新（只读元数据与摘要，不修改文件）。",
                parametersJsonSchema = """{"type":"object","properties":{"full_scan":{"type":"boolean","description":"true 全量重扫，false 增量扫描"}}}"""
            ),
            AiToolDefinition(
                name = "save_user_preference",
                description = "保存或更新一条用户长期偏好规则。",
                parametersJsonSchema = """{"type":"object","properties":{"key_topic":{"type":"string","description":"偏好主题简称"},"rule_text":{"type":"string","description":"偏好规则正文"},"target_category_path":{"type":"string","description":"可选关联分类路径"},"kind":{"type":"string","description":"CLASSIFICATION_RULE / DIRECTORY_POLICY / NAMING_STYLE / GENERAL"}},"required":["rule_text"]}"""
            ),
            AiToolDefinition(
                name = "delete_user_preference",
                description = "按偏好 ID 或主题关键词删除用户长期偏好。",
                parametersJsonSchema = """{"type":"object","properties":{"pref_id":{"type":"string","description":"偏好 ID"},"key_topic":{"type":"string","description":"偏好主题关键词"},"kind":{"type":"string","description":"可选偏好类型"}}}"""
            ),
            AiToolDefinition(
                name = "move_file",
                description = "移动文件到目标目录：L2 仅生成待确认提案，L3 自动确认执行（可撤销）。",
                parametersJsonSchema = """{"type":"object","properties":{"file_ids":{"type":"array","items":{"type":"string"},"description":"要移动的文件 ID 列表"},"target_dir":{"type":"string","description":"目标目录绝对路径"}},"required":["file_ids","target_dir"]}"""
            ),
            AiToolDefinition(
                name = "rename_file",
                description = "重命名单个文件：L2 仅生成待确认提案，L3 自动确认执行。",
                parametersJsonSchema = """{"type":"object","properties":{"file_id":{"type":"string","description":"目标文件 ID"},"new_name":{"type":"string","description":"新文件名（不含路径）"}},"required":["file_id","new_name"]}"""
            ),
            AiToolDefinition(
                name = "delete_files",
                description = "把文件移入应用内安全回收箱（可还原，绝不立即物理抹除）：L2 仅生成待确认提案，L3 自动确认执行。",
                parametersJsonSchema = """{"type":"object","properties":{"file_ids":{"type":"array","items":{"type":"string"},"description":"要移入回收箱的文件 ID 列表"}},"required":["file_ids"]}"""
            ),
            AiToolDefinition(
                name = "extract_archive",
                description = "解压 ZIP 压缩包到目标目录：L2 仅生成待确认提案，L3 自动确认执行。",
                parametersJsonSchema = """{"type":"object","properties":{"file_id":{"type":"string","description":"压缩包文件 ID"},"target_dir":{"type":"string","description":"解压目标目录绝对路径"}},"required":["file_id","target_dir"]}"""
            ),
            AiToolDefinition(
                name = "restore_recycle_item",
                description = "把回收箱条目还原到原位置：L2 仅生成待确认提案，L3 自动确认执行。",
                parametersJsonSchema = """{"type":"object","properties":{"recycle_id":{"type":"string","description":"回收箱条目 ID"},"file_id":{"type":"string","description":"可选：按文件 ID 定位回收箱条目"}}}"""
            )
        )
    }
}
