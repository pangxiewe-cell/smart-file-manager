package me.insitu.files.core.domain.classify

import me.insitu.files.core.domain.model.ArchiveEntryData
import me.insitu.files.core.domain.model.ConfidenceBand
import me.insitu.files.core.domain.model.PrimaryCategory
import me.insitu.files.core.domain.model.ResourceType
import me.insitu.files.core.domain.parser.ProbeResult

enum class RecognitionLayer { L1_MAGIC, L2_SIGNATURE, L3_SEMANTIC_AI, MANUAL }

data class ManualOverrideSnapshot(
    val primaryCategory: PrimaryCategory,
    val subCategory: String?,
    val resourceType: ResourceType,
    val protectionUnlockedByUser: Boolean,
    val userSetAuxTags: List<String> = emptyList()
)

data class AiClassificationHint(
    val suggestedCategory: PrimaryCategory?,
    val suggestedResourceType: ResourceType?,
    val confidence: Double,
    val reason: String
)

data class ClassificationInput(
    val fileId: String,
    val displayName: String,
    val extension: String,
    val relativeParentDir: String,
    val sourceTag: String,
    val templateId: String?,
    val probe: ProbeResult,
    val archiveEntries: List<ArchiveEntryData>? = null,
    val archiveFeatureHits: List<String> = emptyList(),
    val isEncryptedArchive: Boolean = false,
    val manifestJsonHasPackFormat: Boolean = false,
    val torrentBencodeVerified: Boolean = false,
    val existingManualOverride: ManualOverrideSnapshot? = null
)

data class ClassificationResult(
    val primaryCategory: PrimaryCategory,
    val subCategory: String?,
    val auxTags: List<String>,
    val resourceType: ResourceType,
    val hostAppDesc: String?,
    val recognitionSource: String,
    val confidence: Double,
    val matchedRuleIds: List<String>,
    val evidence: List<String>,
    val protectedFlag: Boolean,
    val protectReason: String?,
    val manualOverride: Boolean,
    val protectionUnlockedByUser: Boolean,
    val needsUserConfirmation: Boolean
) {
    val confidenceBand: ConfidenceBand get() = ConfidenceBand.fromScore(confidence)
    val protected: Boolean get() = protectedFlag
}

data class ModSignatureRule(
    val ruleId: String,
    val enabled: Boolean = true,
    val priority: Int = 100,
    val extensions: Set<String> = emptySet(),
    val magicHex: String? = null,
    val zipEntriesAny: Set<String> = emptySet(),
    val zipEntriesAll: Set<String> = emptySet(),
    val dirGlobs: List<String> = emptyList(),
    val resourceType: ResourceType = ResourceType.SOFTWARE_RESOURCE,
    val confidence: Double = 0.8,
    val hostAppDesc: String? = null,
    val excludeIfApk: Boolean = true,
    val requireMinecraftManifestProof: Boolean = false,
    val protectedByDefault: Boolean = true
)

interface VirtualClassifierEngine {
    fun classifyLocal(input: ClassificationInput, rules: List<ModSignatureRule>): ClassificationResult
    fun applyManualOverride(current: ClassificationResult, override: ManualOverrideSnapshot): ClassificationResult
    fun mergeAiHint(
        local: ClassificationResult,
        hint: AiClassificationHint,
        confirmedByUser: Boolean,
        sensitiveFlag: Boolean
    ): ClassificationResult
}

/** 默认实现：manual_override 最高优先，其次 APK 强特征 / Magic Bytes，再非 APK 模组签名与普通格式。 */
open class DefaultVirtualClassifierEngine : VirtualClassifierEngine {

    override fun classifyLocal(input: ClassificationInput, rules: List<ModSignatureRule>): ClassificationResult {
        val auto = classifyAuto(input, rules)
        return if (input.existingManualOverride != null) {
            applyManualOverride(auto, input.existingManualOverride)
        } else auto
    }

    private fun classifyAuto(input: ClassificationInput, rules: List<ModSignatureRule>): ClassificationResult {
        val ext = input.extension.trimStart('.').lowercase()
        val entryPaths = input.archiveEntries.orEmpty()
            .filter { !it.isDir }
            .map { it.innerPath.replace('\\', '/').trimStart('/') }
            .toSet()
        val topLevelApkEntries = entryPaths.count { it.count { ch -> ch == '/' } == 0 && it.endsWith(".apk") }

        if (input.torrentBencodeVerified || ext == "torrent") {
            return baseResult(
                primary = PrimaryCategory.ARCHIVE,
                sub = "TORRENT",
                aux = listOf("种子", "BT元数据"),
                resourceType = ResourceType.UNKNOWN,
                source = "parser",
                confidence = if (input.torrentBencodeVerified) 1.0 else 0.7,
                ruleIds = listOf("builtin.torrent.bencode"),
                evidence = listOf(if (input.torrentBencodeVerified) "Bencode 含合法 info 字典且已算出 info_hash" else "扩展名 .torrent 待 Bencode 校验"),
                protectedFlag = false,
                input = input
            )
        }

        val apkManifestHit = "AndroidManifest.xml" in entryPaths
        val dexOrArscHit = entryPaths.any { it == "classes.dex" || it.startsWith("classes") && it.endsWith(".dex") } ||
            "resources.arsc" in entryPaths
        val outerSplitManifest = entryPaths.any { it.equals("manifest.json", true) } && topLevelApkEntries >= 1
        val isApkFamily = input.probe.isApkFamily || input.probe.detectedFormat in setOf("APK_ZIP", "APKS_ZIP", "XAPK_ZIP") ||
            ext in setOf("apk", "apks", "xapk") ||
            (apkManifestHit && dexOrArscHit) || outerSplitManifest

        if (isApkFamily) {
            val kind = when {
                ext == "xapk" || outerSplitManifest -> "XAPK"
                ext in setOf("apks", "apkm") || entryPaths.count { it.endsWith(".apk") } > 1 -> "APKS"
                else -> "APK"
            }
            val isSplit = kind != "APK"
            return baseResult(
                primary = PrimaryCategory.APK,
                sub = if (isSplit) kind else "APK",
                aux = listOfNotNull(if (isSplit) "分包安装包" else null),
                resourceType = ResourceType.UNKNOWN,
                source = "parser",
                confidence = 0.99,
                ruleIds = listOf("builtin.apk.strong_structure"),
                evidence = buildList {
                    add("真实 ZIP 格式: ${input.probe.detectedFormat}")
                    if (apkManifestHit) add("含 AndroidManifest.xml")
                    if (dexOrArscHit) add("含 classes.dex 或 resources.arsc")
                    if (isSplit) add("判定为 $kind 分包安装包")
                },
                protectedFlag = false,
                input = input
            )
        }

        if (input.probe.detectedFormat.uppercase() in STRONG_MOD_FORMATS) {
            val fmt = input.probe.detectedFormat.uppercase()
            val rt = when (fmt) {
                "GGUF", "ONNX" -> ResourceType.OFFLINE_MODEL
                "TTF", "OTF" -> ResourceType.FONT
                else -> ResourceType.SOFTWARE_RESOURCE
            }
            return baseResult(
                primary = PrimaryCategory.MOD_RESOURCE,
                sub = rt.wire.uppercase(),
                aux = listOf("疑似软件运行资源"),
                resourceType = rt,
                source = "parser",
                confidence = 0.95,
                ruleIds = listOf("builtin.magic.mod_resource.$fmt"),
                evidence = listOf("Magic Bytes 判定二进制资源格式 $fmt"),
                protectedFlag = true,
                protectReason = "模组/依赖资源二进制特征默认保护",
                input = input
            )
        }

        // 非 APK 上下文：模组 ZIP 强清单特征（pack.mcmeta / fabric.mod.json 等）
        val modManifest = MOD_ZIP_MANIFESTS.firstOrNull { m -> entryPaths.any { it == m || it.endsWith("/$m") } }
        if (modManifest != null || "AndroidManifest.xml" in entryPaths) {
            val isAndroidSideResource = apkManifestHit && !dexOrArscHit
            val matchedRule = rules.firstOrNull { r ->
                r.enabled && (r.zipEntriesAny.contains(modManifest) || r.zipEntriesAll.contains(modManifest))
            }
            return baseResult(
                primary = PrimaryCategory.MOD_RESOURCE,
                sub = matchedRule?.resourceType?.wire?.uppercase() ?: ResourceType.RESOURCE_PACK.wire.uppercase(),
                aux = listOf("疑似软件运行资源"),
                resourceType = matchedRule?.resourceType ?: ResourceType.RESOURCE_PACK,
                source = "parser",
                confidence = matchedRule?.confidence ?: 0.95,
                ruleIds = listOf(matchedRule?.ruleId ?: if (isAndroidSideResource) "builtin.mod.android_side_manifest" else "builtin.mod.zip_manifest"),
                evidence = listOf(if (isAndroidSideResource) "非安装包 ZIP 含 AndroidManifest.xml 且无 classes.dex" else "ZIP 内部命中模组专属清单 $modManifest"),
                hostApp = matchedRule?.hostAppDesc ?: if (modManifest in setOf("pack.mcmeta", "fabric.mod.json")) "Minecraft / Fabric 等模组宿主" else null,
                protectedFlag = true,
                protectReason = "疑似软件/游戏运行模组或依赖资源（FR-211/FR-510 默认锁定保护）",
                input = input
            )
        }

        val hitRules = mutableListOf<Pair<ModSignatureRule, String>>()
        val normalizedDir = input.relativeParentDir.replace('\\', '/')
        for (rule in rules.filter { it.enabled }.sortedBy { it.priority }) {
            if (rule.excludeIfApk && isApkFamily) continue
            val reasons = mutableListOf<String>()
            if (rule.magicHex != null) {
                val mh = rule.magicHex.lowercase()
                if (input.probe.magicHex.lowercase().startsWith(mh)) reasons.add("Magic Bytes 命中 ${rule.magicHex}")
            }
            if (rule.extensions.isNotEmpty() && ext in rule.extensions.map { it.lowercase() }.toSet()) {
                reasons.add("扩展名 .$ext 命中模组/资源后缀表")
            }
            val zipAnyHit = rule.zipEntriesAny.isNotEmpty() && entryPaths.any { entry ->
                rule.zipEntriesAny.any { pattern -> globMatch(pattern, entry) }
            }
            val zipAllHit = rule.zipEntriesAll.isNotEmpty() && rule.zipEntriesAll.all { pattern ->
                entryPaths.any { entry -> globMatch(pattern, entry) }
            }
            if (rule.zipEntriesAny.isNotEmpty() && zipAnyHit) reasons.add("ZIP 内部清单命中任一特征")
            if (rule.zipEntriesAll.isNotEmpty() && zipAllHit) reasons.add("ZIP 内部清单组合全部命中")

            if (reasons.isEmpty()) continue
            if (rule.requireMinecraftManifestProof) {
                val onlyManifest = reasons.none { it.startsWith("ZIP") } && !zipAnyHit ||
                    (rule.zipEntriesAny.isNotEmpty() && rule.zipEntriesAny.singleOrNull() == "manifest.json")
                val hasOtherProof = "pack.mcmeta" in entryPaths || "pack.png" in entryPaths ||
                    entryPaths.any { it.startsWith("assets/") } || rule.zipEntriesAll.size > 1
                if (!hasOtherProof && !input.manifestJsonHasPackFormat && zipAnyHit) continue
                if (onlyManifest && !input.manifestJsonHasPackFormat) continue
            }
            val dirHit = rule.dirGlobs.isNotEmpty() && rule.dirGlobs.any { globMatch(it, normalizedDir) }
            val score = if (dirHit && rule.extensions.isEmpty() && rule.magicHex == null && rule.zipEntriesAny.isEmpty()) {
                minOf(rule.confidence, 0.6)
            } else {
                rule.confidence
            }
            hitRules.add(rule.copy(confidence = score) to reasons.joinToString("；"))
        }

        val fallbackCategory = ordinaryCategoryFor(input.probe, ext)
        val topMod = hitRules.maxWithOrNull(compareBy({ it.first.confidence }, { -it.first.priority }))
        val genericExtMod = ext in GENERIC_RESOURCE_EXTENSIONS && fallbackCategory == null

        val chosenMod: Pair<ModSignatureRule, String>? = topMod ?: if (genericExtMod) {
            val rt = resourceTypeForExt(ext)
            ModSignatureRule(
                ruleId = "builtin.ext.$ext",
                extensions = setOf(ext),
                resourceType = rt,
                confidence = if (ext in HIGH_CONFIDENCE_MOD_EXTS) 0.92 else 0.72
            ) to "扩展名 .$ext 属于软件/游戏模组或依赖资源特征后缀"
        } else {
            null
        }

        val nonZipModPick = if (isWeakArchiveOnly(topMod) && fallbackCategory != null) null else chosenMod

        if (nonZipModPick != null) {
            val rule = nonZipModPick.first
            val highEnough = rule.confidence >= 0.5
            return baseResult(
                primary = PrimaryCategory.MOD_RESOURCE,
                sub = if (highEnough) rule.resourceType.wire.uppercase() else "PENDING_CONFIRM",
                aux = listOf("疑似软件运行资源"),
                resourceType = rule.resourceType,
                source = if (rule.magicHex != null || input.probe.magicTypeHint() != null) "parser" else "rule",
                confidence = rule.confidence,
                ruleIds = listOf(rule.ruleId),
                evidence = listOf(nonZipModPick.second) + (rule.hostAppDesc?.let { listOf("关联宿主/用途说明: $it") } ?: emptyList()),
                hostApp = rule.hostAppDesc,
                protectedFlag = true,
                protectReason = "疑似软件/游戏运行模组或依赖资源（FR-211/FR-510 默认锁定保护）",
                needsConfirmation = !highEnough,
                input = input
            )
        }

        if (fallbackCategory != null) {
            val (cat, sub, mimeHint) = fallbackCategory
            val genericResourceFallback = cat == PrimaryCategory.OTHER && ext in GENERIC_RESOURCE_EXTENSIONS
            val finalCat = if (genericResourceFallback) PrimaryCategory.MOD_RESOURCE else cat
            val magicIsMod = input.probe.detectedFormat in STRONG_MOD_FORMATS
            return baseResult(
                primary = finalCat,
                sub = if (genericResourceFallback || magicIsMod) "PENDING_CONFIRM" else sub,
                aux = listOfNotNull(if (genericResourceFallback || magicIsMod) "疑似软件运行资源" else null, mimeHint),
                resourceType = if (magicIsMod) resourceTypeForExt(ext.ifBlank { input.probe.detectedFormat.lowercase() }) else if (genericResourceFallback) resourceTypeForExt(ext) else ResourceType.UNKNOWN,
                source = "parser",
                confidence = if (input.probe.detectedFormat == "UNKNOWN") 0.4 else 0.95,
                ruleIds = listOf("builtin.magic_or_mime.$cat"),
                evidence = listOf("Magic/格式判定: ${input.probe.detectedFormat}"),
                protectedFlag = genericResourceFallback || magicIsMod,
                protectReason = if (genericResourceFallback || magicIsMod) "模组/依赖资源二进制特征默认保护" else null,
                input = input
            )
        }

        return baseResult(
            primary = PrimaryCategory.OTHER,
            sub = null,
            aux = if (input.isEncryptedArchive) listOf("加密压缩包") else emptyList(),
            resourceType = ResourceType.UNKNOWN,
            source = "rule",
            confidence = 0.3,
            ruleIds = listOf("builtin.fallback.other"),
            evidence = listOf(if (input.isEncryptedArchive) "加密压缩包无法读取内部清单，按外部特征兜底归其他" else "未命中明确特征，归入其他"),
            protectedFlag = false,
            input = input
        )
    }

    override fun applyManualOverride(current: ClassificationResult, override: ManualOverrideSnapshot): ClassificationResult {
        val mergedTags = (override.userSetAuxTags + current.auxTags.filter { it in FIXED_SOURCE_TAGS }).distinct()
        val isMod = override.primaryCategory == PrimaryCategory.MOD_RESOURCE
        val unlocked = isMod && override.protectionUnlockedByUser
        return current.copy(
            primaryCategory = override.primaryCategory,
            subCategory = override.subCategory,
            resourceType = override.resourceType,
            recognitionSource = "user",
            confidence = 1.0,
            auxTags = mergedTags,
            protectedFlag = isMod && !unlocked,
            protectReason = when {
                !isMod -> null
                unlocked -> "用户已显式解除模组锁定（二次确认并写审计）"
                else -> current.protectReason ?: "模组默认保护"
            },
            manualOverride = true,
            protectionUnlockedByUser = unlocked,
            needsUserConfirmation = false
        )
    }

    override fun mergeAiHint(
        local: ClassificationResult,
        hint: AiClassificationHint,
        confirmedByUser: Boolean,
        sensitiveFlag: Boolean
    ): ClassificationResult {
        if (sensitiveFlag || local.manualOverride || !confirmedByUser) return local
        val targetCat = hint.suggestedCategory ?: return local
        if (targetCat == PrimaryCategory.APK && local.primaryCategory != PrimaryCategory.APK) return local
        return local.copy(
            primaryCategory = targetCat,
            resourceType = hint.suggestedResourceType ?: local.resourceType,
            recognitionSource = "ai",
            confidence = hint.confidence.coerceIn(0.0, 1.0),
            matchedRuleIds = local.matchedRuleIds + "ai.suggestion",
            evidence = local.evidence + "用户确认采纳 AI 用途建议: ${hint.reason}",
            needsUserConfirmation = false
        )
    }

    private data class Fallback(val cat: PrimaryCategory, val sub: String?, val hint: String?)

    private fun ordinaryCategoryFor(probe: ProbeResult, ext: String): Fallback? {
        val fmt = probe.detectedFormat.uppercase()
        // Magic Bytes 强证据优先于扩展名（防 PNG 改 .txt、ELF 改 .pdf 等误判）
        return when {
            fmt in STRONG_MOD_FORMATS -> null
            fmt in setOf("PDF") -> Fallback(PrimaryCategory.DOCUMENT, "PDF", null)
            fmt in setOf("PNG", "JPEG", "GIF", "WEBP") -> Fallback(PrimaryCategory.IMAGE, null, null)
            fmt in setOf("RAR", "7Z") -> Fallback(PrimaryCategory.ARCHIVE, null, null)
            fmt in setOf("ZIP", "APK_ZIP") -> Fallback(PrimaryCategory.ARCHIVE, null, null)
            fmt == "OLE2" -> Fallback(PrimaryCategory.DOCUMENT, "OFFICE", null)
            fmt in setOf("MP4") -> Fallback(PrimaryCategory.VIDEO, null, null)
            fmt in setOf("M4A", "MP3_ID3") -> Fallback(PrimaryCategory.AUDIO, null, null)
            fmt == "TEXT" && ext in setOf("md", "txt", "csv", "json", "xml", "log", "yaml", "yml", "kt", "py", "java", "js", "ts") ->
                Fallback(PrimaryCategory.DOCUMENT, "TEXT_OR_EBOOK", null)
            probe.isArchiveContainer || ext in setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2") ->
                Fallback(PrimaryCategory.ARCHIVE, null, null)
            fmt == "OOXML" || ext in setOf("docx", "xlsx", "pptx", "doc", "xls", "ppt") -> Fallback(PrimaryCategory.DOCUMENT, "OFFICE", null)
            ext in setOf("txt", "md", "csv", "json", "epub", "log", "xml", "yaml", "yml", "kt", "py", "js", "ts", "java") ->
                Fallback(PrimaryCategory.DOCUMENT, "TEXT_OR_EBOOK", null)
            ext == "pdf" -> Fallback(PrimaryCategory.DOCUMENT, "PDF", null)
            ext in setOf("png", "jpg", "jpeg", "gif", "webp", "heic", "bmp") -> Fallback(PrimaryCategory.IMAGE, null, null)
            probe.primaryCategory == PrimaryCategory.VIDEO -> Fallback(PrimaryCategory.VIDEO, null, null)
            probe.primaryCategory == PrimaryCategory.AUDIO -> Fallback(PrimaryCategory.AUDIO, null, null)
            ext in GENERIC_RESOURCE_EXTENSIONS -> null
            else -> null
        }
    }

    private fun isWeakArchiveOnly(top: Pair<ModSignatureRule, String>?): Boolean {
        if (top == null) return false
        val r = top.first
        return r.extensions.isEmpty() && r.magicHex == null && r.zipEntriesAny.isEmpty() && r.zipEntriesAll.isEmpty() && r.confidence < 0.5
    }

    private fun resourceTypeForExt(ext: String): ResourceType = when (ext.lowercase()) {
        "obb" -> ResourceType.OBB
        "gguf", "onnx", "safetensors", "ggml", "bin" -> ResourceType.OFFLINE_MODEL
        "ttf", "otf", "ttc", "woff2" -> ResourceType.FONT
        "pak", "vpk", "mcpack", "mcworld", "mcaddon", "mcmeta" -> ResourceType.RESOURCE_PACK
        "plugin", "crx" -> ResourceType.PLUGIN
        "so", "dex", "dll", "elf" -> ResourceType.SOFTWARE_RESOURCE
        else -> ResourceType.SOFTWARE_RESOURCE
    }

    private fun baseResult(
        primary: PrimaryCategory,
        sub: String?,
        aux: List<String>,
        resourceType: ResourceType,
        source: String,
        confidence: Double,
        ruleIds: List<String>,
        evidence: List<String>,
        protectedFlag: Boolean,
        protectReason: String? = null,
        hostApp: String? = null,
        needsConfirmation: Boolean = false,
        input: ClassificationInput
    ): ClassificationResult {
        val sourceTagLabel = when (input.sourceTag.uppercase()) {
            "WECHAT" -> "微信来源"
            "QQ" -> "QQ来源"
            "DOWNLOAD", "BROWSER" -> "下载来源"
            "BAIDU_NETDISK" -> "百度网盘"
            "QUARK" -> "夸克网盘"
            "ALIYUNPAN" -> "阿里云盘"
            "THUNDER" -> "迅雷下载"
            "PAN123" -> "123云盘"
            else -> null
        }
        val tags = (aux + listOfNotNull(sourceTagLabel) +
            if (input.probe.extensionMismatch) listOf("扩展名异常") else emptyList()).distinct()
        return ClassificationResult(
            primaryCategory = primary,
            subCategory = sub,
            auxTags = tags,
            resourceType = resourceType,
            hostAppDesc = hostApp,
            recognitionSource = source,
            confidence = confidence.coerceIn(0.0, 1.0),
            matchedRuleIds = ruleIds,
            evidence = evidence,
            protectedFlag = protectedFlag,
            protectReason = protectReason,
            manualOverride = input.existingManualOverride != null,
            protectionUnlockedByUser = input.existingManualOverride?.protectionUnlockedByUser ?: false,
            needsUserConfirmation = needsConfirmation
        )
    }

    private fun globMatch(pattern: String, value: String): Boolean {
        val normalizedPattern = pattern.replace('\\', '/')
        val sb = StringBuilder("^")
        var i = 0
        while (i < normalizedPattern.length) {
            val c = normalizedPattern[i]
            when {
                c == '*' && i + 1 < normalizedPattern.length && normalizedPattern[i + 1] == '*' -> {
                    sb.append(".*"); i++
                }
                c == '*' -> sb.append("[^/]*")
                c == '?' -> sb.append("[^/]")
                c in ".^$+()[]{}|\\" -> sb.append('\\').append(c)
                else -> sb.append(c)
            }
            i++
        }
        sb.append("$")
        return Regex(sb.toString()).matches(value)
    }

    private fun ProbeResult.magicTypeHint(): String? = if (detectedFormat == "UNKNOWN") null else detectedFormat

    companion object {
        val FIXED_SOURCE_TAGS: List<String> = listOf("微信来源", "QQ来源", "下载来源", "百度网盘", "夸克网盘", "阿里云盘", "迅雷下载", "123云盘")
        val HIGH_CONFIDENCE_MOD_EXTS: Set<String> =
            setOf("obb", "gguf", "safetensors", "mcpack", "mcworld", "mcaddon", "pak", "vpk", "onnx")
        val GENERIC_RESOURCE_EXTENSIONS: Set<String> =
            setOf("obb", "gguf", "onnx", "safetensors", "ggml", "mcpack", "mcworld", "mcaddon", "mcmeta", "pak", "vpk", "ttf", "otf")
        val MOD_ZIP_MANIFESTS: Set<String> = setOf("pack.mcmeta", "fabric.mod.json", "quilt.mod.json", "mods.toml", "mcmod.info")
        val STRONG_MOD_FORMATS: Set<String> = setOf("ELF", "GGUF", "TTF", "OTF", "ONNX")
    }
}
