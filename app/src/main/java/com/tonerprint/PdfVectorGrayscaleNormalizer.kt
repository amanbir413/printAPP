package com.tonerprint

import android.graphics.Bitmap
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdfwriter.ContentStreamWriter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDColorSpace
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceGray
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationPopup
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.roundToInt

internal enum class GrayscaleNormalizationOutcome {
    NORMALIZED,
    NEEDS_SATURATION_OVERLAY,
}

/**
 * Per-fade-level deduplication context shared across pages in a single output PDF so shared
 * Form XObjects and raster Image XObjects are normalized once and reused across pages.
 */
internal class PdfNormalizationContext {
    val visitedForms: MutableMap<COSBase, GrayscaleNormalizationOutcome> = IdentityHashMap()
    val convertedImages: MutableMap<COSBase, PDImageXObject> = IdentityHashMap()
    val alreadyNormalizedImages: MutableSet<COSBase> = Collections.newSetFromMap(IdentityHashMap())
}

/**
 * Normalizes PDF vector content streams and embedded raster XObjects to DeviceGray using
 * perceived luminance. Falls back conservatively to a saturation overlay when encountering
 * unsupported color spaces, shadings, patterns, or color inline images.
 */
internal object PdfVectorGrayscaleNormalizer {
    private enum class ColorSpaceKind { GRAY, RGB, CMYK, UNSUPPORTED }

    private data class ColorState(
        var nonStroking: ColorSpaceKind = ColorSpaceKind.GRAY,
        var stroking: ColorSpaceKind = ColorSpaceKind.GRAY,
    )

    fun hasVisiblePrintableAnnotations(page: PDPage): Boolean = page.annotations.any { annotation ->
        annotation !is PDAnnotationLink &&
            annotation !is PDAnnotationPopup &&
            !annotation.isInvisible &&
            !annotation.isHidden &&
            !annotation.isNoView &&
            annotation.appearance?.normalAppearance != null
    }

    fun normalizePage(
        document: PDDocument,
        page: PDPage,
        fadePercent: Int = 0,
        context: PdfNormalizationContext = PdfNormalizationContext(),
    ): GrayscaleNormalizationOutcome {
        return normalizeStream(
            document = document,
            resources = page.resources,
            parseTokens = { PDFStreamParser(page).apply { parse() }.tokens },
            writeTokens = { tokens ->
                val stream = PDStream(document)
                stream.createOutputStream(COSName.FLATE_DECODE).use { out ->
                    ContentStreamWriter(out).writeTokens(tokens)
                }
                page.setContents(stream)
            },
            fadePercent = fadePercent,
            context = context,
        )
    }

    fun normalizeForm(
        document: PDDocument,
        form: PDFormXObject,
        fadePercent: Int = 0,
        context: PdfNormalizationContext = PdfNormalizationContext(),
    ): GrayscaleNormalizationOutcome {
        context.visitedForms[form.cosObject]?.let { return it }
        // Guard against recursive form cycles while normalizing.
        context.visitedForms[form.cosObject] = GrayscaleNormalizationOutcome.NORMALIZED
        val outcome = normalizeStream(
            document = document,
            resources = form.resources,
            parseTokens = { PDFStreamParser(form).apply { parse() }.tokens },
            writeTokens = { tokens ->
                form.cosObject.createOutputStream(COSName.FLATE_DECODE).use { out ->
                    ContentStreamWriter(out).writeTokens(tokens)
                }
            },
            fadePercent = fadePercent,
            context = context,
        )
        context.visitedForms[form.cosObject] = outcome
        return outcome
    }

    private fun normalizeStream(
        document: PDDocument,
        resources: PDResources?,
        parseTokens: () -> List<Any>,
        writeTokens: (List<Any>) -> Unit,
        fadePercent: Int,
        context: PdfNormalizationContext,
    ): GrayscaleNormalizationOutcome {
        val tokens = runCatching(parseTokens).getOrNull() ?: return GrayscaleNormalizationOutcome.NEEDS_SATURATION_OVERLAY
        val stateStack = ArrayDeque<ColorState>()
        var state = ColorState()
        val operands = mutableListOf<Any>()
        val outputTokens = ArrayList<Any>(tokens.size)
        val pendingImageReplacements = linkedMapOf<COSName, PDImageXObject>()
        var needsOverlay = false

        fun flushOperandsAsIs(op: Operator) {
            outputTokens.addAll(operands)
            outputTokens.add(op)
            operands.clear()
        }

        for (token in tokens) {
            if (token !is Operator) {
                operands += token
                continue
            }
            when (token.name) {
                "q" -> {
                    stateStack.addLast(state.copy())
                    flushOperandsAsIs(token)
                }
                "Q" -> {
                    if (stateStack.isNotEmpty()) state = stateStack.removeLast()
                    flushOperandsAsIs(token)
                }
                "g", "G" -> {
                    val gray = (operands.lastOrNull() as? COSNumber)?.floatValue()
                    if (gray == null) {
                        needsOverlay = true
                        flushOperandsAsIs(token)
                    } else {
                        val faded = applyNonInvertingFade(gray, fadePercent)
                        outputTokens.addAll(operands.dropLast(1))
                        outputTokens += com.tom_roush.pdfbox.cos.COSFloat(faded)
                        outputTokens += token
                        operands.clear()
                        if (token.name == "g") state.nonStroking = ColorSpaceKind.GRAY
                        else state.stroking = ColorSpaceKind.GRAY
                    }
                }
                "rg", "RG" -> {
                    if (operands.size >= 3 &&
                        operands[operands.size - 3] is COSNumber &&
                        operands[operands.size - 2] is COSNumber &&
                        operands[operands.size - 1] is COSNumber
                    ) {
                        val r = (operands[operands.size - 3] as COSNumber).floatValue()
                        val g = (operands[operands.size - 2] as COSNumber).floatValue()
                        val b = (operands[operands.size - 1] as COSNumber).floatValue()
                        val luma = applyNonInvertingFade(rgbToGrayLuminance(r, g, b), fadePercent)
                        outputTokens.addAll(operands.dropLast(3))
                        outputTokens += com.tom_roush.pdfbox.cos.COSFloat(luma)
                        outputTokens += Operator.getOperator(if (token.name == "rg") "g" else "G")
                        operands.clear()
                        if (token.name == "rg") state.nonStroking = ColorSpaceKind.GRAY
                        else state.stroking = ColorSpaceKind.GRAY
                    } else {
                        needsOverlay = true
                        flushOperandsAsIs(token)
                    }
                }
                "k", "K" -> {
                    if (operands.size >= 4 &&
                        operands[operands.size - 4] is COSNumber &&
                        operands[operands.size - 3] is COSNumber &&
                        operands[operands.size - 2] is COSNumber &&
                        operands[operands.size - 1] is COSNumber
                    ) {
                        val c = (operands[operands.size - 4] as COSNumber).floatValue()
                        val m = (operands[operands.size - 3] as COSNumber).floatValue()
                        val y = (operands[operands.size - 2] as COSNumber).floatValue()
                        val k = (operands[operands.size - 1] as COSNumber).floatValue()
                        val luma = applyNonInvertingFade(cmykToGrayLuminance(c, m, y, k), fadePercent)
                        outputTokens.addAll(operands.dropLast(4))
                        outputTokens += com.tom_roush.pdfbox.cos.COSFloat(luma)
                        outputTokens += Operator.getOperator(if (token.name == "k") "g" else "G")
                        operands.clear()
                        if (token.name == "k") state.nonStroking = ColorSpaceKind.GRAY
                        else state.stroking = ColorSpaceKind.GRAY
                    } else {
                        needsOverlay = true
                        flushOperandsAsIs(token)
                    }
                }
                "cs", "CS" -> {
                    val name = operands.lastOrNull() as? COSName
                    val kind = resolveColorSpaceKind(name, resources)
                    if (kind == ColorSpaceKind.UNSUPPORTED) {
                        needsOverlay = true
                        flushOperandsAsIs(token)
                    } else {
                        outputTokens.addAll(operands.dropLast(1))
                        outputTokens += COSName.DEVICEGRAY
                        outputTokens += token
                        operands.clear()
                        if (token.name == "cs") state.nonStroking = kind else state.stroking = kind
                    }
                }
                "sc", "SC", "scn", "SCN" -> {
                    val isNonStroking = token.name == "sc" || token.name == "scn"
                    val kind = if (isNonStroking) state.nonStroking else state.stroking
                    val targetOp = if (isNonStroking) "g" else "G"
                    val converted = convertGeneralColorOperands(operands, kind, fadePercent)
                    if (converted == null) {
                        needsOverlay = true
                        flushOperandsAsIs(token)
                    } else {
                        outputTokens.addAll(converted.prefixOperands)
                        outputTokens += com.tom_roush.pdfbox.cos.COSFloat(converted.gray)
                        outputTokens += Operator.getOperator(targetOp)
                        operands.clear()
                    }
                }
                "sh" -> {
                    needsOverlay = true
                    flushOperandsAsIs(token)
                }
                "BI" -> {
                    val cs = token.imageParameters?.getDictionaryObject(COSName.COLORSPACE, COSName.CS)
                    val isGrayInline = cs == COSName.DEVICEGRAY || cs == COSName.G
                    if (!isGrayInline || fadePercent > 0) {
                        needsOverlay = true
                    }
                    flushOperandsAsIs(token)
                }
                "gs" -> {
                    val gsName = operands.lastOrNull() as? COSName
                    val extGs = gsName?.let { runCatching { resources?.getExtGState(it) }.getOrNull() }
                    val bm = extGs?.blendMode
                    if (bm != null && bm != BlendMode.NORMAL && bm != BlendMode.COMPATIBLE) {
                        needsOverlay = true
                    }
                    flushOperandsAsIs(token)
                }
                "Do" -> {
                    val xObjName = operands.lastOrNull() as? COSName
                    val xObj = xObjName?.let { runCatching { resources?.getXObject(it) }.getOrNull() }
                    when (xObj) {
                        is PDFormXObject -> {
                            if (normalizeForm(document, xObj, fadePercent, context) != GrayscaleNormalizationOutcome.NORMALIZED) {
                                needsOverlay = true
                            }
                        }
                        is PDImageXObject -> {
                            if (!xObj.isStencil && !context.alreadyNormalizedImages.contains(xObj.cosObject)) {
                                val cached = context.convertedImages[xObj.cosObject]
                                if (cached != null) {
                                    pendingImageReplacements[xObjName] = cached
                                } else {
                                    val needsConversion = xObj.colorSpace !is PDDeviceGray || fadePercent > 0
                                    if (!needsConversion) {
                                        context.alreadyNormalizedImages.add(xObj.cosObject)
                                    } else {
                                        val replacement = convertImageXObjectToGrayscale(document, xObj, resources, fadePercent)
                                        if (replacement != null) {
                                            context.convertedImages[xObj.cosObject] = replacement
                                            context.alreadyNormalizedImages.add(replacement.cosObject)
                                            pendingImageReplacements[xObjName] = replacement
                                        } else {
                                            needsOverlay = true
                                        }
                                    }
                                }
                            }
                        }
                        else -> if (xObjName != null) needsOverlay = true
                    }
                    flushOperandsAsIs(token)
                }
                else -> flushOperandsAsIs(token)
            }
            if (needsOverlay) break
        }

        if (needsOverlay) return GrayscaleNormalizationOutcome.NEEDS_SATURATION_OVERLAY

        if (operands.isNotEmpty()) outputTokens.addAll(operands)
        pendingImageReplacements.forEach { (name, replacement) ->
            resources?.put(name, replacement)
        }
        writeTokens(outputTokens)
        return GrayscaleNormalizationOutcome.NORMALIZED
    }

    private data class ConvertedGray(val prefixOperands: List<Any>, val gray: Float)

    private fun convertGeneralColorOperands(
        operands: List<Any>,
        kind: ColorSpaceKind,
        fadePercent: Int,
    ): ConvertedGray? {
        return when (kind) {
            ColorSpaceKind.GRAY -> {
                val n = operands.lastOrNull() as? COSNumber ?: return null
                ConvertedGray(operands.dropLast(1), applyNonInvertingFade(n.floatValue(), fadePercent))
            }
            ColorSpaceKind.RGB -> {
                if (operands.size < 3) return null
                val r = (operands[operands.size - 3] as? COSNumber)?.floatValue() ?: return null
                val g = (operands[operands.size - 2] as? COSNumber)?.floatValue() ?: return null
                val b = (operands[operands.size - 1] as? COSNumber)?.floatValue() ?: return null
                ConvertedGray(operands.dropLast(3), applyNonInvertingFade(rgbToGrayLuminance(r, g, b), fadePercent))
            }
            ColorSpaceKind.CMYK -> {
                if (operands.size < 4) return null
                val c = (operands[operands.size - 4] as? COSNumber)?.floatValue() ?: return null
                val m = (operands[operands.size - 3] as? COSNumber)?.floatValue() ?: return null
                val y = (operands[operands.size - 2] as? COSNumber)?.floatValue() ?: return null
                val k = (operands[operands.size - 1] as? COSNumber)?.floatValue() ?: return null
                ConvertedGray(operands.dropLast(4), applyNonInvertingFade(cmykToGrayLuminance(c, m, y, k), fadePercent))
            }
            ColorSpaceKind.UNSUPPORTED -> null
        }
    }

    private fun resolveColorSpaceKind(name: COSName?, resources: PDResources?): ColorSpaceKind {
        if (name == null) return ColorSpaceKind.UNSUPPORTED
        if (name == COSName.DEVICEGRAY) return ColorSpaceKind.GRAY
        if (name == COSName.DEVICERGB) return ColorSpaceKind.RGB
        if (name == COSName.DEVICECMYK) return ColorSpaceKind.CMYK
        val cs: PDColorSpace = runCatching { resources?.getColorSpace(name) }.getOrNull() ?: return ColorSpaceKind.UNSUPPORTED
        return when (cs.name) {
            COSName.DEVICEGRAY.name, COSName.CALGRAY.name -> ColorSpaceKind.GRAY
            COSName.DEVICERGB.name, COSName.CALRGB.name -> ColorSpaceKind.RGB
            COSName.DEVICECMYK.name -> ColorSpaceKind.CMYK
            COSName.ICCBASED.name -> when (cs.numberOfComponents) {
                1 -> ColorSpaceKind.GRAY
                3 -> ColorSpaceKind.RGB
                4 -> ColorSpaceKind.CMYK
                else -> ColorSpaceKind.UNSUPPORTED
            }
            else -> ColorSpaceKind.UNSUPPORTED
        }
    }

    private fun convertImageXObjectToGrayscale(
        document: PDDocument,
        image: PDImageXObject,
        resources: PDResources?,
        fadePercent: Int,
    ): PDImageXObject? = runCatching {
        val bitmap = image.image ?: return null
        val params = ProcessingParameters(fadePercent = fadePercent.coerceIn(0, 100), invert = false)
        var grayBitmap: Bitmap? = null
        try {
            val width = bitmap.width
            val height = bitmap.height
            val row = IntArray(width)
            val hasSoftMask = image.softMask != null || image.mask != null
            if (!hasSoftMask && !bitmap.hasAlpha()) {
                val grayBytes = ByteArray(width * height)
                var offset = 0
                for (y in 0 until height) {
                    bitmap.getPixels(row, 0, width, 0, y, width, 1)
                    for (x in 0 until width) {
                        val transformed = ImageProcessingEngine.transformPixel(row[x], params)
                        grayBytes[offset++] = (transformed and 0xFF).toByte()
                    }
                }
                return createDeviceGrayImage(document, grayBytes, width, height, resources)
            }

            // Preserve alpha/mask accurately when present while checking if all pixels are actually opaque.
            grayBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            var anyTransparent = false
            for (y in 0 until height) {
                bitmap.getPixels(row, 0, width, 0, y, width, 1)
                for (x in 0 until width) {
                    val transformed = ImageProcessingEngine.transformPixel(row[x], params)
                    if ((transformed ushr 24 and 0xFF) < 255) anyTransparent = true
                    row[x] = transformed
                }
                grayBitmap.setPixels(row, 0, width, 0, y, width, 1)
            }
            if (!anyTransparent) {
                val grayBytes = ByteArray(width * height)
                var offset = 0
                for (y in 0 until height) {
                    grayBitmap.getPixels(row, 0, width, 0, y, width, 1)
                    for (x in 0 until width) {
                        grayBytes[offset++] = (row[x] and 0xFF).toByte()
                    }
                }
                createDeviceGrayImage(document, grayBytes, width, height, resources)
            } else {
                LosslessFactory.createFromImage(document, grayBitmap)
            }
        } finally {
            if (grayBitmap != null && !grayBitmap.isRecycled) grayBitmap.recycle()
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }.getOrNull()

    fun createDeviceGrayImage(
        document: PDDocument,
        grayBytes: ByteArray,
        width: Int,
        height: Int,
        resources: PDResources? = null,
    ): PDImageXObject {
        val stream = PDStream(document)
        stream.createOutputStream(COSName.FLATE_DECODE).use { out -> out.write(grayBytes) }
        val cos = stream.cosObject
        cos.setName(COSName.TYPE, COSName.XOBJECT.name)
        cos.setName(COSName.SUBTYPE, COSName.IMAGE.name)
        cos.setInt(COSName.WIDTH, width)
        cos.setInt(COSName.HEIGHT, height)
        cos.setInt(COSName.BITS_PER_COMPONENT, 8)
        cos.setItem(COSName.COLORSPACE, COSName.DEVICEGRAY)
        return PDImageXObject(stream, resources)
    }

    fun rgbToGrayLuminance(r: Float, g: Float, b: Float): Float =
        (0.2126f * r.coerceIn(0f, 1f) + 0.7152f * g.coerceIn(0f, 1f) + 0.0722f * b.coerceIn(0f, 1f)).coerceIn(0f, 1f)

    fun cmykToGrayLuminance(c: Float, m: Float, y: Float, k: Float): Float {
        val cc = c.coerceIn(0f, 1f)
        val mm = m.coerceIn(0f, 1f)
        val yy = y.coerceIn(0f, 1f)
        val kk = k.coerceIn(0f, 1f)
        val r = (1f - cc) * (1f - kk)
        val g = (1f - mm) * (1f - kk)
        val b = (1f - yy) * (1f - kk)
        return rgbToGrayLuminance(r, g, b)
    }

    fun applyNonInvertingFade(gray: Float, fadePercent: Int): Float {
        val g = gray.coerceIn(0f, 1f)
        val f = fadePercent.coerceIn(0, 100) / 100f
        return (g + (1f - g) * f).coerceIn(0f, 1f)
    }

    fun argbToDeviceGrayFloat(argb: Int): Float = ((argb and 0xFF) / 255f).coerceIn(0f, 1f)

    fun isPureDeviceGrayBitmap(bitmap: Bitmap): ByteArray? {
        val width = bitmap.width
        val height = bitmap.height
        val row = IntArray(width)
        val bytes = ByteArray(width * height)
        var offset = 0
        for (y in 0 until height) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1)
            for (x in 0 until width) {
                val pixel = row[x]
                if ((pixel ushr 24 and 0xFF) < 255) return null
                val lum = (0.2126 * (pixel ushr 16 and 255) + 0.7152 * (pixel ushr 8 and 255) + 0.0722 * (pixel and 255)).roundToInt().coerceIn(0, 255)
                bytes[offset++] = lum.toByte()
            }
        }
        return bytes
    }
}
