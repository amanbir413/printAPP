package com.tonerprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageProcessingEngineTest {
    private fun gray(value: Int, alpha: Int = 255) = (alpha shl 24) or (value shl 16) or (value shl 8) or value
    private fun value(pixel: Int) = pixel and 255

    @Test fun fadeZeroReturnsOriginalValuesAsGrayscale() {
        val source = PixelFrame(3, 1, intArrayOf(gray(0), gray(128), gray(255)))
        assertTrue(source.pixels.contentEquals(ImageProcessingEngine.process(source, ProcessingParameters()).pixels))
    }

    @Test fun fadePercentagesMatchExactBlackFormula() {
        val source = PixelFrame(1, 1, intArrayOf(gray(0)))
        listOf(0 to 0, 20 to 51, 40 to 102, 60 to 153, 80 to 204, 100 to 255).forEach { (fade, expected) ->
            assertEquals("fade=$fade", expected, value(ImageProcessingEngine.process(source, ProcessingParameters(fadePercent = fade)).pixels.single()))
        }
    }

    @Test fun fadeMovesGrayTowardWhiteAndLeavesWhiteUnchanged() {
        val source = PixelFrame(2, 1, intArrayOf(gray(128), gray(255)))
        val output = ImageProcessingEngine.process(source, ProcessingParameters(fadePercent = 50)).pixels
        assertEquals(192, value(output[0]))
        assertEquals(gray(255), output[1])
    }

    @Test fun inversionIsTrueGrayscaleAndHappensBeforeFade() {
        val source = PixelFrame(2, 1, intArrayOf(gray(0), gray(255)))
        val inverted = ImageProcessingEngine.process(source, ProcessingParameters(invert = true)).pixels
        assertEquals(gray(255), inverted[0]); assertEquals(gray(0), inverted[1])
        val faded = ImageProcessingEngine.process(source, ProcessingParameters(invert = true, fadePercent = 50)).pixels
        assertEquals(gray(255), faded[0]); assertEquals(gray(128), faded[1])
    }

    @Test fun pdfBackedImageObjectUsesTheSameFadeAndInversionProcessingEngine() {
        val pdfObject = ImageObject(
            id = "pdf-backed", assetPath = "private/pdf-objects/source.pdf", sourceWidth = 2, sourceHeight = 1,
            xMm = 15f, yMm = 20f, widthMm = 80f, heightMm = 40f, sourcePdfPageIndex = 4,
            processing = ProcessingParameters(fadePercent = 50, invert = true),
        )
        val pixels = ImageProcessingEngine.process(
            PixelFrame(2, 1, intArrayOf(gray(0), gray(255))), pdfObject.processing,
        ).pixels
        assertEquals(gray(255), pixels[0])
        assertEquals(gray(128), pixels[1])
        assertEquals(4, pdfObject.sourcePdfPageIndex)
    }

    @Test fun alphaIsPreservedAndColorUsesPerceivedLuminance() {
        val translucentRed = 0x7FFF0000
        val result = ImageProcessingEngine.process(PixelFrame(1, 1, intArrayOf(translucentRed)), ProcessingParameters()).pixels.single()
        assertEquals(127, result ushr 24 and 255)
        assertEquals(54, value(result))
        assertEquals(value(result), result ushr 16 and 255)
        assertEquals(value(result), result ushr 8 and 255)
    }

    @Test fun processingNeverMutatesSourceAndEachPreviewStartsFromSource() {
        val pixels = intArrayOf(0xFF123456.toInt(), gray(0), gray(255))
        val source = PixelFrame(3, 1, pixels)
        val twenty = ImageProcessingEngine.process(source, ProcessingParameters(fadePercent = 20))
        val sixty = ImageProcessingEngine.process(source, ProcessingParameters(fadePercent = 60))
        assertEquals(gray(153), sixty.pixels[1])
        assertTrue(source.pixels.contentEquals(pixels))
        assertNotSame(source.pixels, twenty.pixels)
        assertTrue(sixty.pixels.contentEquals(ImageProcessingEngine.process(source, ProcessingParameters(fadePercent = 60)).pixels))
    }

    @Test fun selectedRegionAndMultipleRegionsLeaveOutsidePixelsUnchanged() {
        val source = PixelFrame(6, 1, IntArray(6) { gray(0) })
        val output = ImageProcessingEngine.process(source, ProcessingParameters(fadePercent = 100), listOf(
            NormalizedRect(1f / 6, 0f, 2f / 6, 1f), NormalizedRect(4f / 6, 0f, 5f / 6, 1f)
        )).pixels
        assertEquals(listOf(0, 255, 0, 0, 255, 0), output.map(::value))
    }

    @Test fun pageRegionIsMappedThroughImagePositionRotationAndCrop() {
        val image = ImageObject(
            id = "pdf-page", assetPath = "private/pdf/source.pdf", sourceWidth = 4, sourceHeight = 1,
            xMm = 0f, yMm = 0f, widthMm = 210f, heightMm = 52.5f, sourcePdfPageIndex = 2,
        )
        val source = PixelFrame(4, 1, IntArray(4) { gray(0) })
        val region = NormalizedRect(.25f, 0f, .5f, 1f)
        val moved = ImageProcessingEngine.processObjectRegionFrame(source, image, ProcessingParameters(fadePercent = 100), listOf(region))
        assertEquals(listOf(0, 255, 0, 0), moved.pixels.map(::value))
        assertEquals(2, image.sourcePdfPageIndex)
    }

    @Test fun fittedA4ScaleSupportsPortraitAndLandscapeWithoutChangingDocumentUnits() {
        val portrait = fitA4PageToWorkspace(400f, 700f)
        assertEquals(A4_WIDTH_MM / A4_HEIGHT_MM, portrait.widthDp / portrait.heightDp, .0001f)
        assertEquals(portrait.dpPerMm, portrait.widthDp / A4_WIDTH_MM, .0001f)
        val landscape = fitA4PageToWorkspace(700f, 400f, A4_HEIGHT_MM, A4_WIDTH_MM)
        assertEquals(A4_HEIGHT_MM / A4_WIDTH_MM, landscape.widthDp / landscape.heightDp, .0001f)
        assertEquals(297f, A4_HEIGHT_MM)
        assertEquals(210f, A4_WIDTH_MM)
    }

    @Test fun everyDefaultProcessedColorBecomesGrayscaleAndParametersHaveNoGrayscaleSwitch() {
        val output = ImageProcessingEngine.process(PixelFrame(1, 1, intArrayOf(0xFF36B2E0.toInt())), ProcessingParameters()).pixels.single()
        assertEquals(output ushr 16 and 255, output ushr 8 and 255)
        assertEquals(output ushr 8 and 255, output and 255)
        assertFalse(ProcessingParameters().invert)
        assertEquals(0, ProcessingParameters().fadePercent)
    }

    @Test fun resetReturnsTheDefaultGrayscaleAppearance() {
        assertEquals(ProcessingParameters(), ProcessingParameters(fadePercent = 73, invert = true).reset())
    }

    @Test fun regionCoordinatesRemainDocumentRelativeAndApplyAllIsFullPageOnly() {
        val region = ProcessingRegion(leftMm = 20f, topMm = 40f, rightMm = 80f, bottomMm = 100f)
        val moved = moveRegion(region, androidx.compose.ui.geometry.Offset(12f, -10f))
        assertEquals(32f, moved.leftMm)
        assertEquals(30f, moved.topMm)
        assertEquals(60f, moved.rightMm - moved.leftMm)
        val clamped = moveRegion(region, androidx.compose.ui.geometry.Offset(500f, 500f))
        assertEquals(150f, clamped.leftMm); assertEquals(237f, clamped.topMm)
        assertEquals(210f, clamped.rightMm); assertEquals(297f, clamped.bottomMm)
        assertTrue(applyToAllPagesAllowed(ProcessingTarget.FullPage))
        assertFalse(applyToAllPagesAllowed(ProcessingTarget.Regions))
        assertFalse(applyToAllPagesAllowed(ProcessingTarget.Image))
    }

    @Test fun scanEnhanceTurnsDimPaperBackgroundPureWhiteWhileKeepingInkDark() {
        val width = 48
        val height = 48
        val pixels = IntArray(width * height) { gray(175) }
        // Draw crisp dark ink pixels in the center
        for (y in 20..24) {
            for (x in 16..32) {
                pixels[y * width + x] = gray(38)
            }
        }
        val enhanced = ImageProcessingEngine.process(PixelFrame(width, height, pixels), ProcessingParameters(scanEnhance = true))
        // Uneven dim paper background should snap cleanly to pure white (255)
        assertEquals(255, value(enhanced.pixels[0]))
        assertEquals(255, value(enhanced.pixels[width * 40 + 40]))
        // Handwriting/ink remains sharply dark
        assertTrue(value(enhanced.pixels[22 * width + 22]) < 25)
    }
}
