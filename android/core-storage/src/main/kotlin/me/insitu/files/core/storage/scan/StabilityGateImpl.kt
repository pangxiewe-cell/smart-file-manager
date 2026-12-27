package me.insitu.files.core.storage.scan

import java.util.concurrent.ConcurrentHashMap
import me.insitu.files.core.domain.model.DiscoveredEntry
import me.insitu.files.core.domain.storage.StabilityDecision
import me.insitu.files.core.domain.storage.StabilityGate
import me.insitu.files.core.domain.storage.StabilityObservation
import me.insitu.files.core.domain.storage.StabilityWindowConfig

/**
 * 基于单调时钟（默认 `System.nanoTime()`，不受用户修改系统时间影响）的稳定防抖门面。
 * 内部委托给 `:core-domain` 的 `StabilityGate` 纯函数求值，并在本层维护按路径隔离的观测游标。
 */
class StabilityGateImpl(
    extraFragmentSuffixes: Set<String> = emptySet(),
    windowConfig: StabilityWindowConfig = StabilityWindowConfig(),
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val delegate: StabilityGate = StabilityGate(extraFragmentSuffixes, windowConfig)
) {
    private val observations = ConcurrentHashMap<String, StabilityObservation>()

    /** 无状态判断是否为下载中残片后缀（`.crdownload/.part/.tmp/.!bt/.!qb/.aria2/.xltd` 等）。 */
    fun shouldSkipIndexing(fileName: String): Boolean = delegate.shouldSkipIndexing(fileName)

    fun fragmentSuffixOf(fileName: String): String? = delegate.fragmentSuffixOf(fileName)

    fun resolveWindowMs(entry: DiscoveredEntry): Long = delegate.resolveWindowMs(entry)

    /** 观测游标当前快照（供持久化镜像或单测断言）。 */
    fun observationOf(path: String): StabilityObservation? = observations[keyOf(path)]

    fun reset(path: String) {
        observations.remove(keyOf(path))
    }

    fun clear() {
        observations.clear()
    }

    /**
     * 使用注入的单调时钟与墙上时钟推进一次观测，返回 `:core-domain` 标准 `StabilityDecision`。
     * - 残片：返回 `IgnoreFragment`，且不保留观测游标；
     * - `Ready`：返回并清除游标（允许下次状态变化重新观测）；
     * - `Defer`：缓存新游标，下次扫描继续比对 size/mtime。
     */
    fun evaluate(
        entry: DiscoveredEntry,
        bypassStability: Boolean = false,
        monotonicElapsedMs: Long = monotonicMs(),
        wallNowMs: Long = wallClockMs()
    ): StabilityDecision {
        val key = keyOf(entry.physicalPath)
        val previous = observations[key]
        val (decision, nextObservation) = delegate.evaluate(
            entry = entry,
            previous = previous,
            monotonicElapsedMs = monotonicElapsedMs,
            wallNowMs = wallNowMs,
            bypassStability = bypassStability
        )
        if (nextObservation == null) {
            observations.remove(key)
        } else {
            observations[key] = nextObservation
        }
        return decision
    }

    fun pruneMissing(activePaths: Set<String>) {
        val normalizedKeys = activePaths.map { keyOf(it) }.toSet()
        val iterator = observations.keys.iterator()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if (key !in normalizedKeys) observations.remove(key)
        }
    }

    private fun keyOf(path: String): String = path.replace('\\', '/')
}
