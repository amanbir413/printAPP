package com.tonerprint

import java.io.File

internal data class OfficeTextRun(
    val text: String,
    val fontSizePt: Float = 11f,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val superscript: Boolean = false,
    val subscript: Boolean = false,
    val monospace: Boolean = false,
    val colorArgb: Int = 0xFF1A1A1A.toInt(),
    val highlightArgb: Int? = null,
)

internal enum class OfficeAlign { Start, Center, End, Justify }
internal enum class OfficeVAlign { Top, Center, Bottom }

internal sealed interface OfficeBlock

internal data class OfficeParagraphBlock(
    val runs: List<OfficeTextRun>,
    val alignment: OfficeAlign = OfficeAlign.Start,
    val spaceBeforePt: Float = 0f,
    val spaceAfterPt: Float = 4f,
    val lineSpacingMult: Float = 1.15f,
    val leftIndentPt: Float = 0f,
    val firstLineIndentPt: Float = 0f,
    val listMarker: String? = null,
    val backgroundArgb: Int? = null,
    val bottomBorderArgb: Int? = null,
    val keepWithNext: Boolean = false,
) : OfficeBlock

internal data class OfficeImageBlock(
    val imageFile: File,
    val widthPt: Float,
    val heightPt: Float,
    val alignment: OfficeAlign = OfficeAlign.Center,
    val spaceBeforePt: Float = 4f,
    val spaceAfterPt: Float = 6f,
) : OfficeBlock

internal data class OfficeTableCell(
    val blocks: List<OfficeBlock>,
    val colSpan: Int = 1,
    val rowSpan: Int = 1,
    val widthWeight: Float = 1f,
    val backgroundArgb: Int? = null,
    val borderColorArgb: Int = 0xFFB8BFC9.toInt(),
    val borderWidthPt: Float = 0.6f,
    val vAlign: OfficeVAlign = OfficeVAlign.Top,
    val paddingH: Float = 5f,
    val paddingV: Float = 4f,
)

internal data class OfficeTableRow(
    val cells: List<OfficeTableCell>,
    val isHeader: Boolean = false,
    val minHeightPt: Float = 0f,
)

internal data class OfficeTableBlock(
    val columnWeights: List<Float>,
    val rows: List<OfficeTableRow>,
    val spaceBeforePt: Float = 4f,
    val spaceAfterPt: Float = 8f,
) : OfficeBlock

internal data object OfficePageBreakBlock : OfficeBlock

internal data class OfficeSection(
    val pageWidthPt: Float,
    val pageHeightPt: Float,
    val marginLeftPt: Float,
    val marginTopPt: Float,
    val marginRightPt: Float,
    val marginBottomPt: Float,
    val headerText: String = "",
    val footerText: String = "",
    val blocks: List<OfficeBlock>,
)

internal enum class SlideShapeKind { Rect, RoundRect, Ellipse, Line }

internal sealed interface SlideElement {
    val xPt: Float
    val yPt: Float
    val widthPt: Float
    val heightPt: Float
    val rotationDeg: Float
}

internal data class SlideShapeElement(
    override val xPt: Float,
    override val yPt: Float,
    override val widthPt: Float,
    override val heightPt: Float,
    override val rotationDeg: Float = 0f,
    val kind: SlideShapeKind = SlideShapeKind.Rect,
    val fillArgb: Int? = null,
    val strokeArgb: Int? = null,
    val strokeWidthPt: Float = 0.75f,
    val paragraphs: List<OfficeParagraphBlock> = emptyList(),
    val vAlign: OfficeVAlign = OfficeVAlign.Top,
    val insetLeftPt: Float = 6f,
    val insetTopPt: Float = 3.5f,
    val insetRightPt: Float = 6f,
    val insetBottomPt: Float = 3.5f,
    val fontScalePercent: Float = 100f,
) : SlideElement

internal data class SlideImageElement(
    override val xPt: Float,
    override val yPt: Float,
    override val widthPt: Float,
    override val heightPt: Float,
    override val rotationDeg: Float = 0f,
    val imageFile: File,
    val cropLeft: Float = 0f,
    val cropTop: Float = 0f,
    val cropRight: Float = 1f,
    val cropBottom: Float = 1f,
) : SlideElement

internal data class SlideTableElement(
    override val xPt: Float,
    override val yPt: Float,
    override val widthPt: Float,
    override val heightPt: Float,
    override val rotationDeg: Float = 0f,
    val table: OfficeTableBlock,
) : SlideElement

internal data class OfficeSlide(
    val slideWidthPt: Float,
    val slideHeightPt: Float,
    val backgroundArgb: Int = 0xFFFFFFFF.toInt(),
    val backgroundImage: File? = null,
    val elements: List<SlideElement>,
)

internal sealed interface ParsedOfficeDocument {
    data class WordDocument(
        val sections: List<OfficeSection>,
        val extractedMedia: List<File>,
    ) : ParsedOfficeDocument

    data class PowerPointDeck(
        val slides: List<OfficeSlide>,
        val extractedMedia: List<File>,
    ) : ParsedOfficeDocument
}
