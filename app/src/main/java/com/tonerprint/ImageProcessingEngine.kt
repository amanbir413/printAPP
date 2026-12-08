package com.tonerprint

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt

/** Pure pixel transformation shared by document previews and the future PDF export pipeline. */
data class PixelFrame(val width: Int, val height: Int, val pixels: IntArray)

object ImageProcessingEngine {
    fun process(source: PixelFrame, parameters: ProcessingParameters, regions: List<NormalizedRect> = emptyList()): PixelFrame {
        require(source.width > 0 && source.height > 0 && source.pixels.size == source.width * source.height)
        val output = source.pixels.copyOf()
        val bounds = regions.map(NormalizedRect::constrained).ifEmpty { listOf(NormalizedRect(0f, 0f, 1f, 1f)) }
        for (y in 0 until source.height) for (x in 0 until source.width) {
            if (bounds.none { contains(it, x, y, source.width, source.height) }) continue
            val index = y * source.width + x
            output[index] = transformPixel(source.pixels[index], parameters)
        }
        return PixelFrame(source.width, source.height, output)
    }

    suspend fun processBitmap(
        source: Bitmap,
        parameters: ProcessingParameters = ProcessingParameters(),
        regions: List<NormalizedRect> = emptyList(),
        maxDimension: Int = 1600,
    ): Bitmap = withContext(Dispatchers.Default) {
        val sample = minOf(1f, maxDimension.toFloat() / maxOf(source.width, source.height))
        val width = (source.width * sample).roundToInt().coerceAtLeast(1)
        val height = (source.height * sample).roundToInt().coerceAtLeast(1)
        val working = if (width == source.width && height == source.height) source else Bitmap.createScaledBitmap(source, width, height, true)
        val pixels = IntArray(width * height)
        working.getPixels(pixels, 0, width, 0, 0, width, height)
        val result = processCancellable(PixelFrame(width, height, pixels), parameters, regions)
        Bitmap.createBitmap(result.pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    suspend fun processObjectRegions(source: Bitmap, image: ImageObject, parameters: ProcessingParameters, regions: List<NormalizedRect>, pageWidthMm: Float = A4_WIDTH_MM, pageHeightMm: Float = A4_HEIGHT_MM): Bitmap = withContext(Dispatchers.Default) {
        val pixels = IntArray(source.width * source.height)
        source.getPixels(pixels, 0, source.width, 0, 0, source.width, source.height)
        val context = currentCoroutineContext()
        val frame = processObjectRegionFrame(PixelFrame(source.width, source.height, pixels), image, parameters, regions, pageWidthMm, pageHeightMm) { row ->
            if (row and 15 == 0) context.ensureActive()
        }
        Bitmap.createBitmap(frame.pixels, frame.width, frame.height, Bitmap.Config.ARGB_8888)
    }

    fun processObjectRegionFrame(source: PixelFrame, image: ImageObject, parameters: ProcessingParameters, regions: List<NormalizedRect>, pageWidthMm: Float = A4_WIDTH_MM, pageHeightMm: Float = A4_HEIGHT_MM, onRow: (Int) -> Unit = {}): PixelFrame {
        require(source.width > 0 && source.height > 0 && source.pixels.size == source.width * source.height)
        if (regions.isEmpty()) return PixelFrame(source.width, source.height, source.pixels.copyOf())
        val bounds = regions.map(NormalizedRect::constrained)
        val crop = image.crop.pixelBounds(image.sourceWidth, image.sourceHeight)
        val angle = Math.toRadians(image.rotationDegrees.toDouble())
        val cosAngle = cos(angle).toFloat()
        val sinAngle = sin(angle).toFloat()
        val centerX = image.xMm + image.widthMm / 2f
        val centerY = image.yMm + image.heightMm / 2f
        val output = source.pixels.copyOf()
        for (y in 0 until source.height) {
            onRow(y)
            for (x in 0 until source.width) {
                val sourceX = (x + .5f) / source.width * image.sourceWidth
                val sourceY = (y + .5f) / source.height * image.sourceHeight
                val cropU = (sourceX - crop.left) / crop.width
                val cropV = (sourceY - crop.top) / crop.height
                if (cropU !in 0f..1f || cropV !in 0f..1f) continue
                val localX = (cropU - .5f) * image.widthMm
                val localY = (cropV - .5f) * image.heightMm
                val pageX = centerX + localX * cosAngle - localY * sinAngle
                val pageY = centerY + localX * sinAngle + localY * cosAngle
                if (bounds.any { pageX >= it.left * pageWidthMm && pageX < it.right * pageWidthMm && pageY >= it.top * pageHeightMm && pageY < it.bottom * pageHeightMm }) {
                    val index = y * source.width + x
                    output[index] = transformPixel(source.pixels[index], parameters)
                }
            }
        }
        return PixelFrame(source.width, source.height, output)
    }

    fun grayscaleArgb(argb: Int): Int {
        val alpha = argb ushr 24 and 255
        val gray = luminance(argb)
        return (alpha shl 24) or (gray shl 16) or (gray shl 8) or gray
    }

    fun transformPixel(argb: Int, parameters: ProcessingParameters): Int {
        val alpha = argb ushr 24 and 255
        var gray = luminance(argb)
        if (parameters.invert) gray = 255 - gray
        val fade = parameters.fadePercent.coerceIn(0, 100) / 100f
        gray = (gray + (255 - gray) * fade).roundToInt().coerceIn(0, 255)
        return (alpha shl 24) or (gray shl 16) or (gray shl 8) or gray
    }

    private suspend fun processCancellable(source: PixelFrame, parameters: ProcessingParameters, regions: List<NormalizedRect>): PixelFrame {
        val output = source.pixels.copyOf()
        val bounds = regions.map(NormalizedRect::constrained).ifEmpty { listOf(NormalizedRect(0f, 0f, 1f, 1f)) }
        for (y in 0 until source.height) {
            if (y and 15 == 0) currentCoroutineContext().ensureActive()
            for (x in 0 until source.width) {
                if (bounds.none { contains(it, x, y, source.width, source.height) }) continue
                val index = y * source.width + x
                output[index] = transformPixel(source.pixels[index], parameters)
            }
        }
        return PixelFrame(source.width, source.height, output)
    }

    private fun luminance(argb: Int): Int {
        val red = argb ushr 16 and 255
        val green = argb ushr 8 and 255
        val blue = argb and 255
        return (0.2126 * red + 0.7152 * green + 0.0722 * blue).roundToInt().coerceIn(0, 255)
    }

    private fun contains(rect: NormalizedRect, x: Int, y: Int, width: Int, height: Int) =
        x >= (rect.left * width).toInt() && x < (rect.right * width).roundToInt().coerceAtMost(width) &&
            y >= (rect.top * height).toInt() && y < (rect.bottom * height).roundToInt().coerceAtMost(height)
}
