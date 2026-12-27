package me.insitu.files.core.domain.storage

import kotlinx.coroutines.flow.Flow
import me.insitu.files.core.domain.model.ChannelType
import me.insitu.files.core.domain.model.DiscoveredEntry
import me.insitu.files.core.domain.model.FileId
import me.insitu.files.core.domain.model.FileLocation
import me.insitu.files.core.domain.model.FileStat
import me.insitu.files.core.domain.model.RelocateResult
import me.insitu.files.core.domain.model.ScanSourceSpec
import me.insitu.files.core.domain.model.SourceAccessState
import me.insitu.files.core.domain.model.SourceId
import java.io.InputStream
import java.util.Locale

/** 通道只读接口：刻意不提供 write / delete / rename / move。 */
interface StorageChannelAdapter {
    val channel: ChannelType
    suspend fun probeAccess(source: ScanSourceSpec): SourceAccessState
    fun walk(source: ScanSourceSpec, maxDepth: Int = source.maxDepth): Flow<DiscoveredEntry>
    suspend fun stat(location: FileLocation): FileStat?
    fun openRead(location: FileLocation): InputStream
    suspend fun findChildren(dir: FileLocation, nameFilter: String?, limit: Int): List<DiscoveredEntry>
    suspend fun listSiblingDirs(parentOfDir: String, limit: Int): List<String>
    suspend fun resolveOpenUri(location: FileLocation): String?
}

enum class StalledClientHint { CHROME, THUNDER, BITTORRENT, QBITTORRENT, XUNLEI, ARIA2, BROWSER_GENERIC, UNKNOWN }

data class StalledFragmentRecord(
    val fragmentId: String,
    val path: String,
    val volumeId: String,
    val parentDir: String,
    val fragmentExt: String,
    val clientHint: StalledClientHint,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val lastSeenAtMs: Long
)

sealed interface StabilityDecision {
    data class IgnoreFragment(val fragment: StalledFragmentRecord) : StabilityDecision
    data class Ready(val entry: DiscoveredEntry) : StabilityDecision
    data class Defer(
        val recheckAfterMs: Long,
        val windowMs: Long,
        val firstSeenElapsedMs: Long,
        val lastSizeBytes: Long,
        val lastMtimeMs: Long
    ) : StabilityDecision
}

data class StabilityObservation(
    val observationCount: Int,
    val firstObservedElapsedMs: Long,
    val lastObservedElapsedMs: Long,
    val lastSizeBytes: Long,
    val lastMtimeMs: Long
)

class StabilityGate(
    extraFragmentSuffixes: Set<String> = emptySet(),
    private val windowConfig: StabilityWindowConfig = StabilityWindowConfig()
) {
    private val fragmentSuffixes: List<String> =
        (DEFAULT_FRAGMENT_SUFFIXES + extraFragmentSuffixes)
            .map { it.lowercase(Locale.ROOT) }
            .distinct()
            .sortedByDescending { it.length }

    companion object {
        val DEFAULT_FRAGMENT_SUFFIXES: List<String> =
            listOf(".crdownload", ".part", ".tmp", ".!bt", ".!qb", ".aria2", ".xltd")
    }

    fun fragmentSuffixOf(fileName: String): String? {
        val lower = fileName.lowercase(Locale.ROOT)
        return fragmentSuffixes.firstOrNull { lower.endsWith(it) && lower.length > it.length }
    }

    fun shouldSkipIndexing(fileName: String): Boolean = fragmentSuffixOf(fileName) != null

    fun resolveWindowMs(entry: DiscoveredEntry, extOverride: String? = null): Long {
        val template = entry.templateId.orEmpty().lowercase(Locale.ROOT)
        val name = entry.displayName.lowercase(Locale.ROOT)
        val path = entry.physicalPath.replace('\\', '/').lowercase(Locale.ROOT)
        return when {
            template == "local_ai_output" || path.contains("/ai_output/") -> windowConfig.localAiOutputMs
            template == "obsidian_vault" || name.endsWith(".md") && template.startsWith("obsidian") -> windowConfig.obsidianVaultMs
            template == "voice_recorder" || path.contains("/sound_recorder/") || path.contains("/recordings/") -> windowConfig.voiceRecorderMs
            template == "screenshot" || path.contains("/screenshots/") -> windowConfig.screenshotMs
            template == "camera" || path.contains("/dcim/camera/") -> windowConfig.cameraMs
            extOverride != null && extOverride in setOf("zip", "crdownload") -> windowConfig.genericMs
            else -> windowConfig.genericMs
        }
    }

    fun evaluate(
        entry: DiscoveredEntry,
        previous: StabilityObservation?,
        monotonicElapsedMs: Long,
        wallNowMs: Long,
        bypassStability: Boolean = false,
        isFragmentOnlyCleanupBypass: Boolean = false
    ): Pair<StabilityDecision, StabilityObservation?> {
        val fragExt = fragmentSuffixOf(entry.displayName)
        if (fragExt != null) {
            val hint = clientHintOf(fragExt)
            val lastSlash = entry.physicalPath.lastIndexOf('/')
            val parent = if (lastSlash > 0) entry.physicalPath.substring(0, lastSlash) else entry.physicalPath
            val fragment = StalledFragmentRecord(
                fragmentId = stableFragmentId(entry.physicalPath),
                path = entry.physicalPath,
                volumeId = entry.location.volumeId,
                parentDir = parent,
                fragmentExt = fragExt,
                clientHint = hint,
                sizeBytes = entry.sizeBytes,
                mtimeMs = entry.mtimeMs,
                lastSeenAtMs = wallNowMs
            )
            return StabilityDecision.IgnoreFragment(fragment) to null
        }
        if (bypassStability || isFragmentOnlyCleanupBypass) {
            return StabilityDecision.Ready(entry) to null
        }

        val windowMs = resolveWindowMs(entry)
        if (previous == null) {
            val obs = StabilityObservation(
                observationCount = 1,
                firstObservedElapsedMs = monotonicElapsedMs,
                lastObservedElapsedMs = monotonicElapsedMs,
                lastSizeBytes = entry.sizeBytes,
                lastMtimeMs = entry.mtimeMs
            )
            return StabilityDecision.Defer(windowMs, windowMs, monotonicElapsedMs, entry.sizeBytes, entry.mtimeMs) to obs
        }

        val changed = previous.lastSizeBytes != entry.sizeBytes || previous.lastMtimeMs != entry.mtimeMs
        val obs = if (changed) {
            StabilityObservation(
                observationCount = previous.observationCount + 1,
                firstObservedElapsedMs = monotonicElapsedMs,
                lastObservedElapsedMs = monotonicElapsedMs,
                lastSizeBytes = entry.sizeBytes,
                lastMtimeMs = entry.mtimeMs
            )
        } else {
            previous.copy(
                observationCount = previous.observationCount + 1,
                lastObservedElapsedMs = monotonicElapsedMs,
                lastSizeBytes = entry.sizeBytes,
                lastMtimeMs = entry.mtimeMs
            )
        }

        val elapsedSinceStableStart = monotonicElapsedMs - obs.firstObservedElapsedMs
        val isReady = !changed && obs.observationCount >= 2 && elapsedSinceStableStart >= windowMs

        return if (isReady) {
            StabilityDecision.Ready(entry) to null
        } else {
            val remaining = (windowMs - elapsedSinceStableStart).coerceAtLeast(500L)
            StabilityDecision.Defer(remaining, windowMs, obs.firstObservedElapsedMs, obs.lastSizeBytes, obs.lastMtimeMs) to obs
        }
    }

    private fun clientHintOf(suffix: String): StalledClientHint = when (suffix) {
        ".crdownload" -> StalledClientHint.CHROME
        ".!bt" -> StalledClientHint.BITTORRENT
        ".!qb" -> StalledClientHint.QBITTORRENT
        ".xltd" -> StalledClientHint.XUNLEI
        ".aria2" -> StalledClientHint.ARIA2
        ".part" -> StalledClientHint.BROWSER_GENERIC
        else -> StalledClientHint.UNKNOWN
    }

    private fun stableFragmentId(path: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(path.toByteArray(Charsets.UTF_8))
            .joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
            .take(32)
}

data class StabilityWindowConfig(
    val screenshotMs: Long = 3_000L,
    val cameraMs: Long = 5_000L,
    val genericMs: Long = 5_000L,
    val localAiOutputMs: Long = 10_000L,
    val obsidianVaultMs: Long = 10_000L,
    val voiceRecorderMs: Long = 30_000L,
    val minRecheckIntervalMs: Long = 2_000L,
    val defaultStalledAgeDays: Int = 7
)

enum class ScanMode { FULL, INCREMENTAL, FOREGROUND_CATCH_UP }

data class ScanProgress(
    val sourceId: SourceId?,
    val scannedEntries: Int,
    val newOrChangedFiles: Int,
    val fragmentsRecorded: Int,
    val deferredStability: Int,
    val relocatedFiles: Int,
    val markedMissing: Int,
    val finished: Boolean,
    val elapsedMs: Long,
    val processedEntries: Int = 0
)

interface IncrementalScanner {
    fun scan(sourceIds: List<SourceId>? = null, mode: ScanMode = ScanMode.INCREMENTAL): Flow<ScanProgress>
    suspend fun foregroundCatchUp(budgetMs: Long = 3_000L): ScanProgress
    suspend fun relocateOnDemand(fileId: FileId, budgetMs: Long = 400L): RelocateResult
    suspend fun reconcileStalledFragments(minAgeDays: Int): Int
}

/** 外部挪动自愈（按需找回），跨通道只读查找，不做任何物理写操作。 */
interface OnDemandRelocator {
    suspend fun relocateOnDemand(fileId: FileId, budgetMs: Long = 400L): RelocateResult
}

data class InboxIngestRequest(
    val originalDisplayName: String,
    val declaredMimeType: String?,
    val declaredSizeBytes: Long?,
    val sourceChannelTag: String,
    val openSourceStream: () -> InputStream
)

sealed interface InboxIngestResult {
    data class Success(
        val fileId: FileId,
        val finalPath: String,
        val sizeBytes: Long,
        val sha256: String,
        val alreadyStable: Boolean = true
    ) : InboxIngestResult

    data class Failure(val reason: String, val insufficientSpace: Boolean) : InboxIngestResult
}

interface L0InboxWriter {
    suspend fun ingestIntoInbox(request: InboxIngestRequest): InboxIngestResult
}
