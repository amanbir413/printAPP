package com.tonerprint

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Maps stable viewport pointer coordinates to logical A4 millimetres. */
data class PageViewportTransform(
    val viewportWidthPx: Float,
    val viewportHeightPx: Float,
    val pageWidthDp: Float,
    val pageHeightDp: Float,
    val density: Float,
    val zoom: Float,
    val panPx: Offset,
    val pageWidthMm: Float = A4_WIDTH_MM,
    val pageHeightMm: Float = A4_HEIGHT_MM,
) {
    private val dpPerMm get() = pageWidthDp / pageWidthMm

    fun screenToDocument(screenPx: Offset): Offset {
        val pageLocalDp = Offset(
            ((screenPx.x - viewportWidthPx / 2f - panPx.x) / zoom / density) + pageWidthDp / 2f,
            ((screenPx.y - viewportHeightPx / 2f - panPx.y) / zoom / density) + pageHeightDp / 2f,
        )
        return Offset(pageLocalDp.x / dpPerMm, pageLocalDp.y / dpPerMm)
    }

    fun documentToScreen(pointMm: Offset): Offset {
        val pageLocalPx = Offset(pointMm.x * dpPerMm * density, pointMm.y * dpPerMm * density)
        return Offset(
            viewportWidthPx / 2f + panPx.x + (pageLocalPx.x - pageWidthDp * density / 2f) * zoom,
            viewportHeightPx / 2f + panPx.y + (pageLocalPx.y - pageHeightDp * density / 2f) * zoom,
        )
    }
}

data class FittedPageSize(val widthDp: Float, val heightDp: Float, val dpPerMm: Float)

/** Fits an A4 portrait or landscape coordinate space inside the current editing viewport. */
fun fitA4PageToWorkspace(availableWidthDp: Float, availableHeightDp: Float, pageWidthMm: Float = A4_WIDTH_MM, pageHeightMm: Float = A4_HEIGHT_MM): FittedPageSize {
    require(availableWidthDp > 0f && availableHeightDp > 0f && pageWidthMm > 0f && pageHeightMm > 0f)
    val dpPerMm = minOf(availableWidthDp / pageWidthMm, availableHeightDp / pageHeightMm)
    return FittedPageSize(pageWidthMm * dpPerMm, pageHeightMm * dpPerMm, dpPerMm)
}

fun objectLocalPositionMm(obj: EditableObject, pointMm: Offset): Offset {
    val centerX = obj.xMm + obj.widthMm / 2f
    val centerY = obj.yMm + obj.heightMm / 2f
    val radians = Math.toRadians(-obj.rotationDegrees.toDouble())
    val dx = pointMm.x - centerX
    val dy = pointMm.y - centerY
    val localX = dx * cos(radians).toFloat() - dy * sin(radians).toFloat() + obj.widthMm / 2f
    val localY = dx * sin(radians).toFloat() + dy * cos(radians).toFloat() + obj.heightMm / 2f
    return Offset(localX, localY)
}

/** Clamps an object's origin without constructing an invalid range when it fills or exceeds the page. */
fun clampObjectOrigin(positionMm: Float, pageExtentMm: Float, objectExtentMm: Float): Float {
    require(pageExtentMm.isFinite() && pageExtentMm >= 0f)
    require(objectExtentMm.isFinite() && objectExtentMm >= 0f)
    if (!positionMm.isFinite()) return 0f
    val maximum = (pageExtentMm - objectExtentMm).coerceAtLeast(0f)
    return positionMm.coerceIn(0f, maximum)
}

/**
 * Clamps the unrotated object origin so its rotated visual bounds can reach the page edges.
 * The object is rotated about its center, so its visible AABB may extend beyond its stored
 * width/height. Clamping the unrotated box directly leaves a visible gap for quarter-turns.
 */
fun clampRotatedObjectOrigin(
    positionMm: Float,
    pageExtentMm: Float,
    objectWidthMm: Float,
    objectHeightMm: Float,
    rotationDegrees: Float,
    horizontal: Boolean,
): Float {
    require(pageExtentMm.isFinite() && pageExtentMm >= 0f)
    require(objectWidthMm.isFinite() && objectWidthMm >= 0f)
    require(objectHeightMm.isFinite() && objectHeightMm >= 0f)
    require(rotationDegrees.isFinite())
    if (!positionMm.isFinite()) return 0f

    val radians = Math.toRadians(rotationDegrees.toDouble())
    val cosAngle = abs(cos(radians))
    val sinAngle = abs(sin(radians))
    val ownExtent = if (horizontal) objectWidthMm.toDouble() else objectHeightMm.toDouble()
    val rotatedExtent = if (horizontal) {
        cosAngle * objectWidthMm + sinAngle * objectHeightMm
    } else {
        sinAngle * objectWidthMm + cosAngle * objectHeightMm
    }
    val minOrigin = (rotatedExtent - ownExtent) / 2.0
    val maxOrigin = pageExtentMm.toDouble() - (rotatedExtent + ownExtent) / 2.0

    // If the rotated bounds exceed the page, center the object; never construct an empty range.
    if (maxOrigin < minOrigin) return ((pageExtentMm.toDouble() - ownExtent) / 2.0).toFloat()
    return positionMm.coerceIn(minOrigin.toFloat(), maxOrigin.toFloat())
}

fun hitTestObject(objects: List<EditableObject>, pointMm: Offset): EditableObject? = objects.asReversed().firstOrNull { obj ->
    val local = objectLocalPositionMm(obj, pointMm)
    local.x in 0f..obj.widthMm && local.y in 0f..obj.heightMm
}

fun regionFromPoints(first: Offset, last: Offset, pageWidthMm: Float = A4_WIDTH_MM, pageHeightMm: Float = A4_HEIGHT_MM): ProcessingRegion {
    val left = minOf(first.x, last.x).coerceIn(0f, pageWidthMm - 1f)
    val top = minOf(first.y, last.y).coerceIn(0f, pageHeightMm - 1f)
    val right = maxOf(first.x, last.x).coerceIn(left + 1f, pageWidthMm)
    val bottom = maxOf(first.y, last.y).coerceIn(top + 1f, pageHeightMm)
    return ProcessingRegion(leftMm = left, topMm = top, rightMm = right, bottomMm = bottom)
}

fun moveRegion(region: ProcessingRegion, deltaMm: Offset, pageWidthMm: Float = A4_WIDTH_MM, pageHeightMm: Float = A4_HEIGHT_MM): ProcessingRegion {
    val width = region.rightMm - region.leftMm
    val height = region.bottomMm - region.topMm
    val left = (region.leftMm + deltaMm.x).coerceIn(0f, (pageWidthMm - width).coerceAtLeast(0f))
    val top = (region.topMm + deltaMm.y).coerceIn(0f, (pageHeightMm - height).coerceAtLeast(0f))
    return region.copy(leftMm = left, topMm = top, rightMm = left + width, bottomMm = top + height)
}

enum class RegionHandle { Move, Left, Top, Right, Bottom, TopLeft, TopRight, BottomLeft, BottomRight }
data class RegionHit(val region: ProcessingRegion, val handle: RegionHandle)

fun hitTestRegion(regions: List<ProcessingRegion>, selectedIds: Set<String>, pointMm: Offset, radiusMm: Float): RegionHit? {
    for (region in regions.sortedByDescending { it.id in selectedIds }) {
        val left = region.leftMm; val top = region.topMm; val right = region.rightMm; val bottom = region.bottomMm
        val candidates = listOf(
            Offset(left, top) to RegionHandle.TopLeft, Offset(right, top) to RegionHandle.TopRight,
            Offset(left, bottom) to RegionHandle.BottomLeft, Offset(right, bottom) to RegionHandle.BottomRight,
            Offset(left, (top + bottom) / 2f) to RegionHandle.Left, Offset(right, (top + bottom) / 2f) to RegionHandle.Right,
            Offset((left + right) / 2f, top) to RegionHandle.Top, Offset((left + right) / 2f, bottom) to RegionHandle.Bottom,
        )
        candidates.minByOrNull { (pointMm - it.first).getDistance() }?.let { (point, handle) ->
            if ((pointMm - point).getDistance() <= radiusMm) return RegionHit(region, handle)
        }
        if (pointMm.x in left..right && pointMm.y in top..bottom) return RegionHit(region, RegionHandle.Move)
    }
    return null
}

fun resizeRegion(region: ProcessingRegion, handle: RegionHandle, delta: Offset, pageWidthMm: Float = A4_WIDTH_MM, pageHeightMm: Float = A4_HEIGHT_MM): ProcessingRegion {
    if (handle == RegionHandle.Move) return moveRegion(region, delta, pageWidthMm, pageHeightMm)
    val minSize = 1f
    var left = region.leftMm; var top = region.topMm; var right = region.rightMm; var bottom = region.bottomMm
    if (handle in setOf(RegionHandle.Left, RegionHandle.TopLeft, RegionHandle.BottomLeft)) left = (left + delta.x).coerceIn(0f, right - minSize)
    if (handle in setOf(RegionHandle.Right, RegionHandle.TopRight, RegionHandle.BottomRight)) right = (right + delta.x).coerceIn(left + minSize, pageWidthMm)
    if (handle in setOf(RegionHandle.Top, RegionHandle.TopLeft, RegionHandle.TopRight)) top = (top + delta.y).coerceIn(0f, bottom - minSize)
    if (handle in setOf(RegionHandle.Bottom, RegionHandle.BottomLeft, RegionHandle.BottomRight)) bottom = (bottom + delta.y).coerceIn(top + minSize, pageHeightMm)
    return region.copy(leftMm = left, topMm = top, rightMm = right, bottomMm = bottom)
}

fun applyToAllPagesAllowed(target: ProcessingTarget): Boolean = target == ProcessingTarget.FullPage

enum class ProcessingTarget { Image, Regions, FullPage }

fun hitTestResizeHandle(objects: List<EditableObject>, selectedIds: Set<String>, pointMm: Offset, radiusMm: Float): EditableObject? =
    objects.asReversed().firstOrNull { obj ->
        if (obj.id !in selectedIds) return@firstOrNull false
        val local = objectLocalPositionMm(obj, pointMm)
        local.x in (obj.widthMm - radiusMm)..(obj.widthMm + radiusMm) &&
            local.y in (obj.heightMm - radiusMm)..(obj.heightMm + radiusMm)
    }

internal fun maxRotatedDimensionsMm(
    rotationDegrees: Float,
    pageWidthMm: Float,
    pageHeightMm: Float,
): Pair<Float, Float> {
    val modRot = ((rotationDegrees % 180f) + 180f) % 180f
    val quarterTurn = abs(modRot - 90f) < 45f
    return if (quarterTurn) pageHeightMm to pageWidthMm else pageWidthMm to pageHeightMm
}

internal fun computePinchObjectScale(
    member: EditableObject,
    zoomFactor: Float,
    pageWidthMm: Float,
    pageHeightMm: Float,
): Float {
    val (maxW, maxH) = maxRotatedDimensionsMm(member.rotationDegrees, pageWidthMm, pageHeightMm)
    val maxScale = minOf(
        maxW / member.widthMm.coerceAtLeast(1f),
        maxH / member.heightMm.coerceAtLeast(1f),
    ).coerceAtLeast(1f)
    return zoomFactor.coerceAtMost(maxScale)
}

internal fun resizeEditableObjectWithHandle(
    resizeStart: EditableObject,
    totalDeltaMm: Offset,
    pageWidthMm: Float,
    pageHeightMm: Float,
): EditableObject {
    val radians = Math.toRadians(resizeStart.rotationDegrees.toDouble())
    val localDx = totalDeltaMm.x * cos(radians).toFloat() + totalDeltaMm.y * sin(radians).toFloat()
    val localDy = -totalDeltaMm.x * sin(radians).toFloat() + totalDeltaMm.y * cos(radians).toFloat()
    val (maxW, maxH) = maxRotatedDimensionsMm(resizeStart.rotationDegrees, pageWidthMm, pageHeightMm)
    val width: Float
    val height: Float
    if (resizeStart is HideAreaObject) {
        width = (resizeStart.widthMm + localDx).coerceIn(8f, maxW)
        height = (resizeStart.heightMm + localDy).coerceIn(6f, maxH)
    } else {
        val aspect = (resizeStart.widthMm / resizeStart.heightMm.coerceAtLeast(.01f)).coerceAtLeast(.01f)
        val dxRatio = localDx / resizeStart.widthMm.coerceAtLeast(1f)
        val dyRatio = localDy / resizeStart.heightMm.coerceAtLeast(1f)
        val factor = if (abs(dxRatio) >= abs(dyRatio)) 1f + dxRatio else 1f + dyRatio
        var w = (resizeStart.widthMm * factor).coerceIn(12f, maxW)
        var h = w / aspect
        if (h > maxH) {
            h = maxH
            w = (h * aspect).coerceAtMost(maxW)
        }
        width = w
        height = h
    }
    return resizeStart.withBounds(
        x = clampRotatedObjectOrigin(resizeStart.xMm, pageWidthMm, width, height, resizeStart.rotationDegrees, horizontal = true),
        y = clampRotatedObjectOrigin(resizeStart.yMm, pageHeightMm, width, height, resizeStart.rotationDegrees, horizontal = false),
        width = width,
        height = height,
    )
}


fun rotationDeltaDegrees(previous: Offset, current: Offset): Float {
    val oldAngle = Math.toDegrees(atan2(previous.y.toDouble(), previous.x.toDouble()))
    val newAngle = Math.toDegrees(atan2(current.y.toDouble(), current.x.toDouble()))
    var delta = (newAngle - oldAngle).toFloat()
    if (delta > 180f) delta -= 360f
    if (delta < -180f) delta += 360f
    return delta
}

class RotationSnapper(
    private val enterThresholdDegrees: Float = 4f,
    private val releaseThresholdDegrees: Float = 7f,
) {
    var snappedAngle: Float? = null
        private set

    fun resolve(rawAngle: Float): Float {
        val held = snappedAngle
        if (held != null && angularDistance(rawAngle, held) <= releaseThresholdDegrees) return held
        snappedAngle = null

        val normalized = normalizeDegrees(rawAngle)
        val nearest = (normalized / 90f).roundToInt().let { ((it * 90) % 360).toFloat() }
        if (angularDistance(rawAngle, nearest) <= enterThresholdDegrees) {
            snappedAngle = nearest
            return nearest
        }
        return rawAngle
    }

    private fun angularDistance(a: Float, b: Float): Float {
        val delta = abs(normalizeDegrees(a) - normalizeDegrees(b))
        return minOf(delta, 360f - delta)
    }
}

fun normalizeDegrees(angle: Float): Float = ((angle % 360f) + 360f) % 360f

enum class CropResizeHandle { Move, Left, Right, Top, Bottom, TopLeft, TopRight, BottomLeft, BottomRight }

fun resizeCrop(
    start: CropRect,
    handle: CropResizeHandle,
    deltaX: Float,
    deltaY: Float,
    sourceWidth: Int,
    sourceHeight: Int,
    freeAspect: Boolean,
    lockedAspect: Float,
): CropRect {
    val crop = start.constrained()
    val minW = (1f / sourceWidth.coerceAtLeast(1)).coerceAtLeast(.015f)
    val minH = (1f / sourceHeight.coerceAtLeast(1)).coerceAtLeast(.015f)
    if (handle == CropResizeHandle.Move) {
        val width = crop.right - crop.left
        val height = crop.bottom - crop.top
        val left = (crop.left + deltaX).coerceIn(0f, 1f - width)
        val top = (crop.top + deltaY).coerceIn(0f, 1f - height)
        return CropRect(left, top, left + width, top + height)
    }

    if (freeAspect) {
        var left = crop.left; var top = crop.top; var right = crop.right; var bottom = crop.bottom
        when (handle) {
            CropResizeHandle.Left, CropResizeHandle.TopLeft, CropResizeHandle.BottomLeft -> left = (left + deltaX).coerceIn(0f, right - minW)
            else -> Unit
        }
        when (handle) {
            CropResizeHandle.Right, CropResizeHandle.TopRight, CropResizeHandle.BottomRight -> right = (right + deltaX).coerceIn(left + minW, 1f)
            else -> Unit
        }
        when (handle) {
            CropResizeHandle.Top, CropResizeHandle.TopLeft, CropResizeHandle.TopRight -> top = (top + deltaY).coerceIn(0f, bottom - minH)
            else -> Unit
        }
        when (handle) {
            CropResizeHandle.Bottom, CropResizeHandle.BottomLeft, CropResizeHandle.BottomRight -> bottom = (bottom + deltaY).coerceIn(top + minH, 1f)
            else -> Unit
        }
        return CropRect(left, top, right, bottom)
    }

    val aspect = lockedAspect.coerceAtLeast(.01f)
    var left = crop.left; var top = crop.top; var right = crop.right; var bottom = crop.bottom
    val leftSide = handle in setOf(CropResizeHandle.Left, CropResizeHandle.TopLeft, CropResizeHandle.BottomLeft)
    val rightSide = handle in setOf(CropResizeHandle.Right, CropResizeHandle.TopRight, CropResizeHandle.BottomRight)
    val topSide = handle in setOf(CropResizeHandle.Top, CropResizeHandle.TopLeft, CropResizeHandle.TopRight)
    val bottomSide = handle in setOf(CropResizeHandle.Bottom, CropResizeHandle.BottomLeft, CropResizeHandle.BottomRight)

    if ((leftSide || rightSide) && (topSide || bottomSide)) {
        val anchorX = if (leftSide) crop.right else crop.left
        val anchorY = if (topSide) crop.bottom else crop.top
        val cursorX = (if (leftSide) crop.left else crop.right) + deltaX
        val cursorY = (if (topSide) crop.top else crop.bottom) + deltaY
        val maxWidthPx = (if (leftSide) anchorX else 1f - anchorX) * sourceWidth
        val maxHeightPx = (if (topSide) anchorY else 1f - anchorY) * sourceHeight
        var widthPx = abs(cursorX - anchorX) * sourceWidth
        var heightPx = abs(cursorY - anchorY) * sourceHeight
        if (widthPx / heightPx.coerceAtLeast(1f) > aspect) heightPx = widthPx / aspect else widthPx = heightPx * aspect
        val fit = minOf(1f, maxWidthPx / widthPx.coerceAtLeast(1f), maxHeightPx / heightPx.coerceAtLeast(1f))
        widthPx = (widthPx * fit).coerceAtLeast(1f)
        heightPx = (heightPx * fit).coerceAtLeast(1f)
        val width = widthPx / sourceWidth
        val height = heightPx / sourceHeight
        left = if (leftSide) anchorX - width else anchorX
        right = if (leftSide) anchorX else anchorX + width
        top = if (topSide) anchorY - height else anchorY
        bottom = if (topSide) anchorY else anchorY + height
    } else if (leftSide || rightSide) {
        val centerY = (crop.top + crop.bottom) / 2f
        val anchorX = if (leftSide) crop.right else crop.left
        val cursorX = (if (leftSide) crop.left else crop.right) + deltaX
        var widthPx = abs(cursorX - anchorX) * sourceWidth
        var heightPx = widthPx / aspect
        val maxHeightPx = (2f * minOf(centerY, 1f - centerY)) * sourceHeight
        val maxWidthPx = (if (leftSide) anchorX else 1f - anchorX) * sourceWidth
        val fit = minOf(1f, maxWidthPx / widthPx.coerceAtLeast(1f), maxHeightPx / heightPx.coerceAtLeast(1f))
        widthPx = (widthPx * fit).coerceAtLeast(1f); heightPx = (heightPx * fit).coerceAtLeast(1f)
        val width = widthPx / sourceWidth; val height = heightPx / sourceHeight
        left = if (leftSide) anchorX - width else anchorX
        right = if (leftSide) anchorX else anchorX + width
        top = centerY - height / 2f; bottom = centerY + height / 2f
    } else if (topSide || bottomSide) {
        val centerX = (crop.left + crop.right) / 2f
        val anchorY = if (topSide) crop.bottom else crop.top
        val cursorY = (if (topSide) crop.top else crop.bottom) + deltaY
        var heightPx = abs(cursorY - anchorY) * sourceHeight
        var widthPx = heightPx * aspect
        val maxWidthPx = (2f * minOf(centerX, 1f - centerX)) * sourceWidth
        val maxHeightPx = (if (topSide) anchorY else 1f - anchorY) * sourceHeight
        val fit = minOf(1f, maxWidthPx / widthPx.coerceAtLeast(1f), maxHeightPx / heightPx.coerceAtLeast(1f))
        widthPx = (widthPx * fit).coerceAtLeast(1f); heightPx = (heightPx * fit).coerceAtLeast(1f)
        val width = widthPx / sourceWidth; val height = heightPx / sourceHeight
        left = centerX - width / 2f; right = centerX + width / 2f
        top = if (topSide) anchorY - height else anchorY
        bottom = if (topSide) anchorY else anchorY + height
    }
    return CropRect(left, top, right, bottom).constrained()
}
