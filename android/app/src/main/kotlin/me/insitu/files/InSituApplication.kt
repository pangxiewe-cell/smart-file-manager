package me.insitu.files

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.os.StrictMode
import android.util.Log
import dagger.hilt.android.HiltAndroidApp
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.db.InSituDatabaseFactory
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.data.rules.RulePackImportPolicy
import me.insitu.files.core.data.rules.RulePackLoader
import me.insitu.files.core.data.rules.RulePackValidationResult
import me.insitu.files.core.domain.storage.IncrementalScanner
import me.insitu.files.core.domain.storage.ScanMode
import me.insitu.files.core.storage.work.InSituWorkerRegistry
import me.insitu.files.core.storage.work.InSituWorkScheduler

/**
 * 轻量启动：仅注册通知渠道并投递一个后台协程，按需初始化内置规则包、
 * 注入周期增量 Worker 回调并注册低耗电 WorkManager 调度。
 *
 * 通过 `Provider<T>` 延迟取用 DI 单例，确保 Room / 密钥库 / 扫描器均不在主线程构造；
 * 不申请任何超出 allowed-permissions.txt 白名单的权限。
 */
@HiltAndroidApp
class InSituApplication : Application() {

    @Inject
    lateinit var rulePackLoaderProvider: Provider<RulePackLoader>

    @Inject
    lateinit var databaseProvider: Provider<InSituDatabase>

    @Inject
    lateinit var workSchedulerProvider: Provider<InSituWorkScheduler>

    @Inject
    lateinit var scannerProvider: Provider<IncrementalScanner>

    private val bootScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
            InSituDiagLog.error(InSituDiagLog.TAG_APP, "boot coroutine failed (non-fatal)", t)
            Log.e(TAG, "boot initialization failed (non-fatal)", t)
        }
    )

    override fun onCreate() {
        InSituDiagLog.init(this)
        installCrashRecorder()
        super.onCreate()
        if (BuildConfig.DEBUG) {
            installDebugStrictMode()
        }
        InSituDiagLog.info(InSituDiagLog.TAG_APP, "application created")
        createNotificationChannels()
        bootScope.launch {
            try {
                verifyDatabaseHealth()
                initializeBuiltInRulePacks()
                registerIncrementalWorkerCallbacks()
                workSchedulerProvider.get().schedulePeriodic()
                InSituDiagLog.info(InSituDiagLog.TAG_APP, "boot initialization complete")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                InSituDiagLog.error(InSituDiagLog.TAG_APP, "boot initialization failed (non-fatal)", t)
                Log.e(TAG, "boot initialization failed (non-fatal)", t)
            }
        }
    }

    /** 仅 Debug 包启用轻量 StrictMode：主线程磁盘 IO 与未关闭资源写入本地诊断日志，绝不闪退。 */
    private fun installDebugStrictMode() {
        runCatching {
            val threadBuilder = StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
            val vmBuilder = StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // API 34+：penaltyListener 仅记录本应用自身代码栈帧的违规，并按 60s 窗口去重，
                // 过滤 MIUI / AndroidX / 系统框架自身的磁盘读写噪声，避免刷爆诊断日志。
                val executor = Executors.newSingleThreadExecutor()
                val lastLoggedAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
                val logViolation: (String, android.os.strictmode.Violation) -> Unit = { kind, violation ->
                    runCatching {
                        val frames = violation.stackTrace?.toList().orEmpty()
                        val appFrame = frames.firstOrNull { it.className.startsWith(APP_PACKAGE_PREFIX) }
                        if (appFrame != null) {
                            val now = System.currentTimeMillis()
                            val topFrame = frames.firstOrNull()
                            val dedupKey = buildString {
                                append(kind).append('|')
                                append(violation.javaClass.simpleName).append('|')
                                append(appFrame.className).append('.').append(appFrame.methodName)
                                    .append(':').append(appFrame.lineNumber).append('|')
                                if (topFrame != null) {
                                    append(topFrame.className).append('.').append(topFrame.methodName)
                                }
                                append('|').append(violation.message.orEmpty().take(160))
                            }
                            if (lastLoggedAtMs.size > 256) {
                                val expireBefore = now - STRICT_THROTTLE_MS
                                lastLoggedAtMs.entries.removeAll { it.value < expireBefore }
                            }
                            val prev = lastLoggedAtMs[dedupKey]
                            if (prev == null || now - prev >= STRICT_THROTTLE_MS) {
                                lastLoggedAtMs[dedupKey] = now
                                InSituDiagLog.warn(TAG_STRICT, "strict mode $kind violation", violation)
                            }
                        }
                    }
                }
                threadBuilder.penaltyListener(executor, StrictMode.OnThreadViolationListener {
                    logViolation("thread", it)
                })
                vmBuilder.penaltyListener(executor, StrictMode.OnVmViolationListener {
                    logViolation("vm", it)
                })
            } else {
                // minSdk=30（Android 11–13）：penaltyLog 为 API 1 稳定接口，绝不闪退。
                threadBuilder.penaltyLog()
                vmBuilder.penaltyLog()
            }
            StrictMode.setThreadPolicy(threadBuilder.build())
            StrictMode.setVmPolicy(vmBuilder.build())
        }.onFailure {
            Log.w(TAG, "StrictMode init skipped (non-fatal)", it)
        }
    }

    /** 先落盘未捕获异常摘要，再交还系统默认崩溃处理器，绝不吞掉原有崩溃流程。 */
    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                InSituDiagLog.error(
                    InSituDiagLog.TAG_APP,
                    "uncaught exception on thread=${thread.name}",
                    throwable
                )
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Log.e(TAG, "uncaught exception on thread=${thread.name}", throwable)
            }
        }
    }

    private suspend fun verifyDatabaseHealth() {
        val db = databaseProvider.get()
        val ftsReady = runCatching { InSituDatabaseFactory.verifyFtsTableExists(db) }
            .onFailure {
                InSituDiagLog.error(InSituDiagLog.TAG_DB, "startup FTS5 table verification failed", it)
            }
            .getOrDefault(false)
        if (ftsReady) {
            InSituDiagLog.info(InSituDiagLog.TAG_DB, "startup database ready: files_fts exists")
        } else {
            InSituDiagLog.error(InSituDiagLog.TAG_DB, "startup database ready but files_fts is missing")
        }
    }

    private suspend fun initializeBuiltInRulePacks() {
        val loader = rulePackLoaderProvider.get()
        val db = databaseProvider.get()
        var imported = 0
        var failed = 0
        for (name in BUILT_IN_RULE_PACKS) {
            val packBytes = readAsset("rules/v1/$name.json")
            val schemaJson = readAssetText("rules/v1/schemas/$name.schema.json")
            if (packBytes == null || schemaJson == null) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "built-in rule pack asset missing: $name")
                failed++
                continue
            }
            val validation = loader.validate(
                bytes = packBytes,
                schemaJson = schemaJson,
                sourceName = "$name.json"
            )
            if (validation !is RulePackValidationResult.Valid) {
                InSituDiagLog.warn(InSituDiagLog.TAG_APP, "built-in rule pack validation skipped: $name")
                continue
            }
            val ok = runCatching {
                loader.importPack(db, validation.pack, RulePackImportPolicy.MERGE)
            }.onFailure {
                InSituDiagLog.error(InSituDiagLog.TAG_DB, "built-in rule pack import failed: $name", it)
            }.isSuccess
            if (ok) {
                imported++
                InSituDiagLog.info(InSituDiagLog.TAG_DB, "built-in rule pack imported: $name")
            } else {
                failed++
            }
        }
        InSituDiagLog.info(
            InSituDiagLog.TAG_APP,
            "built-in rule packs finished: imported=$imported, failed=$failed, total=${BUILT_IN_RULE_PACKS.size}"
        )
    }

    private fun registerIncrementalWorkerCallbacks() {
        val scanner = scannerProvider.get()
        InSituWorkerRegistry.lightScan = {
            var completed = false
            scanner.scan(sourceIds = null, mode = ScanMode.INCREMENTAL).collect { progress ->
                completed = progress.finished
            }
            completed
        }
        InSituWorkerRegistry.foregroundCatchUp = { budgetMs ->
            scanner.foregroundCatchUp(budgetMs).finished
        }
    }

    private fun readAsset(path: String): ByteArray? = runCatching {
        assets.open(path).use { it.readBytes() }
    }.getOrNull()

    private fun readAssetText(path: String): String? =
        readAsset(path)?.toString(Charsets.UTF_8)

    private fun createNotificationChannels() {
        val channel = NotificationChannel(
            CHANNEL_INDEX_PROGRESS,
            getString(R.string.channel_index_progress_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_index_progress_desc)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_INDEX_PROGRESS: String = "index_progress"
        private const val TAG: String = "InSituApplication"
        private const val TAG_STRICT: String = "STRICT"
        private const val APP_PACKAGE_PREFIX: String = "me.insitu.files"
        private const val STRICT_THROTTLE_MS: Long = 60_000L
        private val BUILT_IN_RULE_PACKS = listOf(
            "privacy_rules",
            "app_signature_rules",
            "download_sources",
            "residual_rules"
        )
    }
}
