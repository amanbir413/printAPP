package com.tonerprint

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * High-resolution 600 DPI document compositor using reusable 512-pixel horizontal strips
 * so raster fallbacks never allocate enormous full-page bitmaps.
 */
internal object PrintPageRenderer {
    const val STRIP_HEIGHT_PX = 512

    private data class PreparedObject(
        val obj: EditableObject,
        val minY: Int,
        val maxY: Int,
        var bitmap: Bitmap? = null,
        var failed: Boolean = false,
    )

    fun render(
        page: PageModel,
        backgroundPdf: File?,
        dpi: Int = PRINT_RASTER_DPI,
        cancelled: () -> Boolean,
        retainedBitmaps: MutableList<Bitmap> = mutableListOf(),
        pageNumber1Based: Int? = null,
        pageNumberConfig: PageNumberConfig = PageNumberConfig(),
    ): Bitmap {
        val pixels = printPagePixels(page.widthMm, page.heightMm, dpi)
        val output = Bitmap.createBitmap(pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint()
        try {
            renderToStrips(
                page = page,
                backgroundPdf = backgroundPdf,
                dpi = dpi,
                cancelled = cancelled,
                pageNumber1Based = pageNumber1Based,
                pageNumberConfig = pageNumberConfig,
            ) { stripBitmap, stripTop, stripHeight, widthPx, _ ->
                canvas.drawBitmap(
                    stripBitmap,
                    Rect(0, 0, widthPx, stripHeight),
                    Rect(0, stripTop, widthPx, stripTop + stripHeight),
                    paint,
                )
            }
            return output
        } catch (error: Throwable) {
            if (!output.isRecycled) output.recycle()
            throw error
        }
    }

    fun renderToStrips(
        page: PageModel,
        backgroundPdf: File?,
        dpi: Int = PRINT_RASTER_DPI,
        cancelled: () -> Boolean,
        pageNumber1Based: Int? = null,
        pageNumberConfig: PageNumberConfig = PageNumberConfig(),
        onStrip: (stripBitmap: Bitmap, stripTop: Int, stripHeight: Int, pageWidthPx: Int, pageHeightPx: Int) -> Unit,
    ) {
        val pixels = printPagePixels(page.widthMm, page.heightMm, dpi)
        val sx = pixels.width / page.widthMm
        val sy = pixels.height / page.heightMm
        val stripBufferHeight = minOf(STRIP_HEIGHT_PX, pixels.height)
        val stripBitmap = Bitmap.createBitmap(pixels.width, stripBufferHeight, Bitmap.Config.ARGB_8888)
        val row = IntArray(pixels.width)
        val prepared = page.objects.map { obj ->
            val (minY, maxY) = verticalBoundsPx(obj, sx, sy)
            PreparedObject(obj, minY, maxY)
        }
        val overlayTexts = resolvePageOverlayTextObjects(page, pageNumber1Based, pageNumberConfig)
        val pageParams = page.pageProcessing
        val regionGroups = page.regionProcessing.entries.groupBy({ it.value }, { it.key })
        val regions = regionGroups.mapValues { (_, ids) ->
            page.regions.filter { it.id in ids }.map { it.normalized(page.widthMm, page.heightMm) }
        }
        val needsScanEnhanceGrid = pageParams?.scanEnhance == true || regions.keys.any { it.scanEnhance }
        val paperBgGrid = if (needsScanEnhanceGrid) {
            val previewDpi = (420f / (page.widthMm / 25.4f)).roundToInt().coerceIn(36, 72)
            val barePage = page.copy(pageProcessing = null, regionProcessing = emptyMap())
            val refBitmap = render(
                page = barePage,
                backgroundPdf = backgroundPdf,
                dpi = previewDpi,
                cancelled = cancelled,
                pageNumber1Based = pageNumber1Based,
                pageNumberConfig = pageNumberConfig,
            )
            try {
                ImageProcessingEngine.estimatePaperBackgroundGrid(refBitmap)
            } finally {
                if (!refBitmap.isRecycled) refBitmap.recycle()
            }
        } else null

        var renderer: PdfRenderer? = null
        var pdfPage: PdfRenderer.Page? = null
        try {
            if (page.sourcePage != null && backgroundPdf != null && backgroundPdf.isFile) {
                val opened = PdfPageStore.openRenderer(backgroundPdf)
                renderer = opened
                if (page.sourcePage in 0 until opened.pageCount) {
                    pdfPage = opened.openPage(page.sourcePage)
                }
            }

            for (stripTop in 0 until pixels.height step STRIP_HEIGHT_PX) {
                if (cancelled()) throw InterruptedException("Printing cancelled")
                val stripHeight = minOf(STRIP_HEIGHT_PX, pixels.height - stripTop)
                val stripBottom = stripTop + stripHeight

                stripBitmap.eraseColor(Color.WHITE)

                val bgPage = pdfPage
                if (bgPage != null) {
                    val matrix = Matrix().apply {
                        setScale(
                            pixels.width.toFloat() / bgPage.width.coerceAtLeast(1),
                            pixels.height.toFloat() / bgPage.height.coerceAtLeast(1),
                        )
                        postTranslate(0f, -stripTop.toFloat())
                    }
                    bgPage.render(
                        stripBitmap,
                        Rect(0, 0, pixels.width, stripHeight),
                        matrix,
                        PdfRenderer.Page.RENDER_MODE_FOR_PRINT,
                    )
                    for (y in 0 until stripHeight) {
                        if (y and 31 == 0 && cancelled()) throw InterruptedException("Printing cancelled")
                        stripBitmap.getPixels(row, 0, pixels.width, 0, y, pixels.width, 1)
                        for (x in row.indices) {
                            row[x] = ImageProcessingEngine.grayscaleArgb(row[x])
                        }
                        stripBitmap.setPixels(row, 0, pixels.width, 0, y, pixels.width, 1)
                    }
                }

                val canvas = Canvas(stripBitmap)
                val saved = canvas.save()
                canvas.clipRect(0f, 0f, pixels.width.toFloat(), stripHeight.toFloat())
                canvas.translate(0f, -stripTop.toFloat())
                prepared.forEach { entry ->
                    if (cancelled()) throw InterruptedException("Printing cancelled")
                    if (entry.maxY > stripTop && entry.minY < stripBottom) {
                        when (val obj = entry.obj) {
                            is ImageObject -> {
                                if (entry.bitmap == null && !entry.failed) {
                                    entry.bitmap = prepareImageBitmap(obj, dpi, cancelled)
                                    if (entry.bitmap == null) entry.failed = true
                                }
                                entry.bitmap?.let { drawPreparedImage(canvas, obj, it, sx, sy) }
                            }
                            is TextObject -> drawText(canvas, obj, sx, sy)
                            is HideAreaObject -> drawHideArea(canvas, stripBitmap, obj, sx, sy, stripTop, stripHeight, pixels.width)
                        }
                    }
                }
                if (page.strokes.isNotEmpty()) {
                    drawStrokes(canvas, page.strokes, sx, sy)
                }
                overlayTexts.forEach { overlay ->
                    drawText(canvas, overlay, sx, sy)
                }
                page.watermark?.takeIf { it.isActive }?.let { watermark ->
                    drawWatermark(canvas, watermark, pixels.width, pixels.height, sx)
                }
                canvas.restoreToCount(saved)

                if (pageParams != null || regions.isNotEmpty()) {
                    for (y in 0 until stripHeight) {
                        if (y and 31 == 0 && cancelled()) throw InterruptedException("Printing cancelled")
                        val pageY = stripTop + y
                        val v = (pageY + 0.5f) / pixels.height
                        stripBitmap.getPixels(row, 0, pixels.width, 0, y, pixels.width, 1)
                        for (x in row.indices) {
                            val localBg = paperBgGrid?.sampleNormalized((x + 0.5f) / pixels.width, v) ?: 255f
                            var color = if (pageParams == null) row[x] else ImageProcessingEngine.transformPixel(row[x], pageParams, localBg)
                            regions.forEach { (params, rects) ->
                                if (rects.any {
                                        x >= it.left * pixels.width && x < it.right * pixels.width &&
                                            pageY >= it.top * pixels.height && pageY < it.bottom * pixels.height
                                    }
                                ) {
                                    color = ImageProcessingEngine.transformPixel(color, params, localBg)
                                }
                            }
                            row[x] = color
                        }
                        stripBitmap.setPixels(row, 0, pixels.width, 0, y, pixels.width, 1)
                    }
                }

                onStrip(stripBitmap, stripTop, stripHeight, pixels.width, pixels.height)

                prepared.forEach { entry ->
                    if (entry.maxY <= stripBottom) {
                        entry.bitmap?.let { if (!it.isRecycled) it.recycle() }
                        entry.bitmap = null
                    }
                }
            }
        } finally {
            prepared.forEach { entry ->
                entry.bitmap?.let { if (!it.isRecycled) it.recycle() }
                entry.bitmap = null
            }
            if (!stripBitmap.isRecycled) stripBitmap.recycle()
            runCatching { pdfPage?.close() }
            runCatching { renderer?.close() }
        }
    }

    private fun verticalBoundsPx(obj: EditableObject, sx: Float, sy: Float): Pair<Int, Int> {
        val cy = (obj.yMm + obj.heightMm / 2f) * sy
        val hw = obj.widthMm * sx / 2f
        val hh = obj.heightMm * sy / 2f
        val rad = Math.toRadians(obj.rotationDegrees.toDouble())
        val rotatedHalfH = abs(sin(rad)) * hw + abs(cos(rad)) * hh
        return floor(cy - rotatedHalfH).toInt() - 2 to ceil(cy + rotatedHalfH).toInt() + 2
    }

    private fun prepareImageBitmap(image: ImageObject, dpi: Int, cancelled: () -> Boolean): Bitmap? {
        val targetW = (image.widthMm / 25.4f * dpi).roundToInt().coerceIn(1, 6000)
        val targetH = (image.heightMm / 25.4f * dpi).roundToInt().coerceIn(1, 6000)
        val decoded = if (image.sourcePdfPageIndex != null) {
            val file = File(image.assetPath)
            if (!file.isFile) null else PdfPageStore.renderRegionForPrint(file, image.sourcePdfPageIndex, image.crop, targetW, targetH)
        } else {
            ImageAssetStore.decodeRegionForPrint(
                path = image.assetPath,
                crop = image.crop,
                sourceWidth = image.sourceWidth,
                sourceHeight = image.sourceHeight,
                targetWidthPx = targetW,
                targetHeightPx = targetH,
            )
        } ?: return null

        val processed = ImageProcessingEngine.processBitmapInPlace(decoded, image.processing, cancelled = cancelled)
        if (processed !== decoded && !decoded.isRecycled) decoded.recycle()
        return processed
    }

    private fun drawPreparedImage(canvas: Canvas, image: ImageObject, bitmap: Bitmap, sx: Float, sy: Float) {
        val dst = RectF(image.xMm * sx, image.yMm * sy, (image.xMm + image.widthMm) * sx, (image.yMm + image.heightMm) * sy)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = image.opacityPercent.coerceIn(0, 100) * 255 / 100
        }
        val save = canvas.save()
        canvas.rotate(image.rotationDegrees, dst.centerX(), dst.centerY())
        canvas.drawBitmap(bitmap, null, dst, paint)
        canvas.restoreToCount(save)
    }

    private fun drawHideArea(
        canvas: Canvas,
        stripBitmap: Bitmap,
        hide: HideAreaObject,
        sx: Float,
        sy: Float,
        stripTop: Int,
        stripHeight: Int,
        stripWidth: Int,
    ) {
        val dst = RectF(hide.xMm * sx, hide.yMm * sy, (hide.xMm + hide.widthMm) * sx, (hide.yMm + hide.heightMm) * sy)
        if (hide.style != HideAreaStyle.PixelBlur) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (hide.style == HideAreaStyle.Black) Color.BLACK else Color.WHITE
                style = Paint.Style.FILL
            }
            val save = canvas.save()
            canvas.rotate(hide.rotationDegrees, dst.centerX(), dst.centerY())
            canvas.drawRect(dst, paint)
            canvas.restoreToCount(save)
            return
        }

        val blockSizePx = (4.2f * sx).roundToInt().coerceAtLeast(8)
        if (abs(hide.rotationDegrees % 360f) < 0.01f) {
            val leftPx = floor(dst.left).toInt().coerceIn(0, stripWidth)
            val rightPx = ceil(dst.right).toInt().coerceIn(leftPx, stripWidth)
            val topPx = floor(dst.top - stripTop).toInt().coerceIn(0, stripHeight)
            val bottomPx = ceil(dst.bottom - stripTop).toInt().coerceIn(topPx, stripHeight)
            ImageProcessingEngine.pixelateBitmapRect(
                bitmap = stripBitmap,
                leftPx = leftPx,
                topPx = topPx,
                rightPx = rightPx,
                bottomPx = bottomPx,
                blockSizePx = blockSizePx,
                offsetX = 0,
                offsetY = stripTop,
            )
            return
        }

        val matrix = Matrix().apply { setRotate(hide.rotationDegrees, dst.centerX(), dst.centerY()) }
        val rotatedBounds = RectF(dst)
        matrix.mapRect(rotatedBounds)
        val aabbL = floor(rotatedBounds.left).toInt().coerceIn(0, stripWidth)
        val aabbR = ceil(rotatedBounds.right).toInt().coerceIn(aabbL, stripWidth)
        val aabbT = floor(rotatedBounds.top - stripTop).toInt().coerceIn(0, stripHeight)
        val aabbB = ceil(rotatedBounds.bottom - stripTop).toInt().coerceIn(aabbT, stripHeight)
        if (aabbR <= aabbL || aabbB <= aabbT) return

        val sub = Bitmap.createBitmap(stripBitmap, aabbL, aabbT, aabbR - aabbL, aabbB - aabbT)
        try {
            ImageProcessingEngine.pixelateBitmapRect(
                bitmap = sub,
                leftPx = 0,
                topPx = 0,
                rightPx = sub.width,
                bottomPx = sub.height,
                blockSizePx = blockSizePx,
                offsetX = aabbL,
                offsetY = stripTop + aabbT,
            )
            val save = canvas.save()
            canvas.rotate(hide.rotationDegrees, dst.centerX(), dst.centerY())
            canvas.clipRect(dst)
            canvas.rotate(-hide.rotationDegrees, dst.centerX(), dst.centerY())
            canvas.drawBitmap(sub, aabbL.toFloat(), (stripTop + aabbT).toFloat(), null)
            canvas.restoreToCount(save)
        } finally {
            if (!sub.isRecycled) sub.recycle()
        }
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
            paint.xfermode = if (isHighlighter) PorterDuffXfermode(PorterDuff.Mode.MULTIPLY) else null
            if (pts.size == 1) {
                dotPaint.color = baseGray
                dotPaint.alpha = paint.alpha
                dotPaint.xfermode = paint.xfermode
                canvas.drawCircle(pts[0].xMm * sx, pts[0].yMm * sy, widthPx / 2f, dotPaint)
            } else {
                val path = Path().apply {
                    moveTo(pts[0].xMm * sx, pts[0].yMm * sy)
                    for (i in 1 until pts.size) {
                        lineTo(pts[i].xMm * sx, pts[i].yMm * sy)
                    }
                }
                canvas.drawPath(path, paint)
            }
        }
    }

    private fun drawText(canvas: Canvas, text: TextObject, sx: Float, sy: Float) {
        val bounds = RectF(text.xMm * sx, text.yMm * sy, (text.xMm + text.widthMm) * sx, (text.yMm + text.heightMm) * sy)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ImageProcessingEngine.grayscaleArgb(text.colorArgb.toInt())
            textSize = text.fontSizeSp * sx * 25.4f / 160f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textAlign = when (text.alignment) {
                TextAlignment.Start -> Paint.Align.LEFT
                TextAlignment.Center -> Paint.Align.CENTER
                TextAlignment.End -> Paint.Align.RIGHT
            }
        }
        val save = canvas.save()
        canvas.rotate(text.rotationDegrees, bounds.centerX(), bounds.centerY())
        canvas.clipRect(bounds)
        val x = when (paint.textAlign) {
            Paint.Align.CENTER -> bounds.centerX()
            Paint.Align.RIGHT -> bounds.right
            else -> bounds.left
        }
        var y = bounds.top - paint.fontMetrics.ascent
        val maxWidth = bounds.width().coerceAtLeast(1f)
        val sanitized = text.text.replace("\r\n", "\n").replace('\r', '\n').replace("\t", "    ")
        for (paragraph in sanitized.split('\n')) {
            val wrapped = wrapLines(paragraph) { candidate -> paint.measureText(candidate) <= maxWidth }
            for (line in wrapped) {
                if (y + paint.fontMetrics.descent <= bounds.bottom) {
                    canvas.drawText(line, x, y, paint)
                }
                y += paint.fontSpacing
            }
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

internal fun wrapLines(paragraph: String, fits: (String) -> Boolean): List<String> {
    if (paragraph.isEmpty()) return listOf("")
    if (fits(paragraph)) return listOf(paragraph)
    val result = mutableListOf<String>()
    var current = StringBuilder()
    var index = 0
    while (index < paragraph.length) {
        val nextSpace = paragraph.indexOf(' ', index).let { if (it == -1) paragraph.length else it + 1 }
        val token = paragraph.substring(index, nextSpace)
        val candidate = current.toString() + token
        if (current.isEmpty() || fits(candidate.trimEnd())) {
            if (!fits(token) && current.isEmpty()) {
                // Break overly long single word character-by-character.
                for (ch in token) {
                    val piece = current.toString() + ch
                    if (current.isNotEmpty() && !fits(piece)) {
                        result += current.toString()
                        current = StringBuilder().append(ch)
                    } else {
                        current.append(ch)
                    }
                }
            } else {
                current.append(token)
            }
        } else {
            result += current.toString().trimEnd()
            current = StringBuilder()
            if (!fits(token.trimEnd())) {
                for (ch in token) {
                    val piece = current.toString() + ch
                    if (current.isNotEmpty() && !fits(piece)) {
                        result += current.toString()
                        current = StringBuilder().append(ch)
                    } else {
                        current.append(ch)
                    }
                }
            } else {
                current.append(token.trimStart())
            }
        }
        index = nextSpace
    }
    if (current.isNotEmpty()) result += current.toString().trimEnd()
    return if (result.isEmpty()) listOf("") else result
}
