package me.insitu.files.core.parser.apk

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.insitu.files.core.domain.model.ApkMeta
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * APK / APKS / XAPK 包头元数据解析 + 本机安装状态比对。
 *
 * 纯本地实现：直接解析 ZIP 内的二进制 AndroidManifest.xml（AXML）与分包 manifest.json，
 * 不依赖 AAPT2 / Apache POI / 任何联网接口；安装态通过 PackageManager(QUERY_ALL_PACKAGES)
 * 仅按包名查本机版本并比较，绝不导出或外发应用列表。
 */
class ApkManifestParser(
    private val installedStateProvider: InstalledAppStateProvider? = null
) {

    data class ApkPackageInfo(
        val packageName: String? = null,
        val versionName: String? = null,
        val versionCode: Long? = null,
        val minSdk: Int? = null,
        val targetSdk: Int? = null,
        val label: String? = null,
        val formatKind: String = "APK",
        val isSplit: Boolean = false,
        val splitApkCount: Int = 0,
        val notes: List<String> = emptyList()
    )

    data class ApkParseResult(
        val success: Boolean,
        val info: ApkPackageInfo? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null
    )

    data class InstalledAppSnapshot(val versionName: String?, val versionCode: Long)

    interface InstalledAppStateProvider {
        fun findInstalled(packageName: String): InstalledAppSnapshot?
    }

    /** 仅按包名查询本机已安装版本；调用方需具备 QUERY_ALL_PACKAGES 权限。 */
    class AndroidPackageManagerStateProvider(context: Context) : InstalledAppStateProvider {
        private val pm: PackageManager = context.applicationContext.packageManager
        override fun findInstalled(packageName: String): InstalledAppSnapshot? = try {
            val info = pm.getPackageInfo(packageName, 0)
            InstalledAppSnapshot(info.versionName, info.longVersionCode)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    enum class ApkInstallState(val wire: String) {
        NOT_INSTALLED("NOT_INSTALLED"),
        SAME_VERSION("SAME_VERSION"),
        OLD_VERSION("OLD_VERSION"),
        NEWER_THAN_INSTALLED("NEWER_THAN_INSTALLED"),
        CANNOT_COMPARE("CANNOT_COMPARE")
    }

    companion object {
        const val MAX_AXML_BYTES: Int = 4 * 1024 * 1024
        const val MAX_MANIFEST_JSON_BYTES: Int = 2 * 1024 * 1024
        const val MAX_ZIP_ENTRIES: Int = 20_000
        private const val RES_STRING_POOL_TYPE = 0x0001
        private const val RES_XML_START_ELEMENT_TYPE = 0x0102
        private const val TYPE_STRING = 0x03
        private const val TYPE_REFERENCE = 0x01
        private const val TYPE_INT_DEC = 0x10
        private const val TYPE_INT_HEX = 0x11

        fun compareInstallState(
            candidateVersionCode: Long?,
            installed: InstalledAppSnapshot?
        ): ApkInstallState = when {
            candidateVersionCode == null -> ApkInstallState.CANNOT_COMPARE
            installed == null -> ApkInstallState.NOT_INSTALLED
            candidateVersionCode == installed.versionCode -> ApkInstallState.SAME_VERSION
            candidateVersionCode < installed.versionCode -> ApkInstallState.OLD_VERSION
            else -> ApkInstallState.NEWER_THAN_INSTALLED
        }
    }

    fun parse(bytes: ByteArray, displayName: String = "app.apk"): ApkParseResult =
        parseStream({ bytes.inputStream() }, displayName)

    fun parseStream(
        openStream: () -> InputStream,
        displayName: String = "app.apk"
    ): ApkParseResult = try {
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val formatKind = when (ext) {
            "xapk" -> "XAPK"
            "apks", "apkm" -> "APKS"
            else -> "APK"
        }
        ZipInputStream(openStream()).use { zis ->
            val notes = mutableListOf<String>()
            var entryCount = 0
            var axmlBytes: ByteArray? = null
            var manifestJsonBytes: ByteArray? = null
            var firstSplitApkBytes: ByteArray? = null
            var apkEntryCount = 0
            var firstApkName: String? = null

            while (true) {
                val entry: ZipEntry = zis.nextEntry ?: break
                if (++entryCount > MAX_ZIP_ENTRIES) {
                    notes.add("zip_entries_truncated_at_$MAX_ZIP_ENTRIES")
                    break
                }
                val name = entry.name.replace('\\', '/').trimStart('/')
                val depth = name.count { it == '/' }
                when {
                    name == "AndroidManifest.xml" && depth == 0 && axmlBytes == null ->
                        axmlBytes = readBounded(zis, MAX_AXML_BYTES.toLong()).first
                    name.equals("manifest.json", ignoreCase = true) && depth == 0 && manifestJsonBytes == null ->
                        manifestJsonBytes = readBounded(zis, MAX_MANIFEST_JSON_BYTES.toLong()).first
                    name.endsWith(".apk", ignoreCase = true) -> {
                        apkEntryCount++
                        if (firstApkName == null) firstApkName = name
                        if (firstSplitApkBytes == null && depth <= 1) {
                            val (inner, truncated) = readBounded(zis, 64L * 1024L * 1024L)
                            if (!truncated) firstSplitApkBytes = inner
                        }
                    }
                }
                zis.closeEntry()
            }

            val isSplit = formatKind != "APK" || apkEntryCount > 1
            val baseInfo = when {
                manifestJsonBytes != null -> parseManifestJson(manifestJsonBytes!!, notes)
                firstSplitApkBytes != null -> parseSingleApk(firstSplitApkBytes!!, notes)
                axmlBytes != null -> parseBinaryAxml(axmlBytes!!, notes)
                else -> null
            }

            if (baseInfo == null) {
                return ApkParseResult(false, null, "APK_MANIFEST_NOT_FOUND", "未在包头中找到 AndroidManifest.xml 或 manifest.json")
            }
            val merged = baseInfo.copy(
                formatKind = formatKind,
                isSplit = isSplit,
                splitApkCount = maxOf(apkEntryCount, baseInfo.splitApkCount),
                notes = (baseInfo.notes + notes).distinct()
            )
            ApkParseResult(true, merged)
        }
    } catch (e: Exception) {
        ApkParseResult(false, null, "APK_PARSE_FAILED", e.message)
    }

    /** 解析 AXML bytes 的纯 JVM 入口，返回已识别的属性键值。 */
    fun parseBinaryAxml(bytes: ByteArray): Map<String, String> =
        AxmlReader(bytes).parse()

    fun installState(info: ApkPackageInfo, provider: InstalledAppStateProvider? = installedStateProvider): ApkInstallState {
        val pkg = info.packageName ?: return ApkInstallState.CANNOT_COMPARE
        val resolved = provider ?: installedStateProvider ?: return ApkInstallState.CANNOT_COMPARE
        val installed = runCatching { resolved.findInstalled(pkg) }.getOrNull()
        return compareInstallState(info.versionCode, installed)
    }

    fun toApkMeta(
        result: ApkParseResult,
        provider: InstalledAppStateProvider? = installedStateProvider
    ): ApkMeta? {
        val info = result.info ?: return null
        val state = installState(info, provider)
        return ApkMeta(
            packageName = info.packageName.orEmpty(),
            versionName = info.versionName,
            versionCode = info.versionCode,
            minSdk = info.minSdk,
            targetSdk = info.targetSdk,
            label = info.label,
            formatKind = info.formatKind,
            installState = state.wire
        )
    }

    private fun parseSingleApk(bytes: ByteArray, notes: MutableList<String>): ApkPackageInfo? =
        parseStream({ bytes.inputStream() }, "base.apk").info?.also {
            notes.addAll(it.notes)
        }

    private fun parseManifestJson(bytes: ByteArray, notes: MutableList<String>): ApkPackageInfo? {
        val text = String(bytes, Charsets.UTF_8).trimStart('\uFEFF')
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: run {
                notes.add("manifest_json_invalid")
                return null
            }
        fun str(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
            (root[k] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        }
        fun longVal(vararg keys: String): Long? = keys.firstNotNullOfOrNull { k ->
            (root[k] as? JsonPrimitive)?.content?.toLongOrNull()
        }
        val splitFiles = root["split_apks"] as? kotlinx.serialization.json.JsonArray
        val splitCount = splitFiles?.count { item ->
            val f = (item as? JsonObject)?.get("file") as? JsonPrimitive
            f?.content?.endsWith(".apk", ignoreCase = true) == true
        } ?: 0
        return ApkPackageInfo(
            packageName = str("package_name", "packageName", "package"),
            versionName = str("version_name", "versionName"),
            versionCode = longVal("version_code", "versionCode"),
            minSdk = longVal("min_sdk_version", "minSdkVersion", "min_sdk")?.toInt(),
            label = str("name", "app_name", "application_name"),
            splitApkCount = splitCount
        )
    }

    private fun parseBinaryAxml(bytes: ByteArray, notes: MutableList<String>): ApkPackageInfo? {
        val attrs = AxmlReader(bytes).parse()
        if (attrs.isEmpty()) return null
        if (attrs.containsKey("label_resource_ref")) notes.add("label_is_resource_reference")
        return ApkPackageInfo(
            packageName = attrs["package"],
            versionName = attrs["versionName"],
            versionCode = attrs["versionCode"]?.toLongOrNull(),
            minSdk = attrs["minSdkVersion"]?.toIntOrNull(),
            targetSdk = attrs["targetSdkVersion"]?.toIntOrNull(),
            label = attrs["label"]
        )
    }

    private fun readBounded(input: InputStream, limit: Long): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (total + n > limit) {
                out.write(buf, 0, (limit - total).toInt().coerceAtLeast(0))
                return out.toByteArray() to true
            }
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray() to false
    }

    /** 纯 Kotlin 二进制 AXML（AndroidManifest.xml）解析：字符串池 + START_ELEMENT 属性表。 */
    internal class AxmlReader(private val buf: ByteArray) {
        fun parse(): Map<String, String> {
            if (buf.size < 28 || u16(0) != RES_STRING_POOL_TYPE) return emptyMap()
            val stringCount = u32(8).toInt()
            val flags = u32(16).toInt()
            val stringsStart = u32(20).toInt()
            val poolHeaderSize = u16(2)
            val poolSize = u32(4).toInt()
            if (stringCount <= 0 || stringCount > 65_536 || poolSize > buf.size ||
                poolHeaderSize + stringCount * 4 > buf.size || stringsStart <= 0 || stringsStart > buf.size
            ) return emptyMap()

            val isUtf8 = (flags and 0x100) != 0
            val strings = ArrayList<String>(stringCount)
            for (i in 0 until stringCount) {
                val relOffset = u32(poolHeaderSize + i * 4).toInt()
                val pos = stringsStart + relOffset
                if (pos < 0 || pos >= buf.size) {
                    strings.add("")
                    continue
                }
                strings.add(readPoolString(pos, isUtf8))
            }

            val result = LinkedHashMap<String, String>()
            var offset = poolSize
            while (offset + 8 <= buf.size) {
                val type = u16(offset)
                val chunkSize = u32(offset + 4).toInt()
                if (chunkSize < 8 || offset + chunkSize > buf.size) break
                if (type == RES_XML_START_ELEMENT_TYPE && chunkSize >= 36) {
                    val elementName = strings.getOrNull(u32(offset + 12).toInt())
                    val attrStart = u16(offset + 16)
                    val attrSize = u16(offset + 18)
                    val attrCount = u16(offset + 20)
                    if (elementName == "manifest" || elementName == "application") {
                        var p = offset + 8 + attrStart
                        val end = offset + chunkSize
                        for (i in 0 until attrCount) {
                            if (p + 20 > end || attrSize < 20) break
                            val attrName = strings.getOrNull(u32(p + 4).toInt())
                            val rawIdx = u32(p + 8).toInt()
                            val dataType = buf[p + 15].toInt() and 0xFF
                            val data = u32(p + 16)
                            val raw = if (rawIdx >= 0) strings.getOrNull(rawIdx) else null
                            val typed = when (dataType) {
                                TYPE_STRING -> strings.getOrNull(data.toInt())
                                TYPE_INT_DEC, TYPE_INT_HEX -> data.toLong().toString()
                                else -> null
                            }
                            when (attrName) {
                                "package" -> if (elementName == "manifest") raw?.let { result["package"] = it }
                                "versionName" -> (raw ?: typed)?.let { result["versionName"] = it }
                                "versionCode" -> (raw ?: typed)?.let { result["versionCode"] = it }
                                "minSdkVersion" -> (raw ?: typed)?.let { result["minSdkVersion"] = it }
                                "targetSdkVersion" -> (raw ?: typed)?.let { result["targetSdkVersion"] = it }
                                "label" -> {
                                    val label = raw ?: typed
                                    if (label != null) {
                                        if (elementName == "application" || !result.containsKey("label")) {
                                            result["label"] = label
                                        }
                                    } else if (dataType == TYPE_REFERENCE) {
                                        result["label_resource_ref"] = data.toString()
                                    }
                                }
                            }
                            p += attrSize
                        }
                    }
                }
                offset += chunkSize
            }
            return result
        }

        private fun u16(off: Int): Int =
            ((buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8))

        private fun u32(off: Int): Long =
            (buf[off].toLong() and 0xFF) or
                ((buf[off + 1].toLong() and 0xFF) shl 8) or
                ((buf[off + 2].toLong() and 0xFF) shl 16) or
                ((buf[off + 3].toLong() and 0xFF) shl 24)

        private fun readPoolString(pos: Int, isUtf8: Boolean): String {
            return if (isUtf8) {
                var len = buf[pos].toInt() and 0xFF
                var p = pos + 1
                if ((len and 0x80) != 0) {
                    len = ((len and 0x7F) shl 8) or (buf[p].toInt() and 0xFF)
                    p++
                }
                p += 2 // UTF-16 char length
                if (p + len > buf.size) "" else String(buf, p, len, Charsets.UTF_8)
            } else {
                var len = u16(pos)
                var p = pos + 2
                if ((len and 0x8000) != 0) {
                    len = ((len and 0x7FFF) shl 16) or u16(p)
                    p += 2
                }
                val byteLen = len * 2
                if (p + byteLen > buf.size) "" else String(buf, p, byteLen, Charsets.UTF_16LE)
            }
        }
    }
}
