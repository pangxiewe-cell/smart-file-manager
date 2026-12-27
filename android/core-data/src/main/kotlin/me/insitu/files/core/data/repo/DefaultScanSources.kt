package me.insitu.files.core.data.repo

import android.content.Context
import android.os.Environment
import java.io.File
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.entities.ScanSourceEntity
import me.insitu.files.core.domain.InSituPaths

/**
 * 首次启动/按需授权后播种真实扫描源（此前 scan_sources 表始终为空，导致扫描一键空转）。
 *
 * - L0 收件箱始终登记，无全部文件访问权限时仅扫它；
 * - 获得全部文件访问权限时仅登记唯一全机源 `l1_full_storage`（`/storage/emulated/0`，maxDepth=16），
 *   并停用旧版碎片预设源，避免同一文件被重复遍历；具体来源标签由 L1 适配器按路径特征推导；
 * - 重复调用幂等：保留既有 `createdAtMs` / `lastScanAtMs`，不抹掉扫描历史；
 * - 绝不写任何用户物理文件，也不越权访问 Android/data、Android/obb 私有目录。
 */
object DefaultScanSources {
    const val L0_INBOX_SOURCE_ID: String = "l0_inbox_default"
    const val L1_FULL_STORAGE_SOURCE_ID: String = "l1_full_storage"

    /** 旧版公共存储路径（无 Context 时兜底保留，兼容既有调用方与历史数据）。 */
    fun l0InboxDirPath(): String = InSituPaths.inboxPath(externalStorageRoot())

    /**
     * Android 11–15 零权限必可写的 L0 收件箱目录：
     * 优先应用专属外部目录 `getExternalFilesDir("inbox")`，不可用时兜底 `filesDir/inbox`。
     */
    fun l0InboxDirPath(context: Context): String {
        val appContext = context.applicationContext ?: context
        val external = runCatching { appContext.getExternalFilesDir(INBOX_DIR_NAME) }.getOrNull()
        if (external != null) {
            val ready = external.isDirectory ||
                runCatching { external.mkdirs() }.getOrDefault(false) ||
                external.isDirectory
            if (ready) return external.absolutePath
        }
        val internal = File(appContext.filesDir, INBOX_DIR_NAME)
        runCatching { if (!internal.exists()) internal.mkdirs() }
        return internal.absolutePath
    }

    suspend fun ensureSources(
        db: InSituDatabase,
        hasAllFilesAccess: Boolean,
        context: Context? = null
    ) {
        val now = System.currentTimeMillis()
        val existingById = db.scanSourceDao().listAll().associateBy { it.sourceId }
        val toUpsert = ArrayList<ScanSourceEntity>()

        // 传入 Context 时使用零权限应用专属目录，并同步更新既有 l0_inbox_default 记录的路径。
        val inboxPath = if (context != null) l0InboxDirPath(context) else l0InboxDirPath()
        val existingL0 = existingById[L0_INBOX_SOURCE_ID]
        toUpsert.add(
            ScanSourceEntity(
                sourceId = L0_INBOX_SOURCE_ID,
                name = existingL0?.name ?: "原位收件箱",
                channel = "L0",
                rootUri = "file://$inboxPath",
                canonicalRootPath = inboxPath,
                templateId = null,
                sourceTag = "INBOX",
                enabled = true,
                maxDepth = existingL0?.maxDepth ?: 6,
                maxFileSizeBytes = 0L,
                status = "AVAILABLE",
                lastScanCursor = existingL0?.lastScanCursor,
                lastScanAtMs = existingL0?.lastScanAtMs,
                createdAtMs = existingL0?.createdAtMs ?: now,
                updatedAtMs = now
            )
        )

        if (hasAllFilesAccess) {
            // L1 全机模式：以 /storage/emulated/0 整盘根注册唯一全机源，彻底替代旧碎片预设源，避免同一文件双扫。
            val root = externalStorageRoot()
            val rootFile = File(root)
            val canonicalRoot = if (rootFile.exists()) {
                runCatching { rootFile.canonicalPath }.getOrDefault(root)
            } else {
                root
            }
            val existingFull = existingById[L1_FULL_STORAGE_SOURCE_ID]
            toUpsert.add(
                ScanSourceEntity(
                    sourceId = L1_FULL_STORAGE_SOURCE_ID,
                    name = "全机存储",
                    channel = "L1",
                    rootUri = "file://$canonicalRoot",
                    canonicalRootPath = canonicalRoot,
                    templateId = null,
                    sourceTag = existingFull?.sourceTag ?: "L1",
                    enabled = existingFull?.enabled ?: true,
                    maxDepth = FULL_STORAGE_MAX_DEPTH,
                    maxFileSizeBytes = 0L,
                    status = "AVAILABLE",
                    lastScanCursor = existingFull?.lastScanCursor,
                    lastScanAtMs = existingFull?.lastScanAtMs,
                    createdAtMs = existingFull?.createdAtMs ?: now,
                    updatedAtMs = now
                )
            )
            // 停用旧版碎片预设源及其他 L1 源（保留历史记录与游标，但不再参与扫描，避免与全机源重复遍历）。
            // 注意 scan_sources 存在 (channel, canonical_root_path) 唯一索引：同根旧源已被上面的 REPLACE 覆盖，不能再回写。
            val normalizedFullRoot = canonicalRoot.trimEnd('/')
            for (existing in existingById.values) {
                if (existing.channel != "L1") continue
                if (existing.sourceId == L1_FULL_STORAGE_SOURCE_ID) continue
                if (existing.canonicalRootPath?.trimEnd('/') == normalizedFullRoot) continue
                if (!existing.enabled) continue
                toUpsert.add(existing.copy(enabled = false, updatedAtMs = now))
            }
        } else {
            // 失去全部文件访问权限时停用全机源，仅保留 L0 收件箱可扫。
            val existingFull = existingById[L1_FULL_STORAGE_SOURCE_ID]
            if (existingFull != null && existingFull.enabled) {
                toUpsert.add(existingFull.copy(enabled = false, updatedAtMs = now))
            }
        }
        if (toUpsert.isNotEmpty()) db.scanSourceDao().upsertAll(toUpsert)
    }

    private fun externalStorageRoot(): String = runCatching {
        Environment.getExternalStorageDirectory().absolutePath
    }.getOrDefault("/storage/emulated/0")

    private const val INBOX_DIR_NAME: String = "inbox"
    private const val FULL_STORAGE_MAX_DEPTH: Int = 16
}
