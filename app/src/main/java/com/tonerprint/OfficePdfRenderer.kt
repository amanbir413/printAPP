package com.tonerprint

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Renders parsed OOXML Word (.docx) and PowerPoint (.pptx) documents into crisp vector PDFs
 * using Android's StaticLayout text shaper and PdfDocument Canvas API.
 * Output coordinates stay 100% vector text/shapes/borders with zero overlapping text blocks.
 */
internal object OfficePdfRenderer {
    // 2x layout supersampling avoids low-pt StaticLayout kerning rounding while preserving 1:1 pt PDF output.
    private const val RENDER_SCALE = 2f

    fun renderToPdf(parsed: ParsedOfficeDocument, outputDirectory: File): File {
        if (!outputDirectory.exists()) check(outputDirectory.mkdirs()) { "Could not create PDF storage." }
        val target = File(outputDirectory, "office-${UUID.randomUUID()}.pdf")
        val partial = File(outputDirectory, "${target.name}.partial")
        val pdf = PdfDocument()
        try {
            when (parsed) {
                is ParsedOfficeDocument.WordDocument -> renderWordDocument(parsed, pdf)
                is ParsedOfficeDocument.PowerPointDeck -> renderPowerPointDeck(parsed, pdf)
            }
            FileOutputStream(partial).use { fos ->
                pdf.writeTo(fos)
                fos.fd.sync()
            }
            check(partial.renameTo(target)) { "Could not save converted document PDF." }
            return target
        } catch (error: Exception) {
            partial.delete()
            target.delete()
            throw error
        } finally {
            pdf.close()
        }
    }

    private fun renderWordDocument(doc: ParsedOfficeDocument.WordDocument, pdf: PdfDocument) {
        var pageNum = 0
        for (section in doc.sections) {
            val pageW = section.pageWidthPt.roundToInt().coerceAtLeast(200)
            val pageH = section.pageHeightPt.roundToInt().coerceAtLeast(200)
            val mLeft = section.marginLeftPt * RENDER_SCALE
            val mTop = section.marginTopPt * RENDER_SCALE
            val mRight = section.marginRightPt * RENDER_SCALE
            val mBottom = section.marginBottomPt * RENDER_SCALE
            val contentW = (section.pageWidthPt * RENDER_SCALE - mLeft - mRight).coerceAtLeast(60f)
            val contentBottom = section.pageHeightPt * RENDER_SCALE - mBottom

            var currentPage: PdfDocument.Page? = null
            var canvas: Canvas = Canvas()
            var cursorY = mTop

            fun startNewPage() {
                currentPage?.let { pdf.finishPage(it) }
                pageNum += 1
                val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create()
                val page = pdf.startPage(pageInfo)
                currentPage = page
                canvas = page.canvas
                canvas.scale(1f / RENDER_SCALE, 1f / RENDER_SCALE)
                canvas.drawColor(Color.WHITE)
                drawSectionHeaderFooter(canvas, section, section.pageWidthPt * RENDER_SCALE, section.pageHeightPt * RENDER_SCALE)
                cursorY = mTop
            }

            fun ensurePage() {
                if (currentPage == null) startNewPage()
            }

            fun drawParagraphFlow(para: OfficeParagraphBlock) {
                ensurePage()
                val indentLeft = para.leftIndentPt.coerceIn(0f, contentW * 0.45f / RENDER_SCALE) * RENDER_SCALE
                val availW = (contentW - indentLeft).coerceAtLeast(40f).roundToInt()
                val spaceBefore = para.spaceBeforePt.coerceAtLeast(0f) * RENDER_SCALE
                val spaceAfter = para.spaceAfterPt.coerceAtLeast(2f) * RENDER_SCALE
                val isEmpty = para.runs.all { it.text.isEmpty() } && para.listMarker == null

                if (isEmpty && para.bottomBorderArgb == null) {
                    cursorY += max(6f * RENDER_SCALE, spaceBefore + spaceAfter)
                    if (cursorY > contentBottom) startNewPage()
                    return
                }

                if (cursorY > mTop) cursorY += spaceBefore
                val basePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = (para.runs.firstOrNull()?.fontSizePt ?: 11f) * RENDER_SCALE
                    color = para.runs.firstOrNull()?.colorArgb ?: 0xFF1A1A1A.toInt()
                }
                val spanned = buildSpannable(para.runs, scale = RENDER_SCALE)
                val layout = buildStaticLayout(spanned, basePaint, availW, para.alignment, para.lineSpacingMult)
                val blockTopMargin = if (para.backgroundArgb != null) 4f * RENDER_SCALE else 0f
                val totalNeededH = layout.height + blockTopMargin * 2f

                // Keep short paragraphs intact when crossing page boundaries; split long ones line-by-line.
                if (cursorY > mTop && cursorY + totalNeededH > contentBottom && layout.lineCount <= 5) {
                    startNewPage()
                }

                var startLine = 0
                while (startLine < layout.lineCount) {
                    if (cursorY > mTop && cursorY + (layout.getLineBottom(startLine) - layout.getLineTop(startLine)) > contentBottom) {
                        startNewPage()
                    }
                    val firstTop = layout.getLineTop(startLine)
                    var endLine = startLine + 1
                    while (endLine < layout.lineCount) {
                        val sliceH = layout.getLineBottom(endLine) - firstTop + blockTopMargin * 2f
                        if (cursorY + sliceH > contentBottom) break
                        endLine++
                    }
                    val sliceBottom = layout.getLineBottom(endLine - 1)
                    val sliceH = (sliceBottom - firstTop).toFloat()

                    para.backgroundArgb?.let { bg ->
                        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg }
                        canvas.drawRect(mLeft + indentLeft - 3f * RENDER_SCALE, cursorY, mLeft + contentW, cursorY + sliceH + blockTopMargin * 2f, bgPaint)
                    }
                    if (startLine == 0 && para.listMarker != null) {
                        val markerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                            textSize = (para.runs.firstOrNull()?.fontSizePt ?: 11f) * RENDER_SCALE
                            color = para.runs.firstOrNull()?.colorArgb ?: 0xFF1A1A1A.toInt()
                            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                        }
                        val markerOffset = max(12f * RENDER_SCALE, markerPaint.measureText("${para.listMarker} "))
                        val markerX = (mLeft + indentLeft - markerOffset).coerceAtLeast(mLeft * 0.5f)
                        val baselineY = cursorY + blockTopMargin + layout.getLineBaseline(0)
                        canvas.drawText(para.listMarker, markerX, baselineY, markerPaint)
                    }

                    canvas.save()
                    canvas.clipRect(mLeft + indentLeft - 2f, cursorY + blockTopMargin, mLeft + contentW + 2f, cursorY + blockTopMargin + sliceH + 2f)
                    canvas.translate(mLeft + indentLeft, cursorY + blockTopMargin - firstTop)
                    layout.draw(canvas)
                    canvas.restore()

                    cursorY += sliceH + blockTopMargin * 2f
                    startLine = endLine
                    if (startLine < layout.lineCount) startNewPage()
                }

                para.bottomBorderArgb?.let { borderColor ->
                    val borderPaint = Paint().apply {
                        color = borderColor
                        strokeWidth = 0.8f * RENDER_SCALE
                    }
                    canvas.drawLine(mLeft, cursorY + 2f * RENDER_SCALE, mLeft + contentW, cursorY + 2f * RENDER_SCALE, borderPaint)
                    cursorY += 4f * RENDER_SCALE
                }
                cursorY += spaceAfter
            }

            fun drawImageFlow(img: OfficeImageBlock) {
                ensurePage()
                val decoded = decodeSampledBitmap(img.imageFile, 1800) ?: return
                try {
                    val drawW = (img.widthPt * RENDER_SCALE).coerceIn(20f, contentW)
                    val aspect = decoded.width.coerceAtLeast(1).toFloat() / decoded.height.coerceAtLeast(1)
                    var drawH = (img.heightPt * RENDER_SCALE).coerceAtLeast(20f)
                    val maxPageBodyH = (contentBottom - mTop) * 0.92f
                    if (drawH > maxPageBodyH) {
                        drawH = maxPageBodyH
                    }
                    val finalW = minOf(drawW, drawH * aspect).coerceAtLeast(20f)
                    val finalH = (finalW / aspect).coerceAtLeast(20f)

                    if (cursorY > mTop && cursorY + finalH > contentBottom) startNewPage()
                    val leftX = when (img.alignment) {
                        OfficeAlign.Center -> mLeft + (contentW - finalW) / 2f
                        OfficeAlign.End -> mLeft + (contentW - finalW)
                        else -> mLeft
                    }
                    canvas.drawBitmap(
                        decoded,
                        null,
                        RectF(leftX, cursorY, leftX + finalW, cursorY + finalH),
                        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
                    )
                    cursorY += finalH + img.spaceAfterPt * RENDER_SCALE
                } finally {
                    if (!decoded.isRecycled) decoded.recycle()
                }
            }

            fun drawTableFlow(table: OfficeTableBlock) {
                ensurePage()
                if (table.rows.isEmpty()) return
                cursorY += table.spaceBeforePt * RENDER_SCALE
                val totalWeight = table.columnWeights.sum().coerceAtLeast(1f)
                val colWidthsPx = table.columnWeights.map { contentW * (it / totalWeight) }
                val headerRows = table.rows.takeWhile { it.isHeader }

                fun drawSingleRow(row: OfficeTableRow, checkPageBreak: Boolean) {
                    val measuredCells = mutableListOf<Triple<OfficeTableCell, Float, Pair<Float, List<Any>>>>()
                    var colIdx = 0
                    var rowH = max(row.minHeightPt * RENDER_SCALE, 14f * RENDER_SCALE)
                    for (cell in row.cells) {
                        val endCol = (colIdx + cell.colSpan).coerceAtMost(colWidthsPx.size)
                        val cellW = colWidthsPx.subList(colIdx, endCol).sum().coerceAtLeast(24f)
                        colIdx = endCol
                        val padH = cell.paddingH * RENDER_SCALE
                        val padV = cell.paddingV * RENDER_SCALE
                        val innerW = (cellW - padH * 2f).coerceAtLeast(16f).roundToInt()

                        val items = mutableListOf<Any>()
                        var totalCellH = 0f
                        cell.blocks.forEach { blk ->
                            when (blk) {
                                is OfficeParagraphBlock -> {
                                    val prefix = blk.listMarker?.let { "$it " }.orEmpty()
                                    val runsWithMarker = if (prefix.isNotEmpty() && blk.runs.isNotEmpty()) {
                                        listOf(blk.runs.first().copy(text = prefix + blk.runs.first().text)) + blk.runs.drop(1)
                                    } else if (prefix.isNotEmpty()) {
                                        listOf(OfficeTextRun(prefix))
                                    } else blk.runs
                                    val spanned = buildSpannable(runsWithMarker, RENDER_SCALE)
                                    val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                                        textSize = (runsWithMarker.firstOrNull()?.fontSizePt ?: 10.5f) * RENDER_SCALE
                                        color = runsWithMarker.firstOrNull()?.colorArgb ?: 0xFF1A1A1A.toInt()
                                    }
                                    val lay = buildStaticLayout(spanned, tp, innerW, blk.alignment, blk.lineSpacingMult)
                                    items += lay
                                    totalCellH += lay.height + 2f * RENDER_SCALE
                                }
                                is OfficeImageBlock -> {
                                    val bmp = decodeSampledBitmap(blk.imageFile, 900)
                                    if (bmp != null) {
                                        val w = minOf(blk.widthPt * RENDER_SCALE, innerW.toFloat()).coerceAtLeast(12f)
                                        val h = w * bmp.height / bmp.width.coerceAtLeast(1)
                                        items += Triple(bmp, w, h)
                                        totalCellH += h + 2f * RENDER_SCALE
                                    }
                                }
                                is OfficeTableBlock -> {
                                    val summary = blk.rows.joinToString("\n") { r ->
                                        r.cells.joinToString(" | ") { c ->
                                            c.blocks.filterIsInstance<OfficeParagraphBlock>()
                                                .joinToString(" ") { p -> p.runs.joinToString("") { it.text } }
                                        }
                                    }
                                    val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9.5f * RENDER_SCALE; color = 0xFF1A1A1A.toInt() }
                                    val lay = buildStaticLayout(SpannableStringBuilder(summary), tp, innerW, OfficeAlign.Start, 1.1f)
                                    items += lay
                                    totalCellH += lay.height + 2f * RENDER_SCALE
                                }
                                OfficePageBreakBlock -> Unit
                            }
                        }
                        rowH = max(rowH, totalCellH + padV * 2f)
                        measuredCells += Triple(cell, cellW, totalCellH to items)
                    }

                    if (checkPageBreak && cursorY > mTop && cursorY + rowH > contentBottom) {
                        measuredCells.forEach { (_, _, pair) ->
                            pair.second.forEach { if (it is Triple<*, *, *>) (it.first as? Bitmap)?.recycle() }
                        }
                        startNewPage()
                        headerRows.forEach { hdr -> drawSingleRow(hdr, checkPageBreak = false) }
                        drawSingleRow(row, checkPageBreak = false)
                        return
                    }

                    var x = mLeft
                    for ((cell, cellW, pair) in measuredCells) {
                        val (totalContentH, items) = pair
                        val padH = cell.paddingH * RENDER_SCALE
                        val padV = cell.paddingV * RENDER_SCALE
                        cell.backgroundArgb?.let { bg ->
                            canvas.drawRect(x, cursorY, x + cellW, cursorY + rowH, Paint().apply { color = bg })
                        }
                        if (cell.borderWidthPt > 0f) {
                            val bp = Paint().apply {
                                style = Paint.Style.STROKE
                                color = cell.borderColorArgb
                                strokeWidth = cell.borderWidthPt * RENDER_SCALE
                            }
                            canvas.drawRect(x, cursorY, x + cellW, cursorY + rowH, bp)
                        }
                        var cy = when (cell.vAlign) {
                            OfficeVAlign.Center -> cursorY + max(padV, (rowH - totalContentH) / 2f)
                            OfficeVAlign.Bottom -> cursorY + max(padV, rowH - padV - totalContentH)
                            OfficeVAlign.Top -> cursorY + padV
                        }
                        canvas.save()
                        canvas.clipRect(x + 1f, cursorY + 1f, x + cellW - 1f, cursorY + rowH - 1f)
                        items.forEach { item ->
                            when (item) {
                                is StaticLayout -> {
                                    canvas.save()
                                    canvas.translate(x + padH, cy)
                                    item.draw(canvas)
                                    canvas.restore()
                                    cy += item.height + 2f * RENDER_SCALE
                                }
                                is Triple<*, *, *> -> {
                                    val bmp = item.first as Bitmap
                                    val iw = item.second as Float
                                    val ih = item.third as Float
                                    canvas.drawBitmap(bmp, null, RectF(x + padH, cy, x + padH + iw, cy + ih), Paint(Paint.FILTER_BITMAP_FLAG))
                                    bmp.recycle()
                                    cy += ih + 2f * RENDER_SCALE
                                }
                            }
                        }
                        canvas.restore()
                        x += cellW
                    }
                    cursorY += rowH
                }

                table.rows.forEach { row -> drawSingleRow(row, checkPageBreak = true) }
                cursorY += table.spaceAfterPt * RENDER_SCALE
            }

            ensurePage()
            for (block in section.blocks) {
                when (block) {
                    OfficePageBreakBlock -> startNewPage()
                    is OfficeParagraphBlock -> drawParagraphFlow(block)
                    is OfficeImageBlock -> drawImageFlow(block)
                    is OfficeTableBlock -> drawTableFlow(block)
                }
            }
            currentPage?.let { pdf.finishPage(it) }
        }
    }

    private fun renderPowerPointDeck(deck: ParsedOfficeDocument.PowerPointDeck, pdf: PdfDocument) {
        deck.slides.forEachIndexed { idx, slide ->
            val pageW = slide.slideWidthPt.roundToInt().coerceAtLeast(200)
            val pageH = slide.slideHeightPt.roundToInt().coerceAtLeast(150)
            val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, idx + 1).create()
            val page = pdf.startPage(pageInfo)
            val canvas = page.canvas
            canvas.scale(1f / RENDER_SCALE, 1f / RENDER_SCALE)
            val scaledW = slide.slideWidthPt * RENDER_SCALE
            val scaledH = slide.slideHeightPt * RENDER_SCALE

            canvas.drawColor(slide.backgroundArgb)
            slide.backgroundImage?.let { bgFile ->
                decodeSampledBitmap(bgFile, 2000)?.let { bmp ->
                    try {
                        canvas.drawBitmap(bmp, null, RectF(0f, 0f, scaledW, scaledH), Paint(Paint.FILTER_BITMAP_FLAG))
                    } finally {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                }
            }

            for (elem in slide.elements) {
                val x = elem.xPt * RENDER_SCALE
                val y = elem.yPt * RENDER_SCALE
                val w = (elem.widthPt * RENDER_SCALE).coerceAtLeast(1f)
                val h = (elem.heightPt * RENDER_SCALE).coerceAtLeast(1f)
                val save = canvas.save()
                if (elem.rotationDeg != 0f) {
                    canvas.rotate(elem.rotationDeg, x + w / 2f, y + h / 2f)
                }
                when (elem) {
                    is SlideShapeElement -> drawSlideShape(canvas, elem, x, y, w, h)
                    is SlideImageElement -> drawSlideImage(canvas, elem, x, y, w, h)
                    is SlideTableElement -> drawSlideTable(canvas, elem.table, x, y, w, h)
                }
                canvas.restoreToCount(save)
            }

            pdf.finishPage(page)
        }
    }

    private fun drawSlideShape(canvas: Canvas, shape: SlideShapeElement, x: Float, y: Float, w: Float, h: Float) {
        val rect = RectF(x, y, x + w, y + h)
        if (shape.kind == SlideShapeKind.Line) {
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = shape.strokeArgb ?: 0xFF475569.toInt()
                strokeWidth = shape.strokeWidthPt * RENDER_SCALE
            }
            canvas.drawLine(x, y, x + w, y + h, linePaint)
            return
        }

        shape.fillArgb?.let { fill ->
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = fill
            }
            when (shape.kind) {
                SlideShapeKind.Ellipse -> canvas.drawOval(rect, fillPaint)
                SlideShapeKind.RoundRect -> {
                    val r = minOf(w, h) * 0.1f
                    canvas.drawRoundRect(rect, r, r, fillPaint)
                }
                else -> canvas.drawRect(rect, fillPaint)
            }
        }
        shape.strokeArgb?.let { stroke ->
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = stroke
                strokeWidth = shape.strokeWidthPt * RENDER_SCALE
            }
            when (shape.kind) {
                SlideShapeKind.Ellipse -> canvas.drawOval(rect, strokePaint)
                SlideShapeKind.RoundRect -> {
                    val r = minOf(w, h) * 0.1f
                    canvas.drawRoundRect(rect, r, r, strokePaint)
                }
                else -> canvas.drawRect(rect, strokePaint)
            }
        }

        if (shape.paragraphs.isEmpty()) return
        val insL = shape.insetLeftPt * RENDER_SCALE
        val insT = shape.insetTopPt * RENDER_SCALE
        val insR = shape.insetRightPt * RENDER_SCALE
        val insB = shape.insetBottomPt * RENDER_SCALE
        val innerW = (w - insL - insR).coerceAtLeast(16f)
        val innerH = (h - insT - insB).coerceAtLeast(12f)

        // Auto-fit font scale so slide text never overflows or overlaps adjacent shapes.
        var fontFactor = shape.fontScalePercent / 100f
        lateinit var laidOut: List<Pair<OfficeParagraphBlock, StaticLayout>>
        var totalHeight = 0f

        for (attempt in 0..8) {
            totalHeight = 0f
            val candidate = mutableListOf<Pair<OfficeParagraphBlock, StaticLayout>>()
            for (para in shape.paragraphs) {
                val indent = para.leftIndentPt.coerceIn(0f, (innerW / RENDER_SCALE) * 0.35f) * RENDER_SCALE
                val paraW = (innerW - indent).coerceAtLeast(12f).roundToInt()
                val scaledRuns = para.runs.map { it.copy(fontSizePt = (it.fontSizePt * fontFactor).coerceAtLeast(5.5f)) }
                val marker = para.listMarker?.let { "$it " }.orEmpty()
                val displayRuns = if (marker.isNotEmpty() && scaledRuns.isNotEmpty()) {
                    listOf(scaledRuns.first().copy(text = marker + scaledRuns.first().text)) + scaledRuns.drop(1)
                } else if (marker.isNotEmpty()) {
                    listOf(OfficeTextRun(marker, fontSizePt = 11f * fontFactor))
                } else scaledRuns

                val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = (displayRuns.firstOrNull()?.fontSizePt ?: (12f * fontFactor)) * RENDER_SCALE
                    color = displayRuns.firstOrNull()?.colorArgb ?: 0xFF1A1A1A.toInt()
                }
                val spanned = buildSpannable(displayRuns, RENDER_SCALE)
                val layout = buildStaticLayout(spanned, tp, paraW, para.alignment, para.lineSpacingMult)
                totalHeight += layout.height + para.spaceAfterPt * RENDER_SCALE * fontFactor
                candidate += para to layout
            }
            laidOut = candidate
            if (totalHeight <= innerH + 2f || fontFactor <= 0.45f) break
            val ratio = (innerH / totalHeight.coerceAtLeast(1f)).coerceIn(0.65f, 0.92f)
            fontFactor *= ratio
        }

        var ty = when (shape.vAlign) {
            OfficeVAlign.Center -> y + insT + max(0f, (innerH - totalHeight) / 2f)
            OfficeVAlign.Bottom -> y + insT + max(0f, innerH - totalHeight)
            OfficeVAlign.Top -> y + insT
        }
        canvas.save()
        canvas.clipRect(x + 1f, y + 1f, x + w - 1f, y + h - 1f)
        for ((para, layout) in laidOut) {
            val indent = para.leftIndentPt.coerceIn(0f, (innerW / RENDER_SCALE) * 0.35f) * RENDER_SCALE
            canvas.save()
            canvas.translate(x + insL + indent, ty)
            layout.draw(canvas)
            canvas.restore()
            ty += layout.height + para.spaceAfterPt * RENDER_SCALE * fontFactor
        }
        canvas.restore()
    }

    private fun drawSlideImage(canvas: Canvas, img: SlideImageElement, x: Float, y: Float, w: Float, h: Float) {
        val bmp = decodeSampledBitmap(img.imageFile, 2000) ?: return
        try {
            val l = (img.cropLeft * bmp.width).roundToInt().coerceIn(0, bmp.width - 1)
            val t = (img.cropTop * bmp.height).roundToInt().coerceIn(0, bmp.height - 1)
            val r = (img.cropRight * bmp.width).roundToInt().coerceIn(l + 1, bmp.width)
            val b = (img.cropBottom * bmp.height).roundToInt().coerceIn(t + 1, bmp.height)
            canvas.drawBitmap(
                bmp,
                Rect(l, t, r, b),
                RectF(x, y, x + w, y + h),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
            )
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun drawSlideTable(canvas: Canvas, table: OfficeTableBlock, x: Float, y: Float, w: Float, h: Float) {
        val totalWeight = table.columnWeights.sum().coerceAtLeast(1f)
        val colWidths = table.columnWeights.map { w * (it / totalWeight) }
        var curY = y
        canvas.save()
        canvas.clipRect(x, y, x + w + 1f, y + h + 1f)
        for (row in table.rows) {
            var colIdx = 0
            var rowH = max(row.minHeightPt * RENDER_SCALE, 14f * RENDER_SCALE)
            val layouts = mutableListOf<Triple<OfficeTableCell, Float, List<StaticLayout>>>()
            for (cell in row.cells) {
                val endCol = (colIdx + cell.colSpan).coerceAtMost(colWidths.size)
                val cellW = colWidths.subList(colIdx, endCol).sum().coerceAtLeast(16f)
                colIdx = endCol
                val pad = 4f * RENDER_SCALE
                val innerW = (cellW - pad * 2f).coerceAtLeast(10f).roundToInt()
                val cellLayouts = cell.blocks.filterIsInstance<OfficeParagraphBlock>().map { p ->
                    val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                        textSize = (p.runs.firstOrNull()?.fontSizePt ?: 10.5f) * RENDER_SCALE
                        color = p.runs.firstOrNull()?.colorArgb ?: 0xFF1A1A1A.toInt()
                    }
                    buildStaticLayout(buildSpannable(p.runs, RENDER_SCALE), tp, innerW, p.alignment, 1.1f)
                }
                val ch = cellLayouts.sumOf { it.height }.toFloat() + pad * 2f
                rowH = max(rowH, ch)
                layouts += Triple(cell, cellW, cellLayouts)
            }
            var cx = x
            for ((cell, cellW, cellLayouts) in layouts) {
                cell.backgroundArgb?.let { bg -> canvas.drawRect(cx, curY, cx + cellW, curY + rowH, Paint().apply { color = bg }) }
                canvas.drawRect(
                    cx, curY, cx + cellW, curY + rowH,
                    Paint().apply { style = Paint.Style.STROKE; color = cell.borderColorArgb; strokeWidth = cell.borderWidthPt * RENDER_SCALE },
                )
                var ty = curY + 4f * RENDER_SCALE
                cellLayouts.forEach { lay ->
                    canvas.save()
                    canvas.translate(cx + 4f * RENDER_SCALE, ty)
                    lay.draw(canvas)
                    canvas.restore()
                    ty += lay.height
                }
                cx += cellW
            }
            curY += rowH
        }
        canvas.restore()
    }

    private fun drawSectionHeaderFooter(canvas: Canvas, section: OfficeSection, pageW: Float, pageH: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF64748B.toInt()
            textSize = 9.5f * RENDER_SCALE
            textAlign = Paint.Align.CENTER
        }
        if (section.headerText.isNotBlank()) {
            canvas.drawText(section.headerText, pageW / 2f, 22f * RENDER_SCALE, paint)
        }
        if (section.footerText.isNotBlank()) {
            canvas.drawText(section.footerText, pageW / 2f, pageH - 16f * RENDER_SCALE, paint)
        }
    }

    private fun buildSpannable(runs: List<OfficeTextRun>, scale: Float): SpannableStringBuilder {
        val ssb = SpannableStringBuilder()
        for (run in runs) {
            if (run.text.isEmpty()) continue
            val start = ssb.length
            ssb.append(run.text)
            val end = ssb.length
            val style = when {
                run.bold && run.italic -> Typeface.BOLD_ITALIC
                run.bold -> Typeface.BOLD
                run.italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
            if (style != Typeface.NORMAL) {
                ssb.setSpan(StyleSpan(style), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (run.monospace) {
                ssb.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            ssb.setSpan(AbsoluteSizeSpan(ceil(run.fontSizePt * scale).toInt(), false), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ssb.setSpan(ForegroundColorSpan(run.colorArgb), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            run.highlightArgb?.let { hl ->
                ssb.setSpan(BackgroundColorSpan(hl), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (run.underline) ssb.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (run.strike) ssb.setSpan(StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (run.superscript) {
                ssb.setSpan(SuperscriptSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(RelativeSizeSpan(0.75f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (run.subscript) {
                ssb.setSpan(SubscriptSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(RelativeSizeSpan(0.75f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return ssb
    }

    private fun buildStaticLayout(
        text: CharSequence,
        paint: TextPaint,
        widthPx: Int,
        align: OfficeAlign,
        lineMult: Float,
    ): StaticLayout {
        val layoutAlign = when (align) {
            OfficeAlign.Center -> Layout.Alignment.ALIGN_CENTER
            OfficeAlign.End -> Layout.Alignment.ALIGN_OPPOSITE
            OfficeAlign.Start, OfficeAlign.Justify -> Layout.Alignment.ALIGN_NORMAL
        }
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx.coerceAtLeast(8))
            .setAlignment(layoutAlign)
            .setLineSpacing(0f, lineMult.coerceIn(0.95f, 2.2f))
            .setIncludePad(false)
        if (align == OfficeAlign.Justify && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            builder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
        }
        return builder.build()
    }

    private fun decodeSampledBitmap(file: File, maxDimension: Int): Bitmap? {
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / sample > maxDimension) sample *= 2
        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            },
        )
    }
}
