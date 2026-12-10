package com.tonerprint

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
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

    suspend fun render(
        base: Bitmap?,
        page: PageModel,
        maxWidth: Int = 840,
        includeObjectProcessing: Boolean = true,
        pageNumber1Based: Int? = null,
        pageNumberConfig: PageNumberConfig = PageNumberConfig(),
    ): Bitmap = withContext(Dispatchers.Default) {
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
                is HideAreaObject -> drawHideArea(canvas, bitmap, obj, sx, sy)
            }
        }
        if (page.strokes.isNotEmpty()) {
            drawStrokes(canvas, page.strokes, sx, sy)
        }
        resolvePageOverlayTextObjects(page, pageNumber1Based, pageNumberConfig).forEach { overlay ->
            drawText(canvas, overlay, sx, sy, width, height)
        }
        page.watermark?.takeIf { it.isActive }?.let { watermark ->
            drawWatermark(canvas, watermark, width, height, sx)
        }
        bitmap
    }

    suspend fun renderProcessed(
        base: Bitmap?,
        page: PageModel,
        pageNumber1Based: Int? = null,
        pageNumberConfig: PageNumberConfig = PageNumberConfig(),
    ): Bitmap {
        val composition = render(base, page, pageNumber1Based = pageNumber1Based, pageNumberConfig = pageNumberConfig)
        return applyProcessing(
            composition = composition,
            pageProcessing = page.pageProcessing,
            regions = page.regions,
            regionProcessing = page.regionProcessing,
            pageWidthMm = page.widthMm,
            pageHeightMm = page.heightMm,
            maxWidth = 840,
        )
    }

    suspend fun applyProcessing(
        composition: Bitmap,
        pageProcessing: ProcessingParameters?,
        regions: List<ProcessingRegion>,
        regionProcessing: Map<String, ProcessingParameters>,
        pageWidthMm: Float = A4_WIDTH_MM,
        pageHeightMm: Float = A4_HEIGHT_MM,
        maxWidth: Int = 1100,
    ): Bitmap {
        var result = composition
        pageProcessing?.let { params ->
            result = ImageProcessingEngine.processBitmap(result, params, maxDimension = maxWidth)
        }
        regionProcessing.entries
            .filter { (_, params) -> params.isActive }
            .groupBy({ it.value }, { it.key })
            .forEach { (params, ids) ->
                val bounds = regions.filter { it.id in ids }.map { it.normalized(pageWidthMm, pageHeightMm) }
                if (bounds.isNotEmpty()) {
                    result = ImageProcessingEngine.processBitmap(result, params, bounds, maxDimension = maxWidth)
                }
            }
        return result
    }

    private fun drawHideArea(canvas: Canvas, target: Bitmap, hide: HideAreaObject, sx: Float, sy: Float) {
        val dst = RectF(hide.xMm * sx, hide.yMm * sy, (hide.xMm + hide.widthMm) * sx, (hide.yMm + hide.heightMm) * sy)
        if (hide.style != HideAreaStyle.PixelBlur) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (hide.style == HideAreaStyle.Black) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                style = Paint.Style.FILL
            }
            val save = canvas.save()
            canvas.rotate(hide.rotationDegrees, dst.centerX(), dst.centerY())
            canvas.drawRect(dst, paint)
            canvas.restoreToCount(save)
            return
        }
        val blockSizePx = (4.2f * sx).toInt().coerceAtLeast(6)
        ImageProcessingEngine.pixelateBitmapRect(
            bitmap = target,
            leftPx = dst.left.toInt(),
            topPx = dst.top.toInt(),
            rightPx = dst.right.toInt(),
            bottomPx = dst.bottom.toInt(),
            blockSizePx = blockSizePx,
        )
    }

    private fun drawStrokes(canvas: Canvas, strokes: List<DrawStroke>, sx: Float, sy: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        strokes.forEach { stroke ->
            val pts = stroke.points
            if (pts.isEmpty()) return@forEach
            val baseGray = ImageProcessingEngine.grayscaleArgb(stroke.colorArgb.toInt())
            val isHighlighter = stroke.tool == StrokeTool.Highlighter
            val widthPx = (stroke.thicknessMm * sx).coerceAtLeast(1f)
            paint.color = baseGray
            paint.strokeWidth = widthPx
            paint.alpha = if (isHighlighter) 78 else 255
            paint.xfermode = if (isHighlighter) android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.MULTIPLY) else null
            if (pts.size == 1) {
                dotPaint.color = baseGray
                dotPaint.alpha = paint.alpha
                dotPaint.xfermode = paint.xfermode
                canvas.drawCircle(pts[0].xMm * sx, pts[0].yMm * sy, widthPx / 2f, dotPaint)
            } else {
                val path = android.graphics.Path().apply {
                    moveTo(pts[0].xMm * sx, pts[0].yMm * sy)
                    for (i in 1 until pts.size) {
                        lineTo(pts[i].xMm * sx, pts[i].yMm * sy)
                    }
                }
                canvas.drawPath(path, paint)
            }
        }
    }

    private suspend fun drawImage(canvas: Canvas, image: ImageObject, sx: Float, sy: Float, includeProcessing: Boolean) {
        var bitmap = EditableImageAssetStore.decode(image) ?: return
        bitmap = ImageProcessingEngine.processBitmap(bitmap, if (includeProcessing) image.processing else ProcessingParameters(), maxDimension = 1200)
        val crop = image.crop.pixelBounds(image.sourceWidth, image.sourceHeight)
        val srcLeft = (crop.left.toFloat() * bitmap.width / image.sourceWidth).toInt().coerceIn(0, bitmap.width - 1)
        val srcTop = (crop.top.toFloat() * bitmap.height / image.sourceHeight).toInt().coerceIn(0, bitmap.height - 1)
        val src = Rect(
            srcLeft,
            srcTop,
            (crop.right.toFloat() * bitmap.width / image.sourceWidth).toInt().coerceIn(srcLeft + 1, bitmap.width),
            (crop.bottom.toFloat() * bitmap.height / image.sourceHeight).toInt().coerceIn(srcTop + 1, bitmap.height),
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

    private fun drawWatermark(
        canvas: Canvas,
        watermark: WatermarkConfig,
        pageWidthPx: Int,
        pageHeightPx: Int,
        sx: Float,
    ) {
        val text = watermark.text.trim().replace("\r\n", "\n").replace('\r', '\n')
        if (text.isEmpty()) return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ImageProcessingEngine.grayscaleArgb(watermark.colorArgb.toInt())
            alpha = (watermark.opacityPercent.coerceIn(5, 65) * 255 / 100).coerceIn(1, 255)
            textSize = watermark.fontSizePt.coerceIn(16f, 120f) * (25.4f / 72f) * sx
            typeface = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
        }
        val maxLineWidth = pageWidthPx * 1.35f
        val lines = text.split('\n').flatMap { paragraph ->
            wrapLines(paragraph) { candidate -> paint.measureText(candidate) <= maxLineWidth }
        }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return

        val lineSpacing = paint.fontSpacing * 1.05f
        val fm = paint.fontMetrics
        val ascent = -fm.ascent
        val descent = fm.descent
        val totalHeight = (lines.size - 1) * lineSpacing + ascent + descent
        val centerX = pageWidthPx / 2f
        val centerY = pageHeightPx / 2f
        var baseline = centerY - totalHeight / 2f + ascent

        val save = canvas.save()
        canvas.rotate(watermark.rotationDegrees, centerX, centerY)
        lines.forEach { line ->
            canvas.drawText(line, centerX, baseline, paint)
            baseline += lineSpacing
        }
        canvas.restoreToCount(save)
    }
}

