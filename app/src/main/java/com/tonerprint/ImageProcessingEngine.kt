package com.tonerprint

import android.graphics.Bitmap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlin.math.roundToInt

/** Immutable pixel input/output. The source array is never modified. */
data class PixelFrame(val width: Int, val height: Int, val pixels: IntArray) {
    init { require(width > 0 && height > 0 && pixels.size == width * height) }
    fun copyPixels() = pixels.copyOf()
}

/** Pure Kotlin processing, shared by preview and final in-session rendering. */
object ImageProcessingEngine {
    suspend fun processPageBitmap(source: Bitmap, page: PageModel, maxDimension: Int = 1600): Bitmap = withContext(Dispatchers.Default) {
        val sample = minOf(1f, maxDimension.toFloat() / maxOf(source.width, source.height))
        val width = (source.width * sample).roundToInt().coerceAtLeast(1)
        val height = (source.height * sample).roundToInt().coerceAtLeast(1)
        val working = if (width == source.width && height == source.height) source else Bitmap.createScaledBitmap(source, width, height, true)
        val sourcePixels = IntArray(width * height)
        working.getPixels(sourcePixels, 0, width, 0, 0, width, height)
        var frame = PixelFrame(width, height, sourcePixels)
        val protected = (page.detectedTextRegions.filterNot { it.id in page.excludedDetectedTextIds }.map { it.bounds } + page.protectedTextRegions)
        page.pageProcessing?.let { params ->
            frame = processCancellable(frame, params, emptyList(), if (params.imageOnly) protected else emptyList())
        }
        page.regionProcessing.entries.groupBy({ it.value }, { it.key }).forEach { (params, ids) ->
            val regions = page.regions.filter { it.id in ids }.map { it.normalized() }
            if (regions.isNotEmpty()) frame = processCancellable(frame, params, regions, if (params.imageOnly) protected else emptyList())
        }
        Bitmap.createBitmap(frame.pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    fun process(
        source: PixelFrame,
        parameters: ProcessingParameters,
        regions: List<NormalizedRect> = emptyList(),
        protected: List<NormalizedRect> = emptyList(),
    ): PixelFrame {
        val input = source.pixels
        val output = input.copyOf()
        val bounds = regions.map(NormalizedRect::constrained).ifEmpty { listOf(NormalizedRect(0f, 0f, 1f, 1f)) }
        val protect = protected.map(NormalizedRect::constrained)
        val sharpBase = if (parameters.sharpnessPercent > 0) IntArray(input.size) { applyTone(input[it], parameters) } else input
        for (y in 0 until source.height) for (x in 0 until source.width) {
            if (bounds.none { contains(it, x, y, source.width, source.height) }) continue
            val index = y * source.width + x
            if (protect.any { contains(it, x, y, source.width, source.height) }) continue
            var color = applyTone(input[index], parameters)
            if (parameters.sharpnessPercent > 0) {
                val blur = boxBlurAt(sharpBase, source.width, source.height, x, y)
                val amount = parameters.sharpnessPercent.coerceIn(0, 100) / 100f
                color = unsharp(color, blur, amount)
            }
            output[index] = color
        }
        return PixelFrame(source.width, source.height, output)
    }

    suspend fun processBitmap(
        source: Bitmap,
        parameters: ProcessingParameters,
        regions: List<NormalizedRect> = emptyList(),
        protected: List<NormalizedRect> = emptyList(),
        maxDimension: Int = 1600,
    ): Bitmap = withContext(Dispatchers.Default) {
        val sample = minOf(1f, maxDimension.toFloat() / maxOf(source.width, source.height))
        val width = (source.width * sample).roundToInt().coerceAtLeast(1)
        val height = (source.height * sample).roundToInt().coerceAtLeast(1)
        val working = if (width == source.width && height == source.height) source else Bitmap.createScaledBitmap(source, width, height, true)
        val pixels = IntArray(width * height)
        working.getPixels(pixels, 0, width, 0, 0, width, height)
        val output = processCancellable(PixelFrame(width, height, pixels), parameters, regions, protected)
        Bitmap.createBitmap(output.pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private suspend fun processCancellable(source: PixelFrame, parameters: ProcessingParameters, regions: List<NormalizedRect>, protected: List<NormalizedRect>): PixelFrame {
        val input = source.pixels
        val output = input.copyOf()
        val bounds = regions.map(NormalizedRect::constrained).ifEmpty { listOf(NormalizedRect(0f, 0f, 1f, 1f)) }
        val protect = protected.map(NormalizedRect::constrained)
        val tone = if (parameters.sharpnessPercent > 0) IntArray(input.size) { applyTone(input[it], parameters) } else input
        for (y in 0 until source.height) {
            if (y and 15 == 0) currentCoroutineContext().ensureActive()
            for (x in 0 until source.width) {
                if (bounds.none { contains(it, x, y, source.width, source.height) }) continue
                val index = y * source.width + x
                if (protect.any { contains(it, x, y, source.width, source.height) }) continue
                var color = tone[index]
                if (parameters.sharpnessPercent > 0) color = unsharp(color, boxBlurAt(tone, source.width, source.height, x, y), parameters.sharpnessPercent.coerceIn(0, 100) / 100f)
                output[index] = color
            }
        }
        return PixelFrame(source.width, source.height, output)
    }

    private fun contains(rect: NormalizedRect, x: Int, y: Int, width: Int, height: Int) =
        x >= (rect.left * width).toInt() && x < (rect.right * width).roundToInt().coerceAtMost(width) &&
            y >= (rect.top * height).toInt() && y < (rect.bottom * height).roundToInt().coerceAtMost(height)

    private fun applyTone(argb: Int, p: ProcessingParameters): Int {
        val alpha = argb ushr 24 and 255
        val darkness = p.darknessPercent.coerceIn(0, 100) / 100f
        val contrast = p.contrastPercent.coerceIn(0, 200) / 100f
        fun channel(value: Int): Int {
            var result = 255f - (255f - value) * darkness
            result = (result + p.brightness.coerceIn(-100, 100) * 2.55f).coerceIn(0f, 255f)
            result = ((result - 127.5f) * contrast + 127.5f).coerceIn(0f, 255f)
            return result.roundToInt()
        }
        var r = channel(argb ushr 16 and 255)
        var g = channel(argb ushr 8 and 255)
        var b = channel(argb and 255)
        if (p.grayscale) {
            val gray = (r * 299 + g * 587 + b * 114) / 1000
            r = gray; g = gray; b = gray
        }
        if (p.invert) { r = 255 - r; g = 255 - g; b = 255 - b }
        return (alpha shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun boxBlurAt(pixels: IntArray, width: Int, height: Int, x: Int, y: Int): Int {
        var a = 0; var r = 0; var g = 0; var b = 0; var n = 0
        for (dy in -1..1) for (dx in -1..1) {
            val sx = (x + dx).coerceIn(0, width - 1); val sy = (y + dy).coerceIn(0, height - 1)
            val c = pixels[sy * width + sx]
            a += c ushr 24 and 255; r += c ushr 16 and 255; g += c ushr 8 and 255; b += c and 255; n++
        }
        return ((a / n) shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
    }

    private fun unsharp(color: Int, blur: Int, amount: Float): Int {
        fun channel(shift: Int) = (((color ushr shift and 255) + ((color ushr shift and 255) - (blur ushr shift and 255)) * amount).roundToInt()).coerceIn(0, 255)
        return (color and -0x1000000) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}
