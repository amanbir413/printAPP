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
        pages.indices.forEach { index ->
            val oldObjects = before.pages.getOrNull(index)?.objects?.map(::withoutDetectionMetadata)
            val newObjects = pages.getOrNull(index)?.objects?.map(::withoutDetectionMetadata)
            if (oldObjects != newObjects) updatePage(index) { it.copy(textDetectionAttempted = false, textDetectionComplete = false, textDetectionFailed = false) }
        }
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

    private fun restore(snapshot: DocumentSnapshot) {
        pages.clear()
        pages.addAll(snapshot.pages)
        title = snapshot.title
    }
}

private fun withoutDetectionMetadata(obj: EditableObject): EditableObject = when (obj) {
    is ImageObject -> obj.copy(detectedTextRegions = emptyList(), excludedDetectedTextIds = emptySet(), protectedTextRegions = emptyList())
    is TextObject -> obj
}
