package com.tonerprint

import androidx.compose.runtime.mutableStateListOf

/** Document-relative object model with snapshot history. Snapshots retain paths and parameters, not bitmaps. */
class EditorDocument(initialTitle: String = "Untitled document") {
    val pages = mutableStateListOf(PageModel())
    val undoStack = mutableStateListOf<DocumentSnapshot>()
    val redoStack = mutableStateListOf<DocumentSnapshot>()
    var title: String = initialTitle
        private set

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun snapshot() = DocumentSnapshot(pages.toList(), title)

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
        undoStack.clear(); redoStack.clear()
    }

    fun replaceWithPdfObjects(sourcePath: String, pageDimensions: List<Pair<Int, Int>>, newTitle: String) {
        val importedPages = createPdfObjectPages(sourcePath, pageDimensions)
        pages.clear()
        pages.addAll(importedPages)
        title = newTitle
        undoStack.clear()
        redoStack.clear()
    }

    private fun restore(snapshot: DocumentSnapshot) {
        pages.clear()
        pages.addAll(snapshot.pages)
        title = snapshot.title
    }
}

/** Creates one centered, proportionally fitted PDF-backed image object on each blank A4 page. */
fun createPdfObjectPages(sourcePath: String, pageDimensions: List<Pair<Int, Int>>): List<PageModel> {
    require(sourcePath.isNotBlank()) { "PDF source path is required." }
    require(pageDimensions.isNotEmpty()) { "This PDF has no pages." }
    return pageDimensions.mapIndexed { pageIndex, (sourceWidth, sourceHeight) ->
        require(sourceWidth > 0 && sourceHeight > 0) { "PDF page ${pageIndex + 1} has invalid dimensions." }
        val sourceAspect = sourceWidth.toDouble() / sourceHeight
        val portraitA4Aspect = A4_WIDTH_MM.toDouble() / A4_HEIGHT_MM
        val (width, height) = when {
            kotlin.math.abs(sourceAspect - portraitA4Aspect) < 0.002 -> A4_WIDTH_MM to A4_HEIGHT_MM
            else -> {
                val scale = minOf(A4_WIDTH_MM / sourceWidth, A4_HEIGHT_MM / sourceHeight)
                minOf(sourceWidth * scale, A4_WIDTH_MM) to minOf(sourceHeight * scale, A4_HEIGHT_MM)
            }
        }
        PageModel(objects = listOf(ImageObject(
            assetPath = sourcePath,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            xMm = (A4_WIDTH_MM - width) / 2f,
            yMm = (A4_HEIGHT_MM - height) / 2f,
            widthMm = width,
            heightMm = height,
            sourcePdfPageIndex = pageIndex,
        )))
    }
}
