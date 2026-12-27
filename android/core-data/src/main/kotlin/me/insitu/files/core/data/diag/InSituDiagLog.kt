package me.insitu.files.core.data.diag

import android.content.Context
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 单条本地诊断日志（仅含摘要与精简异常信息，绝不包含文件正文或密钥明文）。 */
data class DiagLogEntry(
    val id: Long,
    val timestampMs: Long,
    val level: String,
    val tag: String,
    val message: String,
    val errorSummary: String? = null,
    val stackSummary: String? = null
) {
    val timeLabel: String get() = InSituDiagLog.formatTime(timestampMs)

    val detailText: String?
        get() = buildString {
            errorSummary?.let { append(it) }
            stackSummary?.takeIf { it.isNotBlank() }?.let {
                if (isNotEmpty()) append('\n')
                append(it)
            }
        }.takeIf { it.isNotBlank() }
}

/**
 * 原位 · InSitu 纯本地诊断日志（零联网、零云端）：
 * - 内存线程安全 RingBuffer（最多 [MAX_ENTRIES] 条），通过 [entries] 暴露 [StateFlow]；
 * - 本地滚动文件 `filesDir/logs/insitu_diag.log`，超过 [MAX_FILE_BYTES] 自动截断保留后半段；
 * - 写入前自动脱敏 API Key / Token / 密码等敏感片段并截断超长内容；
 * - 日志文件仅使用 Kotlin 标准库 File.appendText / File.writeText 读写。
 */
object InSituDiagLog {
    const val MAX_ENTRIES: Int = 300
    const val MAX_FILE_BYTES: Long = 512L * 1024L
    const val MAX_MESSAGE_CHARS: Int = 600
    const val MAX_ERROR_CHARS: Int = 400
    const val MAX_STACK_LINES: Int = 5
    const val MAX_SUMMARY_CHARS: Int = 2_000

    const val LEVEL_INFO: String = "INFO"
    const val LEVEL_WARN: String = "WARN"
    const val LEVEL_ERROR: String = "ERROR"

    const val TAG_DB: String = "DB"
    const val TAG_SCAN: String = "SCAN"
    const val TAG_SHARE: String = "SHARE"
    const val TAG_PERM: String = "PERM"
    const val TAG_APP: String = "APP"

    private const val LOG_DIR_NAME: String = "logs"
    private const val LOG_FILE_NAME: String = "insitu_diag.log"
    private const val MAX_PERSISTED_TAIL_CHARS: Int = 8_000

    private val TIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    private val BEARER_REGEX = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{6,}")
    private val SECRET_BARE_REGEX = Regex(
        "(?i)\\b(sk-[A-Za-z0-9_-]{8,}|AIza[0-9A-Za-z_-]{16,}|ghp_[A-Za-z0-9]{16,})\\b"
    )
    private val SECRET_KV_REGEX = Regex(
        "(?i)(api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|token|secret|password|passwd|pwd|authorization|bearer|key)" +
            "\\s*[:=]\\s*([^\\s,;\"']+)"
    )
    private val CONTROL_CHARS_REGEX = Regex("[\\r\\n\\t]+")

    private val lock = Any()
    private val ring = ArrayDeque<DiagLogEntry>(MAX_ENTRIES)
    private val _entries = MutableStateFlow<List<DiagLogEntry>>(emptyList())
    val entries: StateFlow<List<DiagLogEntry>> = _entries.asStateFlow()

    /** 日志落盘/滚动/清空独占单线程守护执行器：任何调用线程（含 Main）绝不执行同步磁盘 IO。 */
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "insitu-diag-io").apply { isDaemon = true }
    }

    @Volatile
    private var logFile: File? = null

    private var nextId: Long = 1L

    /** 供 core-storage 扫描器 / L0 入箱器等直接注入的回调。 */
    val logger: (level: String, tag: String, message: String, error: Throwable?) -> Unit =
        { level, tag, message, error -> log(level, tag, message, error) }

    /** 在 Application 启动时调用：日志落盘到 `context.filesDir/logs/insitu_diag.log`。 */
    fun init(context: Context) {
        val appContext = context.applicationContext ?: context
        init(appContext.filesDir)
    }

    /** 指定根目录初始化（纯 JVM 单测可直接传入临时目录）。 */
    fun init(filesDir: File) {
        synchronized(lock) {
            val dir = File(filesDir, LOG_DIR_NAME)
            logFile = File(dir, LOG_FILE_NAME)
            submitIo {
                runCatching { if (!dir.exists()) dir.mkdirs() }
            }
        }
    }

    fun info(tag: String, message: String, error: Throwable? = null) {
        log(LEVEL_INFO, tag, message, error)
    }

    fun warn(tag: String, message: String, error: Throwable? = null) {
        log(LEVEL_WARN, tag, message, error)
    }

    fun error(tag: String, message: String, error: Throwable? = null) {
        log(LEVEL_ERROR, tag, message, error)
    }

    fun log(level: String, tag: String, message: String, error: Throwable? = null) {
        val normalizedLevel = normalizeLevel(level)
        val normalizedTag = normalizeTag(tag)
        val safeMessage = sanitizeText(message, MAX_MESSAGE_CHARS)
        val errorSummary = error?.let {
            sanitizeText("${it.javaClass.name}: ${it.message.orEmpty()}", MAX_ERROR_CHARS)
        }
        val stackSummary = error?.let { formatStack(it) }

        synchronized(lock) {
            val entry = DiagLogEntry(
                id = nextId++,
                timestampMs = System.currentTimeMillis(),
                level = normalizedLevel,
                tag = normalizedTag,
                message = safeMessage,
                errorSummary = errorSummary,
                stackSummary = stackSummary
            )
            ring.addLast(entry)
            while (ring.size > MAX_ENTRIES) {
                ring.removeFirst()
            }
            _entries.value = ring.toList()
            val file = logFile
            if (file != null) {
                submitIo { appendToFile(file, entry) }
            }
        }
    }

    /** 生成可复制/分享的纯文本诊断报告（最新日志在前）。 */
    fun exportReport(deviceSummary: String): String {
        flushIo()
        val snapshot: List<DiagLogEntry>
        val file: File?
        synchronized(lock) {
            snapshot = ring.toList()
            file = logFile
        }
        val persistedTail = if (snapshot.isEmpty() && file != null) readPersistedTailAsync(file) else null
        val builder = StringBuilder()
        builder.append("==== 原位 · InSitu 诊断报告 ====\n")
        builder.append("生成时间: ").append(formatTime(System.currentTimeMillis())).append('\n')
        builder.append("设备与运行摘要:\n")
        builder.append(sanitizeText(deviceSummary, MAX_SUMMARY_CHARS)).append("\n\n")
        builder.append("---- 诊断日志（共 ").append(snapshot.size).append(" 条，最新在前）----\n")
        if (snapshot.isEmpty()) {
            if (persistedTail.isNullOrBlank()) {
                builder.append("（暂无日志）\n")
            } else {
                builder.append(persistedTail)
                if (!persistedTail.endsWith("\n")) builder.append('\n')
            }
        } else {
            for (entry in snapshot.asReversed()) {
                builder.append(formatLine(entry).trimEnd('\n')).append('\n')
            }
        }
        return builder.toString()
    }

    /** 清空内存日志与本地日志文件内容（保留文件本身）。 */
    fun clear() {
        synchronized(lock) {
            ring.clear()
            _entries.value = emptyList()
            val file = logFile
            if (file != null) {
                submitIo {
                    runCatching {
                        val dir = file.parentFile
                        if (dir != null && !dir.exists()) dir.mkdirs()
                        file.writeText("", Charsets.UTF_8)
                    }
                }
            }
        }
        flushIo()
    }

    fun formatTime(timestampMs: Long): String =
        TIME_FORMATTER.format(Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()))

    private fun submitIo(block: () -> Unit) {
        runCatching { ioExecutor.execute(Runnable(block)) }
    }

    /** 等待已提交的落盘任务完成（仅等待，不在调用线程执行任何磁盘 IO）。 */
    internal fun flushIo() {
        try {
            ioExecutor.submit(Runnable { }).get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // 后台 IO 不可用时不影响内存 RingBuffer 与报告导出。
        }
    }

    private fun readPersistedTailAsync(file: File): String? = try {
        ioExecutor.submit<String?> { readPersistedTail(file) }.get()
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (_: Exception) {
        null
    }

    private fun appendToFile(file: File, entry: DiagLogEntry) {
        runCatching {
            val dir = file.parentFile
            if (dir != null && !dir.exists()) dir.mkdirs()
            file.appendText(formatLine(entry), Charsets.UTF_8)
            if (file.length() > MAX_FILE_BYTES) {
                rollFile(file)
            }
        }
    }

    /** 超限时保留后半段并重写（按行边界切分，避免半行/半字符）。 */
    private fun rollFile(file: File) {
        val text = file.readText(Charsets.UTF_8)
        if (text.length.toLong() <= MAX_FILE_BYTES) return
        val half = text.length / 2
        val newlineIndex = text.indexOf('\n', half)
        val cutIndex = if (newlineIndex in 0 until text.length - 1) newlineIndex + 1 else half
        file.writeText(text.substring(cutIndex.coerceAtMost(text.length)), Charsets.UTF_8)
    }

    private fun readPersistedTail(file: File): String? {
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText(Charsets.UTF_8)
            if (text.length > MAX_PERSISTED_TAIL_CHARS) {
                text.substring(text.length - MAX_PERSISTED_TAIL_CHARS)
            } else {
                text
            }
        }.getOrNull()
    }

    private fun formatLine(entry: DiagLogEntry): String = buildString {
        append('[').append(formatTime(entry.timestampMs)).append("] [")
            .append(entry.level).append("] [").append(entry.tag).append("] ")
            .append(entry.message)
        entry.errorSummary?.let { append(" | error: ").append(it) }
        entry.stackSummary?.takeIf { it.isNotBlank() }?.let { stack ->
            append("\n    stack: ")
            append(stack.replace("\n", "\n    "))
        }
        append('\n')
    }

    private fun formatStack(error: Throwable): String {
        val frames = error.stackTrace.take(MAX_STACK_LINES).map { frame ->
            val fileName = frame.fileName ?: "Unknown"
            "${frame.className}.${frame.methodName}($fileName:${frame.lineNumber})"
        }
        return sanitizeText(frames.joinToString("\n"), MAX_ERROR_CHARS * 2)
    }

    private fun normalizeLevel(level: String): String = when (level.trim().uppercase(Locale.US)) {
        LEVEL_WARN, "WARNING" -> LEVEL_WARN
        LEVEL_ERROR, "FATAL", "SEVERE" -> LEVEL_ERROR
        else -> LEVEL_INFO
    }

    private fun normalizeTag(tag: String): String {
        val cleaned = tag.trim().uppercase(Locale.US).filter { it.isLetterOrDigit() || it == '_' }
        return cleaned.ifBlank { TAG_APP }.take(16)
    }

    /** 脱敏 + 去除控制字符 + 截断：屏蔽常见密钥/Token/密码片段，避免日志泄漏敏感内容。 */
    internal fun sanitizeText(raw: String, maxChars: Int): String {
        var text = raw.replace(CONTROL_CHARS_REGEX, " ")
        text = BEARER_REGEX.replace(text) { match ->
            val prefix = match.value.substringBefore(' ', "Bearer")
            "$prefix ***"
        }
        text = SECRET_BARE_REGEX.replace(text, "***")
        text = SECRET_KV_REGEX.replace(text) { match ->
            "${match.groupValues[1]}=***"
        }
        if (text.length > maxChars) {
            text = text.substring(0, maxChars.coerceAtLeast(0)) + "…"
        }
        return text
    }
}
