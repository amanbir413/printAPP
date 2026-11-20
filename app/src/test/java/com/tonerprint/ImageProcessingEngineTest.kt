package com.tonerprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageProcessingEngineTest {
    private fun gray(value: Int) = (0xFF shl 24) or (value shl 16) or (value shl 8) or value

    @Test fun unchangedDarknessPreservesPixelsExactly() {
        val source = PixelFrame(3, 1, intArrayOf(gray(0), gray(80), gray(255)))
        assertTrue(source.pixels.contentEquals(ImageProcessingEngine.process(source, ProcessingParameters()).pixels))
    }

    @Test fun reducedDarknessMovesDarkPixelsTowardWhiteAndZeroBecomesWhite() {
        val source = PixelFrame(2, 1, intArrayOf(gray(0), gray(80)))
        val moderate = ImageProcessingEngine.process(source, ProcessingParameters(darknessPercent = 60))
        assertTrue((moderate.pixels[0] and 255) in 100..103)
        assertTrue((moderate.pixels[1] and 255) > 80)
        val white = ImageProcessingEngine.process(source, ProcessingParameters(darknessPercent = 0))
        assertEquals(gray(255), white.pixels[0]); assertEquals(gray(255), white.pixels[1])
    }

    @Test fun inversionAndGrayscaleOperateOnChannels() {
        val source = PixelFrame(2, 1, intArrayOf(0xFF000000.toInt(), 0xFFFF0000.toInt()))
        val inverted = ImageProcessingEngine.process(source, ProcessingParameters(invert = true))
        assertEquals(0xFFFFFFFF.toInt(), inverted.pixels[0]); assertEquals(0xFF00FFFF.toInt(), inverted.pixels[1])
        val gray = ImageProcessingEngine.process(PixelFrame(1, 1, intArrayOf(0xFFFF0000.toInt())), ProcessingParameters(grayscale = true))
        assertEquals(gray.pixels[0] ushr 16 and 255, gray.pixels[0] ushr 8 and 255)
        assertEquals(gray.pixels[0] ushr 8 and 255, gray.pixels[0] and 255)
        assertEquals(76, gray.pixels[0] and 255)
    }

    @Test fun brightnessContrastAndResetAreWellDefined() {
        val source = PixelFrame(1, 1, intArrayOf(gray(80)))
        assertTrue((ImageProcessingEngine.process(source, ProcessingParameters(brightness = 20)).pixels[0] and 255) > 80)
        assertTrue((ImageProcessingEngine.process(source, ProcessingParameters(contrastPercent = 200)).pixels[0] and 255) < 80)
        assertEquals(ProcessingParameters(imageOnly = true), ProcessingParameters(40, 20, 170, true, true, 80, true).reset())
    }

    @Test fun sourceIsNotMutatedAndIdenticalInputsAreDeterministic() {
        val original = intArrayOf(gray(20), gray(150), gray(240))
        val source = PixelFrame(3, 1, original)
        val params = ProcessingParameters(darknessPercent = 72, brightness = 5, contrastPercent = 115, grayscale = true, sharpnessPercent = 20)
        val a = ImageProcessingEngine.process(source, params)
        val b = ImageProcessingEngine.process(source, params)
        assertNotSame(source.pixels, a.pixels)
        assertTrue(original.contentEquals(source.pixels))
        assertTrue(a.pixels.contentEquals(b.pixels))
        assertNotEquals(original.toList(), a.pixels.toList())
    }

    @Test fun processingRegionsAndProtectedTextLeaveOtherPixelsBitExact() {
        val source = PixelFrame(4, 1, IntArray(4) { gray(0) })
        val result = ImageProcessingEngine.process(
            source, ProcessingParameters(darknessPercent = 0),
            regions = listOf(NormalizedRect(.25f, 0f, .75f, 1f)),
            protected = listOf(NormalizedRect(.25f, 0f, .5f, 1f)),
        )
        assertEquals(gray(0), result.pixels[0])
        assertEquals(gray(0), result.pixels[1])
        assertEquals(gray(255), result.pixels[2])
        assertEquals(gray(0), result.pixels[3])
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
        assertTrue(!applyToAllPagesAllowed(ProcessingTarget.Regions))
        assertTrue(!applyToAllPagesAllowed(ProcessingTarget.Image))
    }
}
