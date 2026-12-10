package com.tonerprint

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.multipdf.LayerUtility
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfVectorGrayscaleNormalizerTest {
    @Test fun rgbCmykAndFadeMathMatchesPerceivedLuminanceAndWhiteOverlayFormula() {
        assertEquals(0.2126f, PdfVectorGrayscaleNormalizer.rgbToGrayLuminance(1f, 0f, 0f), 0.0001f)
        assertEquals(0.7152f, PdfVectorGrayscaleNormalizer.rgbToGrayLuminance(0f, 1f, 0f), 0.0001f)
        assertEquals(0.0722f, PdfVectorGrayscaleNormalizer.rgbToGrayLuminance(0f, 0f, 1f), 0.0001f)
        assertEquals(0f, PdfVectorGrayscaleNormalizer.cmykToGrayLuminance(0f, 0f, 0f, 1f), 0.0001f)
        assertEquals(1f, PdfVectorGrayscaleNormalizer.cmykToGrayLuminance(0f, 0f, 0f, 0f), 0.0001f)
        assertEquals(0.5f, PdfVectorGrayscaleNormalizer.applyNonInvertingFade(0f, 50), 0.0001f)
        assertEquals(1f, PdfVectorGrayscaleNormalizer.applyNonInvertingFade(1f, 50), 0.0001f)
    }

    @Test fun pdfPageRgbAndCmykOperatorsAreConvertedToDeviceGrayVectorsInPlace() {
        val document = PDDocument()
        try {
            val page = PDPage(PDRectangle.A4).also(document::addPage)
            PDPageContentStream(document, page).use { stream ->
                stream.setNonStrokingColor(1f, 0f, 0f)
                stream.setStrokingColor(0f, 1f, 0f)
                stream.addRect(10f, 10f, 100f, 50f)
                stream.fillAndStroke()
                stream.setNonStrokingColor(0.2f, 0.4f, 0.6f, 0.1f)
                stream.addRect(20f, 70f, 80f, 40f)
                stream.fill()
            }

            val outcome = PdfVectorGrayscaleNormalizer.normalizePage(document, page, fadePercent = 0)
            assertEquals(GrayscaleNormalizationOutcome.NORMALIZED, outcome)

            val operators = PDFStreamParser(page).apply { parse() }.tokens
                .filterIsInstance<Operator>()
                .map { it.name }
            assertFalse(operators.contains("rg"))
            assertFalse(operators.contains("RG"))
            assertFalse(operators.contains("k"))
            assertFalse(operators.contains("K"))
            assertTrue(operators.contains("g"))
            assertTrue(operators.contains("G"))
        } finally {
            document.close()
        }
    }

    @Test fun importedFormXObjectIsNormalizedToDeviceGrayWithNonInvertingFade() {
        val sourceDoc = PDDocument()
        val destDoc = PDDocument()
        try {
            val sourcePage = PDPage(PDRectangle.A4).also(sourceDoc::addPage)
            PDPageContentStream(sourceDoc, sourcePage).use { stream ->
                stream.setNonStrokingColor(0f, 0f, 0f)
                stream.addRect(0f, 0f, 100f, 100f)
                stream.fill()
            }
            val form = LayerUtility(destDoc).importPageAsForm(sourceDoc, 0)
            val outcome = PdfVectorGrayscaleNormalizer.normalizeForm(destDoc, form, fadePercent = 50)
            assertEquals(GrayscaleNormalizationOutcome.NORMALIZED, outcome)
            val tokens = PDFStreamParser(form).apply { parse() }.tokens
            val operators = tokens.filterIsInstance<Operator>().map { it.name }
            assertTrue(operators.contains("g"))
            assertFalse(operators.contains("rg"))
        } finally {
            destDoc.close()
            sourceDoc.close()
        }
    }

    @Test fun sharedLayerUtilityAndContextDeduplicateSharedFormResourcesAcrossPages() {
        val sourceDoc = PDDocument()
        val reusedDoc = PDDocument()
        val unsharedDoc = PDDocument()
        try {
            val sharedForm = PDFormXObject(sourceDoc).apply {
                bBox = PDRectangle(100f, 100f)
                cosObject.createOutputStream().use { out ->
                    val ops = buildString {
                        append("0.8 0.2 0.1 rg\n")
                        append("0 0 100 100 re f\n")
                        repeat(200) {
                            append("0 0 10 10 re f\n")
                        }
                    }
                    out.write(ops.toByteArray())
                }
            }
            repeat(6) {
                val p = PDPage(PDRectangle.A4).also(sourceDoc::addPage)
                PDPageContentStream(sourceDoc, p).use { s ->
                    s.drawForm(sharedForm)
                }
            }

            val sharedUtility = LayerUtility(reusedDoc)
            val sharedContext = PdfNormalizationContext()
            for (i in 0 until 6) {
                val form = sharedUtility.importPageAsForm(sourceDoc, i)
                assertEquals(
                    GrayscaleNormalizationOutcome.NORMALIZED,
                    PdfVectorGrayscaleNormalizer.normalizeForm(reusedDoc, form, fadePercent = 0, context = sharedContext),
                )
                val outPage = PDPage(PDRectangle.A4).also(reusedDoc::addPage)
                PDPageContentStream(reusedDoc, outPage).use { s -> s.drawForm(form) }
            }

            for (i in 0 until 6) {
                val form = LayerUtility(unsharedDoc).importPageAsForm(sourceDoc, i)
                PdfVectorGrayscaleNormalizer.normalizeForm(unsharedDoc, form, fadePercent = 0)
                val outPage = PDPage(PDRectangle.A4).also(unsharedDoc::addPage)
                PDPageContentStream(unsharedDoc, outPage).use { s -> s.drawForm(form) }
            }

            val reusedBytes = java.io.ByteArrayOutputStream().also { reusedDoc.save(it) }.size()
            val unsharedBytes = java.io.ByteArrayOutputStream().also { unsharedDoc.save(it) }.size()
            assertTrue("Expected shared LayerUtility ($reusedBytes B) < unshared ($unsharedBytes B)", reusedBytes < unsharedBytes)
        } finally {
            unsharedDoc.close()
            reusedDoc.close()
            sourceDoc.close()
        }
    }

    @Test fun sharedNestedFormOverlayOutcomeIsPreservedOnSubsequentPages() {
        val sourceDoc = PDDocument()
        val destDoc = PDDocument()
        try {
            val nestedShadingForm = PDFormXObject(sourceDoc).apply {
                bBox = PDRectangle(50f, 50f)
                cosObject.createOutputStream().use { out ->
                    out.write("/Sh1 sh\n".toByteArray())
                }
            }
            repeat(2) {
                val p = PDPage(PDRectangle.A4).also(sourceDoc::addPage)
                PDPageContentStream(sourceDoc, p).use { s -> s.drawForm(nestedShadingForm) }
            }

            val utility = LayerUtility(destDoc)
            val context = PdfNormalizationContext()
            val form0 = utility.importPageAsForm(sourceDoc, 0)
            val form1 = utility.importPageAsForm(sourceDoc, 1)
            assertEquals(
                GrayscaleNormalizationOutcome.NEEDS_SATURATION_OVERLAY,
                PdfVectorGrayscaleNormalizer.normalizeForm(destDoc, form0, context = context),
            )
            assertEquals(
                GrayscaleNormalizationOutcome.NEEDS_SATURATION_OVERLAY,
                PdfVectorGrayscaleNormalizer.normalizeForm(destDoc, form1, context = context),
            )
        } finally {
            destDoc.close()
            sourceDoc.close()
        }
    }

    @Test fun wrapLinesWrapsLongParagraphsAndPreservesBreaks() {
        val lines = wrapLines("Hello world from TonerPrint") { it.length <= 12 }
        assertEquals(listOf("Hello world", "from", "TonerPrint"), lines)
        val broken = wrapLines("Supercalifragilistic") { it.length <= 6 }
        assertTrue(broken.all { it.length <= 6 })
        assertEquals("Supercalifragilistic", broken.joinToString(""))
    }
}
