package me.insitu.files.core.storage.executor

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.insitu.files.core.storage.util.Fingerprints

/**
 * 外发分享只读暂存副本存储（位于 `/executor/` 收口目录，仅操作本应用私有 `cacheDir/share/`）。
 *
 * 铁律：
 * - 绝不移动、删除或修改源物理文件；源文件仅以只读流打开；
 * - 目标永不覆盖（同批次冲突改名），先写 `.insitu_tmp_` 临时文件并 `fd.sync()` 再原子改名；
 * - 15 分钟 TTL 清理 + 512MB 上限 LRU 淘汰，保留最近使用的批次。
 */
class ShareStagingStore(
    private val cacheDir: File,
    private val maxCacheCeilingBytes: Long = DEFAULT_MAX_CACHE_CEILING_BYTES,
    private val minFreeSpaceAfterBytes: Long = DEFAULT_MIN_FREE_SPACE_AFTER_BYTES,
    private val ttlMs: Long = DEFAULT_STAGING_TTL_MS
) {
    fun stagingRoot(): File = File(cacheDir, STAGING_DIR_NAME)

    fun isUnderStaging(file: File): Boolean {
        return try {
            val root = stagingRoot().canonicalPath
            val target = file.canonicalPath
            target.startsWith(root + File.separator)
        } catch (_: Exception) {
            false
        }
    }

    suspend fun stage(sourceFile: File, displayName: String, maxSingleBytes: Long): File = withContext(Dispatchers.IO) {
        require(sourceFile.isFile && sourceFile.canRead()) { "源文件不可读：${sourceFile.absolutePath}" }
        require(sourceFile.length() <= maxSingleBytes) { "文件超过单次外发暂存上限：${sourceFile.length()}" }

        val batchDir = File(stagingRoot(), UUID.randomUUID().toString())
        val safeName = Fingerprints.sanitizeFileName(displayName)
        val dest = File(batchDir, safeName)

        val freeSpace = runCatching { Fingerprints.nearestExistingDir(cacheDir).usableSpace }.getOrDefault(0L)
        if (freeSpace - sourceFile.length() < minFreeSpaceAfterBytes) {
            throw IllegalStateException("存储剩余空间不足（低于 1GB 安全线），无法生成临时分享文件")
        }

        if (!batchDir.exists() && !batchDir.mkdirs() && !batchDir.isDirectory) {
            throw IllegalStateException("无法创建分享暂存目录：${batchDir.absolutePath}")
        }

        val tmp = File(batchDir, ".insitu_tmp_share_" + UUID.randomUUID().toString().replace("-", ""))
        var committed = false
        try {
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) output.write(buf, 0, n)
                    }
                    output.fd.sync()
                }
            }
            if (tmp.length() != sourceFile.length()) {
                throw IllegalStateException("分享暂存副本长度与源不一致")
            }
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
            committed = true
            dest
        } catch (e: Exception) {
            if (!committed) runCatching { Files.deleteIfExists(tmp.toPath()) }
            if (!dest.exists()) runCatching { batchDir.deleteRecursively() }
            throw e
        } finally {
            // 更新批次目录修改时间供 TTL 与 LRU 判断
            batchDir.setLastModified(System.currentTimeMillis())
        }
    }

    /** 清理过期批次目录并执行 LRU 容量淘汰，返回释放的字节数。 */
    suspend fun pruneStagingIfNeeded(excludeBatchDir: File? = null): Long = withContext(Dispatchers.IO) {
        val root = stagingRoot()
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return@withContext 0L
        val now = System.currentTimeMillis()
        var freed = 0L

        for (d in dirs) {
            if (d == excludeBatchDir) continue
            if (now - d.lastModified() > ttlMs) {
                val size = dirSize(d)
                if (runCatching { d.deleteRecursively() }.getOrDefault(false)) freed += size
            }
        }

        val remaining = dirs.filter { it.exists() && it != excludeBatchDir }.sortedBy { it.lastModified() }
        var total = remaining.sumOf { dirSize(it) }
        if (total > maxCacheCeilingBytes) {
            for (d in remaining) {
                if (total <= maxCacheCeilingBytes / 2) break
                val sz = dirSize(d)
                if (runCatching { d.deleteRecursively() }.getOrDefault(false)) {
                    total -= sz
                    freed += sz
                }
            }
        }
        freed
    }

    private fun dirSize(dir: File): Long = runCatching {
        dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    companion object {
        private const val STAGING_DIR_NAME = "share"
        const val DEFAULT_MAX_CACHE_CEILING_BYTES: Long = 512L * 1024L * 1024L
        const val DEFAULT_MIN_FREE_SPACE_AFTER_BYTES: Long = 1024L * 1024L * 1024L
        const val DEFAULT_STAGING_TTL_MS: Long = 15L * 60L * 1000L
    }
}
