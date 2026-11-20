package com.tonerprint

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Makes a small A4 raster of the complete visible composition for the adjustment preview/page filter. */
internal object ProcessingPreviewRenderer {
    suspend fun render(base: Bitmap?, page: PageModel, maxWidth: Int = 840, includeObjectProcessing: Boolean = true): Bitmap = withContext(Dispatchers.Default) {
        val width = maxWidth.coerceAtLeast(210)
        val height = (width * A4_HEIGHT_MM / A4_WIDTH_MM).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(android.graphics.Color.WHITE)
        base?.let {
            val scale = minOf(width.toFloat() / it.width, height.toFloat() / it.height)
            val fittedWidth = it.width * scale; val fittedHeight = it.height * scale
            val destination = RectF((width - fittedWidth) / 2f, (height - fittedHeight) / 2f, (width + fittedWidth) / 2f, (height + fittedHeight) / 2f)
            canvas.drawBitmap(it, null, destination, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val sx = width / A4_WIDTH_MM
        val sy = height / A4_HEIGHT_MM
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
        val needsTextReview = page.sourcePage != null || page.objects.isNotEmpty()
        val waitingForText = !page.textDetectionComplete && needsTextReview &&
            (page.pageProcessing?.imageOnly == true || page.regionProcessing.values.any { it.imageOnly })
        if (waitingForText) return composition
        var result = composition
        val masks = page.detectedTextRegions.filterNot { it.id in page.excludedDetectedTextIds }.map { it.bounds } +
            page.protectedTextRegions + page.objects.filterIsInstance<TextObject>().map {
                NormalizedRect(it.xMm / A4_WIDTH_MM, it.yMm / A4_HEIGHT_MM, (it.xMm + it.widthMm) / A4_WIDTH_MM, (it.yMm + it.heightMm) / A4_HEIGHT_MM).constrained()
            }
        page.pageProcessing?.let { params -> result = ImageProcessingEngine.processBitmap(result, params, protected = if (params.imageOnly) masks else emptyList(), maxDimension = 840) }
        page.regionProcessing.entries.groupBy({ it.value }, { it.key }).forEach { (params, ids) ->
            val regions = page.regions.filter { it.id in ids }.map { it.normalized() }
            if (regions.isNotEmpty()) result = ImageProcessingEngine.processBitmap(result, params, regions, if (params.imageOnly) masks else emptyList(), maxDimension = 840)
        }
        return result
    }

    private suspend fun drawImage(canvas: Canvas, image: ImageObject, sx: Float, sy: Float, includeProcessing: Boolean) {
        var bitmap = ImageAssetStore.decodeForPreview(image.assetPath) ?: return
        if (includeProcessing && image.processing != ProcessingParameters()) bitmap = ImageProcessingEngine.processBitmap(
            bitmap, image.processing,
            protected = if (image.processing.imageOnly) image.detectedTextRegions.filterNot { it.id in image.excludedDetectedTextIds }.map { it.bounds } + image.protectedTextRegions else emptyList(),
            maxDimension = 1200
        )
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
            color = text.colorArgb.toInt()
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
