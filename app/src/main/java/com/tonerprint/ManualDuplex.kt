package com.tonerprint

internal enum class DuplexBinding { LongEdge, ShortEdge }
internal enum class DuplexStackOrder { FirstPrintedOnTop, LastPrintedOnTop }
internal enum class DuplexFeedOrder { TopOfStackFirst, BottomOfStackFirst }
internal enum class DuplexPrintedSide { Up, Down }
internal enum class DuplexLeadingEdge { OriginalTop, OriginalBottom }
internal enum class DuplexPass { Front, Reverse }
internal enum class DuplexJobOutcome { Running, Completed, Failed, Cancelled }
internal enum class DuplexUiStage { FrontPrinting, Reinsertion, ReversePrinting }

internal data class ManualDuplexConfig(
    val binding: DuplexBinding = DuplexBinding.LongEdge,
    val stackOrder: DuplexStackOrder = DuplexStackOrder.LastPrintedOnTop,
    val feedOrder: DuplexFeedOrder = DuplexFeedOrder.TopOfStackFirst,
    val printedSide: DuplexPrintedSide = DuplexPrintedSide.Down,
    val leadingEdge: DuplexLeadingEdge = DuplexLeadingEdge.OriginalBottom,
)

/** One physical sheet and the two document sides assigned to it. Page numbers are 1-based. */
internal data class DuplexSheet(
    val sheetNumber: Int,
    val frontPageNumber: Int,
    val front: PageModel,
    val reversePageNumber: Int?,
    val reverse: PageModel,
    val reverseRotationDegrees: Float,
)

internal data class DuplexPassPage(
    val sheetNumber: Int,
    val sourcePageNumber: Int?,
    val page: PageModel,
    val rotationDegrees: Float,
)

internal data class ManualDuplexPlan(
    val sheets: List<DuplexSheet>,
    val frontPass: List<DuplexPassPage>,
    val reversePass: List<DuplexPassPage>,
) {
    val physicalSheetCount: Int get() = sheets.size
}

internal data class DuplexWorkflowUi(
    val stage: DuplexUiStage,
    val config: ManualDuplexConfig,
    val pageCount: Int,
    val physicalSheetCount: Int,
)

/** Plans sheet pairing first, then orders reverse sides for the configured stack/feed path. */
internal fun planManualDuplex(pages: List<PageModel>, config: ManualDuplexConfig): ManualDuplexPlan {
    require(pages.isNotEmpty()) { "A document must contain at least one page." }
    val sheets = pages.indices.step(2).map { frontIndex ->
        val front = pages[frontIndex]
        val reverseIndex = frontIndex + 1
        val reverse = pages.getOrNull(reverseIndex) ?: PageModel(widthMm = front.widthMm, heightMm = front.heightMm)
        val reversePageNumber = pages.getOrNull(reverseIndex)?.let { reverseIndex + 1 }
        DuplexSheet(
            sheetNumber = frontIndex / 2 + 1,
            frontPageNumber = frontIndex + 1,
            front = front,
            reversePageNumber = reversePageNumber,
            reverse = reverse,
            reverseRotationDegrees = duplexBackRotationDegrees(front.widthMm, front.heightMm, config),
        )
    }
    val firstOnTop = config.stackOrder == DuplexStackOrder.FirstPrintedOnTop
    val topFirst = config.feedOrder == DuplexFeedOrder.TopOfStackFirst
    val ascendingSheetOrder = firstOnTop == topFirst
    val feedSheets = if (ascendingSheetOrder) sheets else sheets.asReversed()
    return ManualDuplexPlan(
        sheets = sheets,
        frontPass = sheets.map { DuplexPassPage(it.sheetNumber, it.frontPageNumber, it.front, 0f) },
        // Include a true blank page for an odd document so the unmatched sheet is fed in its
        // correct stack position and subsequent backs remain paired with their front sides.
        reversePass = feedSheets.map { DuplexPassPage(it.sheetNumber, it.reversePageNumber, it.reverse, it.reverseRotationDegrees) },
    )
}

/**
 * Rotation needed to keep reverse-side text upright after flipping the sheet at the selected
 * binding edge. Portrait long-edge binding flips left/right; landscape long-edge flips top/bottom.
 * The feed calibration combines the original leading edge and exposed face. Either changing
 * from top-edge/printed-side-down changes the reverse raster's half-turn orientation.
 */
internal fun duplexBackRotationDegrees(widthMm: Float, heightMm: Float, config: ManualDuplexConfig): Float {
    require(widthMm.isFinite() && heightMm.isFinite() && widthMm > 0f && heightMm > 0f)
    val portrait = heightMm >= widthMm
    val bindingRotation = when (config.binding) {
        DuplexBinding.LongEdge -> if (portrait) 0f else 180f
        DuplexBinding.ShortEdge -> if (portrait) 180f else 0f
    }
    val bottomEdgeCorrection = if (config.leadingEdge == DuplexLeadingEdge.OriginalBottom) 180f else 0f
    val printedFaceCorrection = if (config.printedSide == DuplexPrintedSide.Up) 180f else 0f
    val feedCorrection = (bottomEdgeCorrection + printedFaceCorrection) % 360f
    return (bindingRotation + feedCorrection) % 360f
}

internal fun mayStartReversePass(frontOutcome: DuplexJobOutcome): Boolean = frontOutcome == DuplexJobOutcome.Completed

internal fun duplexPassFailureMessage(pass: DuplexPass, outcome: DuplexJobOutcome): String = when (outcome) {
    DuplexJobOutcome.Failed -> if (pass == DuplexPass.Front) "Front-side print failed. The reverse-side pass was not started." else "Reverse-side print failed. Check the printer before retrying; the pass was not repeated."
    DuplexJobOutcome.Cancelled -> if (pass == DuplexPass.Front) "Front-side print was cancelled. The reverse-side pass was not started." else "Reverse-side print was cancelled. It was not repeated."
    DuplexJobOutcome.Running -> "The print job is still running."
    DuplexJobOutcome.Completed -> ""
}
