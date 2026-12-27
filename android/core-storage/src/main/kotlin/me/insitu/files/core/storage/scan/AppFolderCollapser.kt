package me.insitu.files.core.storage.scan

import java.io.File
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.DiscoveredEntry
import me.insitu.files.core.domain.model.FileLocation
import me.insitu.files.core.domain.model.ScanSourceSpec
import me.insitu.files.core.storage.util.Fingerprints

/**
 * 折叠软件/游戏运行目录汇总标记（DiscoveredEntry.sourceTag == software_folder）。
 * 因领域 DiscoveredEntry 位于 :core-domain 不可在此修改，使用扩展属性提供 `isSoftwareFolded` 读取语义。
 */
val DiscoveredEntry.isSoftwareFolded: Boolean
    get() = sourceTag.equals(AppFolderCollapser.SOURCE_TAG, ignoreCase = true)

/**
 * 纯 JVM 折叠决策器：识别应用/游戏/SDK 运行时目录（大量 .dat/.bin/.pak/.db 等内部文件或包名目录），
 * 在 L1 扫描时折叠为单条「软件」虚拟分类汇总条目，避免递归产出数千条垃圾运行时碎片并默认锁定保护。
 * 绝不折叠用户公共根目录，也不移动或修改任何物理文件。
 */
object AppFolderCollapser {
    const val SOURCE_TAG: String = "software_folder"

    private const val MIN_RUNTIME_FILE_COUNT: Int = 15
    private const val MIN_RUNTIME_RATIO: Double = 0.75
    private const val MAX_RATIO_SAMPLE_FILES: Int = 2000
    private const val MAX_SUM_FILES: Int = 5000

    private val NEVER_FOLD_NAMES: Set<String> = setOf(
        "download", "downloads", "documents", "pictures", "dcim", "movies", "music",
        "recordings", "baidunetdisk", "quark", "wechat", "qq", "insitu"
    )

    private val KNOWN_RUNTIME_DIR_NAMES: Set<String> = setOf(
        "miui", "tencent", "games", "obb"
    )

    private val ANDROID_MEDIA_CHILD_REGEX: Regex =
        Regex("(?:^|/)android/media/[^/]+", RegexOption.IGNORE_CASE)

    private val PACKAGE_DIR_REGEX: Regex =
        Regex("^(?:com|org|net|cn|io)\\.[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)*$")

    private val RUNTIME_EXTS: Set<String> = setOf(
        "dat", "bin", "pak", "db", "db-wal", "db-shm", "log", "cfg", "ini", "so", "dex",
        "cache", "tmp", "bak", "0", "1", "nomedia", "res", "assets", "bundle"
    )

    private val USER_DOC_EXTS: Set<String> = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "wps", "et", "dps", "ofd",
        "caj", "txt", "md", "epub", "mobi", "azw3"
    )

    private val USER_ARCHIVE_EXTS: Set<String> = setOf(
        "zip", "rar", "7z", "tar", "gz", "tgz", "xz", "bz2", "iso", "zst", "cab"
    )

    private val USER_APK_EXTS: Set<String> = setOf("apk", "apks", "xapk", "apkm")

    /** 单次计算折叠决策与直接子文件总大小，供 L1 遍历复用同一次 listFiles/lstat 结果。 */
    data class FoldEvalResult(val shouldFold: Boolean, val directSizeBytes: Long)

    /** 是否应将 [dir] 折叠为单条软件汇总条目。[scanRoot] 非空时绝不折叠扫描根本身。 */
    fun shouldFold(dir: File, scanRoot: File? = null): Boolean {
        if (!dir.isDirectory) return false
        val normPath = normalizeSlash(runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath))
        val normRoot = scanRoot?.let { normalizeSlash(runCatching { it.canonicalPath }.getOrDefault(it.absolutePath)) }
        return evaluateFoldCore(dir, normPath, normRoot, null, null).shouldFold
    }

    fun shouldFold(dirPath: String): Boolean = shouldFold(File(dirPath))

    /**
     * 快速折叠评估：绝不调用 `canonicalPath`，`prelistedChildren` 非空时绝不二次 `listFiles()`；
     * `attrsByPath`（键为 `child.absolutePath`）非空时直接复用已读取的 NOFOLLOW lstat 属性，
     * 零额外 stat 系统调用即可得到决策与直接文件大小。
     */
    fun evaluateFold(
        dir: File,
        normRootPath: String?,
        prelistedChildren: Array<File>? = null,
        attrsByPath: Map<String, BasicFileAttributes>? = null
    ): FoldEvalResult = evaluateFoldCore(
        dir = dir,
        normPath = normalizeSlash(dir.absolutePath),
        normRoot = normRootPath?.let(::normalizeSlash),
        prelistedChildren = prelistedChildren,
        attrsByPath = attrsByPath
    )

    private fun evaluateFoldCore(
        dir: File,
        normPath: String,
        normRoot: String?,
        prelistedChildren: Array<File>?,
        attrsByPath: Map<String, BasicFileAttributes>?
    ): FoldEvalResult {
        val name = dir.name
        if (name.isBlank()) return FoldEvalResult(false, 0L)
        val lowerName = name.lowercase(Locale.ROOT)
        if (lowerName in NEVER_FOLD_NAMES) return FoldEvalResult(false, 0L)
        if (normPath == "/storage/emulated/0" || normPath == "/sdcard") return FoldEvalResult(false, 0L)
        if (normRoot != null && normPath == normRoot) return FoldEvalResult(false, 0L)

        val children = prelistedChildren ?: (dir.listFiles() ?: return FoldEvalResult(false, 0L))
        var directSizeBytes = 0L
        var summedFiles = 0
        val directFiles = ArrayList<File>(minOf(children.size, MAX_RATIO_SAMPLE_FILES))
        var hasNomedia = false
        for (child in children) {
            val attrs = attrsByPath?.get(child.absolutePath)
            val isRegularFile = attrs?.isRegularFile ?: child.isFile
            if (!isRegularFile) continue
            val childName = child.name
            if (childName.equals(".nomedia", ignoreCase = true)) hasNomedia = true
            if (summedFiles < MAX_SUM_FILES) {
                directSizeBytes += (attrs?.size() ?: child.length()).coerceAtLeast(0L)
                summedFiles++
            }
            if (directFiles.size < MAX_RATIO_SAMPLE_FILES) directFiles.add(child)
        }
        val hasUserContent = directFiles.any { file -> isUserDocArchiveOrApk(file.name) }
        if (hasUserContent) return FoldEvalResult(false, directSizeBytes)

        // Android/media/<包名> 及其内部子目录
        if (ANDROID_MEDIA_CHILD_REGEX.containsMatchIn(normPath)) return FoldEvalResult(true, directSizeBytes)
        // 已知运行时目录名（MIUI / Tencent / games / obb）
        if (lowerName in KNOWN_RUNTIME_DIR_NAMES) return FoldEvalResult(true, directSizeBytes)
        // com.* 等包名目录（确保不吞掉用户文档/压缩包/安装包）
        if (PACKAGE_DIR_REGEX.matches(name)) return FoldEvalResult(true, directSizeBytes)
        if (hasNomedia) return FoldEvalResult(true, directSizeBytes)

        if (directFiles.size >= MIN_RUNTIME_FILE_COUNT) {
            val runtimeCount = directFiles.count { runtimeExt(it.name) in RUNTIME_EXTS }
            val ratio = runtimeCount.toDouble() / directFiles.size.toDouble()
            if (ratio >= MIN_RUNTIME_RATIO) return FoldEvalResult(true, directSizeBytes)
        }
        return FoldEvalResult(false, directSizeBytes)
    }

    /** 汇总目录直接子文件大小（有界遍历前 5000 个直接文件，不递归子目录、不读文件内容）。 */
    fun summedDirectSizeBytes(dir: File): Long {
        val children = dir.listFiles() ?: return 0L
        var total = 0L
        var count = 0
        for (child in children) {
            if (count >= MAX_SUM_FILES) break
            if (child.isFile) {
                total += child.length().coerceAtLeast(0L)
                count++
            }
        }
        return total
    }

    /** 构造单条折叠合成 DiscoveredEntry（sourceTag=software_folder，extension 留空，inode 置空避免误配移动）。 */
    fun toFoldedEntry(
        dir: File,
        source: ScanSourceSpec,
        canonicalPath: String = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath),
        volumeId: String = Fingerprints.defaultVolumeIdForPath(canonicalPath),
        directSizeBytes: Long? = null,
        mtimeMs: Long? = null
    ): DiscoveredEntry {
        return DiscoveredEntry(
            location = FileLocation(
                canonicalPath = canonicalPath,
                volumeId = volumeId,
                channel = if (source.channel == ChannelType.L0) ChannelType.L0 else ChannelType.L1,
                contentUri = null,
                documentId = null,
                inode = null
            ),
            displayName = dir.name,
            extension = "",
            sizeBytes = directSizeBytes ?: summedDirectSizeBytes(dir),
            mtimeMs = mtimeMs ?: dir.lastModified(),
            inode = null,
            sourceId = source.sourceId,
            sourceTag = SOURCE_TAG,
            templateId = source.templateId,
            quickXxhash64 = null
        )
    }

    private fun isUserDocArchiveOrApk(fileName: String): Boolean {
        val ext = runtimeExt(fileName)
        return ext in USER_DOC_EXTS || ext in USER_ARCHIVE_EXTS || ext in USER_APK_EXTS
    }

    private fun runtimeExt(fileName: String): String = fileName.lowercase(Locale.ROOT).substringAfterLast('.', "")

    private fun normalizeSlash(path: String): String = path.replace('\\', '/').trimEnd('/')
}
