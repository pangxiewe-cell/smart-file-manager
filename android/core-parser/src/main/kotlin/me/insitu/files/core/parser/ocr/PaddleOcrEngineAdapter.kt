package me.insitu.files.core.parser.ocr

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.insitu.files.core.domain.parser.OcrBlock
import me.insitu.files.core.domain.parser.OcrEngine
import me.insitu.files.core.domain.parser.OcrImageFrame
import me.insitu.files.core.domain.parser.OcrPixelFormat
import me.insitu.files.core.domain.parser.OcrResult
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * PaddleOCR 移动端 OcrEngine 适配器（M1 模型状态机 + 可插拔 JNI/ONNX 推理边界）。
 *
 * - 50MP 超大图等比缩放到长边 ≤ 4096px，避免按全分辨率解码 ARGB 导致 OOM；
 * - 长截图按 2048px + 160px 重叠切片，合并时按文本与纵坐标去重；
 * - 模型未就绪 / 原生库不可用时优雅降级 errorCode = "ocr_unavailable"；
 * - 单并发 Mutex 串行化 native 推理（峰值内存 ≤ 256MB），零联网、零落盘。
 */
class PaddleOcrEngineAdapter(
    private val nativeLoader: () -> Boolean = {
        runCatching { System.loadLibrary("insitu_ocr") }.isSuccess
    },
    private val backend: OcrInferenceBackend? = null,
    initialState: OcrModelState = OcrModelState.NOT_DOWNLOADED
) : OcrEngine {

    enum class OcrModelState { NOT_DOWNLOADED, DOWNLOADING, READY, LOAD_FAILED, UNSUPPORTED_ABI }

    interface OcrInferenceBackend {
        val version: String
        fun recognize(frame: OcrImageFrame): OcrBackendResult
    }

    data class OcrBackendResult(
        val blocks: List<OcrBlock>,
        val success: Boolean = true,
        val errorCode: String? = null
    )

    data class SliceRegion(val index: Int, val x: Int, val y: Int, val width: Int, val height: Int)

    companion object {
        const val ENGINE_ID: String = "paddleocr_mobile"
        const val ERROR_OCR_UNAVAILABLE: String = "ocr_unavailable"
        const val MAX_LONG_EDGE: Int = 4096
        const val SLICE_HEIGHT: Int = 2048
        const val SLICE_OVERLAP: Int = 160
        const val LONG_SCREENSHOT_ASPECT: Double = 3.0

        /** 计算长截图切片区域（含重叠带），单图时仅返回 1 个整图区域。 */
        fun sliceRegions(width: Int, height: Int): List<SliceRegion> {
            if (width <= 0 || height <= 0) return emptyList()
            if (height <= SLICE_HEIGHT && height.toDouble() <= width.toDouble() * LONG_SCREENSHOT_ASPECT) {
                return listOf(SliceRegion(0, 0, 0, width, height))
            }
            val step = SLICE_HEIGHT - SLICE_OVERLAP
            val regions = ArrayList<SliceRegion>()
            var y = 0
            while (y < height) {
                val h = minOf(SLICE_HEIGHT, height - y)
                regions.add(SliceRegion(regions.size, 0, y, width, h))
                if (y + h >= height) break
                y = if (y + step >= height) maxOf(0, height - SLICE_HEIGHT) else y + step
            }
            return regions
        }

        /** 重叠区去重合并：同文本且纵坐标接近的块只保留置信度更高者。 */
        fun mergeBlocks(results: List<Pair<SliceRegion, List<OcrBlock>>>): List<OcrBlock> {
            val flat = results.flatMap { (region, blocks) ->
                blocks.map { block ->
                    val shifted = if (region.y == 0) block.quadPoints else
                        block.quadPoints.mapIndexed { idx, coord -> if (idx % 2 == 1) coord + region.y else coord }
                    block.copy(quadPoints = shifted)
                }
            }
            val sorted = flat.sortedWith(compareBy({ centerY(it) }, { minX(it) }))
            val accepted = ArrayList<OcrBlock>()
            for (block in sorted) {
                val key = block.text.trim().filter { !it.isWhitespace() }
                val duplicate = accepted.indexOfFirst { existing ->
                    val existingKey = existing.text.trim().filter { !it.isWhitespace() }
                    (key.isNotEmpty() && key == existingKey && abs(centerY(existing) - centerY(block)) <= 40.0) ||
                        (key.isNotEmpty() && key == existingKey &&
                            verticalOverlap(existing.quadPoints, block.quadPoints) > 0.5 &&
                            horizontalOverlap(existing.quadPoints, block.quadPoints) > 0.5)
                }
                if (duplicate < 0) {
                    accepted.add(block)
                } else if (block.confidence > accepted[duplicate].confidence) {
                    accepted[duplicate] = block
                }
            }
            return accepted.sortedWith(compareBy({ centerY(it) }, { minX(it) }))
        }

        private fun centerY(block: OcrBlock): Double =
            if (block.quadPoints.size < 8) 0.0 else
                (block.quadPoints[1] + block.quadPoints[3] + block.quadPoints[5] + block.quadPoints[7]) / 4.0

        private fun minX(block: OcrBlock): Int =
            if (block.quadPoints.isEmpty()) 0 else block.quadPoints.filterIndexed { idx, _ -> idx % 2 == 0 }.minOrNull() ?: 0

        private fun verticalOverlap(a: List<Int>, b: List<Int>): Double {
            if (a.size < 8 || b.size < 8) return 0.0
            val aRange = (a.filterIndexed { i, _ -> i % 2 == 1 }.minOrNull() ?: 0) to
                (a.filterIndexed { i, _ -> i % 2 == 1 }.maxOrNull() ?: 0)
            val bRange = (b.filterIndexed { i, _ -> i % 2 == 1 }.minOrNull() ?: 0) to
                (b.filterIndexed { i, _ -> i % 2 == 1 }.maxOrNull() ?: 0)
            val overlap = (minOf(aRange.second, bRange.second) - maxOf(aRange.first, bRange.first)).toDouble().coerceAtLeast(0.0)
            val union = (maxOf(aRange.second, bRange.second) - minOf(aRange.first, bRange.first)).toDouble().coerceAtLeast(1.0)
            return overlap / union
        }

        private fun horizontalOverlap(a: List<Int>, b: List<Int>): Double {
            if (a.size < 8 || b.size < 8) return 0.0
            val aRange = (a.filterIndexed { i, _ -> i % 2 == 0 }.minOrNull() ?: 0) to
                (a.filterIndexed { i, _ -> i % 2 == 0 }.maxOrNull() ?: 0)
            val bRange = (b.filterIndexed { i, _ -> i % 2 == 0 }.minOrNull() ?: 0) to
                (b.filterIndexed { i, _ -> i % 2 == 0 }.maxOrNull() ?: 0)
            val overlap = (minOf(aRange.second, bRange.second) - maxOf(aRange.first, bRange.first)).toDouble().coerceAtLeast(0.0)
            val union = (maxOf(aRange.second, bRange.second) - minOf(aRange.first, bRange.first)).toDouble().coerceAtLeast(1.0)
            return overlap / union
        }
    }

    override val engineId: String = ENGINE_ID
    val engineVersion: String get() = backend?.version ?: "paddleocr-m1-inference-boundary"

    private val inferenceMutex = Mutex()
    @Volatile private var currentState: OcrModelState = initialState

    fun modelState(): OcrModelState = currentState
    fun setModelState(state: OcrModelState) { currentState = state }

    override suspend fun isAvailable(): Boolean =
        currentState == OcrModelState.READY && backend != null && nativeLoader()

    override suspend fun recognize(frame: OcrImageFrame): OcrResult {
        val startMs = System.currentTimeMillis()
        if (!isAvailable()) {
            return OcrResult(
                blocks = emptyList(),
                fullText = "",
                durationMs = System.currentTimeMillis() - startMs,
                engineVersion = engineVersion,
                success = false,
                errorCode = ERROR_OCR_UNAVAILABLE
            )
        }
        val activeBackend = backend ?: return unavailable(startMs)
        return inferenceMutex.withLock {
            try {
                val prepared = prepareFrame(frame)
                val regions = sliceRegions(prepared.width, prepared.height)
                val results = regions.map { region ->
                    val tile = cropRgba(prepared, region)
                    val backendResult = activeBackend.recognize(tile)
                    if (!backendResult.success) {
                        return@withLock OcrResult(
                            blocks = emptyList(),
                            fullText = "",
                            durationMs = System.currentTimeMillis() - startMs,
                            engineVersion = engineVersion,
                            success = false,
                            errorCode = backendResult.errorCode ?: "ocr_inference_failed"
                        )
                    }
                    region to backendResult.blocks
                }
                val merged = mergeBlocks(results)
                OcrResult(
                    blocks = merged,
                    fullText = merged.joinToString("\n") { it.text },
                    durationMs = System.currentTimeMillis() - startMs,
                    engineVersion = engineVersion,
                    success = true,
                    errorCode = null
                )
            } catch (e: Exception) {
                OcrResult(
                    blocks = emptyList(),
                    fullText = "",
                    durationMs = System.currentTimeMillis() - startMs,
                    engineVersion = engineVersion,
                    success = false,
                    errorCode = "ocr_inference_failed"
                )
            }
        }
    }

    private fun unavailable(startMs: Long): OcrResult = OcrResult(
        blocks = emptyList(), fullText = "", durationMs = System.currentTimeMillis() - startMs,
        engineVersion = engineVersion, success = false, errorCode = ERROR_OCR_UNAVAILABLE
    )

    /** 等比缩放到长边 ≤ 4096px 并统一归一化到 RGBA_8888。 */
    fun prepareFrame(frame: OcrImageFrame): OcrImageFrame {
        val rgba = normalizeToRgba(frame)
        val longEdge = maxOf(rgba.width, rgba.height)
        if (longEdge <= MAX_LONG_EDGE) return rgba
        val scale = MAX_LONG_EDGE.toDouble() / longEdge.toDouble()
        val newW = max(1, (rgba.width * scale).toInt())
        val newH = max(1, (rgba.height * scale).toInt())
        return resizeRgba(rgba, newW, newH)
    }

    private fun expectedBytes(frame: OcrImageFrame): Long =
        frame.rowStrideBytes.toLong() * frame.height.toLong() *
            if (frame.pixelFormat == OcrPixelFormat.NV21) 3L / 2L else 1L

    private fun normalizeToRgba(frame: OcrImageFrame): OcrImageFrame {
        require(frame.width > 0 && frame.height > 0 && frame.rowStrideBytes >= frame.width)
        require(frame.data.size.toLong() >= expectedBytes(frame))
        if (frame.pixelFormat == OcrPixelFormat.RGBA_8888 && frame.rowStrideBytes == frame.width * 4) return frame

        val stride = frame.width * 4
        val out = ByteArray(stride * frame.height)
        val data = frame.data
        val srcStride = frame.rowStrideBytes
        for (y in 0 until frame.height) {
            for (x in 0 until frame.width) {
                val di = y * stride + x * 4
                when (frame.pixelFormat) {
                    OcrPixelFormat.RGBA_8888 -> {
                        val si = y * srcStride + x * 4
                        out[di] = data[si]; out[di + 1] = data[si + 1]; out[di + 2] = data[si + 2]; out[di + 3] = data[si + 3]
                    }
                    OcrPixelFormat.RGB_888 -> {
                        val si = y * srcStride + x * 3
                        out[di] = data[si]; out[di + 1] = data[si + 1]; out[di + 2] = data[si + 2]; out[di + 3] = -1
                    }
                    OcrPixelFormat.GRAY_8 -> {
                        val v = data[y * srcStride + x]
                        out[di] = v; out[di + 1] = v; out[di + 2] = v; out[di + 3] = -1
                    }
                    OcrPixelFormat.NV21 -> {
                        val yVal = data[y * srcStride + x].toInt() and 0xFF
                        val uvBase = srcStride * frame.height + (y / 2) * srcStride + (x and 1.inv())
                        val v = (data[uvBase].toInt() and 0xFF) - 128
                        val u = (data[uvBase + 1].toInt() and 0xFF) - 128
                        out[di] = (yVal + 1.402 * v).toInt().clampByte()
                        out[di + 1] = (yVal - 0.344136 * u - 0.714136 * v).toInt().clampByte()
                        out[di + 2] = (yVal + 1.772 * u).toInt().clampByte()
                        out[di + 3] = -1
                    }
                }
            }
        }
        return OcrImageFrame(frame.width, frame.height, OcrPixelFormat.RGBA_8888, stride, out)
    }

    private fun resizeRgba(src: OcrImageFrame, newW: Int, newH: Int): OcrImageFrame {
        val stride = newW * 4
        val out = ByteArray(stride * newH)
        for (y in 0 until newH) {
            val sy = min(src.height - 1, (y * src.height) / newH)
            for (x in 0 until newW) {
                val sx = min(src.width - 1, (x * src.width) / newW)
                val si = sy * src.rowStrideBytes + sx * 4
                val di = y * stride + x * 4
                out[di] = src.data[si]
                out[di + 1] = src.data[si + 1]
                out[di + 2] = src.data[si + 2]
                out[di + 3] = src.data[si + 3]
            }
        }
        return OcrImageFrame(newW, newH, OcrPixelFormat.RGBA_8888, stride, out)
    }

    private fun cropRgba(src: OcrImageFrame, region: SliceRegion): OcrImageFrame {
        if (region.x == 0 && region.y == 0 && region.width == src.width && region.height == src.height) return src
        val stride = region.width * 4
        val out = ByteArray(stride * region.height)
        for (row in 0 until region.height) {
            val srcStart = (region.y + row) * src.rowStrideBytes + region.x * 4
            val dstStart = row * stride
            System.arraycopy(src.data, srcStart, out, dstStart, stride)
        }
        return OcrImageFrame(region.width, region.height, OcrPixelFormat.RGBA_8888, stride, out)
    }

    private fun Int.clampByte(): Byte = coerceIn(0, 255).toByte()
}
