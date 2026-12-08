package com.tonerprint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.io.OutputStream
import kotlin.math.abs

/**
 * Builds print PDFs by keeping eligible PDF content as PDF objects. Pages that need
 * destructive pixel processing deliberately fall back to the existing page renderer.
 */
internal object HybridPrintPdfWriter {
    private const val POINTS_PER_MM = 72f / 25.4f

    fun write(
        context: Context,
        pages: List<PageModel>,
        sourcePdf: File?,
        pageRotationsDegrees: List<Float>,
        cancellationRequested: () -> Boolean,
        output: OutputStream,
    ) {
        require(pages.isNotEmpty()) { "There are no pages to print." }
        PDFBoxResourceLoader.init(context.applicationContext)
        val memory = com.tom_roush.pdfbox.io.MemoryUsageSetting.setupTempFileOnly()
        val source = sourcePdf?.takeIf(File::isFile)?.let { PDDocument.load(it, memory) }
        val objectSources = linkedMapOf<String, PDDocument>()
        val destination = PDDocument(memory)
        try {
            val defaultFontFile = listOf(File("/system/fonts/Roboto-Regular.ttf"), File("/system/fonts/RobotoStatic-Regular.ttf"))
                .firstOrNull(File::isFile)
            val textFont = if (defaultFontFile != null && pages.any { page ->
                    page.objects.any { it is TextObject } && !requiresRasterPageProcessing(page)
                }) PDType0Font.load(destination, defaultFontFile) else null
            pages.asSequence().flatMap { it.objects.asSequence() }.filterIsInstance<ImageObject>()
                .filter { it.sourcePdfPageIndex != null }
                .map { it.assetPath }.distinct().forEach { path ->
                    if (sourcePdf?.absolutePath != File(path).absolutePath && File(path).isFile) {
                        objectSources[path] = PDDocument.load(File(path), memory)
                    }
                }
            pages.forEachIndexed { index, page ->
                checkCancelled(cancellationRequested)
                val rotation = pageRotationsDegrees.getOrNull(index) ?: 0f
                val rasterFallback = requiresRasterPageProcessing(page, vectorTextFontAvailable = textFont != null) ||
                    !isVectorBackgroundSafe(page, source)
                val outputPage = if (!rasterFallback && page.sourcePage != null && source != null) {
                    destination.importPage(source.getPage(page.sourcePage))
                } else {
                    PDPage(PDRectangle(page.widthMm * POINTS_PER_MM, page.heightMm * POINTS_PER_MM)).also(destination::addPage)
                }
                val width = page.widthMm * POINTS_PER_MM
                val height = page.heightMm * POINTS_PER_MM
                outputPage.mediaBox = PDRectangle(width, height)
                outputPage.cropBox = PDRectangle(width, height)
                outputPage.rotation = normalizePageRotation(rotation)
                if (rasterFallback) {
                    addRasterizedPage(destination, outputPage, page, sourcePdf, cancellationRequested)
                } else {
                    // TonerPrint's normal output is grayscale. Saturation blending removes color
                    // while retaining the luminosity and the original vector drawing operators.
                    if (page.sourcePage != null && source != null) addGrayscaleOverlay(destination, outputPage, width, height)
                    page.objects.forEach { obj ->
                        checkCancelled(cancellationRequested)
                        when (obj) {
                            is ImageObject -> addImageObject(destination, outputPage, obj, page, source, sourcePdf, objectSources, cancellationRequested)
                            is TextObject -> addTextObject(destination, outputPage, textFont ?: PDType0Font.load(destination, requireNotNull(defaultFontFile)), textForGrayscale(obj), page)
                        }
                    }
                }
            }
            checkCancelled(cancellationRequested)
            destination.save(output)
            output.flush()
        } finally {
            destination.close()
            source?.close()
            objectSources.values.forEach { it.close() }
        }
    }

    private fun isVectorBackgroundSafe(page: PageModel, source: PDDocument?): Boolean {
        val pageIndex = page.sourcePage ?: return true
        val sourcePage = source?.let { if (pageIndex in 0 until it.numberOfPages) it.getPage(pageIndex) else null } ?: return false
        val crop = sourcePage.cropBox
        val media = sourcePage.mediaBox
        // Avoid silently changing pages whose rotation, custom crop origin, or UserUnit needs
        // normalization. Those pages use the mature raster fallback until the PDF geometry path
        // can represent those transforms exactly.
        return sourcePage.rotation % 360 == 0 && abs(sourcePage.userUnit - 1f) < .0001f &&
            abs(crop.lowerLeftX) < .01f && abs(crop.lowerLeftY) < .01f &&
            abs(crop.width - media.width) < .01f && abs(crop.height - media.height) < .01f &&
            sourcePage.annotations.isEmpty() &&
            abs(page.widthMm * POINTS_PER_MM - media.width) < 1f &&
            abs(page.heightMm * POINTS_PER_MM - media.height) < 1f &&
            pageIndex in 0 until (source?.numberOfPages ?: 0)
    }

    private fun addRasterizedPage(
        document: PDDocument,
        pageOut: PDPage,
        page: PageModel,
        sourcePdf: File?,
        cancelled: () -> Boolean,
    ) {
        var bitmap: Bitmap? = null
        val retainedBitmaps = mutableListOf<Bitmap>()
        try {
            bitmap = PrintPageRenderer.render(page, sourcePdf, 300, cancelled, retainedBitmaps)
            checkCancelled(cancelled)
            val image = LosslessFactory.createFromImage(document, bitmap)
            PDPageContentStream(document, pageOut, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
                stream.drawImage(image, 0f, 0f, pageOut.mediaBox.width, pageOut.mediaBox.height)
            }
        } finally {
            bitmap?.let { if (!it.isRecycled) it.recycle() }
            retainedBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun addImageObject(
        document: PDDocument,
        targetPage: PDPage,
        image: ImageObject,
        page: PageModel,
        source: PDDocument?,
        sourcePdf: File?,
        objectSources: Map<String, PDDocument>,
        cancelled: () -> Boolean,
    ) {
        val sourcePageIndex = image.sourcePdfPageIndex
        val objectSource = sourcePageIndex?.let { index ->
            objectSources[image.assetPath] ?: source?.takeIf { sourcePdf?.absolutePath == File(image.assetPath).absolutePath }
        }
        val canKeepPdfObjectVector = sourcePageIndex != null && objectSource != null &&
            sourcePageIndex in 0 until objectSource.numberOfPages &&
            isVectorPageObjectSafe(objectSource, sourcePageIndex) &&
            image.processing.fadePercent == 0 && !image.processing.invert
        if (canKeepPdfObjectVector) {
            val form = com.tom_roush.pdfbox.multipdf.LayerUtility(document).importPageAsForm(objectSource!!, sourcePageIndex!!)
            drawFormObject(document, targetPage, form, image, page)
            // Imported PDF objects also follow TonerPrint's grayscale baseline.
            addObjectGrayscaleOverlay(document, targetPage, image, page)
            return
        }

        checkCancelled(cancelled)
        val sourceBitmap = if (sourcePageIndex != null && sourcePdfFileFor(image) != null) {
            PdfPageStore.renderForPrint(File(image.assetPath), sourcePageIndex, maxOf(1, (image.widthMm * POINTS_PER_MM / 72f * 300).toInt()))
        } else {
            EditableImageAssetStore.decode(image, maxDimension = 5000)
        } ?: return
        var processed: Bitmap? = null
        try {
            processed = kotlinx.coroutines.runBlocking {
                ImageProcessingEngine.processBitmap(sourceBitmap, image.processing, maxDimension = 5000)
            }
            val pdfImage = LosslessFactory.createFromImage(document, processed)
            drawRasterImageObject(document, targetPage, pdfImage, image, page)
        } finally {
            if (processed != null && processed !== sourceBitmap && !processed.isRecycled) processed.recycle()
            if (!sourceBitmap.isRecycled) sourceBitmap.recycle()
        }
    }

    // Kept as a helper so PDF-backed image decoding remains explicit at the call site.
    private fun sourcePdfFileFor(image: ImageObject): File? = image.assetPath.takeIf { image.sourcePdfPageIndex != null }?.let(::File)

    private fun isVectorPageObjectSafe(document: PDDocument, pageIndex: Int): Boolean {
        if (pageIndex !in 0 until document.numberOfPages) return false
        val sourcePage = document.getPage(pageIndex)
        val crop = sourcePage.cropBox
        val media = sourcePage.mediaBox
        return sourcePage.rotation % 360 == 0 && abs(sourcePage.userUnit - 1f) < .0001f &&
            abs(crop.lowerLeftX) < .01f && abs(crop.lowerLeftY) < .01f &&
            abs(crop.width - media.width) < .01f && abs(crop.height - media.height) < .01f &&
            sourcePage.annotations.isEmpty()
    }

    private fun drawFormObject(document: PDDocument, targetPage: PDPage, form: PDFormXObject, image: ImageObject, page: PageModel) {
        val placement = pdfCroppedObjectPlacement(page.heightMm, image.xMm, image.yMm, image.widthMm, image.heightMm, image.crop)
        val visible = placement.visible
        val source = placement.source
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            applyObjectTransform(stream, image, page)
            stream.addRect(visible.left, visible.bottom, visible.width, visible.height); stream.clip()
            stream.setGraphicsStateParameters(PDExtendedGraphicsState().apply { nonStrokingAlphaConstant = image.opacityPercent.coerceIn(0, 100) / 100f })
            stream.transform(Matrix(
                source.width / form.bBox.width, 0f, 0f, source.height / form.bBox.height,
                source.left, source.bottom,
            ))
            stream.drawForm(form)
            stream.restoreGraphicsState()
        }
    }

    private fun drawRasterImageObject(document: PDDocument, targetPage: PDPage, imageObject: PDImageXObject, image: ImageObject, page: PageModel) {
        val placement = pdfCroppedObjectPlacement(page.heightMm, image.xMm, image.yMm, image.widthMm, image.heightMm, image.crop)
        val visible = placement.visible
        val source = placement.source
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            applyObjectTransform(stream, image, page)
            stream.addRect(visible.left, visible.bottom, visible.width, visible.height); stream.clip()
            stream.setGraphicsStateParameters(PDExtendedGraphicsState().apply { nonStrokingAlphaConstant = image.opacityPercent.coerceIn(0, 100) / 100f })
            stream.drawImage(imageObject, source.left, source.bottom, source.width, source.height)
            stream.restoreGraphicsState()
        }
    }

    private fun applyObjectTransform(stream: PDPageContentStream, image: ImageObject, page: PageModel) {
        if (abs(image.rotationDegrees % 360f) < .001f) return
        val centerX = (image.xMm + image.widthMm / 2f) * POINTS_PER_MM
        val centerY = (page.heightMm - image.yMm - image.heightMm / 2f) * POINTS_PER_MM
        stream.transform(Matrix.getRotateInstance(Math.toRadians(-image.rotationDegrees.toDouble()), centerX, centerY))
    }

    private fun addObjectGrayscaleOverlay(document: PDDocument, targetPage: PDPage, image: ImageObject, page: PageModel) {
        val x = image.xMm * POINTS_PER_MM
        val y = (page.heightMm - image.yMm - image.heightMm) * POINTS_PER_MM
        val width = image.widthMm * POINTS_PER_MM
        val height = image.heightMm * POINTS_PER_MM
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState(); applyObjectTransform(stream, image, page)
            stream.addRect(x, y, width, height); stream.clip()
            stream.setGraphicsStateParameters(PDExtendedGraphicsState().apply { blendMode = BlendMode.SATURATION })
            stream.setNonStrokingColor(128, 128, 128); stream.addRect(x, y, width, height); stream.fill()
            stream.restoreGraphicsState()
        }
    }

    private fun addGrayscaleOverlay(document: PDDocument, targetPage: PDPage, width: Float, height: Float) {
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.setGraphicsStateParameters(PDExtendedGraphicsState().apply { blendMode = BlendMode.SATURATION })
            stream.setNonStrokingColor(128, 128, 128); stream.addRect(0f, 0f, width, height); stream.fill()
        }
    }

    private fun textForGrayscale(text: TextObject): TextObject = text.copy(colorArgb = ImageProcessingEngine.grayscaleArgb(text.colorArgb.toInt()).toLong())

    private fun addTextObject(document: PDDocument, targetPage: PDPage, font: PDFont, text: TextObject, page: PageModel) {
        // PDF text remains vector text. A standard sans-serif font is used because editor text
        // uses Android's default sans-serif face and the source Typeface is not stored in the model.
        val boxX = text.xMm * POINTS_PER_MM
        val boxY = (page.heightMm - text.yMm - text.heightMm) * POINTS_PER_MM
        val boxW = text.widthMm * POINTS_PER_MM
        val boxH = text.heightMm * POINTS_PER_MM
        val fontSize = text.fontSizeSp * 72f / 160f
        val color = Color.valueOf(text.colorArgb.toInt())
        val alpha = color.alpha()
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            val radians = Math.toRadians(-text.rotationDegrees.toDouble())
            if (abs(text.rotationDegrees % 360f) >= .001f) stream.transform(Matrix.getRotateInstance(radians, boxX + boxW / 2f, boxY + boxH / 2f))
            stream.addRect(boxX, boxY, boxW, boxH); stream.clip()
            stream.setGraphicsStateParameters(PDExtendedGraphicsState().apply { nonStrokingAlphaConstant = alpha })
            stream.setNonStrokingColor(color.red(), color.green(), color.blue())
            stream.beginText(); stream.setFont(font, fontSize)
            val startX = when (text.alignment) {
                TextAlignment.Center -> boxX + boxW / 2f
                TextAlignment.End -> boxX + boxW
                TextAlignment.Start -> boxX
            }
            val ascent = (font.fontDescriptor.ascent / 1000f).coerceAtLeast(.7f) * fontSize
            val leading = fontSize * 1.2f
            text.text.lines().forEachIndexed { lineIndex, line ->
                val baseline = page.heightMm * POINTS_PER_MM - text.yMm * POINTS_PER_MM - ascent - lineIndex * leading
                if (baseline >= boxY && baseline <= boxY + boxH) {
                val lineWidth = runCatching { font.getStringWidth(line) / 1000f * fontSize }.getOrDefault(0f)
                val lineOffset = when (text.alignment) {
                    TextAlignment.Center -> -lineWidth / 2f
                    TextAlignment.End -> -lineWidth
                    TextAlignment.Start -> 0f
                }
                stream.newLineAtOffset(startX + lineOffset, baseline); stream.showText(line); stream.newLineAtOffset(-(startX + lineOffset), -baseline)
                }
            }
            stream.endText(); stream.restoreGraphicsState()
        }
    }

    private fun normalizePageRotation(degrees: Float): Int {
        val rounded = (degrees / 90f).toInt() * 90
        require(abs(degrees - rounded) < .01f) { "PDF print rotation must be a multiple of 90 degrees." }
        return ((rounded % 360) + 360) % 360
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled()) throw InterruptedException("Printing cancelled")
    }
}
