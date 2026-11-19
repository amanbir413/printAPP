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
    val crop: CropRect = CropRect()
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
    val objects: List<EditableObject> = emptyList()
)

data class DocumentSnapshot(val pages: List<PageModel>, val title: String)
