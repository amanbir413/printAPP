package com.tonerprint

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Makes a small A4 raster of the complete visible composition for the adjustment preview/page filter. */
internal object ProcessingPreviewRenderer {
    private data class BackgroundKey(
        val source: Bitmap?,
        val pageProcessing: ProcessingParameters?,
        val regions: List<ProcessingRegion>,
        val regionProcessing: Map<String, ProcessingParameters>,
        val maxWidth: Int,
    )

    private val backgroundCache = object : LruCache<BackgroundKey, Bitmap>(24 * 1024) {
        override fun sizeOf(key: BackgroundKey, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    /** Rasterizes only the fixed A4 background and its processing; editable objects remain live UI layers. */
    suspend fun renderBackground(base: Bitmap?, page: PageModel, maxWidth: Int = 1200): Bitmap {
        val key = BackgroundKey(base, page.pageProcessing, page.regions, page.regionProcessing, maxWidth)
        backgroundCache.get(key)?.let { return it }
        return withContext(Dispatchers.Default) {
            val width = maxWidth.coerceAtLeast(210)
            val height = (width * page.heightMm / page.widthMm).toInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.WHITE)
            base?.let { source ->
                val gray = ImageProcessingEngine.processBitmap(source, maxDimension = maxOf(source.width, source.height))
                val scale = minOf(width.toFloat() / gray.width, height.toFloat() / gray.height)
                val fittedWidth = gray.width * scale
                val fittedHeight = gray.height * scale
                val dst = RectF((width - fittedWidth) / 2f, (height - fittedHeight) / 2f, (width + fittedWidth) / 2f, (height + fittedHeight) / 2f)
                canvas.drawBitmap(gray, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
            }
            var result = bitmap
            page.pageProcessing?.let { result = ImageProcessingEngine.processBitmap(result, it, maxDimension = width) }
            page.regionProcessing.entries.groupBy({ it.value }, { it.key }).forEach { (parameters, ids) ->
                val regions = page.regions.filter { it.id in ids }.map { it.normalized(page.widthMm, page.heightMm) }
                if (regions.isNotEmpty()) result = ImageProcessingEngine.processBitmap(result, parameters, regions, maxDimension = width)
            }
            backgroundCache.put(key, result)
            result
        }
    }

    suspend fun render(base: Bitmap?, page: PageModel, maxWidth: Int = 840, includeObjectProcessing: Boolean = true): Bitmap = withContext(Dispatchers.Default) {
        val width = maxWidth.coerceAtLeast(210)
        val height = (width * page.heightMm / page.widthMm).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(android.graphics.Color.WHITE)
        base?.let { source ->
            val gray = ImageProcessingEngine.processBitmap(source, maxDimension = maxOf(source.width, source.height))
            val scale = minOf(width.toFloat() / gray.width, height.toFloat() / gray.height)
            val fittedWidth = gray.width * scale; val fittedHeight = gray.height * scale
            val destination = RectF((width - fittedWidth) / 2f, (height - fittedHeight) / 2f, (width + fittedWidth) / 2f, (height + fittedHeight) / 2f)
            canvas.drawBitmap(gray, null, destination, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val sx = width / page.widthMm
        val sy = height / page.heightMm
        page.objects.forEach { obj ->
            when (obj) {
                is ImageObject -> drawImage(canvas, obj, sx, sy, includeObjectProcessing)
                is TextObject -> drawText(canvas, obj, sx, sy, width, height)
            }
        }
        bitmap
    }

    suspend fun renderProcessed(base: Bitmap?, page: PageModel): Bitmap {
        val composition = render(base, page)
        var result = composition
        page.pageProcessing?.let { params -> result = ImageProcessingEngine.processBitmap(result, params, maxDimension = 840) }
        page.regionProcessing.entries.groupBy({ it.value }, { it.key }).forEach { (params, ids) ->
            val regions = page.regions.filter { it.id in ids }.map { it.normalized(page.widthMm, page.heightMm) }
            if (regions.isNotEmpty()) result = ImageProcessingEngine.processBitmap(result, params, regions, maxDimension = 840)
        }
        return result
    }

    private suspend fun drawImage(canvas: Canvas, image: ImageObject, sx: Float, sy: Float, includeProcessing: Boolean) {
        var bitmap = EditableImageAssetStore.decode(image) ?: return
        bitmap = ImageProcessingEngine.processBitmap(bitmap, if (includeProcessing) image.processing else ProcessingParameters(), maxDimension = 1200)
        val crop = image.crop.pixelBounds(image.sourceWidth, image.sourceHeight)
        val src = Rect(
            (crop.left.toFloat() * bitmap.width / image.sourceWidth).toInt().coerceIn(0, bitmap.width - 1),
            (crop.top.toFloat() * bitmap.height / image.sourceHeight).toInt().coerceIn(0, bitmap.height - 1),
            (crop.right.toFloat() * bitmap.width / image.sourceWidth).toInt().coerceIn(1, bitmap.width),
            (crop.bottom.toFloat() * bitmap.height / image.sourceHeight).toInt().coerceIn(1, bitmap.height),
        )
        val dst = RectF(image.xMm * sx, image.yMm * sy, (image.xMm + image.widthMm) * sx, (image.yMm + image.heightMm) * sy)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = if (includeProcessing) image.opacityPercent.coerceIn(0, 100) * 255 / 100 else 255 }
        val save = canvas.save()
        canvas.rotate(image.rotationDegrees, dst.centerX(), dst.centerY())
        canvas.drawBitmap(bitmap, src, dst, paint)
        canvas.restoreToCount(save)
    }

    private fun drawText(canvas: Canvas, text: TextObject, sx: Float, sy: Float, pageWidth: Int, pageHeight: Int) {
        val bounds = RectF(text.xMm * sx, text.yMm * sy, (text.xMm + text.widthMm) * sx, (text.yMm + text.heightMm) * sy)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ImageProcessingEngine.grayscaleArgb(text.colorArgb.toInt())
            textSize = text.fontSizeSp * (pageWidth / 350f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textAlign = when (text.alignment) { TextAlignment.Start -> Paint.Align.LEFT; TextAlignment.Center -> Paint.Align.CENTER; TextAlignment.End -> Paint.Align.RIGHT }
        }
        val save = canvas.save()
        canvas.rotate(text.rotationDegrees, bounds.centerX(), bounds.centerY())
        canvas.clipRect(bounds)
        val x = when (paint.textAlign) { Paint.Align.CENTER -> bounds.centerX(); Paint.Align.RIGHT -> bounds.right; else -> bounds.left }
        val lineHeight = paint.fontSpacing
        var y = bounds.top - paint.fontMetrics.ascent
        text.text.lines().forEach { line ->
            if (y + paint.fontMetrics.descent <= bounds.bottom) canvas.drawText(line, x, y, paint)
            y += lineHeight
        }
        canvas.restoreToCount(save)
    }
}

