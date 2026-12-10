package com.tonerprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrintGeometryTest {
    @Test fun a4At300DpiUsesExpectedPixelAndPhysicalPdfPointDimensions() {
        assertEquals(PrintPagePixels(2480, 3508), printPagePixels(210f, 297f))
        assertEquals(PrintPagePixels(3508, 2480), printPagePixels(297f, 210f))
        assertEquals(PdfPointSize(595, 842), pdfPointSize(210f, 297f))
        assertEquals(PdfPointSize(842, 595), pdfPointSize(297f, 210f))
    }

    @Test fun pageSelectionClipsRequestedRangesPreservesOrderAndSupportsDisjointRanges() {
        assertEquals(listOf(0, 1, 2, 5, 6), requestedPrintPages(7, listOf(0..2, 5..8)))
        assertEquals(emptyList<Int>(), requestedPrintPages(0, listOf(0..Int.MAX_VALUE)))
    }

    @Test fun hybridRendererKeepsUnprocessedTextAndPdfPagesVectorEligible() {
        val page = PageModel(sourcePage = 0, widthMm = 210f, heightMm = 297f, objects = listOf(
            TextObject(text = "Sharp vector text", xMm = 12f, yMm = 20f),
        ))
        assertEquals(false, requiresRasterPageProcessing(page))
        assertEquals(true, requiresRasterPageProcessing(page.copy(pageProcessing = ProcessingParameters(fadePercent = 20))))
        assertEquals(true, requiresRasterPageProcessing(page.copy(regionProcessing = mapOf("region" to ProcessingParameters(invert = true)))))
    }

    @Test fun unsupportedUnicodeTextUsesExistingRasterPathInsteadOfLosingGlyphs() {
        val hindi = PageModel(objects = listOf(TextObject(text = "नमस्ते", xMm = 10f, yMm = 10f)))
        assertEquals(true, requiresRasterPageProcessing(hindi))
        assertEquals(true, requiresRasterPageFallback(hindi))
    }

    @Test fun nonInvertingFadeAndMultilineTextStayVectorEligibleWhileInvertUses600DpiFallback() {
        val multiline = PageModel(
            sourcePage = 0,
            objects = listOf(TextObject(text = "Line 1\nLine 2\tTabbed", xMm = 12f, yMm = 20f)),
        )
        assertEquals(false, requiresRasterPageFallback(multiline))
        assertEquals(false, requiresRasterPageFallback(multiline.copy(pageProcessing = ProcessingParameters(fadePercent = 40, invert = false))))
        assertEquals(false, requiresRasterPageFallback(multiline.copy(regionProcessing = mapOf("r1" to ProcessingParameters(fadePercent = 30, invert = false)))))
        assertEquals(true, requiresRasterPageFallback(multiline.copy(pageProcessing = ProcessingParameters(fadePercent = 0, invert = true))))
        assertEquals(true, requiresRasterPageFallback(multiline.copy(regionProcessing = mapOf("r1" to ProcessingParameters(fadePercent = 20, invert = true)))))
        assertEquals(PrintPagePixels(4961, 7016), printPagePixels(210f, 297f, PRINT_RASTER_DPI))
    }

    @Test fun croppedObjectPlacementUsesPageHeightTopOriginAndCorrectPdfCropRect() {
        val placement = pdfCroppedObjectPlacement(
            pageHeightMm = 297f,
            xMm = 20f,
            yMm = 30f,
            widthMm = 80f,
            heightMm = 40f,
            crop = CropRect(.25f, .1f, .75f, .9f),
        )
        val scale = 72f / 25.4f
        assertEquals(20f * scale, placement.visible.left, .001f)
        assertEquals((297f - 30f - 40f) * scale, placement.visible.bottom, .001f)
        assertEquals(80f * scale, placement.visible.width, .001f)
        assertEquals(160f * scale, placement.source.width, .001f)
        assertEquals(50f * scale, placement.source.height, .001f)
        assertEquals((20f - 40f) * scale, placement.source.left, .001f)
        assertEquals((297f - 30f - 40f - 5f) * scale, placement.source.bottom, .001f)
    }

    @Test fun outputCoordinatesUsePhysicalPageMillimetresAndPreservePageOrder() {
        val pages = listOf(PageModel(widthMm = 210f, heightMm = 297f), PageModel(widthMm = 297f, heightMm = 210f))
        val sizes = pages.map { pdfPointSize(it.widthMm, it.heightMm) }
        assertEquals(PdfPointSize(595, 842), sizes[0])
        assertEquals(PdfPointSize(842, 595), sizes[1])
        val landscape = PageModel(widthMm = 297f, heightMm = 210f, objects = listOf(
            ImageObject(assetPath = "img", sourceWidth = 400, sourceHeight = 200, xMm = 250f, yMm = 150f,
                widthMm = 40f, heightMm = 20f, rotationDegrees = 90f, crop = CropRect(.1f, .1f, .9f, .9f)),
        ))
        val image = landscape.objects.single() as ImageObject
        assertEquals(250f / 297f * sizes[1].width, image.xMm / landscape.widthMm * sizes[1].width, .001f)
        assertEquals(90f, image.rotationDegrees)
        assertEquals(CropRect(.1f, .1f, .9f, .9f), image.crop)
        assertTrue(landscape.widthMm > landscape.heightMm)
    }

    @Test fun hideAreaPixelBlurAndScanEnhanceRouteThroughRasterFallbackWhileWhiteBlackStayVector() {
        val whiteHide = PageModel(objects = listOf(HideAreaObject(xMm = 10f, yMm = 10f, style = HideAreaStyle.White)))
        val blackHide = PageModel(objects = listOf(HideAreaObject(xMm = 10f, yMm = 10f, style = HideAreaStyle.Black)))
        val blurHide = PageModel(objects = listOf(HideAreaObject(xMm = 10f, yMm = 10f, style = HideAreaStyle.PixelBlur)))
        val scanEnhanced = PageModel(pageProcessing = ProcessingParameters(scanEnhance = true))

        assertEquals(false, requiresRasterPageFallback(whiteHide))
        assertEquals(false, requiresRasterPageFallback(blackHide))
        assertEquals(true, requiresRasterPageFallback(blurHide))
        assertEquals(true, requiresRasterPageFallback(scanEnhanced))
    }

    @Test fun resolvePageOverlayTextObjectsPlacesHeaderFooterAndPageNumbersCleanly() {
        val page = PageModel(headerText = "Physics Notes", footerText = "Semester 2")
        val topRight = PageNumberConfig(enabled = true, vertical = VerticalPlacement.Top, horizontal = HorizontalPlacement.Right)
        val overlays = resolvePageOverlayTextObjects(page, 4, topRight)
        assertEquals(3, overlays.size)
        val header = overlays.first { it.id == "__overlay_header" }
        val footer = overlays.first { it.id == "__overlay_footer" }
        val pageNum = overlays.first { it.id == "__overlay_pagenum" }
        assertEquals(TextAlignment.Center, header.alignment)
        assertEquals(TextAlignment.Center, footer.alignment)
        assertEquals("4", pageNum.text)
        assertEquals(TextAlignment.End, pageNum.alignment)
        assertTrue(footer.yMm > header.yMm)
    }

    @Test fun latinWatermarkStaysVectorEligibleWhileUnicodeWatermarkUsesRasterFallback() {
        val latinWatermark = PageModel(watermark = WatermarkConfig(enabled = true, text = "DRAFT"))
        val hindiWatermark = PageModel(watermark = WatermarkConfig(enabled = true, text = "नमस्ते"))
        val blankWatermark = PageModel(watermark = WatermarkConfig(enabled = true, text = "   "))

        assertEquals(false, requiresRasterPageFallback(latinWatermark))
        assertEquals(true, requiresRasterPageFallback(hindiWatermark))
        assertEquals(false, requiresRasterPageFallback(blankWatermark))
    }
}
