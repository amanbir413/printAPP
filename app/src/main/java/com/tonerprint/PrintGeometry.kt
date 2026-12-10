package com.tonerprint

import kotlin.math.roundToInt

internal data class PrintPagePixels(val width: Int, val height: Int)
internal data class PdfPointSize(val width: Int, val height: Int)
internal data class PdfFloatRect(val left: Float, val bottom: Float, val width: Float, val height: Float)
internal data class PdfCroppedObjectPlacement(val visible: PdfFloatRect, val source: PdfFloatRect)

internal const val PRINT_RASTER_DPI = 600

private fun Char.isVectorTextSupported(): Boolean =
    this == '\n' || this == '\r' || this == '\t' || code in 32..255

/** Resolves dynamic header, footer, and page-number text objects for a page. */
internal fun resolvePageOverlayTextObjects(
    page: PageModel,
    pageNumber1Based: Int?,
    pageNumberConfig: PageNumberConfig = PageNumberConfig(),
): List<TextObject> {
    val result = mutableListOf<TextObject>()
    val marginX = 12f.coerceAtMost(page.widthMm * 0.1f)
    val spanW = (page.widthMm - marginX * 2f).coerceAtLeast(20f)
    val bandH = 10f
    val hasHeader = page.headerText.isNotBlank()
    val hasFooter = page.footerText.isNotBlank()

    if (hasHeader) {
        result += TextObject(
            id = "__overlay_header",
            text = page.headerText.trim(),
            xMm = marginX,
            yMm = 5f,
            widthMm = spanW,
            heightMm = bandH,
            fontSizeSp = page.headerFooterFontSizeSp,
            colorArgb = 0xFF202124L,
            alignment = TextAlignment.Center,
        )
    }
    if (hasFooter) {
        result += TextObject(
            id = "__overlay_footer",
            text = page.footerText.trim(),
            xMm = marginX,
            yMm = (page.heightMm - 15f).coerceAtLeast(8f),
            widthMm = spanW,
            heightMm = bandH,
            fontSizeSp = page.headerFooterFontSizeSp,
            colorArgb = 0xFF202124L,
            alignment = TextAlignment.Center,
        )
    }
    if (pageNumberConfig.enabled && pageNumber1Based != null && pageNumber1Based > 0) {
        val overlapSameBand = pageNumberConfig.horizontal == HorizontalPlacement.Center &&
            ((pageNumberConfig.vertical == VerticalPlacement.Top && hasHeader) ||
                (pageNumberConfig.vertical == VerticalPlacement.Bottom && hasFooter))
        val yMm = when (pageNumberConfig.vertical) {
            VerticalPlacement.Top -> if (overlapSameBand) 12.5f else 5f
            VerticalPlacement.Bottom -> if (overlapSameBand) (page.heightMm - 22.5f).coerceAtLeast(8f) else (page.heightMm - 15f).coerceAtLeast(8f)
        }
        val alignment = when (pageNumberConfig.horizontal) {
            HorizontalPlacement.Left -> TextAlignment.Start
            HorizontalPlacement.Center -> TextAlignment.Center
            HorizontalPlacement.Right -> TextAlignment.End
        }
        result += TextObject(
            id = "__overlay_pagenum",
            text = pageNumber1Based.toString(),
            xMm = marginX,
            yMm = yMm,
            widthMm = spanW,
            heightMm = bandH,
            fontSizeSp = pageNumberConfig.fontSizeSp,
            colorArgb = 0xFF202124L,
            alignment = alignment,
        )
    }
    return result
}

/** Page-level pixel effects need a raster page; otherwise the PDF page can stay vector-based. */
internal fun requiresRasterPageProcessing(
    page: PageModel,
    vectorTextFontAvailable: Boolean = true,
    extraOverlayTexts: List<TextObject> = emptyList(),
): Boolean =
    page.pageProcessing != null || page.regionProcessing.isNotEmpty() ||
        page.objects.any { it is HideAreaObject && it.style == HideAreaStyle.PixelBlur } ||
        (page.objects.filterIsInstance<TextObject>() + extraOverlayTexts).any { text ->
            !vectorTextFontAvailable || text.text.any { !it.isVectorTextSupported() }
        } ||
        (page.watermark?.takeIf { it.isActive }?.let { wm ->
            !vectorTextFontAvailable || wm.text.any { !it.isVectorTextSupported() }
        } == true)

/**
 * Returns true only when page output cannot be represented accurately with vector operators
 * and non-inverting white-alpha fade overlays (for example, pixel inversion, scan enhancement,
 * pixel-blur redaction blocks, or non-Latin-1 text).
 */
internal fun requiresRasterPageFallback(
    page: PageModel,
    vectorTextFontAvailable: Boolean = true,
    extraOverlayTexts: List<TextObject> = emptyList(),
): Boolean =
    page.pageProcessing?.invert == true ||
        page.pageProcessing?.scanEnhance == true ||
        page.regionProcessing.values.any { it.invert || it.scanEnhance } ||
        page.objects.any { it is HideAreaObject && it.style == HideAreaStyle.PixelBlur } ||
        (page.objects.filterIsInstance<TextObject>() + extraOverlayTexts).any { text ->
            !vectorTextFontAvailable || text.text.any { !it.isVectorTextSupported() }
        } ||
        (page.watermark?.takeIf { it.isActive }?.let { wm ->
            !vectorTextFontAvailable || wm.text.any { !it.isVectorTextSupported() }
        } == true)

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
