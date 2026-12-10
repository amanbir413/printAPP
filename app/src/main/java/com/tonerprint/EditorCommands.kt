package com.tonerprint

import java.util.UUID

/** User-level editing operations; each command is one undoable document change. */
internal object EditorCommands {
    fun applyPageProcessing(document: EditorDocument, pageIndex: Int, parameters: ProcessingParameters, applyAllPages: Boolean = false) {
        if (applyAllPages && !applyToAllPagesAllowed(ProcessingTarget.FullPage)) return
        val targets = if (applyAllPages) document.pages.indices.toList() else listOf(pageIndex)
        if (targets.isEmpty()) return
        val before = document.snapshot()
        targets.forEach { index -> document.updatePage(index) { it.copy(pageProcessing = parameters) } }
        document.record(before)
    }

    fun applyRegionProcessing(document: EditorDocument, pageIndex: Int, regionIds: Collection<String>, parameters: ProcessingParameters) {
        if (regionIds.isEmpty()) return
        val page = document.pages.getOrNull(pageIndex) ?: return
        val validIds = page.regions.map { it.id }.filter { it in regionIds }.toSet()
        if (validIds.isEmpty()) return
        val before = document.snapshot()
        document.updatePage(pageIndex) { current ->
            current.copy(regionProcessing = current.regionProcessing + validIds.associateWith { parameters })
        }
        document.record(before)
    }

    fun addRegion(document: EditorDocument, pageIndex: Int, region: ProcessingRegion) {
        val before = document.snapshot()
        document.updatePage(pageIndex) { it.copy(regions = it.regions + region) }
        document.record(before)
    }

    fun deleteRegions(document: EditorDocument, pageIndex: Int, regionIds: Collection<String>) {
        val page = document.pages.getOrNull(pageIndex) ?: return
        if (page.regions.none { it.id in regionIds }) return
        val before = document.snapshot()
        document.updatePage(pageIndex) { current ->
            current.copy(regions = current.regions.filterNot { it.id in regionIds }, regionProcessing = current.regionProcessing - regionIds.toSet())
        }
        document.record(before)
    }

    fun resetPageProcessing(document: EditorDocument, pageIndex: Int) {
        val page = document.pages.getOrNull(pageIndex) ?: return
        if (page.pageProcessing == null && page.regionProcessing.isEmpty()) return
        val before = document.snapshot()
        document.updatePage(pageIndex) { it.copy(pageProcessing = null, regionProcessing = emptyMap()) }
        document.record(before)
    }

    fun resetRegionProcessing(document: EditorDocument, pageIndex: Int, regionIds: Collection<String>) {
        val page = document.pages.getOrNull(pageIndex) ?: return
        if (regionIds.none { it in page.regionProcessing }) return
        val before = document.snapshot()
        document.updatePage(pageIndex) { it.copy(regionProcessing = it.regionProcessing - regionIds.toSet()) }
        document.record(before)
    }

    fun cropImage(image: ImageObject, crop: CropRect, pageWidthMm: Float = A4_WIDTH_MM, pageHeightMm: Float = A4_HEIGHT_MM): ImageObject {
        val normalized = crop.constrained()
        val bounds = normalized.pixelBounds(image.sourceWidth, image.sourceHeight)
        val aspect = bounds.aspectRatio.coerceAtLeast(.001f)
        val quarterTurn = kotlin.math.abs((normalizeDegrees(image.rotationDegrees) % 180f) - 90f) < 1f
        val maxW = if (quarterTurn) pageHeightMm else pageWidthMm
        val maxH = if (quarterTurn) pageWidthMm else pageHeightMm
        var width = image.widthMm
        var height = width / aspect
        val fit = minOf(1f, maxW / width.coerceAtLeast(.001f), maxH / height.coerceAtLeast(.001f))
        width *= fit
        height *= fit
        return image.copy(
            crop = normalized,
            xMm = clampRotatedObjectOrigin(image.xMm, pageWidthMm, width, height, image.rotationDegrees, horizontal = true),
            yMm = clampRotatedObjectOrigin(image.yMm, pageHeightMm, width, height, image.rotationDegrees, horizontal = false),
            widthMm = width,
            heightMm = height,
        )
    }

    fun rotate(document: EditorDocument, pageIndex: Int, selectedIds: Collection<String>, degrees: Float = 90f) {
        mutateSelected(document, pageIndex, selectedIds) { it.withBounds(rotation = it.rotationDegrees + degrees) }
    }

    fun duplicate(document: EditorDocument, pageIndex: Int, selectedIds: Collection<String>, pageWidthMm: Float = A4_WIDTH_MM, pageHeightMm: Float = A4_HEIGHT_MM): List<String> {
        val before = document.snapshot()
        val page = document.pages.getOrNull(pageIndex) ?: return emptyList()
        val copies = page.objects.filter { it.id in selectedIds }.map { obj ->
            when (obj) {
                is ImageObject -> obj.copy(
                    id = UUID.randomUUID().toString(),
                    xMm = clampRotatedObjectOrigin(obj.xMm + 8, pageWidthMm, obj.widthMm, obj.heightMm, obj.rotationDegrees, horizontal = true),
                    yMm = clampRotatedObjectOrigin(obj.yMm + 8, pageHeightMm, obj.widthMm, obj.heightMm, obj.rotationDegrees, horizontal = false),
                )
                is TextObject -> obj.copy(id = UUID.randomUUID().toString(), xMm = obj.xMm + 8, yMm = obj.yMm + 8)
                is HideAreaObject -> obj.copy(
                    id = UUID.randomUUID().toString(),
                    xMm = clampRotatedObjectOrigin(obj.xMm + 8, pageWidthMm, obj.widthMm, obj.heightMm, obj.rotationDegrees, horizontal = true),
                    yMm = clampRotatedObjectOrigin(obj.yMm + 8, pageHeightMm, obj.widthMm, obj.heightMm, obj.rotationDegrees, horizontal = false),
                )
            }
        }
        if (copies.isNotEmpty()) {
            document.updatePage(pageIndex) { it.copy(objects = it.objects + copies) }
            document.record(before)
        }
        return copies.map { it.id }
    }

    fun delete(document: EditorDocument, pageIndex: Int, selectedIds: Collection<String>) {
        val before = document.snapshot()
        val page = document.pages.getOrNull(pageIndex) ?: return
        val remaining = page.objects.filterNot { it.id in selectedIds }
        if (remaining.size != page.objects.size) {
            document.updatePage(pageIndex) { it.copy(objects = remaining) }
            document.record(before)
        }
    }

    fun reorder(document: EditorDocument, pageIndex: Int, selectedIds: Collection<String>, front: Boolean) {
        val before = document.snapshot()
        val page = document.pages.getOrNull(pageIndex) ?: return
        val selected = page.objects.filter { it.id in selectedIds }
        if (selected.isEmpty()) return
        val other = page.objects.filterNot { it.id in selectedIds }
        document.updatePage(pageIndex) { it.copy(objects = if (front) other + selected else selected + other) }
        document.record(before)
    }

    fun alignLeft(document: EditorDocument, pageIndex: Int, selectedIds: Collection<String>) {
        val selected = document.pages.getOrNull(pageIndex)?.objects.orEmpty().filter { it.id in selectedIds }
        val left = selected.minOfOrNull { it.xMm } ?: return
        mutateSelected(document, pageIndex, selectedIds) { it.withBounds(x = left) }
    }

    fun scaleGroup(document: EditorDocument, pageIndex: Int, selectedIds: Collection<String>, factor: Float, pageWidthMm: Float = A4_WIDTH_MM, pageHeightMm: Float = A4_HEIGHT_MM) {
        val selected = document.pages.getOrNull(pageIndex)?.objects.orEmpty().filter { it.id in selectedIds }
        if (selected.isEmpty()) return
        val centerX = selected.map { it.xMm + it.widthMm / 2 }.average().toFloat()
        val centerY = selected.map { it.yMm + it.heightMm / 2 }.average().toFloat()
        val before = document.snapshot()
        selected.forEach { obj ->
            val quarterTurn = kotlin.math.abs((normalizeDegrees(obj.rotationDegrees) % 180f) - 90f) < 1f
            val maxW = if (quarterTurn) pageHeightMm else pageWidthMm
            val maxH = if (quarterTurn) pageWidthMm else pageHeightMm
            val width = (obj.widthMm * factor).coerceIn(8f, maxW)
            val height = (obj.heightMm * factor).coerceIn(8f, maxH)
            val x = clampRotatedObjectOrigin(centerX + (obj.xMm + obj.widthMm / 2 - centerX) * factor - width / 2, pageWidthMm, width, height, obj.rotationDegrees, horizontal = true)
            val y = clampRotatedObjectOrigin(centerY + (obj.yMm + obj.heightMm / 2 - centerY) * factor - height / 2, pageHeightMm, width, height, obj.rotationDegrees, horizontal = false)
            document.updateObject(pageIndex, obj.id) { it.withBounds(x = x, y = y, width = width, height = height) }
        }
        document.record(before)
    }

    fun fitToPage(
        document: EditorDocument,
        pageIndex: Int,
        objectId: String,
        pageWidthMm: Float = A4_WIDTH_MM,
        pageHeightMm: Float = A4_HEIGHT_MM,
    ) {
        val obj = document.pages.getOrNull(pageIndex)?.objects?.firstOrNull { it.id == objectId } ?: return
        val before = document.snapshot()
        val (maxW, maxH) = maxRotatedDimensionsMm(obj.rotationDegrees, pageWidthMm, pageHeightMm)
        val updated = if (obj is HideAreaObject) {
            obj.withBounds(
                x = clampRotatedObjectOrigin(0f, pageWidthMm, maxW, maxH, obj.rotationDegrees, horizontal = true),
                y = clampRotatedObjectOrigin(0f, pageHeightMm, maxW, maxH, obj.rotationDegrees, horizontal = false),
                width = maxW,
                height = maxH,
            )
        } else {
            val aspect = if (obj is ImageObject) {
                obj.crop.pixelBounds(obj.sourceWidth, obj.sourceHeight).aspectRatio.coerceAtLeast(.001f)
            } else {
                (obj.widthMm / obj.heightMm.coerceAtLeast(.01f)).coerceAtLeast(.01f)
            }
            val scaleW = maxW
            val scaleH = scaleW / aspect
            val (w, h) = if (scaleH <= maxH) {
                scaleW to scaleH
            } else {
                (maxH * aspect).coerceAtMost(maxW) to maxH
            }
            obj.withBounds(
                x = clampRotatedObjectOrigin((pageWidthMm - w) / 2f, pageWidthMm, w, h, obj.rotationDegrees, horizontal = true),
                y = clampRotatedObjectOrigin((pageHeightMm - h) / 2f, pageHeightMm, w, h, obj.rotationDegrees, horizontal = false),
                width = w,
                height = h,
            )
        }
        document.updateObject(pageIndex, objectId) { updated }
        if (before != document.snapshot()) document.record(before)
    }

    fun mutateSelected(document: EditorDocument, pageIndex: Int, selectedIds: Collection<String>, transform: (EditableObject) -> EditableObject) {
        val selected = document.pages.getOrNull(pageIndex)?.objects.orEmpty().filter { it.id in selectedIds }
        if (selected.isEmpty()) return
        val before = document.snapshot()
        selected.forEach { obj -> document.updateObject(pageIndex, obj.id, transform) }
        document.record(before)
    }
}

internal fun EditableObject.withBounds(
    x: Float = xMm, y: Float = yMm, width: Float = widthMm,
    height: Float = heightMm, rotation: Float = rotationDegrees
): EditableObject = when (this) {
    is ImageObject -> copy(xMm = x, yMm = y, widthMm = width, heightMm = height, rotationDegrees = rotation)
    is TextObject -> copy(xMm = x, yMm = y, widthMm = width, heightMm = height, rotationDegrees = rotation)
    is HideAreaObject -> copy(xMm = x, yMm = y, widthMm = width, heightMm = height, rotationDegrees = rotation)
}
