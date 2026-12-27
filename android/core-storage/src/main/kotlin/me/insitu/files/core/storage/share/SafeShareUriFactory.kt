package me.insitu.files.core.storage.share

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.storage.executor.ShareStagingStore
import me.insitu.files.core.storage.util.Fingerprints

data class ShareCandidate(
    val fileId: String,
    val canonicalPath: String?,
    val contentUri: String?,
    val displayName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val channel: ChannelType
)

data class PreparedShareTarget(
    val uri: Uri,
    val mimeType: String,
    val displayName: String,
    val stagedInCache: Boolean
)

class SafeShareUriException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 对外安全分享 / `ACTION_VIEW` 的 URI 授权工厂（对齐 `docs/03` 6.2.2）。
 *
 * - 已是 `content://`（MediaStore / SAF / 收件箱）直接外发，不重复复制；
 * - 已在 `cacheDir/share/` 下的暂存文件直接走 `FileProvider.getUriForFile`；
 * - 其余 L1 物理路径通过 `ShareStagingStore` 复制到 `cacheDir/share/<uuid>/<name>` 后授权
 *   （物理暂存写入统一收口在 `/executor/ShareStagingStore.kt`，本类不含任何底层写/删原语，也绝不修改源文件）；
 * - 统一只授 `FLAG_GRANT_READ_URI_PERMISSION`，同时填 `EXTRA_STREAM` 与 `ClipData` 兼容国产 ROM 授权链路。
 */
class SafeShareUriFactory(
    private val context: Context,
    private val authority: String = DEFAULT_AUTHORITY,
    private val maxStagedSingleBytes: Long = 4L * 1024L * 1024L * 1024L,
    private val stagingStore: ShareStagingStore = ShareStagingStore(context.cacheDir)
) {
    companion object {
        const val DEFAULT_AUTHORITY: String = "me.insitu.files.fileprovider"

        /**
         * L1 物理文件零拷贝直连判定：已有 content:// 的候选直接外发；
         * 无 content:// 但具备 canonicalPath 的物理文件优先尝试 FileProvider 直出，失败才回退暂存复制。
         */
        fun shouldAttemptDirectFileProvider(candidate: ShareCandidate): Boolean =
            candidate.contentUri?.startsWith("content://") != true &&
                !candidate.canonicalPath.isNullOrBlank()

        fun guessMimeType(displayName: String, fallback: String? = null): String =
            when (displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                // 图片
                "jpg", "jpeg", "jpe" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "bmp" -> "image/bmp"
                "heic" -> "image/heic"
                "heif" -> "image/heif"
                "avif" -> "image/avif"
                "dng" -> "image/x-adobe-dng"
                "raw" -> "image/x-raw"
                "cr2" -> "image/x-canon-cr2"
                "nef" -> "image/x-nikon-nef"
                "arw" -> "image/x-sony-arw"
                "svg" -> "image/svg+xml"
                "ico" -> "image/x-icon"
                "tif", "tiff" -> "image/tiff"
                // 视频
                "mp4" -> "video/mp4"
                "m4v" -> "video/x-m4v"
                "mkv" -> "video/x-matroska"
                "mov" -> "video/quicktime"
                "avi" -> "video/x-msvideo"
                "wmv" -> "video/x-ms-wmv"
                "flv" -> "video/x-flv"
                "webm" -> "video/webm"
                "3gp" -> "video/3gpp"
                "3g2" -> "video/3gpp2"
                "ts", "m2ts" -> "video/mp2t"
                "rmvb" -> "application/vnd.rn-realmedia-vbr"
                "rm" -> "application/vnd.rn-realmedia"
                "mpg", "mpeg" -> "video/mpeg"
                "vob" -> "video/dvd"
                "f4v" -> "video/x-f4v"
                // 音频
                "mp3" -> "audio/mpeg"
                "m4a", "m4b" -> "audio/mp4"
                "aac" -> "audio/aac"
                "wav" -> "audio/wav"
                "flac" -> "audio/flac"
                "ogg" -> "audio/ogg"
                "opus" -> "audio/opus"
                "amr" -> "audio/amr"
                "awb" -> "audio/amr-wb"
                "wma" -> "audio/x-ms-wma"
                "ape" -> "audio/x-ape"
                "mid", "midi" -> "audio/midi"
                "aiff", "aif" -> "audio/aiff"
                "caf" -> "audio/x-caf"
                // 文档与文本
                "pdf" -> "application/pdf"
                "doc" -> "application/msword"
                "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                "xls", "et" -> "application/vnd.ms-excel"
                "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                "ppt", "dps" -> "application/vnd.ms-powerpoint"
                "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
                "wps" -> "application/vnd.ms-works"
                "txt", "md", "markdown", "log", "ini", "cfg", "conf", "properties", "srt", "vtt",
                "kt", "kts", "java", "py", "ts", "tsx", "jsx", "c", "cpp", "h", "hpp", "go",
                "rs", "sql", "sh", "bat", "ps1" -> "text/plain"
                "rtf" -> "application/rtf"
                "epub" -> "application/epub+zip"
                "mobi" -> "application/x-mobipocket-ebook"
                "azw3" -> "application/vnd.amazon.ebook"
                "csv" -> "text/csv"
                "tsv" -> "text/tab-separated-values"
                "json" -> "application/json"
                "jsonl" -> "application/x-ndjson"
                "xml" -> "application/xml"
                "yaml", "yml" -> "application/x-yaml"
                "html", "htm" -> "text/html"
                "js" -> "application/javascript"
                // 压缩包与种子
                "zip" -> "application/zip"
                "rar" -> "application/x-rar-compressed"
                "7z" -> "application/x-7z-compressed"
                "tar" -> "application/x-tar"
                "gz", "tgz" -> "application/gzip"
                "bz2" -> "application/x-bzip2"
                "xz" -> "application/x-xz"
                "zst" -> "application/zstd"
                "iso" -> "application/x-iso9660-image"
                "cab" -> "application/vnd.ms-cab-compressed"
                "lz4" -> "application/x-lz4"
                "cbr" -> "application/vnd.comicbook-rar"
                "cbz" -> "application/vnd.comicbook+zip"
                "torrent" -> "application/x-bittorrent"
                // 安装包
                "apk", "apks", "xapk", "apkm" -> "application/vnd.android.package-archive"
                else -> fallback?.takeIf { it.contains('/') } ?: "*/*"
            }
    }

    suspend fun prepare(candidates: List<ShareCandidate>): List<PreparedShareTarget> = withContext(Dispatchers.IO) {
        require(candidates.isNotEmpty()) { "分享候选不能为空" }
        runCatching { stagingStore.pruneStagingIfNeeded(excludeBatchDir = null) }
        candidates.map { c -> resolveOne(c) }
    }

    private suspend fun resolveOne(c: ShareCandidate): PreparedShareTarget {
        val existingUri = c.contentUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val mime = guessMimeType(c.displayName, c.mimeType)
        val safeName = Fingerprints.sanitizeFileName(c.displayName)

        if (existingUri != null && existingUri.scheme == "content") {
            return PreparedShareTarget(existingUri, mime, safeName, stagedInCache = false)
        }
        val path = c.canonicalPath ?: throw SafeShareUriException("文件缺少可用定位符（无 content:// 也无物理路径）：${c.displayName}")
        val sourceFile = File(path)
        if (!sourceFile.isFile || !sourceFile.canRead()) {
            throw SafeShareUriException("文件当前不可读（可能已被移动或权限已撤销）：${c.displayName}")
        }

        if (stagingStore.isUnderStaging(sourceFile)) {
            val uri = runCatching { FileProvider.getUriForFile(context, authority, sourceFile) }.getOrElse { e ->
                throw SafeShareUriException("FileProvider 无法为该暂存路径生成 URI：${e.message}", e)
            }
            return PreparedShareTarget(uri, mime, safeName, stagedInCache = true)
        }

        // L1 已授权物理文件：优先零复制直出 FileProvider URI，仅当 FileProvider 不支持该路径时才回退暂存复制。
        if (shouldAttemptDirectFileProvider(c)) {
            val directUri = runCatching { FileProvider.getUriForFile(context, authority, sourceFile) }.getOrNull()
            if (directUri != null) {
                return PreparedShareTarget(directUri, mime, safeName, stagedInCache = false)
            }
        }

        val size = sourceFile.length()
        if (size > maxStagedSingleBytes) {
            throw SafeShareUriException("文件超过单次外发暂存上限，请使用系统文件管理器直接分享：${c.displayName}")
        }

        try {
            val dest = stagingStore.stage(sourceFile, safeName, maxStagedSingleBytes)
            val uri = FileProvider.getUriForFile(context, authority, dest)
            return PreparedShareTarget(uri, mime, safeName, stagedInCache = true)
        } catch (e: SafeShareUriException) {
            throw e
        } catch (e: Exception) {
            throw SafeShareUriException("生成外发临时文件失败：${e.message}", e)
        }
    }

    fun buildViewIntent(target: PreparedShareTarget): Intent {
        val uri = target.uri
        return Intent(Intent.ACTION_VIEW).apply {
            // 必须使用 setDataAndType 原子设置 data+type，分开赋值会被后续赋值清空另一项导致无法预览。
            setDataAndType(uri, target.mimeType)
            clipData = ClipData.newRawUri("file", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildShareIntents(targets: List<PreparedShareTarget>): Intent {
        require(targets.isNotEmpty()) { "分享列表不能为空" }
        val uris = ArrayList(targets.map { it.uri })
        val firstMime = targets.map { it.mimeType }.distinct().singleOrNull() ?: "*/*"
        return if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = firstMime
                putExtra(Intent.EXTRA_STREAM, uris[0])
                clipData = ClipData.newRawUri(targets[0].displayName, uris[0])
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = firstMime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                val clip = ClipData.newRawUri("files", uris[0])
                for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    fun launchView(target: PreparedShareTarget) {
        try {
            val chooser = Intent.createChooser(buildViewIntent(target), "打开方式")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        } catch (e: ActivityNotFoundException) {
            throw SafeShareUriException("未找到可处理 ${target.mimeType} 的应用", e)
        }
    }

    fun launchShare(targets: List<PreparedShareTarget>, chooserTitle: String = "分享给") {
        try {
            val chooser = Intent.createChooser(buildShareIntents(targets), chooserTitle)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        } catch (e: ActivityNotFoundException) {
            throw SafeShareUriException("未找到可接收分享的应用", e)
        }
    }
}
