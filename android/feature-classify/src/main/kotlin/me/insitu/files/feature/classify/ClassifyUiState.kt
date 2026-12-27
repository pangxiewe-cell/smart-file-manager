package me.insitu.files.feature.classify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import me.insitu.files.core.domain.exec.ActionCreator
import me.insitu.files.core.domain.exec.ConflictStrategy
import me.insitu.files.core.domain.exec.PendingActionPreview
import me.insitu.files.core.domain.exec.PendingActionType
import me.insitu.files.core.domain.exec.PendingPreviewItem
import me.insitu.files.core.domain.model.ApkMeta
import me.insitu.files.core.domain.model.FileState
import me.insitu.files.core.domain.model.ModEvidence
import me.insitu.files.core.domain.model.TorrentMeta
import me.insitu.files.core.domain.model.TorrentMetaFile
import me.insitu.files.core.domain.model.VirtualCategory
import me.insitu.files.core.domain.security.ZipRejection
import me.insitu.files.core.domain.security.ZipSafetyReport
import me.insitu.files.core.ui.component.ApkCompareData
import me.insitu.files.core.ui.component.ApkCompareStatus
import me.insitu.files.core.ui.component.ArchiveEntryUi
import me.insitu.files.core.ui.component.ArchivePreviewData
import me.insitu.files.core.ui.component.CategorySubViewBadge
import me.insitu.files.core.ui.component.CategorySubViewKind
import me.insitu.files.core.ui.component.CategoryTileData
import me.insitu.files.core.ui.component.CategoryTileState
import me.insitu.files.core.ui.component.ConflictRenameUi
import me.insitu.files.core.ui.component.DuplicateGroupUi
import me.insitu.files.core.ui.component.DuplicatePathUi
import me.insitu.files.core.ui.component.FileAction
import me.insitu.files.core.ui.component.FileCardData
import me.insitu.files.core.ui.component.ImagePreviewData
import me.insitu.files.core.ui.component.KeepReason
import me.insitu.files.core.ui.component.ModEvidenceUi
import me.insitu.files.core.ui.component.ProtectionBadge
import me.insitu.files.core.ui.component.RelocateAction
import me.insitu.files.core.ui.component.RelocateFeedbackState
import me.insitu.files.core.ui.component.SourceBadge
import me.insitu.files.core.ui.component.TextPreviewData
import me.insitu.files.core.ui.component.categoryForExtension
import me.insitu.files.core.ui.component.toArchiveEntries

enum class ClassifyScreenState {
    S1_EMPTY_FIRST_RUN,
    S2_DEGRADED,
    S3_LOCAL_ONLY,
    S4_LOADING,
    S5_PARTIAL_ERROR,
    S6_READY
}

enum class SourceFilter {
    ALL, WECHAT, QQ, DOWNLOAD, NETDISK, BT, ALBUM, INBOX, CUSTOM
}

enum class NetdiskSubFilter {
    BAIDU, QUARK, ALIYUN, THUNDER, PAN123
}

enum class DetailFilter {
    ALL, RECENT_7_DAYS, LARGE_FILES, FAVORITE, TAGGED
}

enum class ClassifyLayout {
    LIST, GRID
}

enum class IndexHealth {
    GOOD, PARTIAL, NOT_READY
}

enum class UndoKind {
    MOVED, RECYCLED, RESTORED
}

data class IndexStatusUi(
    val lastScanAtMs: Long? = null,
    val channelsSummary: String = "L0–L3",
    val health: IndexHealth = IndexHealth.GOOD
)

data class ScanProgressUi(
    val indexedCount: Int,
    val cancellable: Boolean = true,
    val totalEstimate: Int = 0,
    val stageLabel: String = "",
    val isIndeterminate: Boolean = totalEstimate <= 0
)

data class UndoSnackbarUi(
    val id: Long,
    val kind: UndoKind,
    val count: Int
)

enum class BaseCategoryTab(
    val primaryCategory: VirtualCategory,
    val categories: Set<VirtualCategory>
) {
    DOCUMENT(VirtualCategory.DOCUMENT, setOf(VirtualCategory.DOCUMENT)),
    IMAGE(VirtualCategory.IMAGE, setOf(VirtualCategory.IMAGE)),
    MEDIA(VirtualCategory.VIDEO, setOf(VirtualCategory.VIDEO, VirtualCategory.AUDIO)),
    APK(VirtualCategory.APK, setOf(VirtualCategory.APK)),
    ARCHIVE(VirtualCategory.ARCHIVE, setOf(VirtualCategory.ARCHIVE)),
    SOFTWARE(VirtualCategory.MOD_RESOURCE, setOf(VirtualCategory.MOD_RESOURCE)),
    OTHER(VirtualCategory.OTHER, setOf(VirtualCategory.OTHER))
}

data class CustomCategoryUi(
    val categoryPath: String,
    val parentPath: String? = null,
    val displayName: String = categoryPath.substringAfterLast('/'),
    val memoryHint: String? = null,
    val fileCount: Int = 0,
    val isAiSuggested: Boolean = false
)

data class CustomCategorySuggestionUi(
    val suggestionId: String,
    val title: String,
    val categoryPath: String = title,
    val memoryHint: String? = null,
    val fileCount: Int = 0,
    val reason: String? = null,
    val isAiSuggested: Boolean = true
)

data class ClassifyUiState(
    val screenState: ClassifyScreenState = ClassifyScreenState.S6_READY,
    val query: String = "",
    val activeSourceFilter: SourceFilter = SourceFilter.ALL,
    val activeNetdiskFilter: NetdiskSubFilter? = null,
    val indexStatus: IndexStatusUi = IndexStatusUi(),
    val scanProgress: ScanProgressUi? = null,
    val categories: List<CategoryTileData> = emptyList(),
    val allFiles: List<FileCardData> = emptyList(),
    val inboxCount: Int = 0,
    val failedItemCount: Int = 0,
    val activeCategory: VirtualCategory? = null,
    val detailQuery: String = "",
    val detailFilter: DetailFilter = DetailFilter.ALL,
    val layout: ClassifyLayout = ClassifyLayout.LIST,
    val selectionMode: Boolean = false,
    val selectedFileIds: Set<String> = emptySet(),
    val pendingAction: PendingActionPreview? = null,
    val relocateFeedback: RelocateFeedbackState? = null,
    val locatingFileId: String? = null,
    val modEvidence: ModEvidenceUi? = null,
    val archivePreview: ArchivePreviewData? = null,
    val apkCompare: ApkCompareData? = null,
    val imagePreview: ImagePreviewData? = null,
    val textPreview: TextPreviewData? = null,
    val snackbar: UndoSnackbarUi? = null,
    val snackbarCounter: Long = 0L,
    val lastRecycledFiles: List<FileCardData> = emptyList(),
    val isScanning: Boolean = false,
    val inboxAndFavoritesCount: Int = 0,
    val customCategories: List<CustomCategoryUi> = emptyList(),
    val activeCustomCategoryPath: String? = null,
    val activeBaseCategory: BaseCategoryTab? = null,
    val isInboxAndFavoritesActive: Boolean = false,
    val customCategoryFiles: Map<String, List<FileCardData>> = emptyMap(),
    val pendingSuggestions: List<CustomCategorySuggestionUi> = emptyList(),
    val activeFileRelatedItems: List<FileCardData> = emptyList(),
    val moveDialogFile: FileCardData? = null,
    val moreDialogFile: FileCardData? = null,
    val renameDialogFile: FileCardData? = null,
    val archiveTargetDialog: ArchivePreviewData? = null
)

fun ClassifyUiState.matchesSource(file: FileCardData): Boolean {
    return when (activeSourceFilter) {
        SourceFilter.ALL -> true
        SourceFilter.WECHAT -> file.sourceBadge == SourceBadge.WECHAT
        SourceFilter.QQ -> file.sourceBadge == SourceBadge.QQ
        SourceFilter.DOWNLOAD -> file.sourceBadge == SourceBadge.DOWNLOAD
        SourceFilter.NETDISK -> when (activeNetdiskFilter) {
            NetdiskSubFilter.BAIDU -> file.sourceBadge == SourceBadge.BAIDU_NETDISK
            NetdiskSubFilter.QUARK -> file.sourceBadge == SourceBadge.QUARK
            NetdiskSubFilter.ALIYUN -> file.sourceBadge == SourceBadge.ALIYUNPAN
            NetdiskSubFilter.THUNDER -> file.sourceBadge == SourceBadge.THUNDER
            NetdiskSubFilter.PAN123 -> file.sourceBadge == SourceBadge.PAN123
            null -> file.sourceBadge in setOf(
                SourceBadge.BAIDU_NETDISK,
                SourceBadge.QUARK,
                SourceBadge.ALIYUNPAN,
                SourceBadge.THUNDER,
                SourceBadge.PAN123
            )
        }
        SourceFilter.BT -> file.sourceBadge == SourceBadge.BT
        SourceFilter.ALBUM -> file.sourceBadge == SourceBadge.ALBUM
        SourceFilter.INBOX -> file.sourceBadge == SourceBadge.INBOX
        SourceFilter.CUSTOM -> file.sourceBadge == SourceBadge.CUSTOM
    }
}

private fun ClassifyUiState.matchesDetailFilter(file: FileCardData, nowMs: Long): Boolean {
    if (activeCategory == null && activeBaseCategory == null && !isInboxAndFavoritesActive) return true
    return when (detailFilter) {
        DetailFilter.ALL -> true
        DetailFilter.RECENT_7_DAYS -> nowMs - file.mtimeMs <= 7L * 24L * 60L * 60L * 1000L
        DetailFilter.LARGE_FILES -> file.sizeBytes >= 100L * 1024L * 1024L
        DetailFilter.FAVORITE -> file.isFavorite
        DetailFilter.TAGGED -> file.sourceBadge != SourceBadge.NONE || file.protectionBadges.isNotEmpty()
    }
}

fun ClassifyUiState.filesForCustomCategory(categoryPath: String): List<FileCardData> {
    customCategoryFiles[categoryPath]?.let { return it }
    return allFiles.filter { file ->
        file.customCategoryPaths.any { assigned -> assigned == categoryPath || assigned.startsWith("$categoryPath/") }
    }
}

fun ClassifyUiState.filteredFiles(nowMs: Long = System.currentTimeMillis()): List<FileCardData> {
    val inDetail = activeCategory != null || activeBaseCategory != null || isInboxAndFavoritesActive
    val keyword = (if (inDetail) detailQuery else query).trim().lowercase()
    return allFiles.filter { file ->
        val category = file.categoryHint ?: categoryForExtension(file.displayName.substringAfterLast('.', ""))
        val categoryOk = when {
            activeBaseCategory != null -> category in activeBaseCategory.categories
            activeCategory != null -> category == activeCategory
            else -> true
        }
        val sourceOk = if (isInboxAndFavoritesActive) {
            file.sourceBadge == SourceBadge.INBOX || file.isFavorite
        } else {
            matchesSource(file)
        }
        val detailOk = matchesDetailFilter(file, nowMs)
        val queryOk = keyword.isEmpty() ||
            file.displayName.lowercase().contains(keyword) ||
            file.originalName.orEmpty().lowercase().contains(keyword) ||
            file.physicalPath.lowercase().contains(keyword) ||
            file.mimeType.orEmpty().lowercase().contains(keyword)
        categoryOk && sourceOk && detailOk && queryOk
    }
}

fun ClassifyUiState.selectedFiles(): List<FileCardData> =
    allFiles.filter { it.fileId in selectedFileIds }

interface ClassifyActions {
    fun onQueryChange(value: String) {}
    fun onImmediateRescan() {}
    fun onCancelScan() {}
    fun onSourceFilterSelect(filter: SourceFilter) {}
    fun onNetdiskFilterSelect(filter: NetdiskSubFilter?) {}
    fun onCategoryClick(category: VirtualCategory) {}
    fun onCategoryProtectedClick(category: VirtualCategory) {}
    fun onOpenPhysicalBrowser() {}
    fun onOpenInbox() {
        onSourceFilterSelect(SourceFilter.INBOX)
    }
    fun onBackToGrid() {}
    fun onDetailQueryChange(value: String) {}
    fun onDetailFilterChange(filter: DetailFilter) {}
    fun onToggleLayout() {}
    fun onEnterSelectionMode(fileId: String? = null) {}
    fun onExitSelectionMode() {}
    fun onFileSelectionChange(fileId: String, selected: Boolean) {}
    fun onSelectAllUnprotected() {}
    fun onFileClick(file: FileCardData) {}
    fun onFileAction(file: FileCardData, action: FileAction) {}
    fun onDuplicateDedup(keepPath: String, recyclePaths: List<String>) {}
    fun onGeneratePendingPreview() {}
    fun onPendingConfirm() {}
    fun onPendingCancel() {}
    fun onPendingDismiss() {}
    fun onRelocateAction(feedback: RelocateFeedbackState, action: RelocateAction) {}
    fun onRelocateDismiss() {}
    fun onSnackbarUndo() {}
    fun onSnackbarDismiss() {}
    fun onStartLocalScan() {}
    fun onShareToInboxInfo() {}
    fun onViewSources() {}
    fun onViewPermissionGuide() {}
    fun onViewFailureQueue() {}
    fun onRetryFailed() {}
    fun onReauthorize() {}
    fun onConfigureByok() {}
    fun onDismissModEvidence() {}
    fun onCorrectModCategory(fileId: String, target: VirtualCategory) {}
    fun onUnlockModProtection(fileId: String) {}
    fun onArchiveDismiss() {}
    fun onArchiveNextPreview() {}
    fun onArchiveSaveEntry(entry: ArchiveEntryUi) {}
    fun onArchiveChooseTargetDir() {}
    fun onArchiveOpenExternalBt() {}
    fun onArchiveOpenModEvidence() {}
    fun onArchiveOpenWithOtherApp() {}
    fun onDismissMoveDialog() {}
    fun onConfirmMoveFile(file: FileCardData, targetDir: String) {}
    fun onDismissMoreDialog() {}
    fun onOpenRenameDialog(file: FileCardData) {}
    fun onDismissRenameDialog() {}
    fun onConfirmRenameFile(file: FileCardData, newName: String) {}
    fun onDismissArchiveTargetDialog() {}
    fun onConfirmArchiveExtract(archive: ArchivePreviewData, targetDir: String) {}
    fun onApkDismiss() {}
    fun onApkOpenInstaller() {}
    fun onApkSendToCleanPreview() {}
    fun onApkOpenGovernPermission() {}
    fun onDismissImagePreview() {}
    fun onDismissTextPreview() {}
    fun onImagePreviewOpenWith() {}
    fun onImagePreviewShare() {}
    fun onTextPreviewOpenWith() {}
    fun onTextPreviewShare() {}
    fun onMoveToRecycle(file: FileCardData) {
        if (!file.isSelectionLocked && file.state != FileState.RECYCLED) {
            onDuplicateDedup("", listOf(file.physicalPath))
        }
    }
    fun onOpenInboxAndFavorites() {
        onOpenInbox()
    }
    fun onBaseCategorySelect(tab: BaseCategoryTab) {
        onCategoryClick(tab.primaryCategory)
    }
    fun onCustomCategorySelect(categoryPath: String?) {}
    fun onCreateCustomCategory(categoryPath: String, memoryHint: String? = null) {}
    fun onAiClusterRequest(intent: String? = null) {}
    fun onAcceptSuggestion(suggestion: CustomCategorySuggestionUi) {
        onAcceptSuggestion(suggestion.suggestionId)
    }
    fun onAcceptSuggestion(suggestionId: String) {}
    fun onRejectSuggestion(suggestion: CustomCategorySuggestionUi) {
        onRejectSuggestion(suggestion.suggestionId)
    }
    fun onRejectSuggestion(suggestionId: String) {}
    open fun onAcceptAllSuggestions() {}
    open fun onRejectAllSuggestions() {}
    fun onAssignCustomCategory(file: FileCardData, categoryPath: String, memoryNote: String? = null) {}
    fun onUpdateCustomCategoryHint(categoryPath: String, memoryHint: String) {}
    fun onDeleteCustomCategoryAction(categoryPath: String) {}
    fun onSmartMatchCustomCategory(categoryPath: String) {}
    fun onToggleFavorite(file: FileCardData) {
        onToggleFavorite(file.fileId)
    }
    fun onToggleFavorite(fileId: String) {}
    fun onRelatedFileClick(file: FileCardData) {
        onFileClick(file)
    }
}

class ClassifyStateHolder(initial: ClassifyUiState = demoClassifyState()) : ClassifyActions {

    var state by mutableStateOf(initial)
        private set

    override fun onQueryChange(value: String) {
        state = state.copy(query = value)
    }

    override fun onImmediateRescan() {
        state = state.copy(
            screenState = ClassifyScreenState.S4_LOADING,
            isScanning = true,
            scanProgress = ScanProgressUi(state.allFiles.size, true)
        )
    }

    override fun onCancelScan() {
        val hasIndex = state.allFiles.isNotEmpty() || state.categories.any { it.itemCount > 0 }
        state = state.copy(
            screenState = if (hasIndex) ClassifyScreenState.S6_READY else ClassifyScreenState.S1_EMPTY_FIRST_RUN,
            isScanning = false,
            scanProgress = null
        )
    }

    override fun onSourceFilterSelect(filter: SourceFilter) {
        state = state.copy(
            activeSourceFilter = filter,
            activeNetdiskFilter = if (filter == SourceFilter.NETDISK) state.activeNetdiskFilter else null,
            isInboxAndFavoritesActive = false
        )
    }

    override fun onNetdiskFilterSelect(filter: NetdiskSubFilter?) {
        state = state.copy(activeNetdiskFilter = filter)
    }

    override fun onCategoryClick(category: VirtualCategory) {
        state = state.copy(
            activeCategory = category,
            activeBaseCategory = null,
            activeCustomCategoryPath = null,
            isInboxAndFavoritesActive = false,
            detailQuery = "",
            detailFilter = DetailFilter.ALL,
            selectionMode = false,
            selectedFileIds = emptySet(),
            apkCompare = null
        )
    }

    override fun onCategoryProtectedClick(category: VirtualCategory) {
        val protectedFile = state.allFiles.firstOrNull {
            ProtectionBadge.MOD_PROTECTION in it.protectionBadges &&
                (it.categoryHint ?: categoryForExtension(it.displayName.substringAfterLast('.', ""))) == category
        } ?: state.allFiles.firstOrNull { ProtectionBadge.MOD_PROTECTION in it.protectionBadges }
        val evidence = protectedFile?.let { modEvidenceFor(it) }
        if (evidence != null) {
            state = state.copy(modEvidence = evidence)
        } else {
            state = state.copy(activeCategory = category)
        }
    }

    override fun onBackToGrid() {
        state = state.copy(
            activeCategory = null,
            activeBaseCategory = null,
            activeCustomCategoryPath = null,
            isInboxAndFavoritesActive = false,
            detailQuery = "",
            detailFilter = DetailFilter.ALL,
            selectionMode = false,
            selectedFileIds = emptySet(),
            apkCompare = null
        )
    }

    override fun onOpenInboxAndFavorites() {
        state = state.copy(
            isInboxAndFavoritesActive = true,
            activeCategory = null,
            activeBaseCategory = null,
            activeCustomCategoryPath = null,
            activeSourceFilter = SourceFilter.ALL,
            detailQuery = "",
            detailFilter = DetailFilter.ALL,
            selectionMode = false,
            selectedFileIds = emptySet()
        )
    }

    override fun onBaseCategorySelect(tab: BaseCategoryTab) {
        state = state.copy(
            activeBaseCategory = tab,
            activeCategory = null,
            activeCustomCategoryPath = null,
            isInboxAndFavoritesActive = false,
            detailQuery = "",
            detailFilter = DetailFilter.ALL,
            selectionMode = false,
            selectedFileIds = emptySet()
        )
    }

    override fun onCustomCategorySelect(categoryPath: String?) {
        state = state.copy(
            activeCustomCategoryPath = categoryPath?.trim()?.trim('/')?.ifBlank { null },
            detailQuery = "",
            selectionMode = false,
            selectedFileIds = emptySet()
        )
    }

    override fun onCreateCustomCategory(categoryPath: String, memoryHint: String?) {
        val normalized = categoryPath.trim().replace('\\', '/').trim('/')
        if (normalized.isBlank()) return
        if (state.customCategories.any { it.categoryPath == normalized }) return
        val parent = normalized.substringBeforeLast('/', "").ifBlank { null }
        val newItem = CustomCategoryUi(
            categoryPath = normalized,
            parentPath = parent,
            displayName = normalized.substringAfterLast('/'),
            memoryHint = memoryHint,
            fileCount = 0,
            isAiSuggested = false
        )
        state = state.copy(customCategories = state.customCategories + newItem)
    }

    override fun onAiClusterRequest(intent: String?) {
        if (state.pendingSuggestions.isNotEmpty()) return
        state = state.copy(
            pendingSuggestions = listOf(
                CustomCategorySuggestionUi(
                    suggestionId = "suggest-study",
                    title = intent?.takeIf { it.isNotBlank() } ?: "学习与课程资料",
                    categoryPath = intent?.takeIf { it.isNotBlank() } ?: "学习/课程资料",
                    fileCount = 6,
                    reason = "按文件名关键词与用途聚合",
                    isAiSuggested = true
                )
            )
        )
    }

    override fun onAcceptSuggestion(suggestion: CustomCategorySuggestionUi) {
        val normalized = suggestion.categoryPath.trim().trim('/')
        val updatedCategories = if (state.customCategories.none { it.categoryPath == normalized }) {
            state.customCategories + CustomCategoryUi(
                categoryPath = normalized,
                parentPath = normalized.substringBeforeLast('/', "").ifBlank { null },
                displayName = normalized.substringAfterLast('/'),
                memoryHint = suggestion.memoryHint,
                fileCount = suggestion.fileCount,
                isAiSuggested = suggestion.isAiSuggested
            )
        } else {
            state.customCategories
        }
        state = state.copy(
            customCategories = updatedCategories,
            pendingSuggestions = state.pendingSuggestions.filterNot { it.suggestionId == suggestion.suggestionId }
        )
    }

    override fun onRejectSuggestion(suggestion: CustomCategorySuggestionUi) {
        state = state.copy(
            pendingSuggestions = state.pendingSuggestions.filterNot { it.suggestionId == suggestion.suggestionId }
        )
    }

    override fun onAcceptAllSuggestions() {
        state.pendingSuggestions.toList().forEach(::onAcceptSuggestion)
    }

    override fun onRejectAllSuggestions() {
        state = state.copy(pendingSuggestions = emptyList())
    }

    override fun onAssignCustomCategory(file: FileCardData, categoryPath: String, memoryNote: String?) {
        val normalized = categoryPath.trim().trim('/')
        if (normalized.isBlank()) return
        val updatedFiles = state.allFiles.map { item ->
            if (item.fileId == file.fileId) {
                item.copy(customCategoryPaths = (item.customCategoryPaths + normalized).distinct())
            } else {
                item
            }
        }
        val updatedCategories = if (state.customCategories.any { it.categoryPath == normalized }) {
            state.customCategories.map { cat ->
                if (cat.categoryPath == normalized) {
                    val count = updatedFiles.count { normalized in it.customCategoryPaths }
                    cat.copy(fileCount = count, memoryHint = memoryNote ?: cat.memoryHint)
                } else cat
            }
        } else {
            state.customCategories + CustomCategoryUi(
                categoryPath = normalized,
                parentPath = normalized.substringBeforeLast('/', "").ifBlank { null },
                displayName = normalized.substringAfterLast('/'),
                memoryHint = memoryNote,
                fileCount = updatedFiles.count { normalized in it.customCategoryPaths }
            )
        }
        state = state.copy(allFiles = updatedFiles, customCategories = updatedCategories)
    }

    override fun onToggleFavorite(file: FileCardData) {
        state = state.copy(
            allFiles = state.allFiles.map { item ->
                if (item.fileId == file.fileId) item.copy(isFavorite = !item.isFavorite) else item
            }
        )
    }

    override fun onDetailQueryChange(value: String) {
        state = state.copy(detailQuery = value)
    }

    override fun onDetailFilterChange(filter: DetailFilter) {
        state = state.copy(detailFilter = filter)
    }

    override fun onToggleLayout() {
        state = state.copy(
            layout = if (state.layout == ClassifyLayout.LIST) ClassifyLayout.GRID else ClassifyLayout.LIST
        )
    }

    override fun onEnterSelectionMode(fileId: String?) {
        val selected = state.selectedFileIds.toMutableSet()
        if (fileId != null) {
            val file = state.allFiles.firstOrNull { it.fileId == fileId }
            if (file != null && !file.isSelectionLocked) selected.add(fileId)
        }
        state = state.copy(selectionMode = true, selectedFileIds = selected)
    }

    override fun onExitSelectionMode() {
        state = state.copy(selectionMode = false, selectedFileIds = emptySet())
    }

    override fun onFileSelectionChange(fileId: String, selected: Boolean) {
        val file = state.allFiles.firstOrNull { it.fileId == fileId } ?: return
        if (selected && file.isSelectionLocked) return
        val updated = if (selected) state.selectedFileIds + fileId else state.selectedFileIds - fileId
        state = state.copy(selectionMode = true, selectedFileIds = updated)
    }

    override fun onSelectAllUnprotected() {
        val selectable = state.filteredFiles().filterNot { it.isSelectionLocked }.map { it.fileId }.toSet()
        state = state.copy(selectionMode = true, selectedFileIds = selectable)
    }

    override fun onFileClick(file: FileCardData) {
        when {
            state.selectionMode -> onFileSelectionChange(file.fileId, file.fileId !in state.selectedFileIds)
            file.sourceUnavailable || file.fileId == "f-saf" -> {
                state = state.copy(
                    relocateFeedback = RelocateFeedbackState.SourceUnavailable(
                        fileId = file.fileId,
                        displayName = file.displayName,
                        path = file.physicalPath
                    )
                )
            }
            file.state == FileState.MISSING -> {
                state = state.copy(
                    relocateFeedback = RelocateFeedbackState.NotFound(
                        fileId = file.fileId,
                        displayName = file.displayName,
                        oldPath = file.physicalPath,
                        lastIndexedAtMs = file.lastIndexedAtMs ?: state.indexStatus.lastScanAtMs
                    )
                )
            }
            file.state == FileState.MOVED -> {
                state = state.copy(
                    relocateFeedback = RelocateFeedbackState.Found(
                        fileId = file.fileId,
                        displayName = file.displayName,
                        oldPath = file.physicalPath,
                        newPath = "Download/WeiXin/archive/" + file.displayName
                    )
                )
            }
            file.state == FileState.REPLACED -> {
                state = state.copy(
                    relocateFeedback = RelocateFeedbackState.ContentUpdated(
                        fileId = file.fileId,
                        displayName = file.displayName,
                        path = file.physicalPath
                    )
                )
            }
            ProtectionBadge.MOD_PROTECTION in file.protectionBadges -> {
                modEvidenceFor(file)?.let { state = state.copy(modEvidence = it) }
            }
            file.isTorrent || file.displayName.endsWith(".zip", ignoreCase = true) -> {
                buildArchivePreview(file)?.let { state = state.copy(archivePreview = it) }
            }
            file.displayName.endsWith(".apk", ignoreCase = true) -> {
                state = state.copy(apkCompare = buildApkCompare(file))
            }
            file.categoryHint == VirtualCategory.IMAGE ||
                file.mimeType?.startsWith("image/") == true -> {
                state = state.copy(imagePreview = imagePreviewFor(file))
            }
            file.displayName.substringAfterLast('.', "").lowercase() in TEXT_PREVIEW_EXTENSIONS -> {
                state = state.copy(textPreview = textPreviewFor(file))
            }
            else -> onFileAction(file, FileAction.OPEN_WITH)
        }
    }

    override fun onFileAction(file: FileCardData, action: FileAction) {
        when (action) {
            FileAction.PREVIEW -> when {
                file.isTorrent || file.displayName.endsWith(".zip", ignoreCase = true) ->
                    buildArchivePreview(file)?.let { state = state.copy(archivePreview = it) }
                file.displayName.endsWith(".apk", ignoreCase = true) ->
                    state = state.copy(apkCompare = buildApkCompare(file))
                ProtectionBadge.MOD_PROTECTION in file.protectionBadges ->
                    modEvidenceFor(file)?.let { state = state.copy(modEvidence = it) }
                else -> onFileClick(file)
            }
            FileAction.LOCATE -> {
                when {
                    file.sourceUnavailable || file.fileId == "f-saf" -> {
                        state = state.copy(
                            relocateFeedback = RelocateFeedbackState.SourceUnavailable(
                                file.fileId,
                                file.displayName,
                                file.physicalPath
                            )
                        )
                    }
                    file.state == FileState.MISSING -> {
                        state = state.copy(
                            relocateFeedback = RelocateFeedbackState.NotFound(
                                file.fileId,
                                file.displayName,
                                file.physicalPath,
                                file.lastIndexedAtMs ?: state.indexStatus.lastScanAtMs
                            )
                        )
                    }
                    file.state == FileState.MOVED -> {
                        state = state.copy(
                            relocateFeedback = RelocateFeedbackState.Found(
                                file.fileId,
                                file.displayName,
                                file.physicalPath,
                                "Download/WeiXin/archive/" + file.displayName
                            )
                        )
                    }
                    file.state == FileState.REPLACED -> {
                        state = state.copy(
                            relocateFeedback = RelocateFeedbackState.ContentUpdated(
                                file.fileId,
                                file.displayName,
                                file.physicalPath
                            )
                        )
                    }
                    else -> Unit
                }
            }
            FileAction.EXTRACT -> {
                buildArchivePreview(file)?.let { state = state.copy(archivePreview = it) }
            }
            FileAction.COMPARE_VERSIONS -> {
                state = state.copy(apkCompare = buildApkCompare(file))
            }
            FileAction.VIEW_PROTECTION_EVIDENCE -> {
                modEvidenceFor(file)?.let { state = state.copy(modEvidence = it) }
            }
            else -> Unit
        }
    }

    override fun onDuplicateDedup(keepPath: String, recyclePaths: List<String>) {
        val group = state.allFiles.firstNotNullOfOrNull { it.duplicateGroup } ?: return
        val copies = group.paths.filter { it.physicalPath in recyclePaths }
        if (copies.isEmpty()) return
        val now = System.currentTimeMillis()
        val items = copies.map { copy ->
            PendingPreviewItem(
                itemId = copy.physicalPath,
                fileId = null,
                displayName = copy.physicalPath.substringAfterLast('/'),
                sourcePath = copy.physicalPath,
                targetPath = ".insitu_recycle/" + copy.physicalPath.substringAfterLast('/'),
                sizeBytes = copy.sizeBytes,
                conflictStrategy = ConflictStrategy.AUTO_RENAME,
                selectable = true,
                lockedReason = null,
                sensitiveFlag = false
            )
        }
        val totalBytes = copies.sumOf { it.sizeBytes }
        state = state.copy(
            pendingAction = PendingActionPreview(
                actionId = "demo-dedup-${now}",
                actionType = PendingActionType.RECYCLE,
                creator = ActionCreator.USER_MANUAL,
                state = "PENDING",
                title = "",
                canExecute = true,
                disableReason = null,
                totalCount = items.size,
                totalBytes = totalBytes,
                estimatedReleasableBytes = totalBytes,
                createdAtMs = now,
                expiresAtMs = now + 30L * 60L * 1000L,
                reversibilityNote = "",
                crossVolumeWarning = null,
                items = items,
                omittedItemCount = 0
            )
        )
    }

    override fun onGeneratePendingPreview() {
        val files = state.selectedFiles()
        if (files.isEmpty()) return
        val now = System.currentTimeMillis()
        val items = files.map { file ->
            PendingPreviewItem(
                itemId = file.fileId,
                fileId = file.fileId,
                displayName = file.displayName,
                sourcePath = file.physicalPath,
                targetPath = ".insitu_recycle/${file.fileId}",
                sizeBytes = file.sizeBytes,
                conflictStrategy = ConflictStrategy.AUTO_RENAME,
                selectable = !file.isSelectionLocked,
                lockedReason = if (file.isSelectionLocked) "protected" else null,
                sensitiveFlag = ProtectionBadge.LOCAL_ONLY in file.protectionBadges
            )
        }
        val totalBytes = files.sumOf { it.sizeBytes }
        state = state.copy(
            pendingAction = PendingActionPreview(
                actionId = "demo-recycle-${now}",
                actionType = PendingActionType.RECYCLE,
                creator = ActionCreator.USER_MANUAL,
                state = "PENDING",
                title = "",
                canExecute = true,
                disableReason = null,
                totalCount = items.size,
                totalBytes = totalBytes,
                estimatedReleasableBytes = totalBytes,
                createdAtMs = now,
                expiresAtMs = now + 30L * 60L * 1000L,
                reversibilityNote = "",
                crossVolumeWarning = null,
                items = items,
                omittedItemCount = 0
            )
        )
    }

    override fun onPendingConfirm() {
        val pending = state.pendingAction ?: return
        val count = pending.items.size
        val ids = pending.items.mapNotNull { it.fileId }.toSet()
        val removed = state.allFiles.filter { it.fileId in ids }
        val kind = when (pending.actionType) {
            PendingActionType.MOVE -> UndoKind.MOVED
            PendingActionType.RECYCLE, PendingActionType.RESIDUAL_CLEAN, PendingActionType.PURGE_RECYCLE -> UndoKind.RECYCLED
            else -> null
        }
        val nextCounter = state.snackbarCounter + 1
        state = state.copy(
            pendingAction = null,
            selectionMode = false,
            selectedFileIds = emptySet(),
            allFiles = state.allFiles.filterNot { it.fileId in ids },
            lastRecycledFiles = removed,
            snackbarCounter = nextCounter,
            snackbar = kind?.let { UndoSnackbarUi(nextCounter, it, count) }
        )
    }

    override fun onPendingCancel() {
        state = state.copy(pendingAction = null)
    }

    override fun onPendingDismiss() {
        state = state.copy(pendingAction = null)
    }

    override fun onRelocateAction(feedback: RelocateFeedbackState, action: RelocateAction) {
        when (action) {
            RelocateAction.UPDATE_INDEX_AND_OPEN, RelocateAction.UPDATE_INDEX_ONLY -> {
                val found = feedback as? RelocateFeedbackState.Found
                state = if (found != null) {
                    state.copy(
                        allFiles = state.allFiles.map { file ->
                            if (file.fileId == found.fileId) {
                                file.copy(
                                    physicalPath = found.newPath,
                                    state = FileState.ACTIVE,
                                    sourceUnavailable = false,
                                    lastIndexedAtMs = System.currentTimeMillis()
                                )
                            } else {
                                file
                            }
                        },
                        relocateFeedback = null
                    )
                } else {
                    state.copy(relocateFeedback = null)
                }
            }
            RelocateAction.ACKNOWLEDGE, RelocateAction.NOT_NOW, RelocateAction.REPARSE_LATER ->
                state = state.copy(relocateFeedback = null)
            RelocateAction.REPARSE_AND_OPEN -> {
                state = state.copy(
                    allFiles = state.allFiles.map { file ->
                        if (file.fileId == feedback.fileId) file.copy(state = FileState.ACTIVE) else file
                    },
                    relocateFeedback = null
                )
            }
            RelocateAction.RESCAN -> {
                state = state.copy(relocateFeedback = null)
                onImmediateRescan()
            }
            RelocateAction.REMOVE_FROM_INDEX -> {
                state = state.copy(
                    allFiles = state.allFiles.filterNot { it.fileId == feedback.fileId },
                    relocateFeedback = null
                )
            }
            RelocateAction.RESTORE_FROM_INBOX, RelocateAction.REAUTHORIZE ->
                state = state.copy(relocateFeedback = null)
        }
    }

    override fun onRelocateDismiss() {
        state = state.copy(relocateFeedback = null)
    }

    override fun onSnackbarUndo() {
        val snackbar = state.snackbar ?: return
        val restored = if (snackbar.kind == UndoKind.RECYCLED || snackbar.kind == UndoKind.MOVED) {
            state.lastRecycledFiles
        } else {
            emptyList()
        }
        state = state.copy(
            allFiles = restored + state.allFiles,
            lastRecycledFiles = emptyList(),
            snackbar = null
        )
    }

    override fun onSnackbarDismiss() {
        state = state.copy(snackbar = null, lastRecycledFiles = emptyList())
    }

    override fun onStartLocalScan() {
        state = state.copy(
            screenState = ClassifyScreenState.S4_LOADING,
            scanProgress = ScanProgressUi(state.allFiles.size, true)
        )
    }

    override fun onOpenInbox() {
        state = state.copy(
            activeSourceFilter = SourceFilter.INBOX,
            activeNetdiskFilter = null,
            activeCategory = null,
            query = "",
            detailQuery = ""
        )
    }

    override fun onRetryFailed() {
        onImmediateRescan()
    }

    override fun onReauthorize() {
        onStartLocalScan()
    }

    override fun onDismissModEvidence() {
        state = state.copy(modEvidence = null)
    }

    override fun onCorrectModCategory(fileId: String, target: VirtualCategory) {
        state = state.copy(
            allFiles = state.allFiles.map { file ->
                if (file.fileId == fileId) {
                    file.copy(
                        categoryHint = target,
                        protectionBadges = file.protectionBadges.filterNot { it == ProtectionBadge.MOD_PROTECTION }
                    )
                } else {
                    file
                }
            },
            modEvidence = null
        )
    }

    override fun onUnlockModProtection(fileId: String) {
        state = state.copy(
            allFiles = state.allFiles.map { file ->
                if (file.fileId == fileId) {
                    file.copy(
                        protectionBadges = file.protectionBadges.filterNot { it == ProtectionBadge.MOD_PROTECTION }
                    )
                } else {
                    file
                }
            },
            modEvidence = null
        )
    }

    override fun onArchiveDismiss() {
        state = state.copy(archivePreview = null)
    }

    override fun onDismissImagePreview() {
        state = state.copy(imagePreview = null)
    }

    override fun onDismissTextPreview() {
        state = state.copy(textPreview = null)
    }

    override fun onImagePreviewOpenWith() {
        val preview = state.imagePreview ?: return
        val target = state.allFiles.firstOrNull {
            it.fileId == preview.fileId || it.physicalPath == preview.physicalPath
        } ?: return
        onFileAction(target, FileAction.OPEN_WITH)
    }

    override fun onImagePreviewShare() {
        val preview = state.imagePreview ?: return
        val target = state.allFiles.firstOrNull {
            it.fileId == preview.fileId || it.physicalPath == preview.physicalPath
        } ?: return
        onFileAction(target, FileAction.SHARE)
    }

    override fun onTextPreviewOpenWith() {
        val preview = state.textPreview ?: return
        val target = state.allFiles.firstOrNull {
            it.fileId == preview.fileId || it.physicalPath == preview.physicalPath
        } ?: return
        onFileAction(target, FileAction.OPEN_WITH)
    }

    override fun onTextPreviewShare() {
        val preview = state.textPreview ?: return
        val target = state.allFiles.firstOrNull {
            it.fileId == preview.fileId || it.physicalPath == preview.physicalPath
        } ?: return
        onFileAction(target, FileAction.SHARE)
    }

    override fun onMoveToRecycle(file: FileCardData) {
        if (file.isSelectionLocked || file.state == FileState.RECYCLED) return
        val now = System.currentTimeMillis()
        val item = PendingPreviewItem(
            itemId = file.fileId,
            fileId = file.fileId,
            displayName = file.displayName,
            sourcePath = file.physicalPath,
            targetPath = ".insitu_recycle/${file.fileId}",
            sizeBytes = file.sizeBytes,
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            selectable = true,
            lockedReason = null,
            sensitiveFlag = ProtectionBadge.LOCAL_ONLY in file.protectionBadges
        )
        state = state.copy(
            pendingAction = PendingActionPreview(
                actionId = "demo-single-recycle-${now}",
                actionType = PendingActionType.RECYCLE,
                creator = ActionCreator.USER_MANUAL,
                state = "PENDING",
                title = "",
                canExecute = true,
                disableReason = null,
                totalCount = 1,
                totalBytes = file.sizeBytes,
                estimatedReleasableBytes = file.sizeBytes,
                createdAtMs = now,
                expiresAtMs = now + 30L * 60L * 1000L,
                reversibilityNote = "",
                crossVolumeWarning = null,
                items = listOf(item),
                omittedItemCount = 0
            )
        )
    }

    override fun onArchiveNextPreview() {
        val archive = state.archivePreview ?: return
        val now = System.currentTimeMillis()
        val targetBase = archive.suggestedTargetDir ?: "Download/Extract_${archive.archiveName}"
        val files = archive.entries.filterNot { it.isDir }
        val shown = files.take(5)
        val items = shown.mapIndexed { index, entry ->
            PendingPreviewItem(
                itemId = "extract-$index",
                fileId = null,
                displayName = entry.innerName,
                sourcePath = archive.physicalPath,
                targetPath = "$targetBase/${entry.innerPath}",
                sizeBytes = entry.uncompressedSize,
                conflictStrategy = ConflictStrategy.AUTO_RENAME,
                selectable = true,
                lockedReason = null,
                sensitiveFlag = false
            )
        }
        val totalBytes = files.sumOf { it.uncompressedSize }
        state = state.copy(
            archivePreview = null,
            pendingAction = PendingActionPreview(
                actionId = "demo-extract-${now}",
                actionType = PendingActionType.EXTRACT_ZIP,
                creator = ActionCreator.USER_MANUAL,
                state = "PENDING",
                title = "",
                canExecute = items.isNotEmpty(),
                disableReason = null,
                totalCount = files.size,
                totalBytes = totalBytes,
                estimatedReleasableBytes = 0L,
                createdAtMs = now,
                expiresAtMs = now + 30L * 60L * 1000L,
                reversibilityNote = "",
                crossVolumeWarning = null,
                items = items,
                omittedItemCount = (files.size - shown.size).coerceAtLeast(0)
            )
        )
    }

    override fun onArchiveOpenModEvidence() {
        val archive = state.archivePreview ?: return
        val evidence = archive.modEvidence ?: return
        state = state.copy(
            modEvidence = ModEvidenceUi(
                fileId = archive.physicalPath,
                displayName = archive.archiveName,
                physicalPath = archive.physicalPath,
                evidence = evidence,
                sensitive = false
            )
        )
    }

    override fun onApkDismiss() {
        state = state.copy(apkCompare = null)
    }

    override fun onApkSendToCleanPreview() {
        val apk = state.apkCompare ?: return
        val now = System.currentTimeMillis()
        val item = PendingPreviewItem(
            itemId = apk.physicalPath,
            fileId = state.allFiles.firstOrNull { it.physicalPath == apk.physicalPath }?.fileId,
            displayName = apk.displayName,
            sourcePath = apk.physicalPath,
            targetPath = ".insitu_recycle/${apk.displayName}",
            sizeBytes = apk.sizeBytes,
            conflictStrategy = ConflictStrategy.AUTO_RENAME,
            selectable = true,
            lockedReason = null,
            sensitiveFlag = false
        )
        state = state.copy(
            apkCompare = null,
            pendingAction = PendingActionPreview(
                actionId = "demo-apk-${now}",
                actionType = PendingActionType.RECYCLE,
                creator = ActionCreator.USER_MANUAL,
                state = "PENDING",
                title = "",
                canExecute = true,
                disableReason = null,
                totalCount = 1,
                totalBytes = apk.sizeBytes,
                estimatedReleasableBytes = apk.sizeBytes,
                createdAtMs = now,
                expiresAtMs = now + 30L * 60L * 1000L,
                reversibilityNote = "",
                crossVolumeWarning = null,
                items = listOf(item),
                omittedItemCount = 0
            )
        )
    }
}

private const val HOUR_MS = 60L * 60L * 1000L
private const val DAY_MS = 24L * HOUR_MS

private fun mb(value: Long): Long = value * 1024L * 1024L
private fun gb(value: Double): Long = (value * 1024.0 * 1024.0 * 1024.0).toLong()

private fun modEvidenceFor(file: FileCardData): ModEvidenceUi? {
    return when (file.fileId) {
        "f-zip" -> ModEvidenceUi(
            fileId = file.fileId,
            displayName = file.displayName,
            physicalPath = file.physicalPath,
            evidence = ModEvidence(
                hostApp = "Minecraft / Fabric",
                evidenceItems = listOf(
                    "ZIP magic PK\\x03\\x04",
                    "pack.mcmeta found in archive",
                    "Directory pattern /mods/"
                ),
                matchedRuleIds = listOf("#A012"),
                confidence = 0.92,
                protectedByDefault = true
            ),
            sensitive = false
        )
        "f-obb" -> ModEvidenceUi(
            fileId = file.fileId,
            displayName = file.displayName,
            physicalPath = file.physicalPath,
            evidence = ModEvidence(
                hostApp = "Sandbox Game",
                evidenceItems = listOf("OBB container header", "Directory pattern /Android/obb/"),
                matchedRuleIds = listOf("#A030"),
                confidence = 0.86,
                protectedByDefault = true
            ),
            sensitive = false
        )
        else -> null
    }
}

private fun buildArchivePreview(file: FileCardData): ArchivePreviewData? {
    val now = System.currentTimeMillis()
    return when (file.fileId) {
        "f-zip" -> {
            val entries = listOf(
                ArchiveEntryUi("pack.mcmeta", "pack.mcmeta", 1_200L, 600L, false, "pack.mcmeta"),
                ArchiveEntryUi("assets/sounds/click.ogg", "click.ogg", 24_000L, 18_000L, false, null),
                ArchiveEntryUi("config/settings.json", "settings.json", 4_800L, 1_400L, false, null),
                ArchiveEntryUi("textures/block.png", "block.png", 120_000L, 98_000L, false, null)
            )
            val total = entries.sumOf { it.uncompressedSize }
            val required = total * 11L / 10L
            ArchivePreviewData(
                archiveName = file.displayName,
                physicalPath = file.physicalPath,
                archiveSizeBytes = file.sizeBytes,
                entries = entries,
                suggestedTargetDir = "Download/Quark/Extract_modpack-resources",
                availableFreeBytes = gb(8.8),
                requiredFreeBytes = required,
                safetyReport = ZipSafetyReport(
                    isAllowed = true,
                    safeEntries = emptyList(),
                    rejectedEntries = emptyList(),
                    totalUncompressedBytes = total,
                    requiredFreeBytes = required,
                    compressionRatio = 0.62
                ),
                internalModHint = true,
                modEvidence = modEvidenceFor(file)?.evidence,
                encrypted = false,
                conflictMappings = listOf(ConflictRenameUi("config.json", "config (1).json"))
            )
        }
        "f-torrent" -> {
            val meta = TorrentMeta(
                name = "linux-distro",
                totalBytes = gb(4.7),
                files = listOf(
                    TorrentMetaFile("linux-distro.iso", gb(4.6)),
                    TorrentMetaFile("README.txt", 2_048L)
                ),
                infoHashSha1Hex = "0123456789abcdef0123456789abcdef01234567",
                fileCount = 2
            )
            ArchivePreviewData(
                archiveName = file.displayName,
                physicalPath = file.physicalPath,
                archiveSizeBytes = file.sizeBytes,
                entries = meta.toArchiveEntries(),
                isTorrent = true,
                torrentMeta = meta
            )
        }
        "f-zipslip" -> {
            val entries = listOf(
                ArchiveEntryUi("../evil.sh", "evil.sh", 1_024L, 512L, false, null),
                ArchiveEntryUi("readme.txt", "readme.txt", 512L, 256L, false, null)
            )
            ArchivePreviewData(
                archiveName = file.displayName,
                physicalPath = file.physicalPath,
                archiveSizeBytes = file.sizeBytes,
                entries = entries,
                availableFreeBytes = gb(8.8),
                safetyReport = ZipSafetyReport(
                    isAllowed = false,
                    safeEntries = emptyList(),
                    rejectedEntries = listOf(
                        ZipRejection(
                            rawName = "../evil.sh",
                            reasonCode = "ZIP_SLIP_ESCAPE",
                            reason = "Path traversal .. escapes destination directory"
                        )
                    ),
                    totalUncompressedBytes = 0L,
                    requiredFreeBytes = 0L,
                    compressionRatio = 0.0
                )
            )
        }
        else -> null
    }
}

private val TEXT_PREVIEW_EXTENSIONS = setOf("txt", "md", "markdown", "json", "log", "csv", "xml")

private fun imagePreviewFor(file: FileCardData): ImagePreviewData = ImagePreviewData(
    displayName = file.displayName,
    physicalPath = file.physicalPath,
    fileId = file.fileId,
    mimeType = file.mimeType,
    sizeBytes = file.sizeBytes
)

private fun textPreviewFor(file: FileCardData): TextPreviewData = TextPreviewData(
    displayName = file.displayName,
    physicalPath = file.physicalPath,
    text = "{\n  \"file\": \"${file.displayName}\",\n  \"path\": \"${file.physicalPath}\",\n  \"size\": ${file.sizeBytes}\n}",
    fileId = file.fileId,
    mimeType = file.mimeType,
    truncated = false
)

private fun buildApkCompare(file: FileCardData): ApkCompareData = ApkCompareData(
    displayName = file.displayName,
    physicalPath = file.physicalPath,
    meta = ApkMeta(
        packageName = "com.example.demo",
        versionName = "1.2.0",
        versionCode = 12L,
        minSdk = 30,
        targetSdk = 35,
        label = "Demo App",
        formatKind = "APK"
    ),
    sizeBytes = file.sizeBytes,
    abi = "arm64-v8a",
    status = ApkCompareStatus.OLD_VERSION,
    installedVersionName = "2.1.0",
    installedVersionCode = 21L,
    parseFailed = false,
    canSendToCleanPreview = true
)

fun demoClassifyState(nowMs: Long = System.currentTimeMillis()): ClassifyUiState {
    val now = nowMs
    val duplicatePaths = listOf(
        DuplicatePathUi(
            fileId = "f-apk",
            physicalPath = "Download/WeiXin/a(1).apk",
            sizeBytes = 58_200_000L,
            mtimeMs = now - 2L * DAY_MS,
            sourceBadge = SourceBadge.WECHAT,
            recommendedKeep = true,
            keepReason = KeepReason.CANONICAL_PATH
        ),
        DuplicatePathUi(
            fileId = "f-apk-copy-1",
            physicalPath = "Download/Quark/a.apk",
            sizeBytes = 58_200_000L,
            mtimeMs = now - 9L * DAY_MS,
            sourceBadge = SourceBadge.QUARK,
            isFavorite = true,
            canSelectForDedup = false
        ),
        DuplicatePathUi(
            fileId = "f-apk-copy-2",
            physicalPath = "Download/a(1).apk",
            sizeBytes = 58_200_000L,
            mtimeMs = now - 20L * DAY_MS,
            sourceBadge = SourceBadge.DOWNLOAD,
            canSelectForDedup = true
        )
    )

    val files = listOf(
        FileCardData(
            fileId = "f-apk",
            displayName = "demo-app-1.2.0.apk",
            originalName = "a(1).apk",
            physicalPath = "Download/WeiXin/a(1).apk",
            sizeBytes = 58_200_000L,
            mtimeMs = now - 2L * DAY_MS,
            sourceBadge = SourceBadge.WECHAT,
            duplicateGroup = DuplicateGroupUi(count = 3, paths = duplicatePaths),
            protectionBadges = listOf(ProtectionBadge.OLD_APK),
            availActions = setOf(
                FileAction.PREVIEW,
                FileAction.SHARE,
                FileAction.LOCATE,
                FileAction.COMPARE_VERSIONS,
                FileAction.MOVE,
                FileAction.MORE
            ),
            categoryHint = VirtualCategory.APK,
            mimeType = "application/vnd.android.package-archive",
            lastIndexedAtMs = now - HOUR_MS
        ),
        FileCardData(
            fileId = "f-zip",
            displayName = "modpack-resources.zip",
            physicalPath = "Download/Quark/modpack-resources.zip",
            sizeBytes = 128_000_000L,
            mtimeMs = now - 3L * DAY_MS,
            sourceBadge = SourceBadge.QUARK,
            protectionBadges = listOf(ProtectionBadge.MOD_PROTECTION),
            availActions = setOf(
                FileAction.PREVIEW,
                FileAction.SHARE,
                FileAction.LOCATE,
                FileAction.EXTRACT,
                FileAction.VIEW_PROTECTION_EVIDENCE,
                FileAction.MORE
            ),
            categoryHint = VirtualCategory.MOD_RESOURCE,
            mimeType = "application/zip",
            lastIndexedAtMs = now - HOUR_MS
        ),
        FileCardData(
            fileId = "f-torrent",
            displayName = "linux-distro.torrent",
            physicalPath = "Download/Thunder/linux-distro.torrent",
            sizeBytes = 48_000L,
            mtimeMs = now - 6L * HOUR_MS,
            sourceBadge = SourceBadge.THUNDER,
            protectionBadges = listOf(ProtectionBadge.TORRENT_METADATA),
            availActions = setOf(FileAction.PREVIEW, FileAction.SHARE, FileAction.LOCATE, FileAction.MORE),
            categoryHint = VirtualCategory.ARCHIVE,
            isTorrent = true,
            mimeType = "application/x-bittorrent"
        ),
        FileCardData(
            fileId = "f-img",
            displayName = "IMG_20261220.jpg",
            physicalPath = "DCIM/Camera/IMG_20261220.jpg",
            sizeBytes = 4_200_000L,
            mtimeMs = now - 1L * DAY_MS,
            sourceBadge = SourceBadge.ALBUM,
            protectionBadges = listOf(ProtectionBadge.LOCAL_ONLY),
            isFavorite = true,
            categoryHint = VirtualCategory.IMAGE,
            mimeType = "image/jpeg"
        ),
        FileCardData(
            fileId = "f-pdf",
            displayName = "annual-report.pdf",
            physicalPath = "Documents/annual-report.pdf",
            sizeBytes = 2_800_000L,
            mtimeMs = now - 5L * DAY_MS,
            sourceBadge = SourceBadge.CUSTOM,
            categoryHint = VirtualCategory.DOCUMENT,
            mimeType = "application/pdf"
        ),
        FileCardData(
            fileId = "f-part",
            displayName = "movie.mp4.crdownload",
            physicalPath = "Download/Thunder/movie.mp4.crdownload",
            sizeBytes = 520_000_000L,
            mtimeMs = now - 10L * DAY_MS,
            sourceBadge = SourceBadge.DOWNLOAD,
            protectionBadges = listOf(ProtectionBadge.STALE_DOWNLOAD_FRAGMENT),
            availActions = setOf(FileAction.PREVIEW, FileAction.LOCATE, FileAction.MORE),
            categoryHint = VirtualCategory.OTHER
        ),
        FileCardData(
            fileId = "f-moved",
            displayName = "meeting-notes.docx",
            physicalPath = "Download/WeiXin/meeting-notes.docx",
            sizeBytes = 1_100_000L,
            mtimeMs = now - 4L * DAY_MS,
            sourceBadge = SourceBadge.WECHAT,
            categoryHint = VirtualCategory.DOCUMENT,
            state = FileState.MOVED,
            lastIndexedAtMs = now - 2L * HOUR_MS
        ),
        FileCardData(
            fileId = "f-replaced",
            displayName = "config.json",
            physicalPath = "Download/config.json",
            sizeBytes = 12_000L,
            mtimeMs = now - 30L * 60L * 1000L,
            sourceBadge = SourceBadge.DOWNLOAD,
            categoryHint = VirtualCategory.DOCUMENT,
            state = FileState.REPLACED
        ),
        FileCardData(
            fileId = "f-missing",
            displayName = "backup-old.zip",
            physicalPath = "Download/BaiduNetdisk/backup-old.zip",
            sizeBytes = 340_000_000L,
            mtimeMs = now - 15L * DAY_MS,
            sourceBadge = SourceBadge.BAIDU_NETDISK,
            categoryHint = VirtualCategory.ARCHIVE,
            state = FileState.MISSING,
            lastIndexedAtMs = now - 3L * DAY_MS
        ),
        FileCardData(
            fileId = "f-saf",
            displayName = "shared-doc.pdf",
            physicalPath = "Documents/Inbox/shared-doc.pdf",
            sizeBytes = 900_000L,
            mtimeMs = now - 2L * DAY_MS,
            sourceBadge = SourceBadge.INBOX,
            categoryHint = VirtualCategory.DOCUMENT,
            sourceUnavailable = true
        ),
        FileCardData(
            fileId = "f-zipslip",
            displayName = "risky.zip",
            physicalPath = "Download/risky.zip",
            sizeBytes = 6_400_000L,
            mtimeMs = now - 8L * DAY_MS,
            sourceBadge = SourceBadge.DOWNLOAD,
            availActions = setOf(FileAction.PREVIEW, FileAction.SHARE, FileAction.LOCATE, FileAction.EXTRACT, FileAction.MORE),
            categoryHint = VirtualCategory.ARCHIVE
        )
    )

    val categories = listOf(
        CategoryTileData(
            category = VirtualCategory.APK,
            itemCount = 42,
            totalSizeBytes = gb(1.9),
            subViewBadges = listOf(CategorySubViewBadge(CategorySubViewKind.OLD_APK, 5)),
            state = CategoryTileState.READY
        ),
        CategoryTileData(
            category = VirtualCategory.ARCHIVE,
            itemCount = 128,
            totalSizeBytes = gb(2.4),
            subViewBadges = listOf(CategorySubViewBadge(CategorySubViewKind.TORRENT, 6)),
            state = CategoryTileState.READY
        ),
        CategoryTileData(
            category = VirtualCategory.IMAGE,
            itemCount = 3_420,
            totalSizeBytes = gb(18.6),
            subViewBadges = listOf(CategorySubViewBadge(CategorySubViewKind.INFOGRAPHIC, 128)),
            state = CategoryTileState.READY
        ),
        CategoryTileData(
            category = VirtualCategory.VIDEO,
            itemCount = 186,
            totalSizeBytes = gb(42.3),
            state = CategoryTileState.READY
        ),
        CategoryTileData(
            category = VirtualCategory.DOCUMENT,
            itemCount = 512,
            totalSizeBytes = mb(860),
            state = CategoryTileState.READY
        ),
        CategoryTileData(
            category = VirtualCategory.MOD_RESOURCE,
            itemCount = 24,
            totalSizeBytes = gb(3.1),
            protectedCount = 24,
            state = CategoryTileState.DEGRADED
        ),
        CategoryTileData(
            category = VirtualCategory.AUDIO,
            itemCount = 95,
            totalSizeBytes = mb(420),
            state = CategoryTileState.READY
        ),
        CategoryTileData(
            category = VirtualCategory.OTHER,
            itemCount = 36,
            totalSizeBytes = mb(120),
            subViewBadges = listOf(CategorySubViewBadge(CategorySubViewKind.PENDING_CONFIRM, 3)),
            state = CategoryTileState.READY
        )
    )

    return ClassifyUiState(
        screenState = ClassifyScreenState.S6_READY,
        indexStatus = IndexStatusUi(
            lastScanAtMs = now - HOUR_MS,
            channelsSummary = "L0–L3",
            health = IndexHealth.GOOD
        ),
        categories = categories,
        allFiles = files.mapIndexed { index, file ->
            if (index == 0) file.copy(customCategoryPaths = listOf("学习/毕设")) else file
        },
        inboxCount = 3,
        failedItemCount = 12,
        inboxAndFavoritesCount = 5,
        customCategories = listOf(
            CustomCategoryUi(categoryPath = "学习", displayName = "学习", fileCount = 4, memoryHint = "课程与考试资料"),
            CustomCategoryUi(categoryPath = "学习/毕设", parentPath = "学习", displayName = "毕设", fileCount = 1, memoryHint = "毕业论文与开题"),
            CustomCategoryUi(categoryPath = "票据与报销", displayName = "票据与报销", fileCount = 3, memoryHint = "发票、行程单与回执", isAiSuggested = true)
        ),
        pendingSuggestions = listOf(
            CustomCategorySuggestionUi(
                suggestionId = "demo-suggestion-1",
                title = "租房合同与票据",
                categoryPath = "票据与报销/租房",
                fileCount = 3,
                reason = "文件名包含「合同」「押金」「收据」",
                isAiSuggested = true
            )
        )
    )
}
