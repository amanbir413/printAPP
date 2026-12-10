package com.tonerprint

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs

/** Document-relative object model with snapshot history. Snapshots retain paths and parameters, not bitmaps. */
class EditorDocument(initialTitle: String = "Untitled document") {
    val pages = mutableStateListOf(PageModel())
    val undoStack = mutableStateListOf<DocumentSnapshot>()
    val redoStack = mutableStateListOf<DocumentSnapshot>()
    var title: String = initialTitle
        private set
    var pageNumberConfig by mutableStateOf(PageNumberConfig())

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun snapshot() = DocumentSnapshot(pages.toList(), title, pageNumberConfig)

    fun record(before: DocumentSnapshot) {
        undoStack += before
        if (undoStack.size > 80) undoStack.removeAt(0)
        redoStack.clear()
    }

    fun updatePage(index: Int, transform: (PageModel) -> PageModel) {
        val page = pages.getOrNull(index) ?: return
        pages[index] = transform(page)
    }

    fun addObject(pageIndex: Int, obj: EditableObject) {
        val before = snapshot()
        updatePage(pageIndex) { it.copy(objects = it.objects + obj) }
        record(before)
    }

    fun updateObject(pageIndex: Int, id: String, transform: (EditableObject) -> EditableObject) {
        updatePage(pageIndex) { page -> page.copy(objects = page.objects.map { if (it.id == id) transform(it) else it }) }
    }

    fun updatePageNumbers(config: PageNumberConfig) {
        if (config == pageNumberConfig) return
        val before = snapshot()
        pageNumberConfig = config
        record(before)
    }

    fun undo() {
        if (undoStack.isEmpty()) return
        redoStack += snapshot()
        val prior = undoStack.removeAt(undoStack.lastIndex)
        restore(prior)
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        undoStack += snapshot()
        val next = redoStack.removeAt(redoStack.lastIndex)
        restore(next)
    }

    fun replaceWithPdf(pageCount: Int, newTitle: String) {
        pages.clear()
        repeat(pageCount) { pages += PageModel(sourcePage = it) }
        title = newTitle
        pageNumberConfig = PageNumberConfig()
        undoStack.clear()
        redoStack.clear()
    }

    fun replaceWithPdf(newTitle: String, pageGeometryMm: List<Pair<Float, Float>>) {
        require(pageGeometryMm.isNotEmpty()) { "This PDF has no pages." }
        val importedPages = pageGeometryMm.mapIndexed { index, (width, height) ->
            PageModel(sourcePage = index, widthMm = width, heightMm = height)
        }
        pages.clear(); pages.addAll(importedPages)
        title = newTitle
        pageNumberConfig = PageNumberConfig()
        undoStack.clear(); redoStack.clear()
    }

    fun replaceWithPdfObjects(sourcePath: String, pageDimensions: List<Pair<Int, Int>>, newTitle: String) {
        val importedPages = createPdfObjectPages(sourcePath, pageDimensions)
        pages.clear()
        pages.addAll(importedPages)
        title = newTitle
        pageNumberConfig = PageNumberConfig()
        undoStack.clear()
        redoStack.clear()
    }

    fun replaceWithPages(newPages: List<PageModel>, newTitle: String) {
        require(newPages.isNotEmpty()) { "Document has no pages." }
        pages.clear()
        pages.addAll(newPages)
        title = newTitle
        pageNumberConfig = PageNumberConfig()
        undoStack.clear()
        redoStack.clear()
    }

    fun restoreSnapshot(snapshot: DocumentSnapshot) {
        restore(snapshot)
    }

    private fun restore(snapshot: DocumentSnapshot) {
        pages.clear()
        pages.addAll(snapshot.pages)
        title = snapshot.title
        pageNumberConfig = snapshot.pageNumberConfig
    }
}

internal data class FittedRotatedObjectPlacement(
    val xMm: Float,
    val yMm: Float,
    val widthMm: Float,
    val heightMm: Float,
    val rotationDegrees: Float,
)

/**
 * Fits source content onto a portrait A4 page. Landscape content (width > height) is rotated 90 degrees
 * so it fills the full portrait A4 page without top/bottom letterboxing.
 */
internal fun fitContentToPortraitA4(sourceWidth: Float, sourceHeight: Float): FittedRotatedObjectPlacement {
    require(sourceWidth > 0f && sourceHeight > 0f) { "Source dimensions must be positive." }
    val isLandscape = sourceWidth > sourceHeight
    val rotation = if (isLandscape) 90f else 0f
    val visualTargetW = if (isLandscape) A4_HEIGHT_MM else A4_WIDTH_MM
    val visualTargetH = if (isLandscape) A4_WIDTH_MM else A4_HEIGHT_MM
    val sourceAspect = sourceWidth.toDouble() / sourceHeight.toDouble()
    val targetAspect = visualTargetW.toDouble() / visualTargetH.toDouble()
    val (width, height) = if (abs(sourceAspect - targetAspect) < 0.002) {
        visualTargetW to visualTargetH
    } else {
        val scale = minOf(visualTargetW / sourceWidth, visualTargetH / sourceHeight)
        minOf(sourceWidth * scale, visualTargetW) to minOf(sourceHeight * scale, visualTargetH)
    }
    return FittedRotatedObjectPlacement(
        xMm = (A4_WIDTH_MM - width) / 2f,
        yMm = (A4_HEIGHT_MM - height) / 2f,
        widthMm = width,
        heightMm = height,
        rotationDegrees = rotation,
    )
}

/** Creates one centered, proportionally fitted PDF-backed image object on each blank A4 page, rotating landscape pages 90° to fill the portrait sheet. */
fun createPdfObjectPages(sourcePath: String, pageDimensions: List<Pair<Int, Int>>): List<PageModel> {
    require(sourcePath.isNotBlank()) { "PDF source path is required." }
    require(pageDimensions.isNotEmpty()) { "This PDF has no pages." }
    return pageDimensions.mapIndexed { pageIndex, (sourceWidth, sourceHeight) ->
        require(sourceWidth > 0 && sourceHeight > 0) { "PDF page ${pageIndex + 1} has invalid dimensions." }
        val placement = fitContentToPortraitA4(sourceWidth.toFloat(), sourceHeight.toFloat())
        PageModel(
            objects = listOf(
                ImageObject(
                    assetPath = sourcePath,
                    sourceWidth = sourceWidth,
                    sourceHeight = sourceHeight,
                    xMm = placement.xMm,
                    yMm = placement.yMm,
                    widthMm = placement.widthMm,
                    heightMm = placement.heightMm,
                    rotationDegrees = placement.rotationDegrees,
                    sourcePdfPageIndex = pageIndex,
                )
            )
        )
    }
}
