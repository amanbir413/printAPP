package com.tonerprint

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import kotlinx.coroutines.runBlocking
import java.io.File

/** High-resolution document compositor shared by native print output and future page-based workflows. */
internal object PrintPageRenderer {
    fun render(page: PageModel, backgroundPdf: File?, dpi: Int, cancelled: () -> Boolean, retainedBitmaps: MutableList<Bitmap> = mutableListOf()): Bitmap {
        val pixels = printPagePixels(page.widthMm, page.heightMm, dpi)
        val output = Bitmap.createBitmap(pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output).apply { drawColor(Color.WHITE) }
        val sx = pixels.width / page.widthMm
        val sy = pixels.height / page.heightMm
        if (cancelled()) throw InterruptedException("Printing cancelled")
        if (page.sourcePage != null && backgroundPdf != null) {
            val background = PdfPageStore.renderForPrint(backgroundPdf, page.sourcePage, pixels.width)
            val gray = grayscaleCopy(background)
            retainedBitmaps += gray
            canvas.drawBitmap(gray, null, RectF(0f, 0f, pixels.width.toFloat(), pixels.height.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        page.objects.forEach { obj ->
            if (cancelled()) throw InterruptedException("Printing cancelled")
            when (obj) {
                is ImageObject -> drawImage(canvas, obj, sx, sy, retainedBitmaps)
                is TextObject -> drawText(canvas, obj, sx, sy)
            }
        }
        val pageParams = page.pageProcessing
        val regionGroups = page.regionProcessing.entries.groupBy({ it.value }, { it.key })
        if (pageParams != null || regionGroups.isNotEmpty()) {
            val row = IntArray(pixels.width)
            val regions = regionGroups.mapValues { (_, ids) -> page.regions.filter { it.id in ids }.map { it.normalized(page.widthMm, page.heightMm) } }
            for (y in 0 until pixels.height) {
                if (y and 31 == 0 && cancelled()) { output.recycle(); throw InterruptedException("Printing cancelled") }
                output.getPixels(row, 0, pixels.width, 0, y, pixels.width, 1)
                for (x in row.indices) {
                    var color = if (pageParams == null) row[x] else ImageProcessingEngine.transformPixel(row[x], pageParams)
                    regions.forEach { (params, rects) ->
                        if (rects.any { x >= it.left * pixels.width && x < it.right * pixels.width && y >= it.top * pixels.height && y < it.bottom * pixels.height }) {
                            color = ImageProcessingEngine.transformPixel(color, params)
                        }
                    }
                    row[x] = color
                }
                output.setPixels(row, 0, pixels.width, 0, y, pixels.width, 1)
            }
            return output
        }
        return output
    }

    private fun drawImage(canvas: Canvas, image: ImageObject, sx: Float, sy: Float, retainedBitmaps: MutableList<Bitmap>) {
        val ownsSource = image.sourcePdfPageIndex != null
        val bitmap = if (ownsSource) {
            val targetWidth = (image.widthMm / 25.4f * 300f).toInt().coerceIn(1, 5000)
            PdfPageStore.renderForPrint(File(image.assetPath), image.sourcePdfPageIndex!!, targetWidth)
        } else EditableImageAssetStore.decode(image, maxDimension = 5000)
        if (bitmap == null) return
        val bounds = image.crop.pixelBounds(image.sourceWidth, image.sourceHeight)
        val src = Rect(
            (bounds.left.toFloat() * bitmap.width / image.sourceWidth).toInt().coerceIn(0, bitmap.width - 1),
            (bounds.top.toFloat() * bitmap.height / image.sourceHeight).toInt().coerceIn(0, bitmap.height - 1),
            (bounds.right.toFloat() * bitmap.width / image.sourceWidth).toInt().coerceIn(1, bitmap.width),
            (bounds.bottom.toFloat() * bitmap.height / image.sourceHeight).toInt().coerceIn(1, bitmap.height),
        )
        val processed = try {
            runBlocking { ImageProcessingEngine.processBitmap(bitmap, image.processing, maxDimension = 5000) }
        } finally {
            if (ownsSource && !bitmap.isRecycled) bitmap.recycle()
        }
        if (processed !== bitmap) retainedBitmaps += processed
        val dst = RectF(image.xMm * sx, image.yMm * sy, (image.xMm + image.widthMm) * sx, (image.yMm + image.heightMm) * sy)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { alpha = image.opacityPercent.coerceIn(0, 100) * 255 / 100 }
        val save = canvas.save()
        canvas.rotate(image.rotationDegrees, dst.centerX(), dst.centerY())
        canvas.drawBitmap(processed, src, dst, paint)
        canvas.restoreToCount(save)
    }

    private fun drawText(canvas: Canvas, text: TextObject, sx: Float, sy: Float) {
        val bounds = RectF(text.xMm * sx, text.yMm * sy, (text.xMm + text.widthMm) * sx, (text.yMm + text.heightMm) * sy)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ImageProcessingEngine.grayscaleArgb(text.colorArgb.toInt())
            textSize = text.fontSizeSp * sx * 25.4f / 160f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textAlign = when (text.alignment) { TextAlignment.Start -> Paint.Align.LEFT; TextAlignment.Center -> Paint.Align.CENTER; TextAlignment.End -> Paint.Align.RIGHT }
        }
        val save = canvas.save()
        canvas.rotate(text.rotationDegrees, bounds.centerX(), bounds.centerY())
        canvas.clipRect(bounds)
        val x = when (paint.textAlign) { Paint.Align.CENTER -> bounds.centerX(); Paint.Align.RIGHT -> bounds.right; else -> bounds.left }
        var y = bounds.top - paint.fontMetrics.ascent
        text.text.lines().forEach { line -> if (y + paint.fontMetrics.descent <= bounds.bottom) canvas.drawText(line, x, y, paint); y += paint.fontSpacing }
        canvas.restoreToCount(save)
    }

    private fun grayscaleCopy(source: Bitmap): Bitmap {
        val result = source.copy(Bitmap.Config.ARGB_8888, true)
        val row = IntArray(source.width)
        for (y in 0 until source.height) {
            source.getPixels(row, 0, source.width, 0, y, source.width, 1)
            for (x in row.indices) row[x] = ImageProcessingEngine.grayscaleArgb(row[x])
            result.setPixels(row, 0, source.width, 0, y, source.width, 1)
        }
        return result
    }
}
