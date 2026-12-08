package com.tonerprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualDuplexTest {
    private fun pages(count: Int): List<PageModel> = List(count) { index ->
        if (index % 2 == 0) PageModel(sourcePage = index, widthMm = 210f, heightMm = 297f)
        else PageModel(sourcePage = index, widthMm = 297f, heightMm = 210f)
    }

    @Test fun printerReinsertionDefaultsMatchThePreviouslySelectedCanonSettings() {
        val config = ManualDuplexConfig()
        assertEquals(DuplexBinding.LongEdge, config.binding)
        assertEquals(DuplexStackOrder.LastPrintedOnTop, config.stackOrder)
        assertEquals(DuplexFeedOrder.TopOfStackFirst, config.feedOrder)
        assertEquals(DuplexPrintedSide.Down, config.printedSide)
        assertEquals(DuplexLeadingEdge.OriginalBottom, config.leadingEdge)
    }

    @Test fun oddAndEvenPagesAreSeparatedAndPairedByPhysicalSheet() {
        val one = planManualDuplex(pages(1), ManualDuplexConfig())
        assertEquals(listOf(1), one.frontPass.map { it.sourcePageNumber })
        assertEquals(listOf(null), one.reversePass.map { it.sourcePageNumber })
        assertTrue(one.reversePass.single().page.objects.isEmpty())

        val five = planManualDuplex(pages(5), ManualDuplexConfig(stackOrder = DuplexStackOrder.FirstPrintedOnTop))
        assertEquals(listOf(1, 3, 5), five.frontPass.map { it.sourcePageNumber })
        assertEquals(listOf(1, 2, 3), five.sheets.map { it.sheetNumber })
        assertEquals(listOf(2, 4, null), five.sheets.map { it.reversePageNumber })
        assertEquals(3, five.physicalSheetCount)
        assertTrue(five.reversePass.last().page.objects.isEmpty())
        assertEquals(210f, five.reversePass.last().page.widthMm)
        assertEquals(297f, five.reversePass.last().page.heightMm)

        val four = planManualDuplex(pages(4), ManualDuplexConfig(stackOrder = DuplexStackOrder.FirstPrintedOnTop))
        assertEquals(listOf(1, 3), four.frontPass.map { it.sourcePageNumber })
        assertEquals(listOf(2, 4), four.sheets.map { it.reversePageNumber })
    }

    @Test fun reversePassOrderFollowsOutputStackAndFeedOrder() {
        val firstOnTop = ManualDuplexConfig(stackOrder = DuplexStackOrder.FirstPrintedOnTop, feedOrder = DuplexFeedOrder.TopOfStackFirst)
        val lastOnTop = firstOnTop.copy(stackOrder = DuplexStackOrder.LastPrintedOnTop)
        val bottomFirst = firstOnTop.copy(feedOrder = DuplexFeedOrder.BottomOfStackFirst)
        assertEquals(listOf(2, 4, 6), planManualDuplex(pages(6), firstOnTop).reversePass.map { it.sourcePageNumber })
        assertEquals(listOf(6, 4, 2), planManualDuplex(pages(6), lastOnTop).reversePass.map { it.sourcePageNumber })
        assertEquals(listOf(6, 4, 2), planManualDuplex(pages(6), bottomFirst).reversePass.map { it.sourcePageNumber })
        assertEquals(listOf(2, 4, 6), planManualDuplex(pages(6), bottomFirst.copy(stackOrder = DuplexStackOrder.LastPrintedOnTop)).reversePass.map { it.sourcePageNumber })
    }

    @Test fun longAndShortEdgeFlipsUsePortraitAndLandscapePageOrientation() {
        val topFirst = ManualDuplexConfig(leadingEdge = DuplexLeadingEdge.OriginalTop)
        assertEquals(0f, duplexBackRotationDegrees(210f, 297f, topFirst.copy(binding = DuplexBinding.LongEdge)))
        assertEquals(180f, duplexBackRotationDegrees(210f, 297f, topFirst.copy(binding = DuplexBinding.ShortEdge)))
        assertEquals(180f, duplexBackRotationDegrees(297f, 210f, topFirst.copy(binding = DuplexBinding.LongEdge)))
        assertEquals(0f, duplexBackRotationDegrees(297f, 210f, topFirst.copy(binding = DuplexBinding.ShortEdge)))
        assertEquals(0f, duplexBackRotationDegrees(297f, 210f, topFirst.copy(binding = DuplexBinding.LongEdge, leadingEdge = DuplexLeadingEdge.OriginalBottom)))
        assertEquals(180f, duplexBackRotationDegrees(210f, 297f, topFirst.copy(printedSide = DuplexPrintedSide.Up)))
        val landscapePlan = planManualDuplex(
            listOf(PageModel(widthMm = 297f, heightMm = 210f)),
            topFirst.copy(binding = DuplexBinding.LongEdge),
        )
        assertEquals(180f, landscapePlan.reversePass.single().rotationDegrees)
    }

    @Test fun frontPassFailureOrCancellationNeverAllowsReversePass() {
        assertTrue(mayStartReversePass(DuplexJobOutcome.Completed))
        assertFalse(mayStartReversePass(DuplexJobOutcome.Running))
        assertFalse(mayStartReversePass(DuplexJobOutcome.Failed))
        assertFalse(mayStartReversePass(DuplexJobOutcome.Cancelled))
        assertTrue(duplexPassFailureMessage(DuplexPass.Front, DuplexJobOutcome.Failed).contains("not started"))
        assertTrue(duplexPassFailureMessage(DuplexPass.Reverse, DuplexJobOutcome.Cancelled).contains("not repeated"))
    }

    @Test fun partialPageRangeCannotBeUsedForEitherManualPass() {
        assertTrue(isCompletePrintPageSelection(3, listOf(0..Int.MAX_VALUE)))
        assertFalse(isCompletePrintPageSelection(3, listOf(0..1)))
        assertFalse(isCompletePrintPageSelection(3, listOf(1..1)))
    }
}
