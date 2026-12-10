package com.tonerprint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.multipdf.LayerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.io.OutputStream
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Builds print PDFs by keeping eligible PDF content, added text, and non-inverting fade
 * operations in the vector/DeviceGray pipeline. Pages requiring pixel inversion or unsupported
 * glyphs fall back to 600 DPI 512-pixel horizontal strip rendering.
 */
internal object HybridPrintPdfWriter {
    private const val POINTS_PER_MM = 72f / 25.4f

    private val CANDIDATE_FONT_FILES = listOf(
        "/system/fonts/Roboto-Regular.ttf",
        "/system/fonts/RobotoStatic-Regular.ttf",
        "/system/fonts/NotoSans-Regular.ttf",
        "/system/fonts/DroidSans.ttf",
    )

    fun write(
        context: Context,
        pages: List<PageModel>,
        sourcePdf: File?,
        pageRotationsDegrees: List<Float>,
        cancellationRequested: () -> Boolean,
        output: OutputStream,
        pageNumberConfig: PageNumberConfig = PageNumberConfig(),
        resolvedPageNumbers: List<Int?> = emptyList(),
    ) {
        require(pages.isNotEmpty()) { "There are no pages to print." }
        PDFBoxResourceLoader.init(context.applicationContext)
        val memory = com.tom_roush.pdfbox.io.MemoryUsageSetting.setupTempFileOnly()
        val source = sourcePdf?.takeIf(File::isFile)?.let { PDDocument.load(it, memory) }
        val objectSources = linkedMapOf<String, PDDocument>()
        val destination = PDDocument(memory)
        try {
            val pageNumbers1Based = pages.indices.map { index ->
                if (index in resolvedPageNumbers.indices) resolvedPageNumbers[index] else index + 1
            }
            val overlayTextsByPage = pages.mapIndexed { index, page ->
                resolvePageOverlayTextObjects(page, pageNumbers1Based[index], pageNumberConfig)
            }
            val defaultFontFile = CANDIDATE_FONT_FILES.map(::File).firstOrNull(File::isFile)
            val needsVectorTextFont = defaultFontFile != null && pages.indices.any { index ->
                val page = pages[index]
                val overlays = overlayTextsByPage[index]
                (page.objects.any { it is TextObject } || overlays.isNotEmpty() || page.watermark?.isActive == true) &&
                    !requiresRasterPageFallback(page, vectorTextFontAvailable = true, extraOverlayTexts = overlays)
            }
            val textFont = if (needsVectorTextFont) PDType0Font.load(destination, defaultFontFile!!) else null

            pages.asSequence()
                .flatMap { it.objects.asSequence() }
                .filterIsInstance<ImageObject>()
                .filter { it.sourcePdfPageIndex != null }
                .map { it.assetPath }
                .distinct()
                .forEach { path ->
                    if (sourcePdf?.absolutePath != File(path).absolutePath && File(path).isFile) {
                        objectSources[path] = PDDocument.load(File(path), memory)
                    }
                }

            val layerUtilitiesByFade = linkedMapOf<Int, MutableMap<PDDocument, LayerUtility>>()
            val normalizationContextsByFade = linkedMapOf<Int, PdfNormalizationContext>()
            fun layerUtilityFor(sourceDoc: PDDocument, fadePercent: Int): LayerUtility =
                layerUtilitiesByFade.getOrPut(fadePercent) { IdentityHashMap() }
                    .getOrPut(sourceDoc) { LayerUtility(destination) }
            fun normalizationContextFor(fadePercent: Int): PdfNormalizationContext =
                normalizationContextsByFade.getOrPut(fadePercent) { PdfNormalizationContext() }

            pages.forEachIndexed { index, page ->
                checkCancelled(cancellationRequested)
                val rotation = pageRotationsDegrees.getOrNull(index) ?: 0f
                val pageNum = pageNumbers1Based[index]
                val overlayTexts = overlayTextsByPage[index]
                val width = page.widthMm * POINTS_PER_MM
                val height = page.heightMm * POINTS_PER_MM
                val canVectorBackground = isVectorBackgroundSafe(page, source)
                val rasterFallback = requiresRasterPageFallback(
                    page = page,
                    vectorTextFontAvailable = textFont != null,
                    extraOverlayTexts = overlayTexts,
                ) || !canVectorBackground

                if (rasterFallback) {
                    val outputPage = PDPage(PDRectangle(width, height)).also(destination::addPage)
                    outputPage.mediaBox = PDRectangle(width, height)
                    outputPage.cropBox = PDRectangle(width, height)
                    outputPage.rotation = normalizePageRotation(rotation)
                    addRasterizedPage(
                        document = destination,
                        pageOut = outputPage,
                        page = page,
                        sourcePdf = sourcePdf,
                        pageNumber1Based = pageNum,
                        pageNumberConfig = pageNumberConfig,
                        cancelled = cancellationRequested,
                    )
                } else {
                    val outputPage = writeVectorBackground(
                        destination = destination,
                        page = page,
                        source = source,
                        width = width,
                        height = height,
                        layerUtility = source?.let { layerUtilityFor(it, 0) },
                        normalizationContext = normalizationContextFor(0),
                    )
                    outputPage.mediaBox = PDRectangle(width, height)
                    outputPage.cropBox = PDRectangle(width, height)
                    outputPage.rotation = normalizePageRotation(rotation)

                    page.objects.forEach { obj ->
                        checkCancelled(cancellationRequested)
                        when (obj) {
                            is ImageObject -> addImageObject(
                                document = destination,
                                targetPage = outputPage,
                                image = obj,
                                page = page,
                                source = source,
                                sourcePdf = sourcePdf,
                                objectSources = objectSources,
                                layerUtilityProvider = { doc, fade -> layerUtilityFor(doc, fade) },
                                normalizationContextProvider = { fade -> normalizationContextFor(fade) },
                                cancelled = cancellationRequested,
                            )
                            is TextObject -> addTextObject(
                                destination, outputPage, requireNotNull(textFont), textForGrayscale(obj), page,
                            )
                            is HideAreaObject -> addHideAreaObject(destination, outputPage, obj, page)
                        }
                    }

                    if (page.strokes.isNotEmpty()) {
                        addDrawStrokes(destination, outputPage, page.strokes, page)
                    }
                    overlayTexts.forEach { overlay ->
                        addTextObject(
                            destination, outputPage, requireNotNull(textFont), textForGrayscale(overlay), page,
                        )
                    }
                    page.watermark?.takeIf { it.isActive }?.let { watermark ->
                        addWatermarkObject(destination, outputPage, requireNotNull(textFont), watermark, page)
                    }

                    // Non-inverting page/region Fade maps algebraically to a white alpha overlay:
                    // G * (1 - F) + 255 * F = G + (255 - G) * F, preserving vector crispness.
                    page.pageProcessing?.let { params ->
                        if (!params.invert && params.fadePercent > 0) {
                            addWhiteFadeOverlay(destination, outputPage, 0f, 0f, width, height, params.fadePercent)
                        }
                    }
                    page.regionProcessing.entries.forEach { (regionId, params) ->
                        if (!params.invert && params.fadePercent > 0) {
                            val region = page.regions.firstOrNull { it.id == regionId } ?: return@forEach
                            val norm = region.normalized(page.widthMm, page.heightMm)
                            val rx = norm.left * width
                            val rw = (norm.right - norm.left) * width
                            val rh = (norm.bottom - norm.top) * height
                            val ry = height - norm.bottom * height
                            addWhiteFadeOverlay(destination, outputPage, rx, ry, rw, rh, params.fadePercent)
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

    private fun writeVectorBackground(
        destination: PDDocument,
        page: PageModel,
        source: PDDocument?,
        width: Float,
        height: Float,
        layerUtility: LayerUtility?,
        normalizationContext: PdfNormalizationContext,
    ): PDPage {
        val pageIndex = page.sourcePage
        if (pageIndex == null || source == null) {
            return PDPage(PDRectangle(width, height)).also(destination::addPage)
        }
        val sourcePage = source.getPage(pageIndex)
        val crop = sourcePage.cropBox
        val sourceRotation = ((sourcePage.rotation % 360) + 360) % 360
        val exactMatch = sourceRotation == 0 &&
            abs(crop.lowerLeftX) < 0.01f &&
            abs(crop.lowerLeftY) < 0.01f &&
            abs(width - crop.width) < 1f &&
            abs(height - crop.height) < 1f

        if (exactMatch) {
            val imported = destination.importPage(sourcePage)
            imported.annotations = emptyList()
            val outcome = PdfVectorGrayscaleNormalizer.normalizePage(destination, imported, context = normalizationContext)
            if (outcome == GrayscaleNormalizationOutcome.NEEDS_SATURATION_OVERLAY) {
                addGrayscaleOverlay(destination, imported, width, height)
            }
            return imported
        }

        val outputPage = PDPage(PDRectangle(width, height)).also(destination::addPage)
        val form = (layerUtility ?: LayerUtility(destination)).importPageAsForm(source, pageIndex)
        val outcome = PdfVectorGrayscaleNormalizer.normalizeForm(destination, form, context = normalizationContext)
        PDPageContentStream(destination, outputPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            stream.addRect(0f, 0f, width, height)
            stream.clip()
            stream.transform(buildFormPlacementMatrix(form.bBox, sourceRotation, 0f, 0f, width, height))
            stream.drawForm(form)
            stream.restoreGraphicsState()
        }
        if (outcome == GrayscaleNormalizationOutcome.NEEDS_SATURATION_OVERLAY) {
            addGrayscaleOverlay(destination, outputPage, width, height)
        }
        return outputPage
    }

    private fun isVectorBackgroundSafe(page: PageModel, source: PDDocument?): Boolean {
        val pageIndex = page.sourcePage ?: return true
        val sourcePage = source?.let {
            if (pageIndex in 0 until it.numberOfPages) it.getPage(pageIndex) else null
        } ?: return false
        val crop = sourcePage.cropBox
        return abs(sourcePage.userUnit - 1f) < 0.0001f &&
            crop.width > 0.1f &&
            crop.height > 0.1f &&
            !PdfVectorGrayscaleNormalizer.hasVisiblePrintableAnnotations(sourcePage)
    }

    private fun addRasterizedPage(
        document: PDDocument,
        pageOut: PDPage,
        page: PageModel,
        sourcePdf: File?,
        pageNumber1Based: Int?,
        pageNumberConfig: PageNumberConfig,
        cancelled: () -> Boolean,
    ) {
        val pageW = pageOut.mediaBox.width
        val pageH = pageOut.mediaBox.height
        PDPageContentStream(document, pageOut, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            PrintPageRenderer.renderToStrips(
                page = page,
                backgroundPdf = sourcePdf,
                dpi = PRINT_RASTER_DPI,
                cancelled = cancelled,
                pageNumber1Based = pageNumber1Based,
                pageNumberConfig = pageNumberConfig,
            ) { stripBitmap, stripTop, stripHeight, widthPx, heightPx ->
                val stripBytes = extractStripGrayscaleBytes(stripBitmap, widthPx, stripHeight)
                val stripImage = PdfVectorGrayscaleNormalizer.createDeviceGrayImage(document, stripBytes, widthPx, stripHeight)
                val pdfY = pageH - (stripTop + stripHeight).toFloat() / heightPx * pageH
                val pdfH = stripHeight.toFloat() / heightPx * pageH
                stream.drawImage(stripImage, 0f, pdfY, pageW, pdfH)
            }
        }
    }

    private fun extractStripGrayscaleBytes(stripBitmap: Bitmap, width: Int, stripHeight: Int): ByteArray {
        val row = IntArray(width)
        val bytes = ByteArray(width * stripHeight)
        var offset = 0
        for (y in 0 until stripHeight) {
            stripBitmap.getPixels(row, 0, width, 0, y, width, 1)
            for (x in 0 until width) {
                bytes[offset++] = (row[x] and 0xFF).toByte()
            }
        }
        return bytes
    }

    private fun addImageObject(
        document: PDDocument,
        targetPage: PDPage,
        image: ImageObject,
        page: PageModel,
        source: PDDocument?,
        sourcePdf: File?,
        objectSources: Map<String, PDDocument>,
        layerUtilityProvider: (PDDocument, Int) -> LayerUtility,
        normalizationContextProvider: (Int) -> PdfNormalizationContext,
        cancelled: () -> Boolean,
    ) {
        val sourcePageIndex = image.sourcePdfPageIndex
        val objectSource = sourcePageIndex?.let {
            objectSources[image.assetPath] ?: source?.takeIf { sourcePdf?.absolutePath == File(image.assetPath).absolutePath }
        }
        val canKeepPdfObjectVector = sourcePageIndex != null && objectSource != null &&
            sourcePageIndex in 0 until objectSource.numberOfPages &&
            isVectorPageObjectSafe(objectSource, sourcePageIndex) &&
            !image.processing.invert

        if (canKeepPdfObjectVector) {
            val srcPage = objectSource!!.getPage(sourcePageIndex!!)
            val sourceRotation = ((srcPage.rotation % 360) + 360) % 360
            val fade = image.processing.fadePercent.coerceIn(0, 100)
            val form = layerUtilityProvider(objectSource, fade).importPageAsForm(objectSource, sourcePageIndex)
            val outcome = PdfVectorGrayscaleNormalizer.normalizeForm(
                document = document,
                form = form,
                fadePercent = fade,
                context = normalizationContextProvider(fade),
            )
            if (outcome == GrayscaleNormalizationOutcome.NORMALIZED) {
                drawFormObject(document, targetPage, form, sourceRotation, image, page)
                return
            }
            if (fade == 0 || image.opacityPercent == 100) {
                drawFormObject(document, targetPage, form, sourceRotation, image, page)
                addObjectGrayscaleOverlay(document, targetPage, image, page)
                if (fade > 0) {
                    addObjectFadeOverlay(document, targetPage, image, page, fade)
                }
                return
            }
        }

        checkCancelled(cancelled)
        val targetW = (image.widthMm / 25.4f * PRINT_RASTER_DPI).roundToInt().coerceIn(1, 6000)
        val targetH = (image.heightMm / 25.4f * PRINT_RASTER_DPI).roundToInt().coerceIn(1, 6000)
        val sourceBitmap = if (sourcePageIndex != null && sourcePdfFileFor(image) != null) {
            PdfPageStore.renderRegionForPrint(File(image.assetPath), sourcePageIndex, image.crop, targetW, targetH)
        } else {
            ImageAssetStore.decodeRegionForPrint(
                path = image.assetPath,
                crop = image.crop,
                sourceWidth = image.sourceWidth,
                sourceHeight = image.sourceHeight,
                targetWidthPx = targetW,
                targetHeightPx = targetH,
            )
        } ?: return

        var processed: Bitmap? = null
        try {
            processed = ImageProcessingEngine.processBitmapInPlace(sourceBitmap, image.processing, cancelled = cancelled)
            val grayBytes = PdfVectorGrayscaleNormalizer.isPureDeviceGrayBitmap(processed)
            val pdfImage = if (grayBytes != null) {
                PdfVectorGrayscaleNormalizer.createDeviceGrayImage(document, grayBytes, processed.width, processed.height)
            } else {
                LosslessFactory.createFromImage(document, processed)
            }
            drawCroppedRasterImageObject(document, targetPage, pdfImage, image, page)
        } finally {
            if (processed != null && processed !== sourceBitmap && !processed.isRecycled) processed.recycle()
            if (!sourceBitmap.isRecycled) sourceBitmap.recycle()
        }
    }

    private fun sourcePdfFileFor(image: ImageObject): File? =
        image.assetPath.takeIf { image.sourcePdfPageIndex != null }?.let(::File)

    private fun isVectorPageObjectSafe(document: PDDocument, pageIndex: Int): Boolean {
        if (pageIndex !in 0 until document.numberOfPages) return false
        val sourcePage = document.getPage(pageIndex)
        val crop = sourcePage.cropBox
        return abs(sourcePage.userUnit - 1f) < 0.0001f &&
            crop.width > 0.1f &&
            crop.height > 0.1f &&
            !PdfVectorGrayscaleNormalizer.hasVisiblePrintableAnnotations(sourcePage)
    }

    private fun drawFormObject(
        document: PDDocument,
        targetPage: PDPage,
        form: PDFormXObject,
        sourceRotationDegrees: Int,
        image: ImageObject,
        page: PageModel,
    ) {
        val placement = pdfCroppedObjectPlacement(page.heightMm, image.xMm, image.yMm, image.widthMm, image.heightMm, image.crop)
        val visible = placement.visible
        val source = placement.source
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            applyObjectTransform(stream, image, page)
            stream.addRect(visible.left, visible.bottom, visible.width, visible.height)
            stream.clip()
            stream.setGraphicsStateParameters(
                PDExtendedGraphicsState().apply { nonStrokingAlphaConstant = image.opacityPercent.coerceIn(0, 100) / 100f },
            )
            stream.transform(buildFormPlacementMatrix(form.bBox, sourceRotationDegrees, source.left, source.bottom, source.width, source.height))
            stream.drawForm(form)
            stream.restoreGraphicsState()
        }
    }

    private fun buildFormPlacementMatrix(
        bBox: PDRectangle,
        rotationDegrees: Int,
        targetLeft: Float,
        targetBottom: Float,
        targetWidth: Float,
        targetHeight: Float,
    ): Matrix {
        val llx = bBox.lowerLeftX
        val lly = bBox.lowerLeftY
        val cw = bBox.width.coerceAtLeast(0.001f)
        val ch = bBox.height.coerceAtLeast(0.001f)
        val rot = ((rotationDegrees % 360) + 360) % 360
        // Affine matrix mapping form bBox [llx..llx+cw, lly..lly+ch] with PDF /Rotate to target rect.
        return when (rot) {
            90 -> {
                val sx = targetWidth / ch
                val sy = targetHeight / cw
                // (x, y) -> (targetLeft + (y - lly) * sx, targetBottom + (cw - (x - llx)) * sy)
                Matrix(0f, -sy, sx, 0f, targetLeft - lly * sx, targetBottom + (cw + llx) * sy)
            }
            180 -> {
                val sx = targetWidth / cw
                val sy = targetHeight / ch
                // (x, y) -> (targetLeft + (cw - (x - llx)) * sx, targetBottom + (ch - (y - lly)) * sy)
                Matrix(-sx, 0f, 0f, -sy, targetLeft + (cw + llx) * sx, targetBottom + (ch + lly) * sy)
            }
            270 -> {
                val sx = targetWidth / ch
                val sy = targetHeight / cw
                // (x, y) -> (targetLeft + (ch - (y - lly)) * sx, targetBottom + (x - llx) * sy)
                Matrix(0f, sy, -sx, 0f, targetLeft + (ch + lly) * sx, targetBottom - llx * sy)
            }
            else -> {
                val sx = targetWidth / cw
                val sy = targetHeight / ch
                Matrix(sx, 0f, 0f, sy, targetLeft - llx * sx, targetBottom - lly * sy)
            }
        }
    }

    private fun drawCroppedRasterImageObject(
        document: PDDocument,
        targetPage: PDPage,
        imageObject: com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject,
        image: ImageObject,
        page: PageModel,
    ) {
        val placement = pdfCroppedObjectPlacement(page.heightMm, image.xMm, image.yMm, image.widthMm, image.heightMm, image.crop)
        val visible = placement.visible
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            applyObjectTransform(stream, image, page)
            stream.addRect(visible.left, visible.bottom, visible.width, visible.height)
            stream.clip()
            stream.setGraphicsStateParameters(
                PDExtendedGraphicsState().apply { nonStrokingAlphaConstant = image.opacityPercent.coerceIn(0, 100) / 100f },
            )
            stream.drawImage(imageObject, visible.left, visible.bottom, visible.width, visible.height)
            stream.restoreGraphicsState()
        }
    }

    private fun applyObjectTransform(stream: PDPageContentStream, obj: EditableObject, page: PageModel) {
        if (abs(obj.rotationDegrees % 360f) < 0.001f) return
        val centerX = (obj.xMm + obj.widthMm / 2f) * POINTS_PER_MM
        val centerY = (page.heightMm - obj.yMm - obj.heightMm / 2f) * POINTS_PER_MM
        stream.transform(Matrix.getRotateInstance(Math.toRadians(-obj.rotationDegrees.toDouble()), centerX, centerY))
    }

    private fun addHideAreaObject(document: PDDocument, targetPage: PDPage, hide: HideAreaObject, page: PageModel) {
        if (hide.style == HideAreaStyle.PixelBlur) return
        val x = hide.xMm * POINTS_PER_MM
        val y = (page.heightMm - hide.yMm - hide.heightMm) * POINTS_PER_MM
        val width = hide.widthMm * POINTS_PER_MM
        val height = hide.heightMm * POINTS_PER_MM
        val gray = if (hide.style == HideAreaStyle.Black) 0f else 1f
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            applyObjectTransform(stream, hide, page)
            stream.setNonStrokingColor(gray)
            stream.addRect(x, y, width, height)
            stream.fill()
            stream.restoreGraphicsState()
        }
    }

    private fun addDrawStrokes(document: PDDocument, targetPage: PDPage, strokes: List<DrawStroke>, page: PageModel) {
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            strokes.forEach { stroke ->
                val pts = stroke.points
                if (pts.isEmpty()) return@forEach
                val lineW = (stroke.thicknessMm * POINTS_PER_MM).coerceAtLeast(0.5f)
                val gray = PdfVectorGrayscaleNormalizer.argbToDeviceGrayFloat(stroke.colorArgb.toInt())
                stream.saveGraphicsState()
                if (stroke.tool == StrokeTool.Highlighter) {
                    stream.setGraphicsStateParameters(
                        PDExtendedGraphicsState().apply {
                            blendMode = BlendMode.MULTIPLY
                            strokingAlphaConstant = 0.30f
                            nonStrokingAlphaConstant = 0.30f
                        },
                    )
                }
                stream.setStrokingColor(gray)
                stream.setNonStrokingColor(gray)
                stream.setLineWidth(lineW)
                stream.setLineCapStyle(1)
                stream.setLineJoinStyle(1)
                if (pts.size == 1) {
                    val px = pts[0].xMm * POINTS_PER_MM
                    val py = (page.heightMm - pts[0].yMm) * POINTS_PER_MM
                    stream.moveTo(px, py)
                    stream.lineTo(px + 0.01f, py)
                    stream.stroke()
                } else {
                    stream.moveTo(pts[0].xMm * POINTS_PER_MM, (page.heightMm - pts[0].yMm) * POINTS_PER_MM)
                    for (i in 1 until pts.size) {
                        stream.lineTo(pts[i].xMm * POINTS_PER_MM, (page.heightMm - pts[i].yMm) * POINTS_PER_MM)
                    }
                    stream.stroke()
                }
                stream.restoreGraphicsState()
            }
        }
    }

    private fun addObjectGrayscaleOverlay(document: PDDocument, targetPage: PDPage, image: ImageObject, page: PageModel) {
        val x = image.xMm * POINTS_PER_MM
        val y = (page.heightMm - image.yMm - image.heightMm) * POINTS_PER_MM
        val width = image.widthMm * POINTS_PER_MM
        val height = image.heightMm * POINTS_PER_MM
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            applyObjectTransform(stream, image, page)
            stream.addRect(x, y, width, height)
            stream.clip()
            stream.setGraphicsStateParameters(PDExtendedGraphicsState().apply { blendMode = BlendMode.SATURATION })
            stream.setNonStrokingColor(0.5f)
            stream.addRect(x, y, width, height)
            stream.fill()
            stream.restoreGraphicsState()
        }
    }

    private fun addObjectFadeOverlay(
        document: PDDocument,
        targetPage: PDPage,
        image: ImageObject,
        page: PageModel,
        fadePercent: Int,
    ) {
        val alpha = fadePercent.coerceIn(0, 100) / 100f
        if (alpha <= 0f) return
        val x = image.xMm * POINTS_PER_MM
        val y = (page.heightMm - image.yMm - image.heightMm) * POINTS_PER_MM
        val width = image.widthMm * POINTS_PER_MM
        val height = image.heightMm * POINTS_PER_MM
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            applyObjectTransform(stream, image, page)
            stream.addRect(x, y, width, height)
            stream.clip()
            stream.setGraphicsStateParameters(
                PDExtendedGraphicsState().apply {
                    blendMode = BlendMode.NORMAL
                    nonStrokingAlphaConstant = alpha
                },
            )
            stream.setNonStrokingColor(1f)
            stream.addRect(x, y, width, height)
            stream.fill()
            stream.restoreGraphicsState()
        }
    }

    private fun addGrayscaleOverlay(document: PDDocument, targetPage: PDPage, width: Float, height: Float) {
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.setGraphicsStateParameters(PDExtendedGraphicsState().apply { blendMode = BlendMode.SATURATION })
            stream.setNonStrokingColor(0.5f)
            stream.addRect(0f, 0f, width, height)
            stream.fill()
        }
    }

    private fun addWhiteFadeOverlay(
        document: PDDocument,
        targetPage: PDPage,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        fadePercent: Int,
    ) {
        val alpha = fadePercent.coerceIn(0, 100) / 100f
        if (alpha <= 0f || width <= 0f || height <= 0f) return
        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            stream.setGraphicsStateParameters(
                PDExtendedGraphicsState().apply {
                    blendMode = BlendMode.NORMAL
                    nonStrokingAlphaConstant = alpha
                },
            )
            stream.setNonStrokingColor(1f)
            stream.addRect(x, y, width, height)
            stream.fill()
            stream.restoreGraphicsState()
        }
    }

    private fun textForGrayscale(text: TextObject): TextObject =
        text.copy(colorArgb = ImageProcessingEngine.grayscaleArgb(text.colorArgb.toInt()).toLong())

    private fun addTextObject(document: PDDocument, targetPage: PDPage, font: PDFont, text: TextObject, page: PageModel) {
        val boxX = text.xMm * POINTS_PER_MM
        val boxY = (page.heightMm - text.yMm - text.heightMm) * POINTS_PER_MM
        val boxW = text.widthMm * POINTS_PER_MM
        val boxH = text.heightMm * POINTS_PER_MM
        val fontSize = text.fontSizeSp * 72f / 160f
        val argb = text.colorArgb.toInt()
        val alpha = (argb ushr 24 and 255) / 255f
        val gray = PdfVectorGrayscaleNormalizer.argbToDeviceGrayFloat(argb)
        val sanitized = text.text.replace("\r\n", "\n").replace('\r', '\n').replace("\t", "    ")

        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            val radians = Math.toRadians(-text.rotationDegrees.toDouble())
            if (abs(text.rotationDegrees % 360f) >= 0.001f) {
                stream.transform(Matrix.getRotateInstance(radians, boxX + boxW / 2f, boxY + boxH / 2f))
            }
            stream.addRect(boxX, boxY, boxW, boxH)
            stream.clip()
            stream.setGraphicsStateParameters(PDExtendedGraphicsState().apply { nonStrokingAlphaConstant = alpha })
            stream.setNonStrokingColor(gray)
            stream.beginText()
            stream.setFont(font, fontSize)
            val startX = when (text.alignment) {
                TextAlignment.Center -> boxX + boxW / 2f
                TextAlignment.End -> boxX + boxW
                TextAlignment.Start -> boxX
            }
            val ascent = ((font.fontDescriptor?.ascent ?: 750f) / 1000f).coerceAtLeast(0.7f) * fontSize
            val leading = fontSize * 1.2f
            var lineIndex = 0
            for (paragraph in sanitized.split('\n')) {
                val wrapped = wrapLines(paragraph) { candidate ->
                    runCatching { font.getStringWidth(candidate) / 1000f * fontSize <= boxW }.getOrDefault(true)
                }
                for (line in wrapped) {
                    val baseline = page.heightMm * POINTS_PER_MM - text.yMm * POINTS_PER_MM - ascent - lineIndex * leading
                    if (baseline >= boxY && baseline <= boxY + boxH && line.isNotEmpty()) {
                        val lineWidth = runCatching { font.getStringWidth(line) / 1000f * fontSize }.getOrDefault(0f)
                        val lineOffset = when (text.alignment) {
                            TextAlignment.Center -> -lineWidth / 2f
                            TextAlignment.End -> -lineWidth
                            TextAlignment.Start -> 0f
                        }
                        stream.setTextMatrix(Matrix.getTranslateInstance(startX + lineOffset, baseline))
                        runCatching { stream.showText(line) }
                    }
                    lineIndex++
                }
            }
            stream.endText()
            stream.restoreGraphicsState()
        }
    }

    private fun addWatermarkObject(
        document: PDDocument,
        targetPage: PDPage,
        font: PDFont,
        watermark: WatermarkConfig,
        page: PageModel,
    ) {
        val pageWidthPt = page.widthMm * POINTS_PER_MM
        val pageHeightPt = page.heightMm * POINTS_PER_MM
        val centerX = pageWidthPt / 2f
        val centerY = pageHeightPt / 2f
        val fontSize = watermark.fontSizePt.coerceIn(16f, 120f)
        val alpha = watermark.opacityPercent.coerceIn(5, 65) / 100f
        val gray = PdfVectorGrayscaleNormalizer.argbToDeviceGrayFloat(
            ImageProcessingEngine.grayscaleArgb(watermark.colorArgb.toInt()),
        )
        val sanitized = watermark.text.trim().replace("\r\n", "\n").replace('\r', '\n')
        if (sanitized.isEmpty()) return
        val maxLineWidthPt = pageWidthPt * 1.25f
        val lines = sanitized.split('\n').flatMap { paragraph ->
            wrapLines(paragraph) { candidate ->
                runCatching { font.getStringWidth(candidate) / 1000f * fontSize <= maxLineWidthPt }.getOrDefault(true)
            }
        }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return

        val ascent = ((font.fontDescriptor?.ascent ?: 750f) / 1000f).coerceAtLeast(0.7f) * fontSize
        val descent = abs((font.fontDescriptor?.descent ?: -220f) / 1000f) * fontSize
        val lineHeight = fontSize * 1.18f
        val totalHeight = (lines.size - 1) * lineHeight + ascent + descent
        val firstBaseline = centerY + totalHeight / 2f - ascent

        PDPageContentStream(document, targetPage, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            if (abs(watermark.rotationDegrees % 360f) >= 0.001f) {
                stream.transform(Matrix.getRotateInstance(Math.toRadians(-watermark.rotationDegrees.toDouble()), centerX, centerY))
            }
            stream.setGraphicsStateParameters(
                PDExtendedGraphicsState().apply {
                    blendMode = BlendMode.MULTIPLY
                    nonStrokingAlphaConstant = alpha
                },
            )
            stream.setNonStrokingColor(gray)
            stream.beginText()
            stream.setFont(font, fontSize)
            lines.forEachIndexed { index, line ->
                val lineWidth = runCatching { font.getStringWidth(line) / 1000f * fontSize }.getOrDefault(0f)
                val baseline = firstBaseline - index * lineHeight
                stream.setTextMatrix(Matrix.getTranslateInstance(centerX - lineWidth / 2f, baseline))
                runCatching { stream.showText(line) }
            }
            stream.endText()
            stream.restoreGraphicsState()
        }
    }

    private fun normalizePageRotation(degrees: Float): Int {
        val rounded = (degrees / 90f).toInt() * 90
        require(abs(degrees - rounded) < 0.01f) { "PDF print rotation must be a multiple of 90 degrees." }
        return ((rounded % 360) + 360) % 360
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled()) throw InterruptedException("Printing cancelled")
    }
}
