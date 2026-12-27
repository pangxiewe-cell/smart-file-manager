package me.insitu.files.ui

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.storage.StorageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.insitu.files.core.data.diag.InSituDiagLog

data class AppStorageEntry(
    val packageName: String,
    val appName: String,
    val totalBytes: Long,
    val appBytes: Long,
    val dataBytes: Long,
    val cacheBytes: Long
)

data class AppStorageSnapshot(
    val hasUsageAccess: Boolean,
    val appsTotalBytes: Long,
    val topApps: List<AppStorageEntry>
)

@Singleton
class AppStorageStatsReader @Inject constructor(
    @ApplicationContext private val context: Context
) {
    fun hasUsageStatsAccess(): Boolean = runCatching {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        if (mode == AppOpsManager.MODE_ALLOWED) return true
        mode == AppOpsManager.MODE_DEFAULT &&
            context.checkCallingOrSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    suspend fun readSnapshot(limit: Int = 25): AppStorageSnapshot = withContext(Dispatchers.IO) {
        val hasAccess = hasUsageStatsAccess()
        if (!hasAccess) {
            return@withContext AppStorageSnapshot(false, 0L, emptyList())
        }
        val ssm = context.getSystemService(StorageStatsManager::class.java)
            ?: return@withContext AppStorageSnapshot(true, 0L, emptyList())
        val pm = context.packageManager
        val userHandle = Process.myUserHandle()
        val uuid = StorageManager.UUID_DEFAULT
        val installedApps = loadInstalledApplications(pm)

        var appsTotalBytes = 0L
        val countedUids = HashSet<Int>(installedApps.size)
        val candidates = ArrayList<AppStorageEntry>(installedApps.size)
        for (appInfo in installedApps) {
            val stats = try {
                ssm.queryStatsForPackage(uuid, appInfo.packageName, userHandle)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                try {
                    ssm.queryStatsForUid(uuid, appInfo.uid)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    null
                }
            }
            if (!countedUids.add(appInfo.uid)) continue
            val appBytes: Long
            val dataBytes: Long
            val cacheBytes: Long
            if (stats != null) {
                appBytes = stats.appBytes
                dataBytes = stats.dataBytes
                cacheBytes = stats.cacheBytes
            } else {
                val apkBytes = runCatching { File(appInfo.sourceDir).length() }.getOrDefault(0L)
                appBytes = apkBytes
                dataBytes = 0L
                cacheBytes = 0L
            }
            val total = appBytes + dataBytes + cacheBytes
            if (total <= 0L) continue
            appsTotalBytes += total
            if (total >= MIN_LISTED_APP_BYTES) {
                val label = runCatching { pm.getApplicationLabel(appInfo) }.getOrNull()
                    ?.toString()
                    ?.ifBlank { appInfo.packageName }
                    ?: appInfo.packageName
                candidates.add(
                    AppStorageEntry(
                        packageName = appInfo.packageName,
                        appName = label,
                        totalBytes = total,
                        appBytes = appBytes,
                        dataBytes = dataBytes,
                        cacheBytes = cacheBytes
                    )
                )
            }
        }

        val topApps = candidates
            .sortedByDescending { it.totalBytes }
            .take(limit.coerceAtLeast(0))
        InSituDiagLog.info(
            InSituDiagLog.TAG_APP,
            "app storage stats: hasAccess=$hasAccess, installed=${installedApps.size}, " +
                "counted=${countedUids.size}, top=${topApps.size}, totalMB=${appsTotalBytes / 1_048_576}"
        )
        AppStorageSnapshot(
            hasUsageAccess = true,
            appsTotalBytes = appsTotalBytes,
            topApps = topApps
        )
    }

    @Suppress("DEPRECATION")
    private fun loadInstalledApplications(pm: PackageManager) = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            pm.getInstalledApplications(0)
        }
    }.getOrDefault(emptyList())

    private companion object {
        const val MIN_LISTED_APP_BYTES = 1_048_576L
    }
}
