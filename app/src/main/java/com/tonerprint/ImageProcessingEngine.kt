package com.tonerprint

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Pure pixel transformation shared by document previews and the PDF export pipeline. */
data class PixelFrame(val width: Int, val height: Int, val pixels: IntArray)

object ImageProcessingEngine {
    fun process(source: PixelFrame, parameters: ProcessingParameters, regions: List<NormalizedRect> = emptyList()): PixelFrame {
        require(source.width > 0 && source.height > 0 && source.pixels.size == source.width * source.height)
        val output = source.pixels.copyOf()
        val bounds = regions.map(NormalizedRect::constrained).ifEmpty { listOf(NormalizedRect(0f, 0f, 1f, 1f)) }
        val paperBg = if (parameters.scanEnhance) computePaperBackgroundGrid(source.pixels, source.width, source.height) else null
        for (y in 0 until source.height) for (x in 0 until source.width) {
            if (bounds.none { contains(it, x, y, source.width, source.height) }) continue
            val index = y * source.width + x
            val bg = paperBg?.sample(x, y) ?: 255f
            output[index] = transformPixel(source.pixels[index], parameters, bg)
        }
        return PixelFrame(source.width, source.height, output)
    }

    suspend fun processBitmap(
        source: Bitmap,
        parameters: ProcessingParameters = ProcessingParameters(),
        regions: List<NormalizedRect> = emptyList(),
        maxDimension: Int = 1600,
    ): Bitmap = withContext(Dispatchers.Default) {
        val sample = minOf(1f, maxDimension.toFloat() / maxOf(source.width, source.height).coerceAtLeast(1))
        val width = (source.width * sample).roundToInt().coerceAtLeast(1)
        val height = (source.height * sample).roundToInt().coerceAtLeast(1)
        val scaled = if (width == source.width && height == source.height) null else Bitmap.createScaledBitmap(source, width, height, true)
        val working = scaled ?: source
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val bounds = regions.map(NormalizedRect::constrained).ifEmpty { listOf(NormalizedRect(0f, 0f, 1f, 1f)) }
        val paperBg = if (parameters.scanEnhance) {
            val all = IntArray(width * height)
            working.getPixels(all, 0, width, 0, 0, width, height)
            computePaperBackgroundGrid(all, width, height)
        } else null
        val row = IntArray(width)
        try {
            for (y in 0 until height) {
                if (y and 15 == 0) currentCoroutineContext().ensureActive()
                working.getPixels(row, 0, width, 0, y, width, 1)
                for (x in 0 until width) {
                    if (bounds.any { contains(it, x, y, width, height) }) {
                        val bg = paperBg?.sample(x, y) ?: 255f
                        row[x] = transformPixel(row[x], parameters, bg)
                    }
                }
                output.setPixels(row, 0, width, 0, y, width, 1)
            }
        } catch (error: Throwable) {
            if (!output.isRecycled) output.recycle()
            throw error
        } finally {
            if (scaled != null && !scaled.isRecycled) scaled.recycle()
        }
        output
    }

    /** Transforms an owned mutable bitmap in-place row-by-row without allocating a second bitmap. */
    fun processBitmapInPlace(
        bitmap: Bitmap,
        parameters: ProcessingParameters = ProcessingParameters(),
        regions: List<NormalizedRect> = emptyList(),
        cancelled: () -> Boolean = { false },
    ): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        val mutable = if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, true)
        }
        val paperBg = if (parameters.scanEnhance) {
            val all = IntArray(width * height)
            mutable.getPixels(all, 0, width, 0, 0, width, height)
            computePaperBackgroundGrid(all, width, height)
        } else null
        val bounds = regions.map(NormalizedRect::constrained).ifEmpty { listOf(NormalizedRect(0f, 0f, 1f, 1f)) }
        val row = IntArray(width)
        for (y in 0 until height) {
            if (y and 31 == 0 && cancelled()) {
                if (mutable !== bitmap && !mutable.isRecycled) mutable.recycle()
                throw InterruptedException("Printing cancelled")
            }
            mutable.getPixels(row, 0, width, 0, y, width, 1)
            for (x in 0 until width) {
                if (bounds.any { contains(it, x, y, width, height) }) {
                    val bg = paperBg?.sample(x, y) ?: 255f
                    row[x] = transformPixel(row[x], parameters, bg)
                }
            }
            mutable.setPixels(row, 0, width, 0, y, width, 1)
        }
        return mutable
    }

    /**
     * Pixelates an axis-aligned pixel region on [bitmap] using a global block grid aligned to [offsetX]/[offsetY]
     * so tiled/strip rendering produces seamless mosaic blocks across boundaries.
     */
    fun pixelateBitmapRect(
        bitmap: Bitmap,
        leftPx: Int,
        topPx: Int,
        rightPx: Int,
        bottomPx: Int,
        blockSizePx: Int,
        offsetX: Int = 0,
        offsetY: Int = 0,
    ) {
        val l = leftPx.coerceIn(0, bitmap.width)
        val t = topPx.coerceIn(0, bitmap.height)
        val r = rightPx.coerceIn(l, bitmap.width)
        val b = bottomPx.coerceIn(t, bitmap.height)
        val block = blockSizePx.coerceAtLeast(4)
        if (r <= l || b <= t) return

        val w = r - l
        val h = b - t
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, l, t, w, h)

        val startGridY = kotlin.math.floor((t + offsetY).toDouble() / block).toInt() * block - offsetY
        val startGridX = kotlin.math.floor((l + offsetX).toDouble() / block).toInt() * block - offsetX

        var gy = startGridY
        while (gy < b) {
            val y0 = maxOf(t, gy) - t
            val y1 = minOf(b, gy + block) - t
            if (y1 > y0) {
                var gx = startGridX
                while (gx < r) {
                    val x0 = maxOf(l, gx) - l
                    val x1 = minOf(r, gx + block) - l
                    if (x1 > x0) {
                        var sum = 0L
                        var count = 0
                        for (yy in y0 until y1) {
                            val rowOff = yy * w
                            for (xx in x0 until x1) {
                                sum += luminance(pixels[rowOff + xx])
                                count++
                            }
                        }
                        val avg = (sum / count.coerceAtLeast(1)).toInt().coerceIn(0, 255)
                        val fill = (255 shl 24) or (avg shl 16) or (avg shl 8) or avg
                        for (yy in y0 until y1) {
                            val rowOff = yy * w
                            for (xx in x0 until x1) {
                                pixels[rowOff + xx] = fill
                            }
                        }
                    }
                    gx += block
                }
            }
            gy += block
        }
        bitmap.setPixels(pixels, 0, w, l, t, w, h)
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
        val paperBg = if (parameters.scanEnhance) computePaperBackgroundGrid(source.pixels, source.width, source.height) else null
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
                    val bg = paperBg?.sample(x, y) ?: 255f
                    output[index] = transformPixel(source.pixels[index], parameters, bg)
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

    fun transformPixel(argb: Int, parameters: ProcessingParameters, localPaperBg: Float = 255f): Int {
        val alpha = argb ushr 24 and 255
        var gray = luminance(argb)
        if (parameters.scanEnhance) {
            gray = enhanceScannedNoteLuminance(gray, localPaperBg)
        }
        if (parameters.invert) gray = 255 - gray
        val fade = parameters.fadePercent.coerceIn(0, 100) / 100f
        gray = (gray + (255 - gray) * fade).roundToInt().coerceIn(0, 255)
        return (alpha shl 24) or (gray shl 16) or (gray shl 8) or gray
    }

    private fun enhanceScannedNoteLuminance(gray: Int, localBg: Float): Int {
        val bg = localBg.coerceAtLeast(48f)
        val ratio = (gray / bg).coerceIn(0f, 1.3f)
        if (ratio >= 0.84f) return 255
        val t = (ratio / 0.84f).coerceIn(0f, 1f)
        return (t * t * t * 255f).roundToInt().coerceIn(0, 255)
    }

    internal class PaperBackgroundGrid(
        private val cols: Int,
        private val rows: Int,
        private val cellSize: Int,
        private val imgWidth: Int,
        private val imgHeight: Int,
        private val values: FloatArray,
    ) {
        fun sample(x: Int, y: Int): Float = sampleNormalized(
            (x + 0.5f) / imgWidth.coerceAtLeast(1),
            (y + 0.5f) / imgHeight.coerceAtLeast(1),
        )

        fun sampleNormalized(u: Float, v: Float): Float {
            val sx = u.coerceIn(0f, 1f) * imgWidth
            val sy = v.coerceIn(0f, 1f) * imgHeight
            val fx = (sx / cellSize - 0.5f).coerceIn(0f, (cols - 1).toFloat())
            val fy = (sy / cellSize - 0.5f).coerceIn(0f, (rows - 1).toFloat())
            val x0 = fx.toInt().coerceIn(0, cols - 1)
            val y0 = fy.toInt().coerceIn(0, rows - 1)
            val x1 = (x0 + 1).coerceAtMost(cols - 1)
            val y1 = (y0 + 1).coerceAtMost(rows - 1)
            val tx = fx - x0
            val ty = fy - y0
            val v00 = values[y0 * cols + x0]
            val v10 = values[y0 * cols + x1]
            val v01 = values[y1 * cols + x0]
            val v11 = values[y1 * cols + x1]
            val top = v00 + (v10 - v00) * tx
            val bottom = v01 + (v11 - v01) * tx
            return top + (bottom - top) * ty
        }
    }

    internal fun estimatePaperBackgroundGrid(bitmap: Bitmap): PaperBackgroundGrid {
        val all = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(all, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return computePaperBackgroundGrid(all, bitmap.width, bitmap.height)
    }

    private fun computePaperBackgroundGrid(pixels: IntArray, width: Int, height: Int): PaperBackgroundGrid {
        val cellSize = (minOf(width, height) / 24).coerceIn(4, 32)
        val cols = ((width + cellSize - 1) / cellSize).coerceAtLeast(1)
        val rows = ((height + cellSize - 1) / cellSize).coerceAtLeast(1)
        var grid = FloatArray(cols * rows)
        val hist = IntArray(32)
        for (gy in 0 until rows) {
            val y0 = gy * cellSize
            val y1 = minOf(height, y0 + cellSize)
            for (gx in 0 until cols) {
                val x0 = gx * cellSize
                val x1 = minOf(width, x0 + cellSize)
                hist.fill(0)
                var count = 0
                for (y in y0 until y1) {
                    val rowStart = y * width
                    for (x in x0 until x1) {
                        val lum = luminance(pixels[rowStart + x])
                        hist[lum ushr 3]++
                        count++
                    }
                }
                val target = (count * 0.88f).roundToInt().coerceIn(1, count.coerceAtLeast(1))
                var acc = 0
                var chosen = 255
                for (bin in 0 until 32) {
                    acc += hist[bin]
                    if (acc >= target) {
                        chosen = (bin shl 3) + 4
                        break
                    }
                }
                grid[gy * cols + gx] = chosen.toFloat().coerceAtLeast(48f)
            }
        }
        repeat(2) {
            val smoothed = FloatArray(cols * rows)
            for (gy in 0 until rows) {
                for (gx in 0 until cols) {
                    var sum = 0f
                    var wSum = 0f
                    for (dy in -1..1) {
                        val ny = (gy + dy).coerceIn(0, rows - 1)
                        for (dx in -1..1) {
                            val nx = (gx + dx).coerceIn(0, cols - 1)
                            val weight = if (dx == 0 && dy == 0) 4f else if (dx == 0 || dy == 0) 2f else 1f
                            sum += grid[ny * cols + nx] * weight
                            wSum += weight
                        }
                    }
                    smoothed[gy * cols + gx] = sum / wSum
                }
            }
            grid = smoothed
        }
        return PaperBackgroundGrid(cols, rows, cellSize, width, height, grid)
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
