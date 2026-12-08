package com.tonerprint

import java.util.UUID
import kotlin.math.roundToInt

const val A4_WIDTH_MM = 210f
const val A4_HEIGHT_MM = 297f

data class CropRect(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
    fun constrained(): CropRect {
        val l = left.coerceIn(0f, .999f)
        val t = top.coerceIn(0f, .999f)
        return CropRect(l, t, right.coerceIn(l + .001f, 1f), bottom.coerceIn(t + .001f, 1f))
    }

    fun pixelBounds(sourceWidth: Int, sourceHeight: Int): CropPixelBounds {
        require(sourceWidth > 0 && sourceHeight > 0)
        val crop = constrained()
        val l = (crop.left * sourceWidth).roundToInt().coerceIn(0, sourceWidth - 1)
        val t = (crop.top * sourceHeight).roundToInt().coerceIn(0, sourceHeight - 1)
        val r = (crop.right * sourceWidth).roundToInt().coerceIn(l + 1, sourceWidth)
        val b = (crop.bottom * sourceHeight).roundToInt().coerceIn(t + 1, sourceHeight)
        return CropPixelBounds(l, t, r, b)
    }
}

data class CropPixelBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val aspectRatio get() = width.toFloat() / height
}

sealed interface EditableObject {
    val id: String
    val xMm: Float
    val yMm: Float
    val widthMm: Float
    val heightMm: Float
    val rotationDegrees: Float
}

data class ImageObject(
    override val id: String = UUID.randomUUID().toString(),
    val assetPath: String,
    val sourceWidth: Int,
    val sourceHeight: Int,
    override val xMm: Float,
    override val yMm: Float,
    override val widthMm: Float,
    override val heightMm: Float,
    override val rotationDegrees: Float = 0f,
    val crop: CropRect = CropRect(),
    val processing: ProcessingParameters = ProcessingParameters(),
    val opacityPercent: Int = 100,
    /** Zero-based page index when this editable image is backed by a retained PDF file. */
    val sourcePdfPageIndex: Int? = null,
) : EditableObject

data class TextObject(
    override val id: String = UUID.randomUUID().toString(),
    val text: String,
    override val xMm: Float,
    override val yMm: Float,
    override val widthMm: Float = 75f,
    override val heightMm: Float = 28f,
    override val rotationDegrees: Float = 0f,
    val fontSizeSp: Float = 18f,
    val colorArgb: Long = 0xFF202124,
    val alignment: TextAlignment = TextAlignment.Start
) : EditableObject

enum class TextAlignment { Start, Center, End }

data class PageModel(
    val sourcePage: Int? = null,
    val widthMm: Float = A4_WIDTH_MM,
    val heightMm: Float = A4_HEIGHT_MM,
    val objects: List<EditableObject> = emptyList(),
    val regions: List<ProcessingRegion> = emptyList(),
    val pageProcessing: ProcessingParameters? = null,
    val regionProcessing: Map<String, ProcessingParameters> = emptyMap(),
) {
    init { require(widthMm.isFinite() && heightMm.isFinite() && widthMm > 0f && heightMm > 0f) { "Page dimensions must be finite positive millimetres." } }
}

data class ProcessingParameters(
    val fadePercent: Int = 0,
    val invert: Boolean = false,
) {
    fun reset() = ProcessingParameters()
}

data class NormalizedRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun constrained(): NormalizedRect {
        val l = left.coerceIn(0f, .999f)
        val t = top.coerceIn(0f, .999f)
        return NormalizedRect(l, t, right.coerceIn(l + .001f, 1f), bottom.coerceIn(t + .001f, 1f))
    }
}

data class ProcessingRegion(
    val id: String = UUID.randomUUID().toString(),
    val leftMm: Float,
    val topMm: Float,
    val rightMm: Float,
    val bottomMm: Float,
) {
    fun normalized(pageWidthMm: Float = A4_WIDTH_MM, pageHeightMm: Float = A4_HEIGHT_MM) = NormalizedRect(
        (leftMm / pageWidthMm).coerceIn(0f, 1f), (topMm / pageHeightMm).coerceIn(0f, 1f),
        (rightMm / pageWidthMm).coerceIn(0f, 1f), (bottomMm / pageHeightMm).coerceIn(0f, 1f),
    ).constrained()
}

data class DocumentSnapshot(val pages: List<PageModel>, val title: String)
