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
    val detectedTextRegions: List<DetectedTextRegion> = emptyList(),
    val excludedDetectedTextIds: Set<String> = emptySet(),
    val protectedTextRegions: List<NormalizedRect> = emptyList(),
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
    val objects: List<EditableObject> = emptyList(),
    val regions: List<ProcessingRegion> = emptyList(),
    val protectedTextRegions: List<NormalizedRect> = emptyList(),
    val detectedTextRegions: List<DetectedTextRegion> = emptyList(),
    val excludedDetectedTextIds: Set<String> = emptySet(),
    val textDetectionAttempted: Boolean = false,
    val textDetectionComplete: Boolean = false,
    val textDetectionFailed: Boolean = false,
    val pageProcessing: ProcessingParameters? = null,
    val regionProcessing: Map<String, ProcessingParameters> = emptyMap(),
)

data class ProcessingParameters(
    val darknessPercent: Int = 100,
    val brightness: Int = 0,
    val contrastPercent: Int = 100,
    val grayscale: Boolean = false,
    val invert: Boolean = false,
    val sharpnessPercent: Int = 0,
    val imageOnly: Boolean = false,
) {
    fun reset() = ProcessingParameters(imageOnly = imageOnly)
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
    fun normalized() = NormalizedRect(
        (leftMm / A4_WIDTH_MM).coerceIn(0f, 1f), (topMm / A4_HEIGHT_MM).coerceIn(0f, 1f),
        (rightMm / A4_WIDTH_MM).coerceIn(0f, 1f), (bottomMm / A4_HEIGHT_MM).coerceIn(0f, 1f),
    ).constrained()
}

data class DetectedTextRegion(
    val bounds: NormalizedRect,
    val source: TextDetectionSource,
    val id: String = "${source.name}:${(bounds.left * 10_000).roundToInt()}:${(bounds.top * 10_000).roundToInt()}:${(bounds.right * 10_000).roundToInt()}:${(bounds.bottom * 10_000).roundToInt()}",
)
enum class TextDetectionSource { PdfText, OnDeviceOcr, Manual }

data class DocumentSnapshot(val pages: List<PageModel>, val title: String)
