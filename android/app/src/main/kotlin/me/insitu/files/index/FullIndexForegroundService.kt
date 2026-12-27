package me.insitu.files.index

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import me.insitu.files.InSituApplication
import me.insitu.files.R
import me.insitu.files.core.data.db.InSituDatabase
import me.insitu.files.core.data.diag.InSituDiagLog
import me.insitu.files.core.data.repo.DefaultScanSources
import me.insitu.files.core.domain.storage.IncrementalScanner
import me.insitu.files.core.domain.storage.ScanMode
import me.insitu.files.core.domain.storage.ScanProgress

/**
 * 用户显式触发的全量/增量索引前台服务（`foregroundServiceType = dataSync`）。
 *
 * - 低打扰进度通知（`IMPORTANCE_LOW` 无声音震动）+ 通知栏「停止」按钮；
 * - 扫描进度与状态持久化到 `insitu_index_runtime_state`，与 `IncrementalScannerImpl` 共用超时接力标志；
 * - Android 14/15 `dataSync` 累计超时时写交接标志并优雅退出，交给周期增量扫描续跑。
 */
@AndroidEntryPoint
class FullIndexForegroundService : Service() {

    @Inject
    lateinit var incrementalScanner: IncrementalScanner

    @Inject
    lateinit var db: InSituDatabase

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var indexJob: Job? = null
    private var timedOut = false
    private var lastNotifyElapsedMs = 0L
    private var lastNotifyEntries = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            cancelAndStop()
            return START_NOT_STICKY
        }

        val mode = if (intent?.action == ACTION_START_INCREMENTAL) {
            ScanMode.INCREMENTAL
        } else {
            ScanMode.FULL
        }
        val sourceIds = intent?.getStringArrayExtra(EXTRA_SOURCE_IDS)?.toList()

        if (indexJob?.isActive == true) return START_NOT_STICKY
        if (!startForegroundSafely()) {
            InSituDiagLog.warn(InSituDiagLog.TAG_SCAN, "foreground service could not start: mode=$mode")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        timedOut = false
        lastNotifyElapsedMs = SystemClock.elapsedRealtime()
        lastNotifyEntries = 0
        persistStatus(STATUS_RUNNING, mode)

        val hasAllFiles = Environment.isExternalStorageManager()
        indexJob = serviceScope.launch {
            try {
                val sourceCount = withContext(Dispatchers.IO) {
                    runCatching {
                        DefaultScanSources.ensureSources(db, hasAllFiles, applicationContext)
                        db.scanSourceDao().listAll().count { it.enabled }
                    }.onFailure {
                        InSituDiagLog.error(InSituDiagLog.TAG_SCAN, "ensure scan sources failed", it)
                    }.getOrDefault(0)
                }
                InSituDiagLog.info(
                    InSituDiagLog.TAG_SCAN,
                    "foreground scan start: mode=${mode.name}, sourceIds=${sourceIds?.size ?: "all"}, " +
                        "enabledSources=$sourceCount, hasAllFiles=$hasAllFiles"
                )
                incrementalScanner.scan(sourceIds = sourceIds, mode = mode).collect { progress ->
                    if (progress.finished || shouldThrottleNotify(progress)) {
                        InSituDiagLog.info(
                            InSituDiagLog.TAG_SCAN,
                            "foreground scan progress: mode=${mode.name}, finished=${progress.finished}, " +
                                "scanned=${progress.scannedEntries}, newOrChanged=${progress.newOrChangedFiles}, " +
                                "fragments=${progress.fragmentsRecorded}, deferred=${progress.deferredStability}, " +
                                "relocated=${progress.relocatedFiles}, missing=${progress.markedMissing}"
                        )
                        val text = if (progress.finished) {
                            getString(
                                R.string.index_notification_done,
                                progress.scannedEntries,
                                progress.newOrChangedFiles
                            )
                        } else {
                            getString(
                                R.string.index_notification_scanning,
                                progress.scannedEntries,
                                progress.newOrChangedFiles
                            )
                        }
                        notifyProgress(text)
                        persistProgress(
                            progress = progress,
                            status = if (progress.finished) STATUS_FINISHED else STATUS_RUNNING,
                            mode = mode
                        )
                    }
                }
                InSituDiagLog.info(InSituDiagLog.TAG_SCAN, "foreground scan finished: mode=${mode.name}")
            } catch (ce: CancellationException) {
                // 用户停止或系统 dataSync 超时取消，属正常终止路径
                InSituDiagLog.warn(
                    InSituDiagLog.TAG_SCAN,
                    "foreground scan cancelled: mode=${mode.name}, timedOut=$timedOut"
                )
                persistStatus(if (timedOut) STATUS_TIMEOUT else STATUS_STOPPED, mode)
            } catch (t: Exception) {
                InSituDiagLog.error(InSituDiagLog.TAG_SCAN, "foreground scan failed: mode=${mode.name}", t)
                persistStatus(STATUS_FAILED, mode)
                notifyProgress(getString(R.string.index_notification_failed))
            } finally {
                ServiceCompat.stopForeground(
                    this@FullIndexForegroundService,
                    ServiceCompat.STOP_FOREGROUND_REMOVE
                )
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundSafely(): Boolean {
        createNotificationChannelIfNeeded()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            checkSelfPermission(android.Manifest.permission.FOREGROUND_SERVICE_DATA_SYNC) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(getString(R.string.index_notification_preparing)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun createNotificationChannelIfNeeded() {
        val channel = NotificationChannel(
            InSituApplication.CHANNEL_INDEX_PROGRESS,
            getString(R.string.channel_index_progress_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_index_progress_desc)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun shouldThrottleNotify(progress: ScanProgress): Boolean {
        val now = SystemClock.elapsedRealtime()
        val byTime = now - lastNotifyElapsedMs >= NOTIFY_INTERVAL_MS
        val byEntries = progress.scannedEntries - lastNotifyEntries >= NOTIFY_ENTRY_STEP
        if (byTime || byEntries) {
            lastNotifyElapsedMs = now
            lastNotifyEntries = progress.scannedEntries
            return true
        }
        return false
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, FullIndexForegroundService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            getString(R.string.index_notification_action_stop),
            stopPendingIntent
        ).build()
        return NotificationCompat.Builder(this, InSituApplication.CHANNEL_INDEX_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.index_notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .addAction(stopAction)
            .build()
    }

    private fun notifyProgress(text: String) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    /** Android 14（API 34）`dataSync` 累计 6h 超时回调。 */
    override fun onTimeout(startId: Int) {
        handleTimeout(startId)
    }

    /** Android 15（API 35+）按前台服务类型区分的超时回调。 */
    override fun onTimeout(startId: Int, fgsType: Int) {
        if (fgsType == ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) {
            handleTimeout(startId)
        } else {
            super.onTimeout(startId, fgsType)
        }
    }

    /**
     * 超时后不得立即重启 `dataSync` 前台服务：写交接标志并优雅停止，
     * 下次 `periodic_light_scan` 或前台 3 秒补扫时由 `IncrementalScannerImpl` 读取标志续跑。
     */
    private fun handleTimeout(startId: Int) {
        timedOut = true
        InSituDiagLog.warn(InSituDiagLog.TAG_SCAN, "foreground scan dataSync timeout handoff")
        runtimePrefs().edit()
            .putBoolean(KEY_PENDING_TIMEOUT_HANDOFF, true)
            .putString(KEY_STATUS, STATUS_TIMEOUT)
            .putLong(KEY_UPDATED_AT_MS, System.currentTimeMillis())
            .apply()
        indexJob?.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun cancelAndStop() {
        timedOut = false
        indexJob?.cancel()
        persistStatus(STATUS_STOPPED, null)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun persistStatus(status: String, mode: ScanMode?) {
        val editor = runtimePrefs().edit()
        editor.putString(KEY_STATUS, status)
        if (mode != null) editor.putString(KEY_MODE, mode.name)
        editor.putLong(KEY_UPDATED_AT_MS, System.currentTimeMillis())
        editor.apply()
    }

    private fun persistProgress(progress: ScanProgress, status: String, mode: ScanMode) {
        runtimePrefs().edit()
            .putString(KEY_STATUS, status)
            .putString(KEY_MODE, mode.name)
            .putInt(KEY_SCANNED_ENTRIES, progress.scannedEntries)
            .putInt(KEY_NEW_OR_CHANGED_FILES, progress.newOrChangedFiles)
            .putInt(KEY_FRAGMENTS_RECORDED, progress.fragmentsRecorded)
            .putInt(KEY_DEFERRED_STABILITY, progress.deferredStability)
            .putInt(KEY_RELOCATED_FILES, progress.relocatedFiles)
            .putInt(KEY_MARKED_MISSING, progress.markedMissing)
            .putLong(KEY_ELAPSED_MS, progress.elapsedMs)
            .putLong(KEY_UPDATED_AT_MS, System.currentTimeMillis())
            .apply()
    }

    private fun runtimePrefs() = getSharedPreferences(HANDOFF_PREFS, Context.MODE_PRIVATE)

    override fun onDestroy() {
        indexJob?.cancel()
        serviceScope.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = InSituApplication.CHANNEL_INDEX_PROGRESS
        private const val NOTIFICATION_ID = 4101
        private const val STOP_REQUEST_CODE = 4102
        private const val NOTIFY_INTERVAL_MS = 500L
        private const val NOTIFY_ENTRY_STEP = 100

        private const val HANDOFF_PREFS = "insitu_index_runtime_state"
        private const val KEY_PENDING_TIMEOUT_HANDOFF = "pending_full_index_timeout_handoff"
        private const val KEY_STATUS = "last_scan_status"
        private const val KEY_MODE = "last_scan_mode"
        private const val KEY_SCANNED_ENTRIES = "last_scanned_entries"
        private const val KEY_NEW_OR_CHANGED_FILES = "last_new_or_changed_files"
        private const val KEY_FRAGMENTS_RECORDED = "last_fragments_recorded"
        private const val KEY_DEFERRED_STABILITY = "last_deferred_stability"
        private const val KEY_RELOCATED_FILES = "last_relocated_files"
        private const val KEY_MARKED_MISSING = "last_marked_missing"
        private const val KEY_ELAPSED_MS = "last_elapsed_ms"
        private const val KEY_UPDATED_AT_MS = "last_updated_at_ms"

        private const val STATUS_RUNNING = "RUNNING"
        private const val STATUS_FINISHED = "FINISHED"
        private const val STATUS_STOPPED = "STOPPED"
        private const val STATUS_TIMEOUT = "TIMEOUT"
        private const val STATUS_FAILED = "FAILED"

        const val ACTION_START_FULL: String = "me.insitu.files.index.START_FULL"
        const val ACTION_START_INCREMENTAL: String = "me.insitu.files.index.START_INCREMENTAL"
        const val ACTION_STOP: String = "me.insitu.files.index.STOP"
        const val EXTRA_SOURCE_IDS: String = "extra_source_ids"

        /** 仅由应用在用户显式点击「立即全量索引」时于前台调用。 */
        fun startExplicitly(
            context: Context,
            mode: ScanMode = ScanMode.FULL,
            sourceIds: List<String>? = null
        ) {
            val intent = Intent(context, FullIndexForegroundService::class.java).apply {
                action = if (mode == ScanMode.INCREMENTAL) ACTION_START_INCREMENTAL else ACTION_START_FULL
                if (sourceIds != null) putExtra(EXTRA_SOURCE_IDS, sourceIds.toTypedArray())
            }
            runCatching { context.startForegroundService(intent) }
        }

        fun stopExplicitly(context: Context) {
            context.startService(Intent(context, FullIndexForegroundService::class.java).setAction(ACTION_STOP))
        }
    }
}
