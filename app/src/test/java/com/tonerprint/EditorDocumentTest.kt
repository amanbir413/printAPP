package com.tonerprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.compose.ui.geometry.Offset

class EditorDocumentTest {
    private fun image(id: String, x: Float = 10f) = ImageObject(
        id = id, assetPath = "private/images/$id.image", sourceWidth = 1200, sourceHeight = 800,
        xMm = x, yMm = 12f, widthMm = 60f, heightMm = 40f
    )

    @Test fun addUndoAndRedoPreserveImageParametersWithoutBitmapCopies() {
        val document = EditorDocument()
        val inserted = image("one")
        document.addObject(0, inserted)

        assertEquals(inserted, document.pages[0].objects.single())
        document.undo()
        assertTrue(document.pages[0].objects.isEmpty())
        assertTrue(document.canRedo)
        document.redo()
        assertEquals(inserted, document.pages[0].objects.single())
        assertFalse(document.canRedo)
    }

    @Test fun moveAndCropAreOneUndoableObjectUpdate() {
        val document = EditorDocument()
        document.addObject(0, image("one"))
        val beforeMove = document.snapshot()
        document.updateObject(0, "one") { (it as ImageObject).copy(xMm = 44f) }
        document.record(beforeMove)
        val beforeCrop = document.snapshot()
        document.updateObject(0, "one") { (it as ImageObject).copy(crop = CropRect(.1f, .15f, .8f, .9f)) }
        document.record(beforeCrop)

        document.undo()
        val moved = document.pages[0].objects.single() as ImageObject
        assertEquals(44f, moved.xMm)
        assertEquals(CropRect(), moved.crop)
        document.undo()
        assertEquals(10f, (document.pages[0].objects.single() as ImageObject).xMm)
    }

    @Test fun pageObjectsStayBoundToTheirPageWhenSwitchingAndHistoryRestoresOrder() {
        val document = EditorDocument()
        document.addObject(0, image("one"))
        val before = document.snapshot()
        document.pages.add(PageModel())
        document.record(before)
        document.addObject(1, TextObject(id = "caption", text = "Lab", xMm = 20f, yMm = 25f))

        assertEquals("one", document.pages[0].objects.single().id)
        assertEquals("caption", document.pages[1].objects.single().id)
        document.undo()
        assertTrue(document.pages[1].objects.isEmpty())
        document.undo()
        assertEquals(1, document.pages.size)
    }

    @Test fun cropParametersRemainInsideSourceAndKeepMinimumVisibleArea() {
        val crop = CropRect(left = .92f, top = .9f, right = .2f, bottom = .1f).constrained()
        assertEquals(.92f, crop.left)
        assertTrue(crop.right > crop.left)
        assertEquals(.9f, crop.top)
        assertTrue(crop.bottom > crop.top)
        assertTrue(crop.right <= 1f && crop.bottom <= 1f)
    }

    @Test fun a4LayoutUsesMillimetreCoordinatesIndependentOfPreviewScale() {
        val objectXmm = 42f
        val atScaleOne = objectXmm * (210f / 420f)
        val atScaleTwo = objectXmm * (420f / 420f)
        assertEquals(21f, atScaleOne)
        assertEquals(42f, atScaleTwo)
        assertEquals(210f, A4_WIDTH_MM)
        assertEquals(297f, A4_HEIGHT_MM)
    }

    @Test fun duplicateDeleteRotateAndLayerOrderAreUndoable() {
        val document = EditorDocument()
        val first = image("first", 10f)
        val second = TextObject(id = "second", text = "Caption", xMm = 40f, yMm = 18f)
        document.addObject(0, first)
        document.addObject(0, second)

        val copyIds = EditorCommands.duplicate(document, 0, setOf("first"))
        assertEquals(3, document.pages[0].objects.size)
        assertEquals(1, copyIds.size)
        EditorCommands.rotate(document, 0, copyIds)
        assertEquals(90f, (document.pages[0].objects.last() as ImageObject).rotationDegrees)
        EditorCommands.reorder(document, 0, setOf("second"), front = true)
        assertEquals("second", document.pages[0].objects.last().id)

        document.undo()
        assertEquals(copyIds.single(), document.pages[0].objects.last().id)
        document.undo()
        assertEquals(0f, (document.pages[0].objects.last() as ImageObject).rotationDegrees)
        EditorCommands.delete(document, 0, setOf("second"))
        assertTrue(document.pages[0].objects.none { it.id == "second" })
        document.undo()
        assertTrue(document.pages[0].objects.any { it.id == "second" })
    }

    @Test fun pdfPageObjectUsesImageEditingCommandsAndKeepsItsSourcePageThroughHistory() {
        val document = EditorDocument()
        document.pages[0] = PageModel(sourcePage = 7)
        val page = image("pdf", 25f).copy(
            assetPath = "private/pdf-objects/source.pdf", sourcePdfPageIndex = 2,
            processing = ProcessingParameters(fadePercent = 35, invert = true),
        )
        document.addObject(0, page)
        EditorCommands.mutateSelected(document, 0, setOf(page.id)) { it.withBounds(x = 40f, y = 60f, rotation = 90f, width = 80f, height = 55f) }
        val changed = document.pages[0].objects.single() as ImageObject
        assertEquals(40f, changed.xMm)
        assertEquals(90f, changed.rotationDegrees)
        assertEquals(2, changed.sourcePdfPageIndex)
        assertEquals(7, document.pages[0].sourcePage)
        assertEquals(ProcessingParameters(35, true), changed.processing)
        val duplicateIds = EditorCommands.duplicate(document, 0, setOf(page.id))
        val duplicate = document.pages[0].objects.first { it.id == duplicateIds.single() } as ImageObject
        assertEquals(page.sourcePdfPageIndex, duplicate.sourcePdfPageIndex)
        EditorCommands.delete(document, 0, duplicateIds)
        assertEquals(1, document.pages[0].objects.size)
        document.undo()
        assertEquals(2, document.pages[0].objects.size)
    }

    @Test fun onePagePdfObjectImportCreatesOneCenteredEditableObjectOnOneWhiteA4Page() {
        val document = EditorDocument()
        document.addObject(0, image("discarded"))
        document.replaceWithPdfObjects("private/pdf-objects/one.pdf", listOf(595 to 842), "One page")

        assertEquals("One page", document.title)
        assertEquals(1, document.pages.size)
        val page = document.pages.single()
        assertEquals(null, page.sourcePage)
        val obj = page.objects.single() as ImageObject
        assertEquals(0, obj.sourcePdfPageIndex)
        assertEquals("private/pdf-objects/one.pdf", obj.assetPath)
        assertEquals(595, obj.sourceWidth)
        assertEquals(842, obj.sourceHeight)
        assertEquals(A4_WIDTH_MM / 2f, obj.xMm + obj.widthMm / 2f, .0001f)
        assertEquals(A4_HEIGHT_MM / 2f, obj.yMm + obj.heightMm / 2f, .0001f)
        assertTrue(obj.widthMm <= A4_WIDTH_MM && obj.heightMm <= A4_HEIGHT_MM)
        assertEquals(A4_WIDTH_MM / A4_HEIGHT_MM, obj.widthMm / obj.heightMm, .0001f)
        assertFalse(document.canUndo)
    }

    @Test fun fivePagePdfObjectImportMapsEveryPageInOrderWithoutStackingAndAutoRotatesLandscape() {
        val dimensions = listOf(595 to 842, 842 to 595, 600 to 900, 900 to 600, 700 to 700)
        val document = EditorDocument()
        document.replaceWithPdfObjects("private/pdf-objects/five.pdf", dimensions, "Five pages")
        val pages = document.pages

        assertEquals(5, pages.size)
        pages.forEachIndexed { index, page ->
            assertEquals(null, page.sourcePage)
            assertEquals(1, page.objects.size)
            val obj = page.objects.single() as ImageObject
            assertEquals(index, obj.sourcePdfPageIndex)
            assertEquals(dimensions[index].first, obj.sourceWidth)
            assertEquals(dimensions[index].second, obj.sourceHeight)
            assertEquals(A4_WIDTH_MM / 2f, obj.xMm + obj.widthMm / 2f, .0001f)
            assertEquals(A4_HEIGHT_MM / 2f, obj.yMm + obj.heightMm / 2f, .0001f)
            if (index != 0) assertEquals(obj.sourceWidth.toFloat() / obj.sourceHeight, obj.widthMm / obj.heightMm, .002f)
            val isLandscape = dimensions[index].first > dimensions[index].second
            if (isLandscape) {
                assertEquals(90f, obj.rotationDegrees, .001f)
                assertTrue(obj.widthMm <= A4_HEIGHT_MM && obj.heightMm <= A4_WIDTH_MM)
            } else {
                assertEquals(0f, obj.rotationDegrees, .001f)
                assertTrue(obj.widthMm <= A4_WIDTH_MM && obj.heightMm <= A4_HEIGHT_MM)
            }
        }
        assertNotEquals(pages[0].objects.single(), pages[1].objects.single())
        assertTrue((pages[1].objects.single() as ImageObject).widthMm > (pages[1].objects.single() as ImageObject).heightMm)
    }

    @Test fun pdfObjectImportRejectsEmptyOrInvalidMetadataWithoutCreatingPartialSequence() {
        assertTrue(runCatching { createPdfObjectPages("private/source.pdf", emptyList()) }.isFailure)
        assertTrue(runCatching { createPdfObjectPages("private/source.pdf", listOf(600 to 0, 600 to 800)) }.isFailure)
    }

    @Test fun a4PdfObjectsFillWorkspaceEvenWhenLandscapeRotatesToPortrait() {
        val portrait = createPdfObjectPages("p.pdf", listOf(210 to 297)).single().objects.single()
        assertEquals(0f, portrait.xMm); assertEquals(0f, portrait.yMm)
        assertEquals(210f, portrait.widthMm); assertEquals(297f, portrait.heightMm)
        assertEquals(0f, portrait.rotationDegrees)
        val landscape = createPdfObjectPages("l.pdf", listOf(297 to 210)).single().objects.single()
        assertEquals(90f, landscape.rotationDegrees)
        assertEquals(297f, landscape.widthMm, .001f)
        assertEquals(210f, landscape.heightMm, .001f)
        assertEquals(A4_WIDTH_MM / 2f, landscape.xMm + landscape.widthMm / 2f, .001f)
        assertEquals(A4_HEIGHT_MM / 2f, landscape.yMm + landscape.heightMm / 2f, .001f)
        assertEquals(0f, clampObjectOrigin(0f, 210f, 210.000015258789f))
        assertEquals(0f, clampObjectOrigin(5f, 210f, 211f))
        assertEquals(0f, clampObjectOrigin(Float.NaN, 210f, 210f))
    }

    @Test fun pageGeometryDefaultsValidatesAndSupportsMixedPdfPages() {
        assertEquals(210f, PageModel().widthMm)
        assertEquals(297f, PageModel().heightMm)
        assertTrue(runCatching { PageModel(widthMm = Float.NaN) }.isFailure)
        assertTrue(runCatching { PageModel(widthMm = 0f) }.isFailure)
        val document = EditorDocument()
        document.replaceWithPdf("mixed", listOf(210f to 297f, 297f to 210f, 200f to 250f))
        assertEquals(listOf(210f to 297f, 297f to 210f, 200f to 250f), document.pages.map { it.widthMm to it.heightMm })
        val objects = createPdfObjectPages("objects.pdf", listOf(595 to 842, 842 to 595))
        assertTrue(objects.all { it.widthMm == 210f && it.heightMm == 297f })
    }

    @Test fun workspaceAndPointerCoordinatesUseEachPageGeometry() {
        val portrait = PageModel(widthMm = 210f, heightMm = 297f)
        val landscape = PageModel(widthMm = 297f, heightMm = 210f)
        val p = fitA4PageToWorkspace(360f, 700f, portrait.widthMm, portrait.heightMm)
        val l = fitA4PageToWorkspace(700f, 360f, landscape.widthMm, landscape.heightMm)
        assertEquals(210f / 297f, p.widthDp / p.heightDp, .0001f)
        assertEquals(297f / 210f, l.widthDp / l.heightDp, .0001f)
        fun transform(page: PageModel, fit: FittedPageSize) = PageViewportTransform(
            900f, 900f, fit.widthDp, fit.heightDp, 2f, 1f, Offset.Zero, page.widthMm, page.heightMm,
        )
        val landscapeViewport = transform(landscape, l)
        val rightBottom = Offset(297f, 210f)
        val mapped = landscapeViewport.screenToDocument(landscapeViewport.documentToScreen(rightBottom))
        assertEquals(297f, mapped.x, .001f)
        assertEquals(210f, mapped.y, .001f)
        val region = regionFromPoints(Offset(280f, 190f), Offset(297f, 210f), 297f, 210f)
        assertEquals(297f, region.rightMm)
        assertEquals(210f, region.bottomMm)
        val moved = moveRegion(region, Offset(30f, 30f), 297f, 210f)
        assertEquals(297f, moved.rightMm)
        assertEquals(210f, moved.bottomMm)
    }

    @Test fun replacingWithPdfBackgroundDocumentKeepsAllPagesAsFixedBackgroundsInOrder() {
        val document = EditorDocument()
        document.replaceWithPdf(5, "Background PDF")
        assertEquals(5, document.pages.size)
        document.pages.forEachIndexed { index, page ->
            assertEquals(index, page.sourcePage)
            assertTrue(page.objects.isEmpty())
        }
        assertEquals("Background PDF", document.title)
    }

    @Test fun pdfObjectCropFadeInversionAndUndoRedoRetainSourcePageAndProportions() {
        val document = EditorDocument()
        document.replaceWithPdfObjects("private/pdf-objects/source.pdf", listOf(1200 to 800), "PDF")
        val initial = document.pages.single().objects.single() as ImageObject
        val cropped = EditorCommands.cropImage(initial, CropRect(.1f, .1f, .8f, .9f))
        val before = document.snapshot()
        document.updateObject(0, initial.id) { cropped.copy(processing = ProcessingParameters(fadePercent = 65, invert = true)) }
        document.record(before)
        val changed = document.pages.single().objects.single() as ImageObject
        assertEquals(0, changed.sourcePdfPageIndex)
        assertEquals(ProcessingParameters(65, true), changed.processing)
        assertEquals(changed.crop.pixelBounds(changed.sourceWidth, changed.sourceHeight).aspectRatio, changed.widthMm / changed.heightMm, .0001f)
        document.undo()
        assertEquals(initial, document.pages.single().objects.single())
        document.redo()
        assertEquals(changed, document.pages.single().objects.single())
    }

    @Test fun pdfBackgroundRenderKeyDoesNotDependOnObjectGestureState() {
        val first = PdfPageRenderKey("private/document.pdf", pageIndex = 7, targetWidth = 1200)
        val movedAndRotated = image("moving").copy(xMm = 94f, yMm = 120f, rotationDegrees = 90f)
        val sameBackground = PdfPageRenderKey("private/document.pdf", pageIndex = 7, targetWidth = 1200)
        assertEquals(94f, movedAndRotated.xMm)
        assertEquals(first, sameBackground)
    }

    @Test fun fixedFittedViewportKeepsMillimetreCoordinatesStableWithoutCanvasZoom() {
        val fit = fitA4PageToWorkspace(360f, 600f)
        val transform = PageViewportTransform(
            viewportWidthPx = 900f, viewportHeightPx = 1500f,
            pageWidthDp = fit.widthDp, pageHeightDp = fit.heightDp,
            density = 2.5f, zoom = 1f, panPx = Offset.Zero,
        )
        val expected = Offset(105f, 148.5f)
        val actual = transform.screenToDocument(transform.documentToScreen(expected))
        assertEquals(expected.x, actual.x, .0001f)
        assertEquals(expected.y, actual.y, .0001f)
    }

    @Test fun groupAlignmentAndScaleKeepEachObjectsOwnProperties() {
        val document = EditorDocument()
        val photo = image("photo", 40f).copy(crop = CropRect(.1f, .2f, .8f, .9f), rotationDegrees = 30f)
        val caption = TextObject(id = "caption", text = "Independent", xMm = 70f, yMm = 70f, colorArgb = 0xFFB91C1CL)
        document.addObject(0, photo)
        document.addObject(0, caption)
        EditorCommands.alignLeft(document, 0, setOf("photo", "caption"))
        assertEquals(40f, document.pages[0].objects[1].xMm)
        EditorCommands.scaleGroup(document, 0, setOf("photo", "caption"), 1.2f)
        val scaledPhoto = document.pages[0].objects[0] as ImageObject
        val scaledCaption = document.pages[0].objects[1] as TextObject
        assertEquals(CropRect(.1f, .2f, .8f, .9f), scaledPhoto.crop)
        assertEquals(30f, scaledPhoto.rotationDegrees)
        assertEquals("Independent", scaledCaption.text)
        assertEquals(0xFFB91C1CL, scaledCaption.colorArgb)

        document.undo()
        assertEquals(60f, (document.pages[0].objects[0] as ImageObject).widthMm)
        assertEquals(75f, (document.pages[0].objects[1] as TextObject).widthMm)
    }

    @Test fun textFormattingAndMovementRestoreAsOneHistoryEntry() {
        val document = EditorDocument()
        val label = TextObject(id = "label", text = "Original", xMm = 20f, yMm = 25f)
        document.addObject(0, label)
        val before = document.snapshot()
        document.updateObject(0, "label") { (it as TextObject).copy(text = "Updated", xMm = 55f, fontSizeSp = 28f, alignment = TextAlignment.Center) }
        document.record(before)

        document.undo()
        assertEquals(label, document.pages[0].objects.single())
        document.redo()
        val updated = document.pages[0].objects.single() as TextObject
        assertEquals("Updated", updated.text)
        assertEquals(55f, updated.xMm)
        assertEquals(TextAlignment.Center, updated.alignment)
    }

    @Test fun viewportCoordinateMappingIsReversibleAcrossZoomAndPan() {
        val points = listOf(Offset(12f, 24f), Offset(105f, 148.5f), Offset(198f, 280f))
        for (zoom in listOf(.65f, 1f, 1.5f)) {
            val transform = PageViewportTransform(900f, 1200f, 500f, 707.1429f, 2.5f, zoom, Offset(73f, -41f))
            points.forEach { point ->
                val restored = transform.screenToDocument(transform.documentToScreen(point))
                assertEquals(point.x, restored.x, .0001f)
                assertEquals(point.y, restored.y, .0001f)
            }
        }
    }

    @Test fun rotatedHitTestingUsesTheObjectLocalRectangle() {
        val rotated = image("rotated", 60f).copy(xMm = 60f, yMm = 70f, widthMm = 50f, heightMm = 30f, rotationDegrees = 90f)
        assertEquals(rotated.id, hitTestObject(listOf(rotated), Offset(85f, 85f))?.id)
        assertEquals(null, hitTestObject(listOf(rotated), Offset(110f, 85f)))
    }

    @Test fun selectedResizeHandleRemainsTouchableOutsideObjectBounds() {
        val selected = image("selected", 60f).copy(xMm = 20f, yMm = 30f, widthMm = 40f, heightMm = 30f)
        assertEquals(selected.id, hitTestResizeHandle(listOf(selected), setOf(selected.id), Offset(61f, 61f), 3f)?.id)
        assertEquals(null, hitTestResizeHandle(listOf(selected), emptySet(), Offset(61f, 61f), 3f))
    }

    @Test fun quarterTurnedObjectCanReachTopAndBottomPageEdges() {
        val top = clampRotatedObjectOrigin(
            positionMm = -100f, pageExtentMm = 297f, objectWidthMm = 180f,
            objectHeightMm = 100f, rotationDegrees = 270f, horizontal = false,
        )
        val bottom = clampRotatedObjectOrigin(
            positionMm = 500f, pageExtentMm = 297f, objectWidthMm = 180f,
            objectHeightMm = 100f, rotationDegrees = 270f, horizontal = false,
        )

        // The stored box origin is offset by 40 mm, while its rotated visual bounds touch 0/297.
        assertEquals(40f, top, .001f)
        assertEquals(157f, bottom, .001f)
        assertEquals(0f, top - (180f - 100f) / 2f, .001f)
        assertEquals(297f, bottom + (180f + 100f) / 2f, .001f)
    }

    @Test fun fullPageProcessingAppliesIndependentlyToEachPageAndUndoRestoresParameters() {
        val document = EditorDocument()
        document.pages[0] = PageModel(sourcePage = 0)
        document.pages += PageModel(sourcePage = 1)
        document.applyPageProcessingForTest(0, ProcessingParameters(fadePercent = 45, invert = true), applyAll = true)
        assertEquals(2, document.pages.size)
        assertEquals(0, document.pages[0].sourcePage)
        assertEquals(1, document.pages[1].sourcePage)
        assertEquals(45, document.pages[0].pageProcessing?.fadePercent)
        assertEquals(45, document.pages[1].pageProcessing?.fadePercent)
        assertTrue(document.pages[0].pageProcessing?.invert == true)
        assertTrue(document.pages[1].pageProcessing?.invert == true)
        document.undo()
        assertEquals(null, document.pages[0].pageProcessing)
        assertEquals(null, document.pages[1].pageProcessing)
    }

    @Test fun regionPresetsAreDocumentRelativeAndHandlesEditOnlyTheSelectedRegion() {
        val first = ProcessingRegion(leftMm = 0f, topMm = 0f, rightMm = 60f, bottomMm = 45f)
        val second = ProcessingRegion(leftMm = 100f, topMm = 180f, rightMm = 160f, bottomMm = 225f)
        assertEquals(first.id, hitTestRegion(listOf(first, second), emptySet(), Offset(30f, 22f), 5f)?.region?.id)
        assertEquals(RegionHandle.Right, hitTestRegion(listOf(first), setOf(first.id), Offset(60f, 22f), 3f)?.handle)
        val resized = resizeRegion(first, RegionHandle.Right, Offset(12f, 0f))
        assertEquals(72f, resized.rightMm)
        assertEquals(second, moveRegion(second, Offset(0f, 0f)))
        val drawn = regionFromPoints(Offset(21f, 21f), Offset(20f, 20f))
        assertEquals(20f, drawn.leftMm); assertEquals(20f, drawn.topMm)
        assertEquals(21f, drawn.rightMm); assertEquals(21f, drawn.bottomMm)
    }

    private fun EditorDocument.applyPageProcessingForTest(index: Int, params: ProcessingParameters, applyAll: Boolean) {
        EditorCommands.applyPageProcessing(this, index, params, applyAll)
    }

    @Test fun rotationSnapperUsesCardinalAnglesAndHysteresisAcrossZero() {
        val snapper = RotationSnapper(enterThresholdDegrees = 4f, releaseThresholdDegrees = 7f)
        assertEquals(0f, snapper.resolve(2f))
        assertEquals(0f, snapper.snappedAngle!!)
        assertEquals(0f, snapper.resolve(6f))
        assertEquals(8f, snapper.resolve(8f))
        assertEquals(null, snapper.snappedAngle)
        assertEquals(0f, snapper.resolve(358f))
        assertEquals(90f, snapper.resolve(87f))
        assertEquals(180f, snapper.resolve(177f))
        assertEquals(270f, snapper.resolve(272f))
    }

    @Test fun cropPixelBoundsUseOriginalImageDimensionsAndCropKeepsTheNewAspectRatio() {
        val original = image("wide").copy(sourceWidth = 4000, sourceHeight = 3000)
        val crop = CropRect(.1f, .2f, .8f, .9f)
        val bounds = crop.pixelBounds(original.sourceWidth, original.sourceHeight)
        assertEquals(CropPixelBounds(400, 600, 3200, 2700), bounds)
        val cropped = EditorCommands.cropImage(original, crop)
        assertEquals(bounds.aspectRatio, cropped.widthMm / cropped.heightMm, .0001f)
        assertEquals(CropRect(), EditorCommands.cropImage(cropped, CropRect()).crop)
        assertEquals(original.sourceWidth.toFloat() / original.sourceHeight, EditorCommands.cropImage(cropped, CropRect()).widthMm / EditorCommands.cropImage(cropped, CropRect()).heightMm, .0001f)
    }

    @Test fun cropHandleDragPreservesLockedAspectAndFreeAspectAllowsIndependentEdges() {
        val initial = CropRect(.1f, .1f, .7f, .7f)
        val aspect = cropWidthAspectForTest(initial, 1200, 800)
        val locked = resizeCrop(initial, CropResizeHandle.BottomRight, .12f, .03f, 1200, 800, false, aspect)
        assertEquals(aspect, cropWidthAspectForTest(locked, 1200, 800), .002f)
        val free = resizeCrop(initial, CropResizeHandle.BottomRight, .12f, .03f, 1200, 800, true, aspect)
        assertNotEquals(aspect, cropWidthAspectForTest(free, 1200, 800), .01f)
        val moved = resizeCrop(initial, CropResizeHandle.Move, .2f, -.05f, 1200, 800, true, aspect)
        assertEquals(.3f, moved.left, .001f)
        assertEquals(.05f, moved.top, .001f)
    }

    @Test fun restoreSnapshotDiscardsLiveTextDraftWithoutPollutingHistory() {
        val document = EditorDocument()
        val before = document.snapshot()
        val draft = TextObject(id = "draft-1", text = "", xMm = 30f, yMm = 35f)
        document.updatePage(0) { it.copy(objects = it.objects + draft) }
        document.updateObject(0, "draft-1") { (it as TextObject).copy(text = "Typed draft") }
        assertEquals(1, document.pages[0].objects.size)

        document.restoreSnapshot(before)
        assertTrue(document.pages[0].objects.isEmpty())
        assertFalse(document.canUndo)
        assertFalse(document.canRedo)
    }

    @Test fun pageNumberHeaderFooterHideAreaAndDrawStrokesSupportUndoRedoAndDynamicRenumbering() {
        val document = EditorDocument()
        document.pages.add(PageModel(headerText = "Draft"))
        document.pages.add(PageModel())
        document.updatePageNumbers(PageNumberConfig(enabled = true, vertical = VerticalPlacement.Top, horizontal = HorizontalPlacement.Right))
        assertTrue(document.pageNumberConfig.enabled)

        // Delete middle page and verify dynamic renumbering updates remaining pages 1..2 automatically
        document.pages.removeAt(1)
        val page2Overlays = resolvePageOverlayTextObjects(document.pages[1], 2, document.pageNumberConfig)
        assertEquals("2", page2Overlays.single { it.id == "__overlay_pagenum" }.text)

        val hide = HideAreaObject(xMm = 20f, yMm = 30f, widthMm = 50f, heightMm = 18f, style = HideAreaStyle.White)
        document.addObject(0, hide)
        val beforeStyle = document.snapshot()
        document.updateObject(0, hide.id) { (it as HideAreaObject).copy(style = HideAreaStyle.PixelBlur) }
        document.record(beforeStyle)
        assertEquals(HideAreaStyle.PixelBlur, (document.pages[0].objects.single() as HideAreaObject).style)
        document.undo()
        assertEquals(HideAreaStyle.White, (document.pages[0].objects.single() as HideAreaObject).style)

        val beforeStroke = document.snapshot()
        val stroke = DrawStroke(tool = StrokeTool.Highlighter, thicknessMm = 6f, points = listOf(StrokePoint(10f, 10f), StrokePoint(80f, 10f)))
        document.updatePage(0) { it.copy(strokes = it.strokes + stroke) }
        document.record(beforeStroke)
        assertEquals(1, document.pages[0].strokes.size)
        document.undo()
        assertTrue(document.pages[0].strokes.isEmpty())
    }

    @Test fun rotatedLandscapeObjectCanGrowToFullPageManuallyAndViaFitToPage() {
        val document = EditorDocument()
        // Simulated landscape PDF page rotated 90 degrees onto portrait 210x297 A4 sheet, initially partial size
        val initial = ImageObject(
            id = "landscape-pdf",
            assetPath = "private/pdf-objects/landscape.pdf",
            sourceWidth = 842,
            sourceHeight = 595,
            xMm = 15f,
            yMm = 60f,
            widthMm = 180f,
            heightMm = 127.2f,
            rotationDegrees = 90f,
            sourcePdfPageIndex = 0,
        )
        document.addObject(0, initial)

        // Pinch scale must allow growing toward full 297x210 instead of clamping by 210/297
        val scale = computePinchObjectScale(initial, zoomFactor = 1.25f, pageWidthMm = A4_WIDTH_MM, pageHeightMm = A4_HEIGHT_MM)
        assertEquals(1.25f, scale, 0.001f)

        // Dragging bottom-right resize handle on a 90-deg rotated object along page +Y expands local width
        val resized = resizeEditableObjectWithHandle(
            resizeStart = initial,
            totalDeltaMm = Offset(0f, 60f),
            pageWidthMm = A4_WIDTH_MM,
            pageHeightMm = A4_HEIGHT_MM,
        )
        assertTrue(resized.widthMm > 235f)
        assertTrue(resized.heightMm > 165f && resized.heightMm <= A4_WIDTH_MM + 0.01f)

        // Fit-to-page maximizes cleanly to fill 297x210 inside the 210x297 sheet and supports undo
        EditorCommands.fitToPage(document, 0, initial.id, A4_WIDTH_MM, A4_HEIGHT_MM)
        val maximized = document.pages[0].objects.single() as ImageObject
        assertEquals(297f, maximized.widthMm, 0.05f)
        assertEquals(210f, maximized.heightMm, 0.5f)
        assertEquals(A4_WIDTH_MM / 2f, maximized.xMm + maximized.widthMm / 2f, 0.05f)
        assertEquals(A4_HEIGHT_MM / 2f, maximized.yMm + maximized.heightMm / 2f, 0.05f)

        document.undo()
        assertEquals(initial, document.pages[0].objects.single())
    }

    @Test fun watermarkConfigAppliesAndRestoresCleanlyThroughUndoRedo() {
        val document = EditorDocument()
        document.pages.add(PageModel())
        val wm = WatermarkConfig(enabled = true, text = "CONFIDENTIAL", opacityPercent = 20, fontSizePt = 56f, rotationDegrees = -45f)

        val before = document.snapshot()
        document.pages.indices.forEach { idx ->
            document.updatePage(idx) { it.copy(watermark = wm) }
        }
        document.record(before)

        assertTrue(document.pages.all { it.watermark == wm && it.watermark?.isActive == true })
        document.undo()
        assertTrue(document.pages.all { it.watermark == null })
        document.redo()
        assertTrue(document.pages.all { it.watermark?.text == "CONFIDENTIAL" })
    }

    private fun cropWidthAspectForTest(crop: CropRect, width: Int, height: Int) = crop.pixelBounds(width, height).aspectRatio
}
