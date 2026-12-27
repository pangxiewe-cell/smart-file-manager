package me.insitu.files.core.storage.scan

import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import me.insitu.files.core.domain.classify.ClassificationInput
import me.insitu.files.core.domain.classify.ClassificationResult
import me.insitu.files.core.domain.classify.DefaultVirtualClassifierEngine
import me.insitu.files.core.domain.classify.ModSignatureRule
import me.insitu.files.core.domain.classify.VirtualClassifierEngine
import me.insitu.files.core.domain.model.ArchiveEntryData
import me.insitu.files.core.domain.model.MetadataExtData
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.model.ResourceType
import me.insitu.files.core.domain.parser.FileProbe
import me.insitu.files.core.domain.parser.ProbeResult
import me.insitu.files.core.domain.parser.ProbeSource
import me.insitu.files.core.parser.probe.MagicBytesFileProbe
import me.insitu.files.core.storage.util.Fingerprints

/**
 * 文件性质自动分析：Magic Bytes 探测 + 轻量 ZIP/APK/Torrent 结构特征 + 内置规则 + [VirtualClassifierEngine]。
 *
 * 只读文件头与 ZIP 中央目录，不整文件加载、不写任何物理文件；8 大性质分类全部由真实内容特征推导，
 * 绝不按来源目录臆测分类。探测结果与分类引擎结果之间增加一层“普通格式/模组资源纠偏”：
 * - 普通图片/视频/音频/文档/压缩包绝不因通用格式指纹规则（低置信）被误判为模组资源；
 * - 真实模组/依赖资源后缀（.so/.dex/.jar/.mcpack/.gguf/.ttf 等）与模组 ZIP 清单保持默认保护。
 */
class FileNatureAnalyzer(
    private val probe: FileProbe = MagicBytesFileProbe,
    private val classifier: VirtualClassifierEngine = DefaultVirtualClassifierEngine(),
    private val rulesSupplier: () -> List<ModSignatureRule> = { emptyList() }
) {
    @Volatile
    private var cachedRules: List<ModSignatureRule> = emptyList()

    /** 规则包导入或启动完成后刷新内置规则缓存；扫描/入箱热路径只读缓存，不做数据库 IO。 */
    fun setRules(rules: List<ModSignatureRule>) {
        cachedRules = rules
    }

    data class NatureAnalysis(
        val probe: ProbeResult,
        val classification: ClassificationResult,
        val archiveEntries: List<ArchiveEntryData> = emptyList(),
        val metadataExt: MetadataExtData? = null
    )

    fun analyze(
        path: String,
        displayName: String,
        sizeBytes: Long,
        extension: String,
        relativeParentDir: String,
        sourceTag: String,
        templateId: String? = null,
        headBytes: ByteArray = ByteArray(0)
    ): NatureAnalysis? {
        val file = File(path)
        val ext = extension.trimStart('.').ifBlank { displayName.substringAfterLast('.', "") }
            .lowercase(Locale.ROOT)

        // 折叠软件目录（sourceTag=software_folder 或目录条目）直接归「软件」MOD_RESOURCE 并默认保护。
        if (sourceTag.equals(AppFolderCollapser.SOURCE_TAG, ignoreCase = true) || file.isDirectory) {
            val folderProbe = ProbeResult(
                detectedFormat = "SOFTWARE_FOLDER",
                mimeType = "inode/directory",
                magicHex = "",
                extensionMismatch = false,
                isEncrypted = false,
                primaryCategory = PrimaryCategory.MOD_RESOURCE,
                isArchiveContainer = false,
                isApkFamily = false
            )
            val folderClassification = ClassificationResult(
                primaryCategory = PrimaryCategory.MOD_RESOURCE,
                subCategory = ResourceType.SOFTWARE_RESOURCE.wire.uppercase(Locale.ROOT),
                auxTags = listOf("疑似软件运行资源"),
                resourceType = ResourceType.SOFTWARE_RESOURCE,
                hostAppDesc = null,
                recognitionSource = "parser",
                confidence = 0.99,
                matchedRuleIds = listOf("builtin.software_folder.folded"),
                evidence = listOf("软件/游戏运行目录折叠汇总（原位只读保护）"),
                protectedFlag = true,
                protectReason = "软件/游戏运行目录默认保护，防止误删破坏路径依赖",
                manualOverride = false,
                protectionUnlockedByUser = false,
                needsUserConfirmation = false
            )
            return NatureAnalysis(probe = folderProbe, classification = folderClassification)
        }

        // 明确无歧义标准用户扩展名快速路径：未传入测试 headBytes 时免读 4KB 磁盘头。
        // APK 家族同样走免读头快路径，避免真机上 ZIP 中央目录检查失败或误落 ARCHIVE/OTHER。
        if (headBytes.isEmpty() && (isFastPathExtension(ext) || isFastApkExtension(ext))) {
            if (!file.isFile) return null
            return fastExtensionAnalysis(ext)
        }

        val head = if (headBytes.isNotEmpty()) headBytes else FileBundleFactory.readHead(file, HEAD_BYTES)
        if (!file.isFile && head.isEmpty()) return null

        val probeResult = probe.probe(headSource(head, sizeBytes), displayName)
        val magicUpper = probeResult.magicHex.uppercase(Locale.ROOT)
        val isZipContainer = probeResult.detectedFormat in ZIP_FORMATS ||
            magicUpper.startsWith("504B0304") || magicUpper.startsWith("504B0506") || magicUpper.startsWith("504B0708")
        val isTorrent = probeResult.detectedFormat == "TORRENT" ||
            (ext == "torrent" && head.firstOrNull() == 'd'.code.toByte() &&
                head.toString(Charsets.ISO_8859_1).contains("4:info"))

        val zipFacts = if (isZipContainer) inspectZipCentralDirectory(file) else null
        val archiveEntries = zipFacts?.entries.orEmpty()
        val featureHits = zipFacts?.featureHits.orEmpty()
        val encryptedArchive = probeResult.isEncrypted || zipFacts?.isEncrypted == true
        val manifestJsonHasPackFormat = zipFacts?.manifestJsonHasPackFormat == true

        val input = ClassificationInput(
            fileId = "pending",
            displayName = displayName,
            extension = ext,
            relativeParentDir = relativeParentDir,
            sourceTag = sourceTag,
            templateId = templateId,
            probe = probeResult,
            archiveEntries = archiveEntries.ifEmpty { null },
            archiveFeatureHits = featureHits,
            isEncryptedArchive = encryptedArchive,
            manifestJsonHasPackFormat = manifestJsonHasPackFormat,
            torrentBencodeVerified = isTorrent
        )
        val rules = cachedRules.ifEmpty { runCatching { rulesSupplier() }.getOrDefault(emptyList()) }
        val rawResult = classifier.classifyLocal(input, rules)
        val result = reconcileWithProbe(rawResult, probeResult, ext, archiveEntries)
        val metadataExt = when {
            zipFacts != null -> MetadataExtData(
                archiveEntryCount = zipFacts.entries.size,
                archiveUncompressedBytes = zipFacts.entries.sumOf { it.uncompressedSize }.takeIf { it > 0L },
                archiveFeatures = featureHits
            )
            isTorrent -> MetadataExtData(torrentMetaJson = "{\"verified\":true}")
            else -> null
        }
        return NatureAnalysis(
            probe = probeResult,
            classification = result,
            archiveEntries = archiveEntries,
            metadataExt = metadataExt
        )
    }

    /**
     * 以真实 Magic/后缀证据对分类引擎结果纠偏：
     * 1) 真实模组资源后缀/强特征/模组 ZIP 清单 → 保证 MOD_RESOURCE 且默认保护（修复引擎未覆盖的 jar/dex/mcpack 等）；
     * 2) 低置信通用格式规则（如 PNG/JPEG/ZIP 指纹规则）造成的伪模组 → 还原为普通分类并解除保护；
     * 3) 引擎未覆盖的普通后缀/探测格式（HEIC/DNG/WPS/EPUB/AMR/M4A/TS 等）→ 归入正确一级分类。
     */
    private fun reconcileWithProbe(
        result: ClassificationResult,
        probe: ProbeResult,
        ext: String,
        archiveEntries: List<ArchiveEntryData>
    ): ClassificationResult {
        if (result.primaryCategory == PrimaryCategory.APK) return result

        val strongOrdinaryFormat = probe.primaryCategory in ORDINARY_CATEGORIES &&
            probe.detectedFormat != "UNKNOWN" &&
            probe.detectedFormat !in GENERIC_CONTAINER_FORMATS
        val modManifestHit = MOD_MANIFESTS.any { manifest ->
            archiveEntries.any { entry ->
                !entry.isDir && (entry.innerName.equals(manifest, ignoreCase = true) ||
                    entry.innerPath.equals(manifest, ignoreCase = true) ||
                    entry.innerPath.endsWith("/$manifest", ignoreCase = true))
            }
        }
        val strongModFormat = probe.detectedFormat.uppercase(Locale.ROOT) in STRONG_MOD_FORMATS
        val isModExt = ext in MOD_RESOURCE_EXTS
        val modEvidence = isModExt || strongModFormat || modManifestHit
        val ordinaryCategory = ordinaryCategoryFor(probe, ext)

        if (modEvidence && !strongOrdinaryFormat) {
            if (result.primaryCategory == PrimaryCategory.MOD_RESOURCE && result.confidence >= 0.5) {
                return result
            }
            val resourceType = resourceTypeForExt(ext.ifBlank { probe.detectedFormat.lowercase(Locale.ROOT) })
            return overrideToMod(result, resourceType)
        }

        if (result.primaryCategory == PrimaryCategory.MOD_RESOURCE) {
            val onlyFormatFingerprintRules = result.matchedRuleIds.isNotEmpty() &&
                result.matchedRuleIds.all { it.startsWith("sig.magic.") || it.startsWith("apk.") }
            if ((result.confidence < 0.5 || onlyFormatFingerprintRules) && ordinaryCategory != null) {
                return overrideToOrdinary(result, ordinaryCategory, probe, ext)
            }
            return result
        }

        if (result.primaryCategory == PrimaryCategory.OTHER &&
            ordinaryCategory != null &&
            ordinaryCategory != PrimaryCategory.MOD_RESOURCE
        ) {
            return overrideToOrdinary(result, ordinaryCategory, probe, ext)
        }

        // Magic 证据明确指向普通类别（如 MPEG_TS 视频）但引擎按歧义后缀（.ts）判为文档时，按 Magic 纠偏。
        if (strongOrdinaryFormat && ordinaryCategory != null &&
            result.primaryCategory != ordinaryCategory &&
            result.primaryCategory != PrimaryCategory.MOD_RESOURCE
        ) {
            return overrideToOrdinary(result, ordinaryCategory, probe, ext)
        }

        if (result.primaryCategory == PrimaryCategory.ARCHIVE &&
            ordinaryCategory == PrimaryCategory.DOCUMENT &&
            ext in OFFICE_OR_EBOOK_CONTAINER_EXTS
        ) {
            return overrideToOrdinary(result, ordinaryCategory, probe, ext)
        }
        return result
    }

    private fun ordinaryCategoryFor(probe: ProbeResult, ext: String): PrimaryCategory? {
        val extCategory = categoryForExtension(ext, probe)
        val probeCategory = probe.primaryCategory
        return when {
            probe.detectedFormat == "UNKNOWN" || probeCategory == PrimaryCategory.OTHER -> extCategory
            probeCategory == PrimaryCategory.MOD_RESOURCE -> null
            probeCategory == PrimaryCategory.APK -> PrimaryCategory.APK
            probeCategory == PrimaryCategory.ARCHIVE &&
                probe.detectedFormat in GENERIC_CONTAINER_FORMATS &&
                extCategory != null && extCategory != PrimaryCategory.ARCHIVE -> extCategory
            probeCategory in ORDINARY_CATEGORIES -> probeCategory
            else -> extCategory
        }
    }

    private fun categoryForExtension(ext: String, probe: ProbeResult): PrimaryCategory? {
        if (ext == "ts") {
            return if (probe.detectedFormat == "MPEG_TS" || probe.primaryCategory == PrimaryCategory.VIDEO) {
                PrimaryCategory.VIDEO
            } else {
                PrimaryCategory.DOCUMENT
            }
        }
        return when {
            ext in APK_EXTS -> PrimaryCategory.APK
            ext in MOD_RESOURCE_EXTS -> PrimaryCategory.MOD_RESOURCE
            ext in ARCHIVE_EXTS -> PrimaryCategory.ARCHIVE
            ext in IMAGE_EXTS -> PrimaryCategory.IMAGE
            ext in VIDEO_EXTS -> PrimaryCategory.VIDEO
            ext in AUDIO_EXTS -> PrimaryCategory.AUDIO
            ext in DOCUMENT_EXTS -> PrimaryCategory.DOCUMENT
            else -> null
        }
    }

    private fun overrideToOrdinary(
        result: ClassificationResult,
        category: PrimaryCategory,
        probe: ProbeResult,
        ext: String
    ): ClassificationResult {
        val sub = when (category) {
            PrimaryCategory.DOCUMENT -> when {
                ext == "pdf" || probe.detectedFormat == "PDF" -> "PDF"
                probe.detectedFormat == "OOXML" || ext in OFFICE_EXTS -> "OFFICE"
                else -> "TEXT_OR_EBOOK"
            }
            PrimaryCategory.ARCHIVE ->
                if (ext == "torrent" || probe.detectedFormat == "TORRENT") "TORRENT" else null
            else -> null
        }
        return result.copy(
            primaryCategory = category,
            subCategory = sub,
            auxTags = result.auxTags.filterNot { it == "疑似软件运行资源" },
            resourceType = ResourceType.UNKNOWN,
            hostAppDesc = null,
            recognitionSource = "parser",
            confidence = maxOf(result.confidence, if (probe.detectedFormat == "UNKNOWN") 0.85 else 0.95),
            matchedRuleIds = (result.matchedRuleIds + "builtin.format.reconcile").distinct(),
            evidence = (result.evidence + "Magic/后缀纠偏: ${probe.detectedFormat} .$ext").distinct(),
            protectedFlag = false,
            protectReason = null,
            needsUserConfirmation = false
        )
    }

    private fun overrideToMod(
        result: ClassificationResult,
        resourceType: ResourceType
    ): ClassificationResult = result.copy(
        primaryCategory = PrimaryCategory.MOD_RESOURCE,
        subCategory = resourceType.wire.uppercase(Locale.ROOT),
        auxTags = (result.auxTags.filterNot { it == "疑似软件运行资源" } + "疑似软件运行资源").distinct(),
        resourceType = resourceType,
        recognitionSource = "parser",
        confidence = maxOf(result.confidence, 0.9),
        matchedRuleIds = (result.matchedRuleIds + "builtin.mod.reconcile").distinct(),
        evidence = (result.evidence + "真实模组/依赖资源特征纠偏").distinct(),
        protectedFlag = true,
        protectReason = "模组/依赖资源二进制特征默认保护",
        needsUserConfirmation = false
    )

    private fun resourceTypeForExt(ext: String): ResourceType = when (ext.lowercase(Locale.ROOT)) {
        "obb" -> ResourceType.OBB
        "gguf", "onnx", "safetensors", "ggml", "tflite" -> ResourceType.OFFLINE_MODEL
        "ttf", "otf", "ttc" -> ResourceType.FONT
        "pak", "vpk", "mcpack", "mcworld", "mcaddon" -> ResourceType.RESOURCE_PACK
        else -> ResourceType.SOFTWARE_RESOURCE
    }

    private fun headSource(head: ByteArray, declaredSizeBytes: Long): ProbeSource = object : ProbeSource {
        override val sizeBytes: Long get() = declaredSizeBytes
        override fun readSlice(offset: Long, length: Int): ByteArray {
            val start = offset.coerceIn(0, head.size.toLong()).toInt()
            val end = (start + length).coerceIn(start, head.size)
            return head.copyOfRange(start, end)
        }
        override fun sha256(): String = Fingerprints.sha256Hex(head)
        override fun xxhash64Hex(): String = Fingerprints.xxHash64Hex(head)
        override fun quickXxhash64Hex(): String = Fingerprints.xxHash64Hex(head)
    }

    private data class ZipFacts(
        val entries: List<ArchiveEntryData>,
        val featureHits: List<String>,
        val isEncrypted: Boolean,
        val manifestJsonHasPackFormat: Boolean
    )

    /** 只读 ZIP 中央目录，最多 256 条，耗时受控；超大备份包直接归类 ARCHIVE 不做中央目录检查。 */
    private fun inspectZipCentralDirectory(file: File): ZipFacts? = runCatching {
        val size = file.length()
        if (!file.isFile || size <= 0L || size > MAX_ZIP_INSPECT_BYTES) return null
        ZipFile(file).use { zip ->
            val entries = ArrayList<ArchiveEntryData>(MAX_ZIP_ENTRIES)
            val hits = LinkedHashSet<String>()
            var encrypted = false
            var manifestPackFormat = false
            val enumeration = zip.entries()
            while (enumeration.hasMoreElements() && entries.size < MAX_ZIP_ENTRIES) {
                val entry: ZipEntry = enumeration.nextElement()
                val rawName = entry.name.orEmpty()
                if (rawName.isBlank()) continue
                val innerPath = normalizeInnerPath(rawName)
                val innerName = innerPath.substringAfterLast('/').ifBlank { innerPath }
                val feature = FEATURE_MANIFESTS.firstOrNull { it.equals(innerName, ignoreCase = true) }
                if (feature != null) hits.add(feature)
                if (feature == "manifest.json" && !manifestPackFormat) {
                    manifestPackFormat = runCatching {
                        zip.getInputStream(entry).use { input ->
                            val buf = ByteArray(1024)
                            val read = input.read(buf)
                            if (read > 0) String(buf, 0, read, Charsets.UTF_8).contains("pack_format", ignoreCase = true)
                            else false
                        }
                    }.getOrDefault(false)
                }
                entries.add(
                    ArchiveEntryData(
                        entryKind = "ZIP_ENTRY",
                        innerPath = innerPath,
                        innerName = innerName,
                        uncompressedSize = entry.size.coerceAtLeast(0L),
                        compressedSize = entry.compressedSize.coerceAtLeast(0L),
                        crc32 = if (entry.crc >= 0L) entry.crc else null,
                        isDir = entry.isDirectory,
                        featureHit = feature
                    )
                )
            }
            ZipFacts(entries, hits.toList(), encrypted, manifestPackFormat)
        }
    }.getOrNull()

    private fun normalizeInnerPath(raw: String): String {
        val parts = ArrayList<String>()
        for (piece in raw.replace('\\', '/').split('/')) {
            when (piece) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1) else parts.add(piece)
                else -> parts.add(piece)
            }
        }
        return parts.joinToString("/").take(2048)
    }

    private fun fastExtensionAnalysis(ext: String): NatureAnalysis {
        val (category, sub, mime) = when (ext) {
            in FAST_APK_EXTS -> Triple(PrimaryCategory.APK, null, "application/vnd.android.package-archive")
            in FAST_IMAGE_EXTS -> Triple(PrimaryCategory.IMAGE, null, "image/$ext")
            in FAST_VIDEO_EXTS -> Triple(PrimaryCategory.VIDEO, null, "video/$ext")
            in FAST_AUDIO_EXTS -> Triple(PrimaryCategory.AUDIO, null, "audio/$ext")
            in FAST_ARCHIVE_EXTS -> Triple(PrimaryCategory.ARCHIVE, null, "application/x-archive")
            "pdf" -> Triple(PrimaryCategory.DOCUMENT, "PDF", "application/pdf")
            in FAST_OFFICE_EXTS -> Triple(PrimaryCategory.DOCUMENT, "OFFICE", "application/octet-stream")
            else -> Triple(PrimaryCategory.DOCUMENT, "TEXT_OR_EBOOK", "text/plain")
        }
        val probeResult = ProbeResult(
            detectedFormat = "EXT_${ext.uppercase(Locale.ROOT)}",
            mimeType = mime,
            magicHex = "",
            extensionMismatch = false,
            isEncrypted = false,
            primaryCategory = category,
            isArchiveContainer = category == PrimaryCategory.ARCHIVE,
            isApkFamily = category == PrimaryCategory.APK
        )
        val classification = ClassificationResult(
            primaryCategory = category,
            subCategory = sub,
            auxTags = emptyList(),
            resourceType = ResourceType.UNKNOWN,
            hostAppDesc = null,
            recognitionSource = "parser",
            confidence = 0.95,
            matchedRuleIds = listOf("builtin.ext.fast_path.$ext"),
            evidence = listOf("明确标准用户扩展名快速归类 .$ext（免读头）"),
            protectedFlag = false,
            protectReason = null,
            manualOverride = false,
            protectionUnlockedByUser = false,
            needsUserConfirmation = false
        )
        return NatureAnalysis(probe = probeResult, classification = classification)
    }

    companion object {
        private const val HEAD_BYTES: Int = 4096

        private val FAST_APK_EXTS = setOf("apk", "apks", "xapk", "apkm")
        private val FAST_IMAGE_EXTS = setOf(
            "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "dng", "raw", "avif",
            "svg", "ico", "tif", "tiff", "jfif"
        )
        private val FAST_VIDEO_EXTS = setOf(
            "mp4", "mkv", "mov", "avi", "flv", "webm", "m4v", "3gp", "wmv", "rmvb",
            "mpg", "mpeg", "rm", "vob", "f4v", "asf"
        )
        private val FAST_AUDIO_EXTS = setOf(
            "mp3", "m4a", "flac", "wav", "ogg", "opus", "aac", "amr", "wma",
            "ape", "alac", "aiff", "mid", "midi", "mka"
        )
        private val FAST_DOCUMENT_EXTS = setOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "wps", "et", "dps", "ofd",
            "caj", "epub", "mobi", "azw3", "xmind", "pages", "numbers", "key", "md", "txt",
            "csv", "rtf", "srt", "ass", "html", "htm", "tsv", "json", "xml", "yaml", "yml",
            "lrc", "vtt", "chm", "djvu", "tex"
        )
        private val FAST_OFFICE_EXTS = setOf(
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "wps", "et", "dps", "ofd"
        )
        private val FAST_ARCHIVE_EXTS = setOf(
            "7z", "rar", "tar", "gz", "tgz", "xz", "bz2", "iso"
        )
        private val FAST_PATH_EXTS: Set<String> =
            FAST_IMAGE_EXTS + FAST_VIDEO_EXTS + FAST_AUDIO_EXTS + FAST_DOCUMENT_EXTS + FAST_ARCHIVE_EXTS

        /** 是否为免读头快速路径扩展名（zip/ts/无扩展名/模组资源等返回 false）。 */
        @JvmStatic
        fun isFastPathExtension(ext: String): Boolean =
            ext.trimStart('.').lowercase(Locale.ROOT) in FAST_PATH_EXTS

        /**
         * APK 家族免读头快路径单独判定：保留 [isFastPathExtension] 对 APK 的既有契约，
         * 同时确保扫描真机时 `.apk/.apks/.xapk/.apkm` 直接归入 APK 而不做 ZIP 中央目录检查。
         */
        @JvmStatic
        fun isFastApkExtension(ext: String): Boolean =
            ext.trimStart('.').lowercase(Locale.ROOT) in FAST_APK_EXTS

        private const val MAX_ZIP_INSPECT_BYTES: Long = 50L * 1024 * 1024
        private const val MAX_ZIP_ENTRIES: Int = 256
        private val ZIP_FORMATS = setOf("ZIP", "APK_ZIP", "APKS_ZIP", "XAPK_ZIP", "JAR_ZIP", "MOD_ZIP", "OOXML", "EPUB")
        private val FEATURE_MANIFESTS = setOf(
            "pack.mcmeta", "pack.png", "fabric.mod.json", "quilt.mod.json",
            "mods.toml", "mcmod.info", "modinfo", "neoforge.mods.toml",
            "AndroidManifest.xml", "manifest.json", "classes.dex", "resources.arsc"
        )
        private val MOD_MANIFESTS = setOf(
            "pack.mcmeta", "fabric.mod.json", "quilt.mod.json", "mods.toml",
            "mcmod.info", "modinfo", "neoforge.mods.toml"
        )
        private val GENERIC_CONTAINER_FORMATS = setOf(
            "ZIP", "RAR4", "RAR5", "7Z", "TAR", "GZIP", "BZIP2", "XZ", "ZSTD", "CAB", "LZ4"
        )
        private val STRONG_MOD_FORMATS = setOf(
            "ELF", "GGUF", "ONNX", "TTF", "OTF", "TTC", "DEX", "TFLITE", "JAR_ZIP", "MOD_ZIP"
        )
        private val ORDINARY_CATEGORIES = setOf(
            PrimaryCategory.IMAGE, PrimaryCategory.VIDEO, PrimaryCategory.AUDIO,
            PrimaryCategory.DOCUMENT, PrimaryCategory.ARCHIVE
        )
        private val IMAGE_EXTS = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif",
            "dng", "raw", "cr2", "nef", "arw", "svg", "ico", "tif", "tiff"
        )
        private val VIDEO_EXTS = setOf(
            "mp4", "m4v", "mkv", "mov", "avi", "wmv", "flv", "webm", "3gp", "3g2",
            "ts", "m2ts", "rmvb", "rm", "mpg", "mpeg", "vob", "f4v"
        )
        private val AUDIO_EXTS = setOf(
            "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "amr", "awb",
            "wma", "ape", "mid", "midi", "aiff", "caf", "m4b"
        )
        private val DOCUMENT_EXTS = setOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "wps", "et", "dps", "ofd",
            "caj", "xmind", "pages", "numbers", "key", "ass",
            "txt", "md", "markdown", "rtf", "epub", "mobi", "azw3", "csv", "tsv",
            "json", "jsonl", "xml", "yaml", "yml", "html", "htm", "log", "ini",
            "cfg", "conf", "properties", "srt", "vtt", "kt", "kts", "java", "py",
            "js", "ts", "tsx", "jsx", "c", "cpp", "h", "hpp", "go", "rs", "sql",
            "sh", "bat", "ps1"
        )
        private val ARCHIVE_EXTS = setOf(
            "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst",
            "iso", "cab", "lz4", "cbr", "cbz", "torrent"
        )
        private val APK_EXTS = setOf("apk", "apks", "xapk", "apkm")
        private val MOD_RESOURCE_EXTS = setOf(
            "so", "dex", "jar", "mcpack", "mcaddon", "mcworld", "gguf", "onnx",
            "tflite", "safetensors", "ttf", "otf", "ttc", "pak", "obb", "ggml", "vpk"
        )
        private val OFFICE_EXTS = setOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "wps", "et", "dps")
        private val OFFICE_OR_EBOOK_CONTAINER_EXTS = OFFICE_EXTS + setOf("ofd", "epub", "mobi", "azw3", "rtf")
    }
}
