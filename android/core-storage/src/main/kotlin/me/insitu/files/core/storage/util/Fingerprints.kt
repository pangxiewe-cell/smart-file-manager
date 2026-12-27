package me.insitu.files.core.storage.util

import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale

/**
 * 纯 JVM 指纹、文件名清洗与路径工具：不执行任何物理写/删/移操作。
 */
object Fingerprints {
    private const val BUFFER_SIZE = 64 * 1024
    const val QUICK_HASH_MAX_BYTES: Long = 1024L * 1024L

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    fun sha256StreamDigest(): MessageDigest = MessageDigest.getInstance("SHA-256")

    fun ByteArray.toHex(): String =
        joinToString("") { byte -> "%02x".format(Locale.ROOT, byte.toInt() and 0xFF) }

    fun quickXxhash64Hex(file: File, maxBytes: Long = QUICK_HASH_MAX_BYTES): String {
        val toRead = minOf(file.length(), maxBytes).coerceAtLeast(0L).toInt()
        val data = ByteArray(toRead)
        var offset = 0
        FileInputStream(file).use { input ->
            while (offset < toRead) {
                val n = input.read(data, offset, toRead - offset)
                if (n < 0) break
                offset += n
            }
        }
        return xxHash64Hex(data, 0, offset)
    }

    fun xxHash64Hex(data: ByteArray, offset: Int = 0, length: Int = data.size - offset, seed: Long = 0L): String =
        java.lang.Long.toUnsignedString(xxHash64(data, offset, length, seed), 16).padStart(16, '0')

    fun xxHash64(input: ByteArray, offset: Int = 0, length: Int = input.size - offset, seed: Long = 0L): Long {
        require(offset >= 0 && length >= 0 && offset + length <= input.size) { "Invalid xxhash range" }
        val end = offset + length
        var index = offset
        val h: Long

        if (length >= 32) {
            val limit = end - 32
            var v1 = seed + PRIME1 + PRIME2
            var v2 = seed + PRIME2
            var v3 = seed
            var v4 = seed - PRIME1
            while (index <= limit) {
                v1 = round(v1, readLongLe(input, index)); index += 8
                v2 = round(v2, readLongLe(input, index)); index += 8
                v3 = round(v3, readLongLe(input, index)); index += 8
                v4 = round(v4, readLongLe(input, index)); index += 8
            }
            var acc = rotl(v1, 1) + rotl(v2, 7) + rotl(v3, 12) + rotl(v4, 18)
            acc = mergeRound(acc, v1)
            acc = mergeRound(acc, v2)
            acc = mergeRound(acc, v3)
            acc = mergeRound(acc, v4)
            h = acc
        } else {
            h = seed + PRIME5
        }

        var acc = h + length.toLong()
        while (index + 8 <= end) {
            val k1 = round(0L, readLongLe(input, index))
            acc = acc xor k1
            acc = rotl(acc, 27) * PRIME1 + PRIME4
            index += 8
        }
        if (index + 4 <= end) {
            acc = acc xor ((readIntLe(input, index).toLong() and 0xFFFFFFFFL) * PRIME1)
            acc = rotl(acc, 23) * PRIME2 + PRIME3
            index += 4
        }
        while (index < end) {
            acc = acc xor ((input[index].toLong() and 0xFFL) * PRIME5)
            acc = rotl(acc, 11) * PRIME1
            index++
        }

        acc = acc xor (acc ushr 33)
        acc *= PRIME2
        acc = acc xor (acc ushr 29)
        acc *= PRIME3
        acc = acc xor (acc ushr 32)
        return acc
    }

    private val PRIME1 = 0x9E3779B185EBCA87UL.toLong()
    private val PRIME2 = 0xC2B2AE3D27D4EB4FUL.toLong()
    private val PRIME3 = 0x165667B19E3779F9UL.toLong()
    private val PRIME4 = 0x85EBCA77C2B2AE63UL.toLong()
    private val PRIME5 = 0x27D4EB2F165667C5UL.toLong()

    private fun rotl(value: Long, bits: Int): Long = (value shl bits) or (value ushr (64 - bits))

    private fun round(acc: Long, value: Long): Long {
        var a = acc + value * PRIME2
        a = rotl(a, 31)
        return a * PRIME1
    }

    private fun mergeRound(acc: Long, value: Long): Long {
        var a = acc xor round(0L, value)
        a = a * PRIME1 + PRIME4
        return a
    }

    private fun readLongLe(buf: ByteArray, pos: Int): Long {
        var value = 0L
        for (i in 7 downTo 0) {
            value = (value shl 8) or (buf[pos + i].toLong() and 0xFFL)
        }
        return value
    }

    private fun readIntLe(buf: ByteArray, pos: Int): Int =
        (buf[pos].toInt() and 0xFF) or
            ((buf[pos + 1].toInt() and 0xFF) shl 8) or
            ((buf[pos + 2].toInt() and 0xFF) shl 16) or
            ((buf[pos + 3].toInt() and 0xFF) shl 24)

    fun extensionOf(displayName: String): String {
        val clean = displayName.substringAfterLast('/').substringAfterLast('\\')
        val dot = clean.lastIndexOf('.')
        return if (dot <= 0 || dot == clean.length - 1) "" else clean.substring(dot + 1).lowercase(Locale.ROOT)
    }

    fun splitBaseAndExtension(fileName: String): Pair<String, String> {
        val dot = fileName.lastIndexOf('.')
        return if (dot <= 0) fileName to "" else fileName.substring(0, dot) to fileName.substring(dot)
    }

    /** 冲突重命名第 0 候选为原名，第 n 候选为 `名称 (n).ext`。 */
    fun conflictCandidate(target: File, index: Int): File {
        if (index <= 0) return target
        val (base, ext) = splitBaseAndExtension(target.name)
        return File(target.parentFile, "$base ($index)$ext")
    }

    /** 文件名清洗：剥离路径分隔符、控制字符与首尾空白/点，限制 UTF-8 字节长度并保留扩展名。 */
    fun sanitizeFileName(raw: String, fallback: String = "file", maxUtf8Bytes: Int = 240): String {
        val base = raw.replace('\\', '/').substringAfterLast('/')
            .replace(Regex("[\\u0000-\\u001F\\u007F/:*?\"<>|\\\\]"), "_")
            .trim(' ', '.')
        val safeBase = base.ifBlank { fallback }
        if (safeBase.toByteArray(Charsets.UTF_8).size <= maxUtf8Bytes) return safeBase

        val (stem, ext) = splitBaseAndExtension(safeBase)
        val extBytes = ext.toByteArray(Charsets.UTF_8).size
        val budget = (maxUtf8Bytes - extBytes).coerceAtLeast(8)
        var end = minOf(stem.length, budget)
        var candidate = stem.take(end)
        while (candidate.toByteArray(Charsets.UTF_8).size > budget && end > 1) {
            end--
            candidate = stem.take(end)
        }
        return candidate.trim(' ', '.').ifBlank { fallback.take(16) } + ext
    }

    fun globMatches(glob: String, value: String): Boolean {
        val normalizedGlob = glob.replace('\\', '/').lowercase(Locale.ROOT)
        val normalizedValue = value.replace('\\', '/').lowercase(Locale.ROOT)
        val regexText = buildString {
            append('^')
            var i = 0
            while (i < normalizedGlob.length) {
                val c = normalizedGlob[i]
                when (c) {
                    '*' -> {
                        if (i + 1 < normalizedGlob.length && normalizedGlob[i + 1] == '*') {
                            append(".*")
                            i++
                        } else {
                            append("[^/]*")
                        }
                    }
                    '?' -> append("[^/]")
                    '.', '\\', '[', ']', '{', '}', '(', ')', '+', '^', '$', '|' -> append('\\').append(c)
                    else -> append(c)
                }
                i++
            }
            append('$')
        }
        return Regex(regexText).matches(normalizedValue) || Regex(regexText).matches(normalizedValue.substringAfterLast('/'))
    }

    fun defaultVolumeIdForPath(path: String): String {
        val norm = path.replace('\\', '/')
        if (norm.startsWith("/storage/")) {
            val parts = norm.split('/').filter { it.isNotEmpty() }
            // parts = ["storage", "emulated", "0", ...] 或 ["storage", "ABCD-EF01", ...]
            return when {
                parts.getOrNull(1) == "emulated" && parts.size >= 3 -> "/storage/emulated/" + parts[2]
                parts.size >= 2 -> "/storage/" + parts[1]
                else -> "/storage"
            }
        }
        return runCatching {
            val f = nearestExistingDir(File(path))
            Files.getFileStore(f.toPath()).name() + "|" + (f.toPath().root?.toString() ?: "")
        }.getOrElse {
            File(path).absoluteFile.toPath().root?.toString() ?: "/"
        }
    }

    fun nearestExistingDir(file: File): File {
        var current: File? = file
        while (current != null && !current.exists()) {
            current = current.parentFile
        }
        return current ?: File(".").absoluteFile
    }

    fun usableSpaceFor(path: String): Long {
        val dir = nearestExistingDir(File(path))
        return runCatching { dir.usableSpace }.getOrDefault(0L)
    }

    fun defaultVolumeRootForPath(path: String): String {
        val norm = path.replace('\\', '/')
        if (norm.startsWith("/storage/")) {
            val parts = norm.split('/').filter { it.isNotEmpty() }
            if (parts.size >= 3) return "/" + parts.take(3).joinToString("/")
            return "/storage"
        }
        val f = File(path).absoluteFile
        val root = f.toPath().root?.toString()
        // JVM / Linux 非 Android 路径：默认取最近的非根现有上级目录，避免在系统盘根目录创建回收箱。
        return nearestExistingDir(f.parentFile ?: f).absolutePath.trimEnd('/', '\\').let { parent ->
            if (parent.isBlank()) (root ?: f.absolutePath) else parent
        }
    }
}
