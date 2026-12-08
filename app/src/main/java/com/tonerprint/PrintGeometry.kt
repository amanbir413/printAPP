package com.tonerprint

import kotlin.math.roundToInt

internal data class PrintPagePixels(val width: Int, val height: Int)
internal data class PdfPointSize(val width: Int, val height: Int)
internal data class PdfFloatRect(val left: Float, val bottom: Float, val width: Float, val height: Float)
internal data class PdfCroppedObjectPlacement(val visible: PdfFloatRect, val source: PdfFloatRect)

/** Page-level pixel effects need a raster page; otherwise the PDF page can stay vector-based. */
internal fun requiresRasterPageProcessing(page: PageModel, vectorTextFontAvailable: Boolean = true): Boolean =
    page.pageProcessing != null || page.regionProcessing.isNotEmpty() ||
        page.objects.filterIsInstance<TextObject>().any { text ->
            !vectorTextFontAvailable || text.text.any { it.code !in 32..255 }
        }

/** Converts top-origin editor millimetres and normalized top-origin cropping into PDF points. */
internal fun pdfCroppedObjectPlacement(
    pageHeightMm: Float,
    xMm: Float,
    yMm: Float,
    widthMm: Float,
    heightMm: Float,
    crop: CropRect,
): PdfCroppedObjectPlacement {
    require(pageHeightMm.isFinite() && pageHeightMm > 0f)
    require(xMm.isFinite() && yMm.isFinite() && widthMm.isFinite() && heightMm.isFinite() && widthMm > 0f && heightMm > 0f)
    val c = crop.constrained()
    val scale = 72f / 25.4f
    val visibleX = xMm * scale
    val visibleY = (pageHeightMm - yMm - heightMm) * scale
    val visibleW = widthMm * scale
    val visibleH = heightMm * scale
    val fullW = visibleW / (c.right - c.left)
    val fullH = visibleH / (c.bottom - c.top)
    return PdfCroppedObjectPlacement(
        visible = PdfFloatRect(visibleX, visibleY, visibleW, visibleH),
        source = PdfFloatRect(visibleX - c.left * fullW, visibleY - (1f - c.bottom) * fullH, fullW, fullH),
    )
}

internal fun requestedPrintPages(pageCount: Int, ranges: List<IntRange>): List<Int> {
    require(pageCount >= 0)
    return ranges.flatMap { range ->
        val first = range.first.coerceAtLeast(0)
        val last = range.last.coerceAtMost(pageCount - 1)
        if (first <= last) first..last else IntRange.EMPTY
    }.distinct().sorted()
}

internal fun isCompletePrintPageSelection(pageCount: Int, ranges: List<IntRange>): Boolean =
    requestedPrintPages(pageCount, ranges) == (0 until pageCount).toList()

internal fun printPagePixels(widthMm: Float, heightMm: Float, dpi: Int = 300): PrintPagePixels {
    require(widthMm.isFinite() && heightMm.isFinite() && widthMm > 0f && heightMm > 0f && dpi > 0)
    return PrintPagePixels((widthMm / 25.4f * dpi).roundToInt(), (heightMm / 25.4f * dpi).roundToInt())
}

internal fun pdfPointSize(widthMm: Float, heightMm: Float): PdfPointSize {
    require(widthMm.isFinite() && heightMm.isFinite() && widthMm > 0f && heightMm > 0f)
    return PdfPointSize((widthMm / 25.4f * 72f).roundToInt(), (heightMm / 25.4f * 72f).roundToInt())
}
