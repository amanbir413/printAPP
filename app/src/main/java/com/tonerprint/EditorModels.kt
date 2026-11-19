package com.tonerprint

import java.util.UUID

const val A4_WIDTH_MM = 210f
const val A4_HEIGHT_MM = 297f

data class CropRect(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
    fun constrained(): CropRect {
        val l = left.coerceIn(0f, .9f)
        val t = top.coerceIn(0f, .9f)
        return CropRect(l, t, right.coerceIn(l + .1f, 1f), bottom.coerceIn(t + .1f, 1f))
    }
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
