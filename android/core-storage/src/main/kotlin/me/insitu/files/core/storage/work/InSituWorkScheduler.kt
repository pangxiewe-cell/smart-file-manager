package me.insitu.files.core.storage.work

import android.content.Context
import android.os.PowerManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import me.insitu.files.core.storage.executor.ShareStagingStore

/**
 * Worker 业务回调注册表：`:app` 在启动时注入具体扫描器 / 解析器 / 执行器回调。
 * 默认空实现直接成功，保证 Worker 在无注入时安全空跑；Worker 本身不含任何直接文件写/删原语。
 */
object InSituWorkerRegistry {
    @Volatile
    var lightScan: suspend () -> Boolean = { true }

    @Volatile
    var foregroundCatchUp: suspend (budgetMs: Long) -> Boolean = { true }

    @Volatile
    var recycleBinExpiryCheck: suspend (autoPurge: Boolean) -> Int = { 0 }

    /** 返回值：是否还有剩余待处理项（用于预算未耗尽时的链式续跑判断）。 */
    @Volatile
    var heavyParseBatch: suspend (budgetMs: Long) -> Boolean = { false }

    @Volatile
    var ocrBatch: suspend (budgetMs: Long) -> Boolean = { false }

    @Volatile
    var conservativeLabelBatch: suspend (budgetMs: Long) -> Boolean = { false }

    @Volatile
    var shareCacheCleanup: suspend () -> Unit = {}
}

/** 轻量周期增量扫描（6h，电量非低 + 存储非低，不联网、不拉前台服务）。 */
class LightScanWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        coroutineContext.ensureActive()
        return try {
            if (InSituWorkerRegistry.lightScan()) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

/** 回收箱到期前 24h 提醒与到期检查（纯回调，到期清理由 `SafeFileExecutor` 走 `SYSTEM_EXPIRE` 通道）。 */
class RecycleBinExpiryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        coroutineContext.ensureActive()
        val autoPurge = inputData.getBoolean(KEY_AUTO_PURGE, false)
        return try {
            InSituWorkerRegistry.recycleBinExpiryCheck(autoPurge)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val KEY_AUTO_PURGE = "auto_purge"
    }
}

/** 前台回前台 3 秒增量补扫（无网络约束、无电量强约束，3 秒预算）。 */
class ForegroundCatchUpWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        coroutineContext.ensureActive()
        return try {
            InSituWorkerRegistry.foregroundCatchUp(3_000L)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.success()
        }
    }
}

/** 正文 / ZIP 目录 / OOXML / Bencode 重解析批处理：8 分钟软预算主动断点续链。 */
class HeavyParseWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = runBatchLoop(InSituWorkScheduler.CHAIN_HEAVY_PARSE) {
        InSituWorkerRegistry.heavyParseBatch(it)
    }
}

/** OCR 充电 + 设备空闲批处理。 */
class OcrBatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = runBatchLoop(InSituWorkScheduler.CHAIN_OCR) {
        InSituWorkerRegistry.ocrBatch(it)
    }
}

/** 保守自动标注链（UNMETERED 网络约束，预算未熔断由回调保证）。 */
class ConservativeLabelWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = runBatchLoop(InSituWorkScheduler.CHAIN_CONSERVATIVE_LABEL) {
        InSituWorkerRegistry.conservativeLabelBatch(it)
    }
}

/** 分享暂存副本延迟 15 分钟清理 Worker（无网络约束）。 */
class ShareCacheCleanupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        coroutineContext.ensureActive()
        return try {
            InSituWorkerRegistry.shareCacheCleanup()
            ShareStagingStore(applicationContext.cacheDir).pruneStagingIfNeeded()
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.success()
        }
    }
}

private suspend fun CoroutineWorker.runBatchLoop(uniqueName: String, block: suspend (budgetMs: Long) -> Boolean): Result {
    val startedElapsed = System.nanoTime() / 1_000_000L
    return try {
        var hasMore = false
        do {
            coroutineContext.ensureActive()
            val elapsed = System.nanoTime() / 1_000_000L - startedElapsed
            if (elapsed >= InSituWorkScheduler.WORKER_SOFT_BUDGET_MS) {
                hasMore = true
                break
            }
            hasMore = block((InSituWorkScheduler.WORKER_SOFT_BUDGET_MS - elapsed).coerceAtMost(60_000L))
        } while (hasMore && (System.nanoTime() / 1_000_000L - startedElapsed) < InSituWorkScheduler.WORKER_SOFT_BUDGET_MS)

        if (hasMore) enqueueContinuation(uniqueName)
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        Result.retry()
    }
}

private fun CoroutineWorker.enqueueContinuation(uniqueName: String) {
    val next = OneTimeWorkRequest.Builder(resolveWorkerClass(uniqueName))
        .setConstraints(
            when (uniqueName) {
                InSituWorkScheduler.CHAIN_OCR -> Constraints.Builder()
                    .setRequiresCharging(true).setRequiresDeviceIdle(true).setRequiresBatteryNotLow(true).build()
                InSituWorkScheduler.CHAIN_CONSERVATIVE_LABEL -> Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build()
                else -> Constraints.Builder().setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true).build()
            }
        )
        .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
        .addTag(uniqueName)
        .build()
    WorkManager.getInstance(applicationContext)
        .enqueueUniqueWork(uniqueName, ExistingWorkPolicy.APPEND_OR_REPLACE, next)
}

private fun resolveWorkerClass(uniqueName: String): Class<out androidx.work.ListenableWorker> = when (uniqueName) {
    InSituWorkScheduler.CHAIN_OCR -> OcrBatchWorker::class.java
    InSituWorkScheduler.CHAIN_CONSERVATIVE_LABEL -> ConservativeLabelWorker::class.java
    else -> HeavyParseWorker::class.java
}

/**
 * WorkManager 任务拓扑调度器（对齐 `docs/03` 6.3）：
 * - 不申请精确闹钟、不声明开机自启接收器、不为周期任务拉起前台服务；
 * - 派生链统一 `APPEND_OR_REPLACE`，周期任务 `KEEP` 防重复；
 * - 温控达到 SEVERE 时立即取消 OCR / 重解析 / 自动标注链。
 */
class InSituWorkScheduler(private val context: Context) {
    private val workManager: WorkManager by lazy { WorkManager.getInstance(context) }

    /** 注册 6 小时周期轻量扫描与回收箱到期检查。 */
    fun schedulePeriodic() {
        val lightConstraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .build()
        val lightRequest = PeriodicWorkRequest.Builder(LightScanWorker::class.java, 6, TimeUnit.HOURS)
            .setConstraints(lightConstraints)
            .addTag(PERIODIC_LIGHT_SCAN)
            .build()
        workManager.enqueueUniquePeriodicWork(PERIODIC_LIGHT_SCAN, ExistingPeriodicWorkPolicy.KEEP, lightRequest)

        val recycleConstraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
            .build()
        val recycleRequest = PeriodicWorkRequest.Builder(RecycleBinExpiryWorker::class.java, 6, TimeUnit.HOURS)
            .setConstraints(recycleConstraints)
            .addTag(PERIODIC_RECYCLE_CHECK)
            .build()
        workManager.enqueueUniquePeriodicWork(PERIODIC_RECYCLE_CHECK, ExistingPeriodicWorkPolicy.KEEP, recycleRequest)
    }

    /** 兼容语义化命名。 */
    fun schedulePeriodicTasks() = schedulePeriodic()

    /** 前台 `onStart` 超过 60s 未扫描时调用（`KEEP` 防并发叠加）。 */
    fun enqueueForegroundCatchUp() {
        val request = OneTimeWorkRequest.Builder(ForegroundCatchUpWorker::class.java)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
            .addTag(ONE_SHOT_FOREGROUND_CATCHUP)
            .build()
        workManager.enqueueUniqueWork(ONE_SHOT_FOREGROUND_CATCHUP, ExistingWorkPolicy.KEEP, request)
    }

    fun enqueueHeavyParseChain() {
        val request = OneTimeWorkRequest.Builder(HeavyParseWorker::class.java)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                    .setRequiresBatteryNotLow(true)
                    .setRequiresStorageNotLow(true)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .addTag(CHAIN_HEAVY_PARSE)
            .build()
        workManager.enqueueUniqueWork(CHAIN_HEAVY_PARSE, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    fun enqueueOcrChain() {
        val request = OneTimeWorkRequest.Builder(OcrBatchWorker::class.java)
            .setConstraints(
                Constraints.Builder()
                    .setRequiresCharging(true)
                    .setRequiresDeviceIdle(true)
                    .setRequiresBatteryNotLow(true)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .addTag(CHAIN_OCR)
            .build()
        workManager.enqueueUniqueWork(CHAIN_OCR, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    fun enqueueConservativeLabelChain(unmeteredOnly: Boolean = true) {
        val request = OneTimeWorkRequest.Builder(ConservativeLabelWorker::class.java)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .addTag(CHAIN_CONSERVATIVE_LABEL)
            .build()
        workManager.enqueueUniqueWork(CHAIN_CONSERVATIVE_LABEL, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    fun enqueueRecycleCheckNow(autoPurge: Boolean = false) {
        val data = androidx.work.Data.Builder().putBoolean(RecycleBinExpiryWorker.KEY_AUTO_PURGE, autoPurge).build()
        val request = OneTimeWorkRequest.Builder(RecycleBinExpiryWorker::class.java)
            .setInputData(data)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
            .build()
        workManager.enqueueUniqueWork("one_shot_recycle_check", ExistingWorkPolicy.KEEP, request)
    }

    /** 分享完成后延迟 15 分钟清理 `cacheDir/share/` 暂存副本。 */
    fun scheduleShareCacheCleanup(delayMinutes: Long = 15L) {
        val request = OneTimeWorkRequest.Builder(ShareCacheCleanupWorker::class.java)
            .setInitialDelay(delayMinutes.coerceAtLeast(0L), TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
            .addTag("share_cache_cleanup")
            .build()
        workManager.enqueueUniqueWork("one_shot_share_cache_cleanup", ExistingWorkPolicy.REPLACE, request)
    }

    /** 温控回调：`status >= THERMAL_STATUS_SEVERE` 时立即取消重任务链。 */
    fun onThermalStatusChanged(status: Int) {
        if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
            cancelHeavyChains()
        }
    }

    fun cancelHeavyChains() {
        workManager.cancelUniqueWork(CHAIN_OCR)
        workManager.cancelUniqueWork(CHAIN_HEAVY_PARSE)
        workManager.cancelUniqueWork(CHAIN_CONSERVATIVE_LABEL)
    }

    fun cancelAll() {
        workManager.cancelUniqueWork(PERIODIC_LIGHT_SCAN)
        workManager.cancelUniqueWork(PERIODIC_RECYCLE_CHECK)
        workManager.cancelUniqueWork(ONE_SHOT_FOREGROUND_CATCHUP)
        cancelHeavyChains()
    }

    companion object {
        const val PERIODIC_LIGHT_SCAN: String = "periodic_light_scan"
        const val PERIODIC_RECYCLE_CHECK: String = "periodic_recycle_check"
        const val ONE_SHOT_FOREGROUND_CATCHUP: String = "one_shot_foreground_catchup"
        const val CHAIN_HEAVY_PARSE: String = "chain_heavy_parse"
        const val CHAIN_OCR: String = "chain_ocr"
        const val CHAIN_CONSERVATIVE_LABEL: String = "chain_conservative_label"
        const val WORKER_SOFT_BUDGET_MS: Long = 8L * 60L * 1000L
    }
}
