package me.insitu.files.core.storage.channel

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import me.insitu.files.core.domain.InSituPaths
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.DiscoveredEntry
import me.insitu.files.core.domain.model.FileLocation
import me.insitu.files.core.domain.model.FileStat
import me.insitu.files.core.domain.model.ScanSourceSpec
import me.insitu.files.core.domain.model.SourceAccessState
import me.insitu.files.core.domain.storage.StabilityGate
import me.insitu.files.core.domain.storage.StorageChannelAdapter
import me.insitu.files.core.storage.scan.AppFolderCollapser
import me.insitu.files.core.storage.util.Fingerprints

/** 支持单独枚举下载残片以写入 `stalled_fragments` 的只读通道扩展（残片不进 `files` 表）。 */
interface FragmentWalkSupport {
    fun walkFragments(source: ScanSourceSpec, maxDepth: Int = source.maxDepth): Flow<DiscoveredEntry>
}

/** 支持按目录 mtime 检查点跳过未变化子目录递归的通道扩展。 */
interface DirCheckpointWalkSupport {
    fun walkWithDirCheckpoints(
        source: ScanSourceSpec,
        maxDepth: Int,
        isDirUnchanged: (path: String, mtimeMs: Long) -> Boolean
    ): Flow<DiscoveredEntry>
}

/**
 * L1 直连文件系统只读适配器（MANAGE_EXTERNAL_STORAGE 或普通可读目录）。
 * 所有方法只读，不执行任何物理写入；`walk` 跳过黑名单目录、临时文件与下载残片，
 * 并将应用/游戏运行时目录折叠为单条 `software_folder` 软件汇总条目。
 */
class L1DirectStorageAdapter(
    private val context: Context? = null,
    private val fragmentGate: StabilityGate = StabilityGate(),
    private val excludedDirNames: Set<String> = DEFAULT_EXCLUDED_DIR_NAMES,
    private val volumeIdResolver: (String) -> String = { Fingerprints.defaultVolumeIdForPath(it) },
    private val foldSoftwareFolders: Boolean = true
) : StorageChannelAdapter, FragmentWalkSupport, DirCheckpointWalkSupport {

    override val channel: ChannelType = ChannelType.L1

    override suspend fun probeAccess(source: ScanSourceSpec): SourceAccessState {
        val root = rootFileOf(source)
        if (!root.exists()) return SourceAccessState.UNAVAILABLE
        return if (root.canRead()) SourceAccessState.AVAILABLE else SourceAccessState.UNAUTHORIZED
    }

    override fun walk(source: ScanSourceSpec, maxDepth: Int): Flow<DiscoveredEntry> =
        walkInternal(source, maxDepth, fragmentsOnly = false).flowOn(Dispatchers.IO)

    override fun walkWithDirCheckpoints(
        source: ScanSourceSpec,
        maxDepth: Int,
        isDirUnchanged: (path: String, mtimeMs: Long) -> Boolean
    ): Flow<DiscoveredEntry> =
        walkInternal(source, maxDepth, fragmentsOnly = false, isDirUnchanged = isDirUnchanged).flowOn(Dispatchers.IO)

    override fun walkFragments(source: ScanSourceSpec, maxDepth: Int): Flow<DiscoveredEntry> =
        walkInternal(source, maxDepth, fragmentsOnly = true).flowOn(Dispatchers.IO)

    private data class WalkNode(
        val dir: File,
        val depth: Int,
        val dirAttrs: BasicFileAttributes? = null,
        val prelistedChildren: Array<File>? = null,
        val childAttrs: Map<String, BasicFileAttributes>? = null
    )

    private fun walkInternal(
        source: ScanSourceSpec,
        maxDepth: Int,
        fragmentsOnly: Boolean,
        isDirUnchanged: ((path: String, mtimeMs: Long) -> Boolean)? = null
    ): Flow<DiscoveredEntry> = flow {
        val root = rootFileOf(source)
        if (!root.exists() || !root.canRead()) return@flow
        // 符号链接一律跳过，因此仅解析根一次，所有后代 absolutePath 即为规范路径，
        // 避免 15,000+ 次 realpath() 与每文件 5-6 次冗余 stat() FUSE 调用。
        val canonicalRoot = runCatching { root.canonicalFile }.getOrDefault(root)
        val canonicalRootPath = canonicalRoot.absolutePath
        val normRootPath = canonicalRootPath.replace('\\', '/').trimEnd('/')
        val effectiveDepth = maxDepth.coerceAtLeast(0)
        val queue = ArrayDeque<WalkNode>()
        queue.addLast(WalkNode(canonicalRoot, 0))

        while (queue.isNotEmpty()) {
            val (current, depth, dirAttrs, prelisted, cachedAttrs) = queue.removeFirst()
            val currentAttrs = dirAttrs ?: lstat(current)
            if (currentAttrs != null && currentAttrs.isRegularFile) {
                if (matchesFiltersFast(current, currentAttrs, source, fragmentsOnly, canonicalRootPath)) {
                    emit(toDiscoveredFast(current, currentAttrs, source))
                }
                continue
            }
            if (depth >= effectiveDepth) continue
            val children = prelisted ?: (current.listFiles() ?: continue)
            val attrsByPath = cachedAttrs ?: attrsMapOf(children)
            for (child in children) {
                val attrs = attrsByPath[child.absolutePath] ?: continue
                if (attrs.isSymbolicLink) continue
                if (isBlacklistedEntryFast(child, attrs)) continue

                if (attrs.isDirectory) {
                    if (depth + 1 <= effectiveDepth) {
                        if (!fragmentsOnly && foldSoftwareFolders) {
                            val childChildren = child.listFiles()
                            val childAttrs = if (childChildren != null) attrsMapOf(childChildren) else emptyMap()
                            val foldEval = AppFolderCollapser.evaluateFold(
                                dir = child,
                                normRootPath = normRootPath,
                                prelistedChildren = childChildren,
                                attrsByPath = childAttrs
                            )
                            if (foldEval.shouldFold) {
                                val canonicalPath = child.absolutePath
                                emit(
                                    AppFolderCollapser.toFoldedEntry(
                                        dir = child,
                                        source = source,
                                        canonicalPath = canonicalPath,
                                        volumeId = volumeIdResolver(canonicalPath),
                                        directSizeBytes = foldEval.directSizeBytes,
                                        mtimeMs = attrs.lastModifiedTime().toMillis()
                                    )
                                )
                                continue
                            }
                            // 未折叠：复用同一次 listFiles 与 lstat 结果继续递归，绝不二次枚举。
                            if (isDirUnchanged == null ||
                                !isDirUnchanged(child.absolutePath, attrs.lastModifiedTime().toMillis())
                            ) {
                                queue.addLast(WalkNode(child, depth + 1, attrs, childChildren, childAttrs))
                            }
                        } else if (isDirUnchanged == null ||
                            !isDirUnchanged(child.absolutePath, attrs.lastModifiedTime().toMillis())
                        ) {
                            queue.addLast(WalkNode(child, depth + 1, attrs))
                        }
                    }
                } else if (attrs.isRegularFile) {
                    if (matchesFiltersFast(child, attrs, source, fragmentsOnly, canonicalRootPath)) {
                        emit(toDiscoveredFast(child, attrs, source))
                    }
                }
            }
        }
    }

    override suspend fun stat(location: FileLocation): FileStat? {
        val file = File(location.canonicalPath)
        if (!file.exists()) return null
        return FileStat(
            sizeBytes = if (file.isDirectory) 0L else file.length(),
            mtimeMs = file.lastModified(),
            isDirectory = file.isDirectory,
            inode = inodeOf(file)
        )
    }

    override fun openRead(location: FileLocation): InputStream = FileInputStream(location.canonicalPath)

    override suspend fun findChildren(dir: FileLocation, nameFilter: String?, limit: Int): List<DiscoveredEntry> {
        val root = File(dir.canonicalPath)
        if (!root.isDirectory || !root.canRead() || limit <= 0) return emptyList()
        val filterLower = nameFilter?.lowercase(Locale.ROOT)
        val result = ArrayList<DiscoveredEntry>()
        val files = root.listFiles() ?: return emptyList()
        for (file in files) {
            if (result.size >= limit) break
            if (!file.isFile) continue
            if (isBlacklistedEntry(file)) continue
            val name = file.name
            if (filterLower != null && filterLower.isNotEmpty() && !name.lowercase(Locale.ROOT).contains(filterLower)) continue
            val source = syntheticSourceFor(root)
            if (fragmentGate.shouldSkipIndexing(name)) continue
            result.add(toDiscovered(file, source))
        }
        return result
    }

    override suspend fun listSiblingDirs(parentOfDir: String, limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val target = File(parentOfDir).canonicalFile
        val parent = target.parentFile ?: return emptyList()
        val siblings = parent.listFiles { f -> f.isDirectory && !isBlacklistedEntry(f) } ?: return emptyList()
        val result = LinkedHashSet<String>()
        if (target.isDirectory) result.add(target.path)
        siblings.sortedByDescending { it.lastModified() }.forEach { result.add(it.path) }
        return result.take(limit)
    }

    override suspend fun resolveOpenUri(location: FileLocation): String? {
        location.contentUri?.let { if (it.startsWith("content://")) return it }
        // 不依赖 MediaStore 也可由上层 SafeShareUriFactory 通过 FileProvider 包装；优先尝试 MediaStore 查询。
        val ctx = context
        if (ctx != null) {
            val found = runCatching {
                val collection = android.provider.MediaStore.Files.getContentUri("external")
                val projection = arrayOf(android.provider.MediaStore.MediaColumns._ID)
                ctx.contentResolver.query(
                    collection, projection, "_data = ?",
                    arrayOf(location.canonicalPath), null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        android.content.ContentUris.withAppendedId(collection, id).toString()
                    } else null
                }
            }.getOrNull()
            if (found != null) return found
        }
        return "file://" + location.canonicalPath
    }

    private fun rootFileOf(source: ScanSourceSpec): File {
        val path = source.canonicalRootPath ?: run {
            val uri = Uri.parse(source.rootUri)
            if (uri.scheme == "file") uri.path ?: source.rootUri else source.rootUri.removePrefix("file://")
        }
        return File(path)
    }

    private fun syntheticSourceFor(root: File): ScanSourceSpec = ScanSourceSpec(
        sourceId = "synthetic_l1_${root.name}",
        name = root.name,
        channel = ChannelType.L1,
        rootUri = root.absolutePath,
        canonicalRootPath = root.absolutePath,
        templateId = null,
        sourceTag = "L1",
        enabled = true,
        maxDepth = 1,
        maxFileSizeBytes = 0L,
        includeGlobs = emptyList(),
        excludeGlobs = emptyList(),
        status = SourceAccessState.AVAILABLE
    )

    private fun lstat(file: File): BasicFileAttributes? = runCatching {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }.getOrNull()

    private fun attrsMapOf(children: Array<File>): Map<String, BasicFileAttributes> {
        val map = HashMap<String, BasicFileAttributes>((children.size * 4) / 3 + 1)
        for (child in children) {
            if (isBlacklistedName(child.name)) continue
            lstat(child)?.let { map[child.absolutePath] = it }
        }
        return map
    }

    private fun isBlacklistedName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return name.startsWith(InSituPaths.TMP_DIR_PREFIX) ||
            lower == ".insitu_tmp" ||
            name == InSituPaths.RECYCLE_DIR_NAME ||
            lower.startsWith(".trash") ||
            lower in excludedDirNames ||
            lower in ALWAYS_EXCLUDED_NAMES
    }

    private fun isBlacklistedEntry(file: File): Boolean {
        val name = file.name
        if (isBlacklistedName(name)) return true
        val lower = name.lowercase(Locale.ROOT)
        if (file.isDirectory && lower in CACHE_DIR_NAMES) return true
        if (file.isFile && lower == ".nomedia" && file.length() == 0L) return true
        val normalizedPath = file.absolutePath.replace('\\', '/')
        if (ANDROID_PRIVATE_DIR_REGEX.containsMatchIn(normalizedPath)) return true
        return false
    }

    private fun isBlacklistedEntryFast(file: File, attrs: BasicFileAttributes): Boolean {
        val name = file.name
        if (isBlacklistedName(name)) return true
        val lower = name.lowercase(Locale.ROOT)
        if (attrs.isDirectory && lower in CACHE_DIR_NAMES) return true
        if (attrs.isRegularFile && lower == ".nomedia" && attrs.size() == 0L) return true
        val normalizedPath = file.absolutePath.replace('\\', '/')
        return ANDROID_PRIVATE_DIR_REGEX.containsMatchIn(normalizedPath)
    }

    private fun matchesFiltersFast(
        file: File,
        attrs: BasicFileAttributes?,
        source: ScanSourceSpec,
        fragmentsOnly: Boolean,
        canonicalRootPath: String
    ): Boolean {
        val name = file.name
        if (name.startsWith(InSituPaths.TMP_DIR_PREFIX)) return false
        if (name == InSituPaths.RECYCLE_DIR_NAME) return false
        val size = attrs?.size() ?: runCatching { file.length() }.getOrDefault(0L)
        if (name.equals(".nomedia", ignoreCase = true) && size == 0L) return false
        val isFragment = fragmentGate.shouldSkipIndexing(name)
        if (fragmentsOnly && !isFragment) return false
        if (!fragmentsOnly && isFragment) return false

        if (source.maxFileSizeBytes > 0L && size > source.maxFileSizeBytes) return false
        val relativePath = rootRelativizedFast(canonicalRootPath, file)
        if (source.excludeGlobs.isNotEmpty() && source.excludeGlobs.any { g -> Fingerprints.globMatches(g, relativePath) }) {
            return false
        }
        if (source.includeGlobs.isNotEmpty() && source.includeGlobs.none { g -> Fingerprints.globMatches(g, relativePath) }) {
            return false
        }
        return true
    }

    private fun rootRelativizedFast(canonicalRootPath: String, file: File): String {
        val rootNorm = canonicalRootPath.replace('\\', '/').trimEnd('/')
        val childNorm = file.absolutePath.replace('\\', '/')
        return when {
            childNorm == rootNorm -> ""
            childNorm.startsWith("$rootNorm/") -> childNorm.removePrefix("$rootNorm/")
            else -> file.name
        }
    }

    private fun toDiscovered(file: File, source: ScanSourceSpec): DiscoveredEntry {
        val canonicalPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val volumeId = volumeIdResolver(canonicalPath)
        return DiscoveredEntry(
            location = FileLocation(
                canonicalPath = canonicalPath,
                volumeId = volumeId,
                channel = ChannelType.L1,
                contentUri = null,
                documentId = null,
                inode = inodeOf(file)
            ),
            displayName = file.name,
            extension = Fingerprints.extensionOf(file.name),
            sizeBytes = file.length(),
            mtimeMs = file.lastModified(),
            inode = inodeOf(file),
            sourceId = source.sourceId,
            sourceTag = deriveSourceTag(canonicalPath, source.sourceTag),
            templateId = source.templateId,
            quickXxhash64 = null
        )
    }

    /** 由单次 NOFOLLOW lstat 属性直接构造条目：0 次 canonicalPath / length / lastModified / inode 追加调用。 */
    private fun toDiscoveredFast(
        file: File,
        attrs: BasicFileAttributes,
        source: ScanSourceSpec
    ): DiscoveredEntry {
        val canonicalPath = file.absolutePath
        val size = attrs.size().coerceAtLeast(0L)
        val mtimeMs = attrs.lastModifiedTime().toMillis()
        val inode = extractInodeFromFileKey(attrs.fileKey())
        val volumeId = volumeIdResolver(canonicalPath)
        return DiscoveredEntry(
            location = FileLocation(
                canonicalPath = canonicalPath,
                volumeId = volumeId,
                channel = ChannelType.L1,
                contentUri = null,
                documentId = null,
                inode = inode
            ),
            displayName = file.name,
            extension = Fingerprints.extensionOf(file.name),
            sizeBytes = size,
            mtimeMs = mtimeMs,
            inode = inode,
            sourceId = source.sourceId,
            sourceTag = deriveSourceTag(canonicalPath, source.sourceTag),
            templateId = source.templateId,
            quickXxhash64 = null
        )
    }

    private fun extractInodeFromFileKey(fileKey: Any?): Long? {
        if (fileKey == null) return null
        INODE_FROM_FILE_KEY_REGEX.find(fileKey.toString())?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
        val cls = fileKey.javaClass
        return runCatching { cls.getMethod("ino").invoke(fileKey) as? Number }.getOrNull()?.toLong()
            ?: runCatching { cls.getDeclaredField("ino").apply { isAccessible = true }.getLong(fileKey) }.getOrNull()
    }

    private fun deriveSourceTag(canonicalPath: String, fallback: String): String {
        val normalized = "/" + canonicalPath.replace('\\', '/').trimStart('/').lowercase(Locale.ROOT)
        fun has(token: String): Boolean = normalized.contains(token)
        return when {
            has("micromsg") || has("/weixin/") || has("wechat") || has("/download/weixin/") -> "WECHAT"
            has("qqfile_recv") || has("mobileqq") || has("/tencent/qq/") || has("/download/qq/") -> "QQ"
            has("baidunetdisk") || has("baidu_netdisk") || has("/baidu/netdisk/") -> "BAIDU_NETDISK"
            has("/quark/") || has("quarkdownload") -> "QUARK"
            has("aliyunpan") || has("ali_yun_pan") || has("/alipan/") -> "ALI_YUN_PAN"
            has("thunderdownload") || has("/thunder/") || has("xunlei") -> "THUNDER"
            has("123pan") -> "PAN_123"
            has("/screenshots/") || has("/screenshot/") -> "SCREENSHOT"
            has("/dcim/camera/") -> "CAMERA"
            has("sound_recorder") || has("/recordings/") || has("/recording/") -> "RECORDER"
            has("/download/") || has("/downloads/") -> "DOWNLOAD"
            else -> fallback
        }
    }

    private fun inodeOf(file: File): Long? = runCatching {
        val attrs = Files.readAttributes(file.toPath(), "unix:ino", LinkOption.NOFOLLOW_LINKS)
        (attrs["ino"] as? Number)?.toLong()
    }.getOrNull()

    companion object {
        val DEFAULT_EXCLUDED_DIR_NAMES: Set<String> = setOf(
            ".thumbnails", ".git", ".svn", ".hg", ".cache", "lost+found"
        )
        private val ALWAYS_EXCLUDED_NAMES: Set<String> = setOf(
            ".thumbnails", ".cache", ".git", ".svn", ".hg", ".gradle", "lost+found"
        )
        private val CACHE_DIR_NAMES: Set<String> = setOf("cache", "code_cache", "tmp")
        private val ANDROID_PRIVATE_DIR_REGEX: Regex =
            Regex("(?:^|/)Android/(?:data|obb)(?:/|$)", RegexOption.IGNORE_CASE)
        private val INODE_FROM_FILE_KEY_REGEX: Regex = Regex("ino=(-?\\d+)")
    }
}

/** L2 SAF 只读适配器：基于 DocumentsContract 批量查询，不逐文件查库、不写不删。 */
class L2SafStorageAdapter(
    private val context: Context,
    private val fragmentGate: StabilityGate = StabilityGate()
) : StorageChannelAdapter {

    override val channel: ChannelType = ChannelType.L2

    override suspend fun probeAccess(source: ScanSourceSpec): SourceAccessState {
        return try {
            val treeUri = Uri.parse(source.rootUri)
            val docId = rootDocumentId(treeUri)
            val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            context.contentResolver.query(
                childUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null
            )?.use { SourceAccessState.AVAILABLE } ?: SourceAccessState.UNAVAILABLE
        } catch (_: SecurityException) {
            SourceAccessState.UNAUTHORIZED
        } catch (_: Exception) {
            SourceAccessState.UNAVAILABLE
        }
    }

    override fun walk(source: ScanSourceSpec, maxDepth: Int): Flow<DiscoveredEntry> = flow {
        val treeUri = Uri.parse(source.rootUri)
        val rootDocId = rootDocumentId(treeUri)
        val queue = ArrayDeque<Triple<String, Int, String>>()
        queue.addLast(Triple(rootDocId, 0, ""))
        val effectiveDepth = maxDepth.coerceAtLeast(0)

        while (queue.isNotEmpty()) {
            val (parentDocId, depth, relativeParent) = queue.removeFirst()
            if (depth > effectiveDepth) continue
            for (raw in queryRawChildren(treeUri, parentDocId)) {
                val child = raw.toDiscovered(treeUri, source)
                val isDir = raw.mimeType == DocumentsContract.Document.MIME_TYPE_DIR
                if (child.displayName == InSituPaths.RECYCLE_DIR_NAME || child.displayName.startsWith(InSituPaths.TMP_DIR_PREFIX)) {
                    continue
                }
                if (isDir) {
                    if (depth < effectiveDepth) {
                        val nextRel = if (relativeParent.isEmpty()) child.displayName else "$relativeParent/${child.displayName}"
                        queue.addLast(Triple(raw.documentId, depth + 1, nextRel))
                    }
                } else {
                    if (fragmentGate.shouldSkipIndexing(child.displayName)) continue
                    if (source.maxFileSizeBytes > 0L && child.sizeBytes > source.maxFileSizeBytes) continue
                    val rel = if (relativeParent.isEmpty()) child.displayName else "$relativeParent/${child.displayName}"
                    if (source.excludeGlobs.isNotEmpty() && source.excludeGlobs.any { Fingerprints.globMatches(it, rel) }) continue
                    if (source.includeGlobs.isNotEmpty() && source.includeGlobs.none { Fingerprints.globMatches(it, rel) }) continue
                    emit(child)
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun stat(location: FileLocation): FileStat? {
        val uriString = location.contentUri ?: location.canonicalPath
        val uri = Uri.parse(uriString)
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null, null, null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val timeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val mime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx) else null
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                val mtime = if (timeIdx >= 0 && !cursor.isNull(timeIdx)) cursor.getLong(timeIdx) else 0L
                FileStat(sizeBytes = size, mtimeMs = mtime, isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR)
            }
        }.getOrNull()
    }

    override fun openRead(location: FileLocation): InputStream {
        val uri = Uri.parse(location.contentUri ?: location.canonicalPath)
        return context.contentResolver.openInputStream(uri)
            ?: throw FileNotFoundException("SAF document stream unavailable: $uri")
    }

    override suspend fun findChildren(dir: FileLocation, nameFilter: String?, limit: Int): List<DiscoveredEntry> {
        if (limit <= 0) return emptyList()
        val docUri = Uri.parse(dir.contentUri ?: dir.canonicalPath)
        val treeUri = buildTreeUriForDocument(docUri) ?: return emptyList()
        val docId = runCatching { DocumentsContract.getDocumentId(docUri) }.getOrNull() ?: return emptyList()
        val filterLower = nameFilter?.lowercase(Locale.ROOT)
        val synthetic = syntheticSource(treeUri.toString(), treeUri)
        return queryRawChildren(treeUri, docId)
            .filter { raw ->
                raw.mimeType != DocumentsContract.Document.MIME_TYPE_DIR &&
                    (filterLower.isNullOrEmpty() || raw.displayName.lowercase(Locale.ROOT).contains(filterLower))
            }
            .take(limit)
            .map { raw -> raw.toDiscovered(treeUri, synthetic) }
    }

    override suspend fun listSiblingDirs(parentOfDir: String, limit: Int): List<String> {
        if (limit <= 0) return emptyList()
        val targetUri = Uri.parse(parentOfDir)
        val treeUri = buildTreeUriForDocument(targetUri) ?: return emptyList()
        val parentDocId = parentDocumentIdOf(targetUri) ?: return emptyList()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val result = mutableListOf<String>()
        runCatching {
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_MIME_TYPE),
                null, null, null
            )?.use { cursor ->
                while (cursor.moveToNext() && result.size < limit) {
                    val mime = cursor.getString(1)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        val childId = cursor.getString(0)
                        result.add(DocumentsContract.buildDocumentUriUsingTree(treeUri, childId).toString())
                    }
                }
            }
        }
        return result
    }

    override suspend fun resolveOpenUri(location: FileLocation): String? =
        location.contentUri ?: location.canonicalPath

    private data class SafChild(
        val documentId: String,
        val displayName: String,
        val sizeBytes: Long,
        val mtimeMs: Long,
        val mimeType: String?
    )

    private fun queryRawChildren(treeUri: Uri, parentDocId: String): List<SafChild> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val out = ArrayList<SafChild>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val docId = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: "unknown"
                val size = if (cursor.isNull(2)) 0L else cursor.getLong(2)
                val mtime = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                val mime = cursor.getString(4)
                out.add(SafChild(docId, name, size, mtime, mime))
            }
        }
        return out
    }

    private fun SafChild.toDiscovered(treeUri: Uri, source: ScanSourceSpec): DiscoveredEntry {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId).toString()
        return DiscoveredEntry(
            location = FileLocation(
                canonicalPath = docUri,
                volumeId = "saf:" + (treeUri.authority ?: "default"),
                channel = ChannelType.L2,
                contentUri = docUri,
                documentId = documentId
            ),
            displayName = displayName,
            extension = Fingerprints.extensionOf(displayName),
            sizeBytes = sizeBytes,
            mtimeMs = mtimeMs,
            inode = null,
            sourceId = source.sourceId,
            sourceTag = source.sourceTag,
            templateId = source.templateId
        )
    }

    private fun rootDocumentId(treeUri: Uri): String = runCatching {
        DocumentsContract.getTreeDocumentId(treeUri)
    }.getOrNull() ?: DocumentsContract.getDocumentId(treeUri)

    /** SAF Document ID 形如 `primary:Documents/InSitu/收件箱`，逐级回退到父目录 ID。 */
    private fun parentDocumentIdOf(docUri: Uri): String? {
        val docId = runCatching { DocumentsContract.getDocumentId(docUri) }.getOrNull() ?: return null
        val colon = docId.indexOf(':')
        val prefix = if (colon >= 0) docId.substring(0, colon + 1) else ""
        val path = if (colon >= 0) docId.substring(colon + 1) else docId
        val slash = path.lastIndexOf('/')
        if (slash < 0) return null
        return prefix + path.substring(0, slash)
    }

    private fun buildTreeUriForDocument(docUri: Uri): Uri? {
        val authority = docUri.authority ?: return null
        return runCatching {
            val treeDocId = DocumentsContract.getTreeDocumentId(docUri)
            DocumentsContract.buildTreeDocumentUri(authority, treeDocId)
        }.getOrElse {
            runCatching { DocumentsContract.buildDocumentUriUsingTree(docUri, DocumentsContract.getDocumentId(docUri)) }.getOrNull()
        }
    }

    private fun syntheticSource(rootUri: String, treeUri: Uri): ScanSourceSpec = ScanSourceSpec(
        sourceId = "synthetic_l2_${treeUri.authority ?: "default"}",
        name = rootUri,
        channel = ChannelType.L2,
        rootUri = rootUri,
        canonicalRootPath = null,
        templateId = null,
        sourceTag = "L2",
        enabled = true,
        maxDepth = 2,
        maxFileSizeBytes = 0L,
        includeGlobs = emptyList(),
        excludeGlobs = emptyList(),
        status = SourceAccessState.AVAILABLE
    )
}

/** L3 Shizuku 只读桥接接口（由 :app 在 P1 注入 Binder 实现；core-storage 不绑定任何 Shizuku 写 API）。 */
interface ShizukuReadOnlyBridge {
    fun isBinderAlive(): Boolean
    fun hasReadPermission(): Boolean
    fun canRead(path: String): Boolean
    fun listEntries(path: String): List<ShizukuReadOnlyEntry>
    fun statEntry(path: String): ShizukuReadOnlyEntry?
    fun openReadStream(path: String): InputStream
}

data class ShizukuReadOnlyEntry(
    val name: String,
    val absolutePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val mtimeMs: Long
)

/**
 * L3 Shizuku 只读通道（P1 预留 + 优雅降级）。
 * 安全红线：本类与对应桥接口刻意只声明读能力，不含任何写入、重命名、删除或 shell 执行方法。
 */
class L3ShizukuReadOnlyAdapter(
    private val bridge: ShizukuReadOnlyBridge? = null,
    private val fragmentGate: StabilityGate = StabilityGate()
) : StorageChannelAdapter {

    override val channel: ChannelType = ChannelType.L3

    override suspend fun probeAccess(source: ScanSourceSpec): SourceAccessState {
        val b = bridge ?: return SourceAccessState.DISABLED
        return try {
            when {
                !b.isBinderAlive() -> SourceAccessState.UNAVAILABLE
                !b.hasReadPermission() -> SourceAccessState.UNAUTHORIZED
                else -> {
                    val root = source.canonicalRootPath ?: source.rootUri
                    if (b.canRead(root)) SourceAccessState.AVAILABLE else SourceAccessState.UNAVAILABLE
                }
            }
        } catch (_: Exception) {
            SourceAccessState.UNAVAILABLE
        }
    }

    override fun walk(source: ScanSourceSpec, maxDepth: Int): Flow<DiscoveredEntry> = flow {
        val b = bridge ?: return@flow
        if (!b.isBinderAlive() || !b.hasReadPermission()) return@flow
        val root = source.canonicalRootPath ?: source.rootUri
        if (!b.canRead(root)) return@flow

        val queue = ArrayDeque<Pair<String, Int>>()
        queue.addLast(root to 0)
        val effectiveDepth = maxDepth.coerceAtLeast(0)
        while (queue.isNotEmpty()) {
            val (dirPath, depth) = queue.removeFirst()
            val entries = runCatching { b.listEntries(dirPath) }.getOrDefault(emptyList())
            for (entry in entries) {
                if (entry.name == InSituPaths.RECYCLE_DIR_NAME || entry.name.startsWith(InSituPaths.TMP_DIR_PREFIX)) continue
                if (entry.isDirectory) {
                    if (depth < effectiveDepth) queue.addLast(entry.absolutePath to (depth + 1))
                } else {
                    if (fragmentGate.shouldSkipIndexing(entry.name)) continue
                    if (source.maxFileSizeBytes > 0L && entry.sizeBytes > source.maxFileSizeBytes) continue
                    emit(entry.toDiscovered(source))
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun stat(location: FileLocation): FileStat? {
        val b = bridge ?: return null
        if (!b.isBinderAlive() || !b.hasReadPermission()) return null
        val entry = runCatching { b.statEntry(location.canonicalPath) }.getOrNull() ?: return null
        return FileStat(entry.sizeBytes, entry.mtimeMs, entry.isDirectory)
    }

    override fun openRead(location: FileLocation): InputStream {
        val b = bridge ?: throw FileNotFoundException("L3 Shizuku bridge not bound")
        if (!b.isBinderAlive() || !b.hasReadPermission()) {
            throw SecurityException("L3 Shizuku read-only permission unavailable")
        }
        return b.openReadStream(location.canonicalPath)
    }

    override suspend fun findChildren(dir: FileLocation, nameFilter: String?, limit: Int): List<DiscoveredEntry> {
        val b = bridge ?: return emptyList()
        if (!b.isBinderAlive() || !b.hasReadPermission() || limit <= 0) return emptyList()
        val source = ScanSourceSpec(
            sourceId = "synthetic_l3", name = dir.canonicalPath, channel = ChannelType.L3,
            rootUri = dir.canonicalPath, canonicalRootPath = dir.canonicalPath, templateId = null,
            sourceTag = "L3", enabled = true, maxDepth = 1, maxFileSizeBytes = 0L,
            includeGlobs = emptyList(), excludeGlobs = emptyList(), status = SourceAccessState.AVAILABLE
        )
        val filterLower = nameFilter?.lowercase(Locale.ROOT)
        return runCatching { b.listEntries(dir.canonicalPath) }.getOrDefault(emptyList())
            .filter { !it.isDirectory && !fragmentGate.shouldSkipIndexing(it.name) }
            .filter { filterLower.isNullOrEmpty() || it.name.lowercase(Locale.ROOT).contains(filterLower) }
            .take(limit)
            .map { it.toDiscovered(source) }
    }

    override suspend fun listSiblingDirs(parentOfDir: String, limit: Int): List<String> {
        val b = bridge ?: return emptyList()
        if (!b.isBinderAlive() || !b.hasReadPermission() || limit <= 0) return emptyList()
        val parent = File(parentOfDir).parent ?: return emptyList()
        return runCatching { b.listEntries(parent) }.getOrDefault(emptyList())
            .filter { it.isDirectory }
            .take(limit)
            .map { it.absolutePath }
    }

    override suspend fun resolveOpenUri(location: FileLocation): String? =
        if (bridge != null && bridge.isBinderAlive() && bridge.hasReadPermission()) location.canonicalPath else null

    private fun ShizukuReadOnlyEntry.toDiscovered(source: ScanSourceSpec): DiscoveredEntry = DiscoveredEntry(
        location = FileLocation(
            canonicalPath = absolutePath,
            volumeId = Fingerprints.defaultVolumeIdForPath(absolutePath),
            channel = ChannelType.L3
        ),
        displayName = name,
        extension = Fingerprints.extensionOf(name),
        sizeBytes = sizeBytes,
        mtimeMs = mtimeMs,
        inode = null,
        sourceId = source.sourceId,
        sourceTag = source.sourceTag,
        templateId = source.templateId
    )
}
