package me.insitu.files.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.room.Transactor
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.entities.ResidualCandidateEntity
import me.insitu.files.core.data.db.entities.StalledFragmentEntity
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.ui.component.categoryForExtension
import me.insitu.files.feature.clean.CleanCandidateFile
import org.json.JSONArray
import org.json.JSONObject

/**
 * 清理页「全机真实体检」扫描器：直接查询本地 SQLite 与公共存储真实文件，
 * 不依赖 UI 层 500 条最近修改窗口；全程只读物理文件，写操作仅限本地候选表。
 */
@Singleton
class StorageCheckupScanner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val db: InSituDatabase
) {

    // ------------------------------------------------------------------
    // 1) 全机真实重复文件检测
    // ------------------------------------------------------------------

    suspend fun findFullDeviceDuplicates(maxGroups: Int = 80): List<CleanCandidateFile> =
        withContext(Dispatchers.IO) {
            val rows = db.useReaderConnection { transactor ->
                transactor.usePrepared(DUPLICATE_CANDIDATE_SQL) { stmt ->
                    val out = ArrayList<DuplicateRow>()
                    while (stmt.step()) {
                        out.add(
                            DuplicateRow(
                                fileId = stmt.getText(0).orEmpty(),
                                displayName = stmt.getText(1).orEmpty(),
                                physicalPath = stmt.getText(2).orEmpty(),
                                sizeBytes = stmt.getLong(3),
                                mtimeMs = stmt.getLong(4),
                                extension = stmt.getText(5).orEmpty(),
                                contentHash = stmt.getText(7),
                                quickXxhash64 = stmt.getText(6),
                                protectedFlag = stmt.getInt(8) != 0,
                                sensitiveFlag = stmt.getInt(9) != 0,
                                isFavorite = stmt.getInt(10) != 0
                            )
                        )
                    }
                    out
                }
            }
            val result = ArrayList<CleanCandidateFile>()
            var dupGroups = 0
            for ((_, sameSize) in rows.groupBy { it.sizeBytes }) {
                if (dupGroups >= maxGroups) break
                if (sameSize.size < 2) continue
                val fingerprinted = ArrayList<Pair<DuplicateRow, String>>()
                for (row in sameSize) {
                    if (!File(row.physicalPath).isFile) continue
                    val fingerprint = when {
                        !row.contentHash.isNullOrBlank() -> "c:${row.contentHash.lowercase(Locale.ROOT)}"
                        !row.quickXxhash64.isNullOrBlank() -> "q:${row.quickXxhash64.lowercase(Locale.ROOT)}"
                        else -> sampledFingerprint(row.physicalPath)?.let { "s:$it" }
                    } ?: continue
                    fingerprinted.add(row to fingerprint)
                }
                if (fingerprinted.size < 2) continue
                // 同一尺寸组内混用库内哈希与 12KB 采样哈希时统一重采样，避免漏判。
                val kinds = fingerprinted.map { it.second.substringBefore(':') }.distinct()
                val effective = if ("s" in kinds && kinds.size > 1) {
                    fingerprinted.mapNotNull { (row, _) ->
                        sampledFingerprint(row.physicalPath)?.let { row to "s:$it" }
                    }
                } else fingerprinted
                val groups = LinkedHashMap<String, List<DuplicateRow>>()
                effective.groupBy { it.second }.forEach { (fp, pairs) ->
                    val copies = pairs.map { it.first }
                    if (copies.size >= 2) groups[fp] = copies
                }
                val alreadyGrouped = groups.values.flatMap { it }.map { it.fileId }.toSet()
                effective.mapNotNull { (row, _) ->
                    row.contentHash?.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)?.let { it to row }
                }.groupBy({ it.first }, { it.second }).forEach { (hash, copies) ->
                    val extra = copies.filter { it.fileId !in alreadyGrouped }
                    if (extra.size >= 2) groups["h:$hash"] = extra
                }
                for (copies in groups.values) {
                    if (dupGroups >= maxGroups) break
                    if (copies.size < 2) continue
                    dupGroups++
                    val sorted = copies.sortedWith(
                        compareBy<DuplicateRow> { !it.isFavorite }
                            .thenBy { it.physicalPath.length }
                            .thenBy { it.physicalPath }
                            .thenBy { it.mtimeMs }
                    )
                    val canonical = sorted.first()
                    sorted.drop(1).forEach { row -> result.add(row.toCandidate()) }
                }
            }
            InSituDiagLog.info(
                InSituDiagLog.TAG_APP,
                "checkup duplicates: groups=$dupGroups, extraFiles=${result.size}"
            )
            result
        }

    /** 4KB 头 + 4KB 中 + 4KB 尾的 12KB SHA-256 快速采样指纹。 */
    private fun sampledFingerprint(path: String): String? = runCatching {
        val file = File(path)
        if (!file.isFile) return null
        val size = file.length()
        if (size <= 0L) return null
        val md = MessageDigest.getInstance("SHA-256")
        val tailOffset = (size - SAMPLE_CHUNK_BYTES).coerceAtLeast(0L)
        val middleOffset = (size / 2L - SAMPLE_CHUNK_BYTES / 2L).coerceIn(0L, tailOffset)
        RandomAccessFile(file, "r").use { raf ->
            val buffer = ByteArray(SAMPLE_CHUNK_BYTES)
            for (offset in listOf(0L, middleOffset, tailOffset).distinct()) {
                raf.seek(offset)
                var read = 0
                while (read < buffer.size) {
                    val n = raf.read(buffer, read, buffer.size - read)
                    if (n < 0) break
                    read += n
                }
                md.update(buffer, 0, read)
            }
        }
        md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }.getOrNull()

    // ------------------------------------------------------------------
    // 2) 全机真实大文件查询
    // ------------------------------------------------------------------

    suspend fun findLargeFiles(
        minBytes: Long = 50L * 1024L * 1024L,
        limit: Int = 200
    ): List<CleanCandidateFile> = withContext(Dispatchers.IO) {
        db.useReaderConnection { transactor ->
            transactor.usePrepared(LARGE_FILES_SQL) { stmt ->
                stmt.bindLong(1, minBytes)
                stmt.bindLong(2, limit.coerceIn(1, 1_000).toLong())
                val out = ArrayList<CleanCandidateFile>()
                while (stmt.step()) {
                    val path = stmt.getText(2).orEmpty()
                    val file = File(path)
                    if (!file.isFile) continue
                    out.add(
                        CleanCandidateFile(
                            fileId = stmt.getText(0).orEmpty(),
                            displayName = stmt.getText(1).orEmpty().ifBlank { path.substringAfterLast('/') },
                            physicalPath = path,
                            sizeBytes = file.length(),
                            mtimeMs = file.lastModified(),
                            category = categoryForExtension(stmt.getText(5).orEmpty()),
                            isProtected = stmt.getInt(6) != 0 || stmt.getInt(8) != 0,
                            isSensitive = stmt.getInt(7) != 0
                        )
                    )
                }
                out
            }
        }
    }

    // ------------------------------------------------------------------
    // 3) 真实卸载残留目录扫描
    // ------------------------------------------------------------------

    suspend fun scanUninstallResiduals(): List<ResidualCandidateEntity> =
        withContext(Dispatchers.IO) {
            val installedPackages = installedPackageNames()
            val nowMs = System.currentTimeMillis()
            val assetRoot = loadResidualRulesAsset()
            val assetExtensions = assetRoot?.optJSONArray("user_asset_extensions")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
                    .map { it.lowercase(Locale.ROOT) }.toSet()
            } ?: DEFAULT_USER_ASSET_EXTENSIONS
            val rules = buildResidualDirRules(assetRoot)
            val candidates = LinkedHashMap<String, ResidualCandidateEntity>()

            // a) 已知应用目录规则（内置 + 规则包 JSON + 本地规则库）
            for (rule in rules) {
                if (rule.packageName in installedPackages) continue
                for (spec in rule.paths) {
                    val relative = resolveResidualRelativePath(spec.root, spec.pattern) ?: continue
                    val dir = File(STORAGE_ROOT, relative)
                    if (!dir.isDirectory) continue
                    val stats = measureDirectory(dir, RESIDUAL_MAX_DEPTH, RESIDUAL_MAX_FILES, assetExtensions)
                    if (stats.fileCount == 0 && stats.sizeBytes <= 0L) continue
                    val path = dir.absolutePath
                    val confidence = spec.confidence.ifBlank { "LOW" }
                    val hasAssets = stats.assetCount > 0
                    val evidence = JSONArray().apply {
                        put("package_not_installed:${rule.packageName}")
                        put("dir_rule:$relative")
                        put("files=${stats.fileCount}")
                    }
                    candidates[path] = ResidualCandidateEntity(
                        candidateId = "residual:$path",
                        ruleId = rule.dbRuleId,
                        path = path,
                        packageName = rule.packageName,
                        appLabel = rule.appLabel,
                        confidence = confidence,
                        sizeBytes = stats.sizeBytes,
                        fileCount = stats.fileCount,
                        hasUserAssets = hasAssets,
                        assetSummaryJson = JSONObject().apply {
                            put("userAssetFiles", stats.assetCount)
                            put("sample", JSONArray().apply { stats.sampleAssets.forEach { put(it) } })
                        }.toString(),
                        matchedEvidenceJson = evidence.toString(),
                        channel = "L1",
                        defaultChecked = confidence.equals("HIGH", ignoreCase = true) && !hasAssets,
                        protectedFlag = false,
                        lastScannedAtMs = nowMs
                    )
                }
            }

            // b) Android/media 与 Android/obb 下直接以包名命名的目录
            for (baseName in listOf("Android/media", "Android/obb")) {
                val base = File(STORAGE_ROOT, baseName)
                val children = runCatching { base.listFiles() }.getOrNull() ?: continue
                for (dir in children) {
                    if (!dir.isDirectory) continue
                    val pkg = dir.name
                    if (!PACKAGE_DIR_REGEX.matches(pkg)) continue
                    if (pkg in installedPackages || SYSTEM_PACKAGE_PREFIX_EXCLUSIONS.any { pkg.startsWith(it) }) continue
                    val stats = measureDirectory(dir, RESIDUAL_MAX_DEPTH, RESIDUAL_MAX_FILES, assetExtensions)
                    if (stats.fileCount == 0 && stats.sizeBytes <= 0L) continue
                    val path = dir.absolutePath
                    val hasAssets = stats.assetCount > 0
                    candidates[path] = ResidualCandidateEntity(
                        candidateId = "residual:$path",
                        ruleId = null,
                        path = path,
                        packageName = pkg,
                        appLabel = null,
                        confidence = "HIGH",
                        sizeBytes = stats.sizeBytes,
                        fileCount = stats.fileCount,
                        hasUserAssets = hasAssets,
                        assetSummaryJson = JSONObject().apply {
                            put("userAssetFiles", stats.assetCount)
                            put("sample", JSONArray().apply { stats.sampleAssets.forEach { put(it) } })
                        }.toString(),
                        matchedEvidenceJson = JSONArray()
                            .put("package_dir_not_installed:$pkg")
                            .put("root:$baseName")
                            .toString(),
                        channel = "L1",
                        defaultChecked = !hasAssets,
                        protectedFlag = false,
                        lastScannedAtMs = nowMs
                    )
                }
            }

            val results = candidates.values.sortedByDescending { it.sizeBytes }
            // 替换过期候选（已重装应用或已删除目录不再残留）
            db.useWriterConnection { transactor ->
                transactor.withTransaction(Transactor.SQLiteTransactionType.IMMEDIATE) {
                    usePrepared("DELETE FROM residual_candidates") { it.step() }
                }
            }
            if (results.isNotEmpty()) db.residualCandidateDao().upsertAll(results)
            InSituDiagLog.info(
                InSituDiagLog.TAG_APP,
                "checkup residuals: found=${results.size}"
            )
            results
        }

    private fun installedPackageNames(): Set<String> {
        val manager = context.packageManager
        val apps = if (Build.VERSION.SDK_INT >= 33) {
            manager.getInstalledApplications(
                PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            manager.getInstalledApplications(PackageManager.GET_META_DATA)
        }
        return apps.mapTo(HashSet()) { it.packageName }
    }

    private fun loadResidualRulesAsset(): JSONObject? = runCatching {
        context.assets.open("rules/v1/residual_rules.json").use { stream ->
            JSONObject(String(stream.readBytes(), Charsets.UTF_8))
        }
    }.getOrNull()

    private suspend fun buildResidualDirRules(assetRoot: JSONObject?): List<ResidualDirRule> {
        val byKey = LinkedHashMap<String, ResidualDirRule>()
        fun add(
            dbRuleId: String?,
            packageName: String?,
            appLabel: String?,
            root: String,
            pattern: String,
            confidence: String
        ) {
            if (packageName.isNullOrBlank()) return
            val relative = resolveResidualRelativePath(root, pattern) ?: return
            val key = "$relative|$packageName"
            val existing = byKey[key]
            val spec = DirPathSpec(root, pattern, confidence)
            if (existing == null) {
                byKey[key] = ResidualDirRule(dbRuleId, packageName, appLabel, mutableListOf(spec))
            } else {
                if (dbRuleId != null) existing.dbRuleId = dbRuleId
                if (existing.paths.none { it.pattern.equals(pattern, ignoreCase = true) }) {
                    existing.paths.add(spec)
                }
            }
        }

        // 内置常见国内应用与 Android 目录映射
        for ((relative, packageName) in BUILTIN_APP_DIR_RULES) {
            add(null, packageName, null, "STORAGE_ROOT", relative, "LOW")
        }
        // assets/rules/v1/residual_rules.json
        assetRoot?.optJSONArray("mappings")?.let { mappings ->
            for (i in 0 until mappings.length()) {
                val mapping = mappings.optJSONObject(i) ?: continue
                val pkg = mapping.optString("package_name")
                val hint = mapping.optString("app_hint").ifBlank { null }
                val patterns = mapping.optJSONArray("dir_patterns") ?: continue
                for (j in 0 until patterns.length()) {
                    val p = patterns.optJSONObject(j) ?: continue
                    add(
                        null, pkg, hint,
                        p.optString("root").ifBlank { "STORAGE_ROOT" },
                        p.optString("pattern"),
                        p.optString("confidence").ifBlank { "LOW" }
                    )
                }
            }
        }
        // 本地导入的规则库（仅使用真实存在的 DB rule_id 以满足外键约束）
        runCatching {
            db.appSignatureRuleDao().listAll()
                .filter { it.enabled && it.ruleKind.equals("RESIDUAL_DIR", ignoreCase = true) }
        }.getOrDefault(emptyList()).forEach { rule ->
            val assetJson = runCatching { JSONObject(rule.signatureJson) }.getOrNull()
            val patterns = assetJson?.optJSONArray("dir_patterns")
            if (patterns != null && patterns.length() > 0) {
                for (j in 0 until patterns.length()) {
                    val p = patterns.optJSONObject(j) ?: continue
                    add(
                        rule.ruleId, rule.packageName ?: assetJson.optString("package_name"),
                        assetJson.optString("app_hint").ifBlank { null },
                        p.optString("root").ifBlank { "STORAGE_ROOT" },
                        p.optString("pattern"),
                        p.optString("confidence").ifBlank { "LOW" }
                    )
                }
            } else {
                val pattern = rule.dirPattern
                if (!pattern.isNullOrBlank()) {
                    add(rule.ruleId, rule.packageName, null, "STORAGE_ROOT", pattern, "LOW")
                }
            }
        }
        return byKey.values.toList()
    }

    private fun resolveResidualRelativePath(rootWire: String, pattern: String): String? {
        val clean = pattern.trim().trimStart('/').trimEnd('/').removeSuffix("/*").trimEnd('/')
        if (clean.isEmpty() || clean.contains('*') || clean.contains('?')) return null
        val prefix = when (rootWire.uppercase(Locale.ROOT)) {
            "STORAGE_ROOT" -> ""
            "DOWNLOAD" -> "Download"
            "PICTURES" -> "Pictures"
            "DCIM" -> "DCIM"
            "DOCUMENTS" -> "Documents"
            // ANDROID_DATA 属 L3 Shizuku 通道，L1 不虚标能力。
            else -> return null
        }
        return if (prefix.isEmpty()) clean else "$prefix/$clean"
    }

    private fun measureDirectory(
        root: File,
        maxDepth: Int,
        maxFiles: Int,
        assetExtensions: Set<String>
    ): DirStats {
        var sizeBytes = 0L
        var fileCount = 0
        var assetCount = 0
        val samples = ArrayList<String>(5)
        fun walk(dir: File, depth: Int) {
            if (depth > maxDepth || fileCount >= maxFiles) return
            val children = runCatching { dir.listFiles() }.getOrNull() ?: return
            for (child in children) {
                if (fileCount >= maxFiles) break
                if (child.isDirectory) {
                    walk(child, depth + 1)
                } else if (child.isFile) {
                    fileCount++
                    sizeBytes += child.length()
                    val ext = child.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (ext in assetExtensions) {
                        assetCount++
                        if (samples.size < 5) samples.add(child.name)
                    }
                }
            }
        }
        walk(root, 0)
        return DirStats(sizeBytes, fileCount, assetCount, samples)
    }

    // ------------------------------------------------------------------
    // 4) 真实未完成下载残片扫描
    // ------------------------------------------------------------------

    suspend fun scanDownloadFragments(): List<CleanCandidateFile> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, FragmentInfo>()
        val nowMs = System.currentTimeMillis()

        // a) stalled_fragments 表 + 已索引的残片文件
        val stalledPaths = db.useReaderConnection { transactor ->
            transactor.usePrepared("SELECT path, size_bytes, mtime_ms FROM stalled_fragments") { stmt ->
                val paths = ArrayList<String>()
                while (stmt.step()) {
                    val path = stmt.getText(0).orEmpty()
                    if (path.isEmpty()) continue
                    paths.add(path)
                    found[path] = FragmentInfo(path = path, sizeBytes = stmt.getLong(1), mtimeMs = stmt.getLong(2))
                }
                paths
            }
        }
        val indexedSql = buildIndexedFragmentSql()
        db.useReaderConnection { transactor ->
            transactor.usePrepared(indexedSql) { stmt ->
                FRAGMENT_EXTENSIONS.forEachIndexed { index, ext ->
                    stmt.bindText(index + 1, "%$ext")
                }
                while (stmt.step()) {
                    val path = stmt.getText(2).orEmpty()
                    if (path.isEmpty()) continue
                    val previous = found[path]
                    found[path] = FragmentInfo(
                        fileId = stmt.getText(0).orEmpty().ifBlank { previous?.fileId },
                        path = path,
                        sizeBytes = stmt.getLong(3),
                        mtimeMs = stmt.getLong(4),
                        protectedFlag = stmt.getInt(5) != 0 || stmt.getInt(7) != 0,
                        sensitiveFlag = stmt.getInt(6) != 0
                    )
                }
            }
        }

        // b) 常见下载与文档目录快速直扫（深度 <= 4，单目录最多 2000 项）
        val diskFiles = ArrayList<File>()
        for (rootPath in FRAGMENT_SCAN_ROOTS) {
            val root = File(STORAGE_ROOT, rootPath)
            if (root.isDirectory) walkFragments(root, 0, 4, 2_000, diskFiles)
        }
        for (file in diskFiles) {
            val path = file.absolutePath
            val previous = found[path]
            found[path] = FragmentInfo(
                fileId = previous?.fileId,
                path = path,
                sizeBytes = file.length(),
                mtimeMs = file.lastModified(),
                protectedFlag = previous?.protectedFlag == true,
                sensitiveFlag = previous?.sensitiveFlag == true
            )
        }

        val real = found.values.filter { File(it.path).isFile }.map { info ->
            val file = File(info.path)
            info.copy(sizeBytes = file.length(), mtimeMs = file.lastModified())
        }.sortedByDescending { it.sizeBytes }

        val realPaths = real.mapTo(HashSet()) { it.path }
        val stalePaths = stalledPaths.filter { it !in realPaths }
        if (stalePaths.isNotEmpty()) {
            for (chunk in stalePaths.chunked(400)) {
                runCatching { db.stalledFragmentDao().deleteByPaths(chunk) }
            }
        }
        if (real.isNotEmpty()) {
            val entities = real.map { info ->
                val ext = FRAGMENT_EXTENSIONS.firstOrNull { info.path.endsWith(it, ignoreCase = true) }
                    .orEmpty()
                StalledFragmentEntity(
                    fragmentId = stableFragmentId(info.path),
                    path = info.path,
                    volumeId = "external_primary",
                    parentDir = info.path.substringBeforeLast('/'),
                    fragmentExt = ext,
                    clientHint = "UNKNOWN",
                    sizeBytes = info.sizeBytes,
                    mtimeMs = info.mtimeMs,
                    lastSeenAtMs = nowMs
                )
            }
            // 先按 path 清理旧行，避免历史 fragment_id 与 path 唯一索引冲突。
            db.useWriterConnection { transactor ->
                transactor.withTransaction(Transactor.SQLiteTransactionType.IMMEDIATE) {
                    for (entity in entities) {
                        usePrepared("DELETE FROM stalled_fragments WHERE path = ?") { stmt ->
                            stmt.bindText(1, entity.path)
                            stmt.step()
                        }
                    }
                }
            }
            db.stalledFragmentDao().upsertAll(entities)
        }
        val results = real.map { info ->
            val ext = FRAGMENT_EXTENSIONS.firstOrNull { info.path.endsWith(it, ignoreCase = true) }
                .orEmpty().trimStart('.')
            CleanCandidateFile(
                fileId = info.fileId ?: stableFragmentId(info.path),
                displayName = info.path.substringAfterLast('/'),
                physicalPath = info.path,
                sizeBytes = info.sizeBytes,
                mtimeMs = info.mtimeMs,
                category = categoryForExtension(ext),
                isProtected = info.protectedFlag,
                isSensitive = info.sensitiveFlag
            )
        }
        InSituDiagLog.info(
            InSituDiagLog.TAG_APP,
            "checkup fragments: found=${results.size}"
        )
        results
    }

    private fun buildIndexedFragmentSql(): String {
        val clause = FRAGMENT_EXTENSIONS.joinToString(" OR ") { "LOWER(f.display_name) LIKE ?" }
        return "SELECT f.file_id, f.display_name, f.physical_path, f.size_bytes, f.mtime_ms, " +
            "f.protected_flag, f.sensitive_flag, f.is_favorite FROM files f " +
            "WHERE f.state IN ('active', 'moved') AND ($clause) ORDER BY f.size_bytes DESC LIMIT 2000"
    }

    private fun walkFragments(
        root: File,
        depth: Int,
        maxDepth: Int,
        maxEntriesPerDir: Int,
        out: MutableCollection<File>
    ) {
        if (depth > maxDepth) return
        val entries = runCatching { root.listFiles() }.getOrNull() ?: return
        var seen = 0
        for (entry in entries) {
            if (seen++ >= maxEntriesPerDir) break
            if (entry.isDirectory) {
                walkFragments(entry, depth + 1, maxDepth, maxEntriesPerDir, out)
            } else if (entry.isFile && FRAGMENT_EXTENSIONS.any { entry.name.endsWith(it, ignoreCase = true) }) {
                out.add(entry)
            }
        }
    }

    private fun stableFragmentId(path: String): String = runCatching {
        MessageDigest.getInstance("SHA-256")
            .digest(path.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            .take(32)
    }.getOrDefault("frag:${path.hashCode()}")

    private data class DuplicateRow(
        val fileId: String,
        val displayName: String,
        val physicalPath: String,
        val sizeBytes: Long,
        val mtimeMs: Long,
        val extension: String,
        val contentHash: String?,
        val quickXxhash64: String?,
        val protectedFlag: Boolean,
        val sensitiveFlag: Boolean,
        val isFavorite: Boolean
    ) {
        fun toCandidate(): CleanCandidateFile = CleanCandidateFile(
            fileId = fileId,
            displayName = displayName.ifBlank { physicalPath.substringAfterLast('/') },
            physicalPath = physicalPath,
            sizeBytes = sizeBytes,
            mtimeMs = mtimeMs,
            category = categoryForExtension(extension),
            isProtected = protectedFlag || isFavorite || sensitiveFlag,
            isSensitive = sensitiveFlag
        )
    }

    private data class FragmentInfo(
        val fileId: String? = null,
        val path: String,
        val sizeBytes: Long,
        val mtimeMs: Long,
        val protectedFlag: Boolean = false,
        val sensitiveFlag: Boolean = false
    )

    private data class DirPathSpec(
        val root: String,
        val pattern: String,
        val confidence: String
    )

    private class ResidualDirRule(
        var dbRuleId: String?,
        val packageName: String,
        val appLabel: String?,
        val paths: MutableList<DirPathSpec>
    )

    private data class DirStats(
        val sizeBytes: Long,
        val fileCount: Int,
        val assetCount: Int,
        val sampleAssets: List<String>
    )

    companion object {
        private const val STORAGE_ROOT: String = "/storage/emulated/0"
        private const val SAMPLE_CHUNK_BYTES: Int = 4096
        private const val RESIDUAL_MAX_DEPTH: Int = 3
        private const val RESIDUAL_MAX_FILES: Int = 400

        private val DUPLICATE_CANDIDATE_SQL: String = """
            SELECT f.file_id, f.display_name, f.physical_path, f.size_bytes, f.mtime_ms,
                   f.extension, f.quick_xxhash64, f.content_hash, f.protected_flag,
                   f.sensitive_flag, f.is_favorite
            FROM files f
            LEFT JOIN virtual_classifications vc ON f.file_id = vc.file_id
            WHERE f.state IN ('active','moved')
              AND f.size_bytes >= 4096
              AND COALESCE(vc.primary_category, 'OTHER') != 'MOD_RESOURCE'
              AND f.size_bytes IN (
                  SELECT size_bytes FROM files
                  WHERE state IN ('active','moved') AND size_bytes >= 4096
                  GROUP BY size_bytes HAVING COUNT(*) > 1
              )
            ORDER BY f.size_bytes DESC LIMIT 1200
        """.trimIndent()

        private val LARGE_FILES_SQL: String = """
            SELECT f.file_id, f.display_name, f.physical_path, f.size_bytes, f.mtime_ms,
                   f.extension, f.protected_flag, f.sensitive_flag, f.is_favorite
            FROM files f
            WHERE f.state IN ('active','moved') AND f.size_bytes >= ?
            ORDER BY f.size_bytes DESC LIMIT ?
        """.trimIndent()

        private val PACKAGE_DIR_REGEX = Regex("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+){2,}$")

        private val SYSTEM_PACKAGE_PREFIX_EXCLUSIONS: List<String> = listOf(
            "me.insitu.files", "com.android.", "com.google.", "com.miui.", "com.xiaomi."
        )

        private val FRAGMENT_EXTENSIONS: List<String> = listOf(
            ".crdownload", ".part", ".tmp", ".downloading", ".bc!", ".aria2",
            ".td", ".!ut", ".!qb", ".download", ".dltmp", ".ucdl", ".qbdl",
            ".baiduyun.p.downloading"
        )

        private val FRAGMENT_SCAN_ROOTS: List<String> = listOf(
            "Download", "BaiduNetdisk", "Quark", "UCDownloads",
            "Tencent/QQfile_recv", "Documents"
        )

        private val DEFAULT_USER_ASSET_EXTENSIONS: Set<String> = setOf(
            "jpg", "jpeg", "png", "gif", "webp", "mp4", "mov", "mkv", "mp3",
            "m4a", "wav", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "txt", "md", "zip"
        )

        private val BUILTIN_APP_DIR_RULES: Map<String, String> = linkedMapOf(
            "BaiduNetdisk" to "com.baidu.netdisk",
            "BaiduNetdiskDownload" to "com.baidu.netdisk",
            "Quark" to "com.quark.browser",
            "UCDownloads" to "com.UCMobile",
            "Bilibili" to "tv.danmaku.bili",
            "Douyin" to "com.ss.android.ugc.aweme",
            "Kuaishou" to "com.smile.gifmaker",
            "Weibo" to "com.sina.weibo",
            "Sina" to "com.sina.weibo",
            "Taobao" to "com.taobao.taobao",
            "JD" to "com.jingdong.app.mall",
            "DingTalk" to "com.alibaba.android.rimet",
            "Feishu" to "com.ss.android.lark",
            "NetEase" to "com.netease.cloudmusic",
            "QQMusic" to "com.tencent.qqmusic",
            "Kugou" to "com.kugou.android",
            "Ximalaya" to "com.ximalaya.ting.android",
            "Zhihu" to "com.zhihu.android",
            "Xiaohongshu" to "com.xingin.xhs",
            "TapTap" to "com.taptap",
            "Alipay" to "com.eg.android.AlipayGphone",
            "Youku" to "com.youku.phone",
            "iQIYI" to "com.qiyi.video",
            "TencentVideo" to "com.tencent.qqlive",
            "WPS" to "cn.wps.moffice_eng",
            "Migu" to "cmccwm.mobilemusic",
            "ThunderDownload" to "com.xunlei.downloadprovider",
            "MicroMsg" to "com.tencent.mm"
        )
    }
}
