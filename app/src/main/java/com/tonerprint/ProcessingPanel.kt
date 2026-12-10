package com.tonerprint

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal enum class TonerStudioScope { FullPage, Regions }

@Composable
internal fun TonerStudioOverlay(
    target: ProcessingTarget,
    page: PageModel,
    pagePreviewBitmap: Bitmap?,
    selectedImage: ImageObject?,
    pageNumber1Based: Int = 1,
    pageNumberConfig: PageNumberConfig = PageNumberConfig(),
    onDismiss: () -> Unit,
    onApplyImage: (parameters: ProcessingParameters, opacity: Int) -> Unit,
    onApplyPage: (
        pageProcessing: ProcessingParameters?,
        regions: List<ProcessingRegion>,
        regionProcessing: Map<String, ProcessingParameters>,
        applyAllPages: Boolean,
    ) -> Unit,
) {
    BackHandler(onBack = onDismiss)

    val isImageTarget = target == ProcessingTarget.Image
    val sessionKey = remember(target, selectedImage?.id, pagePreviewBitmap) {
        Triple(target, selectedImage?.id, System.identityHashCode(pagePreviewBitmap))
    }

    var scope by remember(sessionKey) {
        mutableStateOf(if (target == ProcessingTarget.Regions) TonerStudioScope.Regions else TonerStudioScope.FullPage)
    }

    var draftImageProcessing by remember(sessionKey) {
        mutableStateOf(selectedImage?.processing ?: ProcessingParameters())
    }
    var draftOpacity by remember(sessionKey) {
        mutableIntStateOf((selectedImage?.opacityPercent ?: 100).coerceIn(0, 100))
    }

    var draftPageProcessing by remember(sessionKey) {
        mutableStateOf(page.pageProcessing ?: ProcessingParameters())
    }
    var draftRegions by remember(sessionKey) {
        mutableStateOf(page.regions)
    }
    var draftRegionProcessing by remember(sessionKey) {
        mutableStateOf(page.regionProcessing)
    }
    var selectedRegionId by remember(sessionKey) {
        mutableStateOf(page.regions.lastOrNull()?.id)
    }
    var sketchRegion by remember(sessionKey) {
        mutableStateOf<ProcessingRegion?>(null)
    }
    var applyAllPages by remember(sessionKey) { mutableStateOf(false) }
    var showOriginal by remember(sessionKey) { mutableStateOf(false) }

    val imageSource by produceState<Bitmap?>(initialValue = null, selectedImage) {
        if (!isImageTarget || selectedImage == null) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val decoded = EditableImageAssetStore.decode(selectedImage, maxDimension = 1200) ?: return@withContext null
            val crop = selectedImage.crop.constrained()
            if (crop == CropRect()) {
                decoded
            } else {
                val left = (crop.left * decoded.width).roundToInt().coerceIn(0, (decoded.width - 1).coerceAtLeast(0))
                val top = (crop.top * decoded.height).roundToInt().coerceIn(0, (decoded.height - 1).coerceAtLeast(0))
                val width = ((crop.right - crop.left) * decoded.width).roundToInt().coerceIn(1, decoded.width - left)
                val height = ((crop.bottom - crop.top) * decoded.height).roundToInt().coerceIn(1, decoded.height - top)
                Bitmap.createBitmap(decoded, left, top, width, height)
            }
        }
    }

    var imageProcessed by remember(sessionKey) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(imageSource, draftImageProcessing) {
        imageProcessed = imageSource?.let {
            ImageProcessingEngine.processBitmap(it, draftImageProcessing, maxDimension = 1100)
        }
    }

    val pageBaseComposition by produceState<Bitmap?>(
        initialValue = null,
        pagePreviewBitmap,
        page.objects,
        page.strokes,
        page.headerText,
        page.footerText,
        page.watermark,
        page.widthMm,
        page.heightMm,
        pageNumber1Based,
        pageNumberConfig,
        isImageTarget,
    ) {
        value = if (isImageTarget) null else ProcessingPreviewRenderer.render(
            base = pagePreviewBitmap,
            page = page,
            maxWidth = 1100,
            pageNumber1Based = pageNumber1Based,
            pageNumberConfig = pageNumberConfig,
        )
    }

    var pageProcessed by remember(sessionKey) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(
        pageBaseComposition,
        draftPageProcessing,
        draftRegions,
        draftRegionProcessing,
        page.widthMm,
        page.heightMm,
    ) {
        val base = pageBaseComposition ?: return@LaunchedEffect
        val effectivePageParams = if (draftPageProcessing == ProcessingParameters()) null else draftPageProcessing
        pageProcessed = ProcessingPreviewRenderer.applyProcessing(
            composition = base,
            pageProcessing = effectivePageParams,
            regions = draftRegions,
            regionProcessing = draftRegionProcessing,
            pageWidthMm = page.widthMm,
            pageHeightMm = page.heightMm,
            maxWidth = 1100,
        )
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF0E1015),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("toner_close_button"),
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Close toner saver", tint = Color.White)
                }
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        text = if (isImageTarget) "Toner saver · Image" else "Toner saver",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                    Text(
                        text = if (isImageTarget) "Adjust fade, opacity and invert" else "Full page & region ink control",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF9EA5B5),
                    )
                }
                TextButton(
                    onClick = {
                        when {
                            isImageTarget -> draftImageProcessing = ProcessingParameters()
                            scope == TonerStudioScope.FullPage -> draftPageProcessing = ProcessingParameters()
                            else -> selectedRegionId?.let { id ->
                                draftRegionProcessing = draftRegionProcessing - id
                            }
                        }
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("toner_reset_button"),
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Reset")
                }
                Spacer(Modifier.width(4.dp))
                Button(
                    onClick = {
                        if (isImageTarget) {
                            onApplyImage(draftImageProcessing, draftOpacity)
                        } else {
                            val nextPageParams = if (!draftPageProcessing.isActive) null else draftPageProcessing
                            val validRegionIds = draftRegions.mapTo(HashSet()) { it.id }
                            val cleanedRegionParams = draftRegionProcessing
                                .filterKeys { it in validRegionIds }
                                .filterValues { it.isActive }
                            onApplyPage(
                                nextPageParams,
                                draftRegions,
                                cleanedRegionParams,
                                applyAllPages && scope == TonerStudioScope.FullPage,
                            )
                        }
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("toner_apply_button"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text("Apply")
                }
            }

            // Segmented mode toggle for Page Toner: Full page | Regions
            if (!isImageTarget) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF1A1D24))
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ScopeTabButton(
                        label = "Full page",
                        selected = scope == TonerStudioScope.FullPage,
                        onClick = { scope = TonerStudioScope.FullPage },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("toner_scope_full_page"),
                    )
                    val regionCount = draftRegions.size
                    ScopeTabButton(
                        label = if (regionCount > 0) "Regions ($regionCount)" else "Regions",
                        selected = scope == TonerStudioScope.Regions,
                        onClick = {
                            scope = TonerStudioScope.Regions
                            if (selectedRegionId == null || draftRegions.none { it.id == selectedRegionId }) {
                                selectedRegionId = draftRegions.lastOrNull()?.id
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("toner_scope_regions"),
                    )
                }
            }

            // Large single interactive preview
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (isImageTarget) {
                    val activeBitmap = if (showOriginal) imageSource else (imageProcessed ?: imageSource)
                    val activeAlpha = (if (showOriginal) (selectedImage?.opacityPercent ?: 100) else draftOpacity) / 100f
                    if (activeBitmap != null) {
                        Image(
                            bitmap = activeBitmap.asImageBitmap(),
                            contentDescription = if (showOriginal) "Original image preview" else "Edited image preview",
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(10.dp))
                                .graphicsLayer { alpha = activeAlpha },
                            contentScale = ContentScale.Fit,
                            filterQuality = FilterQuality.Medium,
                        )
                    } else {
                        CircularProgressIndicator()
                    }
                } else if (maxWidth.value > 1f && maxHeight.value > 1f) {
                    val fitted = fitA4PageToWorkspace(maxWidth.value, maxHeight.value, page.widthMm, page.heightMm)
                    val displayBitmap = if (showOriginal) pageBaseComposition else (pageProcessed ?: pageBaseComposition)
                    val latestRegions by rememberUpdatedState(draftRegions)
                    val latestSelectedRegionId by rememberUpdatedState(selectedRegionId)
                    val latestScope by rememberUpdatedState(scope)

                    Box(
                        modifier = Modifier
                            .width(fitted.widthDp.dp)
                            .height(fitted.heightDp.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.White)
                            .then(
                                if (scope == TonerStudioScope.Regions) {
                                    Modifier.pointerInput(page.widthMm, page.heightMm, fitted.widthDp, fitted.heightDp) {
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = false)
                                            val scalePxPerMm = size.width / page.widthMm
                                            if (scalePxPerMm <= 0f) return@awaitEachGesture
                                            fun toMm(pos: Offset) = Offset(
                                                (pos.x / scalePxPerMm).coerceIn(0f, page.widthMm),
                                                (pos.y / scalePxPerMm).coerceIn(0f, page.heightMm),
                                            )
                                            val firstMm = toMm(down.position)
                                            val hitRadiusMm = 20.dp.toPx() / scalePxPerMm
                                            val hit = hitTestRegion(
                                                latestRegions,
                                                setOfNotNull(latestSelectedRegionId),
                                                firstMm,
                                                hitRadiusMm,
                                            )
                                            var lastMm = firstMm
                                            var moved = false
                                            while (true) {
                                                val event = awaitPointerEvent()
                                                val change = event.changes.firstOrNull { it.id == down.id }
                                                if (change != null) {
                                                    lastMm = toMm(change.position)
                                                }
                                                if (change != null && change.pressed) {
                                                    val delta = lastMm - firstMm
                                                    if (hit != null) {
                                                        selectedRegionId = hit.region.id
                                                        val updated = resizeRegion(hit.region, hit.handle, delta, page.widthMm, page.heightMm)
                                                        draftRegions = latestRegions.map { if (it.id == hit.region.id) updated else it }
                                                        moved = moved || delta.getDistance() > 0.4f
                                                    } else if (delta.getDistance() > 2.2f) {
                                                        sketchRegion = regionFromPoints(firstMm, lastMm, page.widthMm, page.heightMm)
                                                        moved = true
                                                    }
                                                }
                                                event.changes.forEach { it.consume() }
                                                if (event.changes.none { it.pressed }) break
                                            }
                                            sketchRegion = null
                                            if (hit == null && moved) {
                                                val created = regionFromPoints(firstMm, lastMm, page.widthMm, page.heightMm)
                                                draftRegions = latestRegions + created
                                                selectedRegionId = created.id
                                            } else if (hit != null && !moved) {
                                                selectedRegionId = hit.region.id
                                            }
                                        }
                                    }
                                } else Modifier
                            ),
                    ) {
                        if (displayBitmap != null) {
                            Image(
                                bitmap = displayBitmap.asImageBitmap(),
                                contentDescription = if (showOriginal) "Original page preview" else "Edited page preview",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit,
                                filterQuality = FilterQuality.Medium,
                            )
                        } else {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = Color(0xFF394B78))
                            }
                        }

                        if (!showOriginal) {
                            Canvas(Modifier.fillMaxSize()) {
                                val pxPerMm = size.width / page.widthMm
                                if (scope == TonerStudioScope.FullPage) {
                                    val dash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()), 0f)
                                    draftRegions.forEach { region ->
                                        drawRect(
                                            color = Color(0xAAFFB74D),
                                            topLeft = Offset(region.leftMm * pxPerMm, region.topMm * pxPerMm),
                                            size = Size((region.rightMm - region.leftMm) * pxPerMm, (region.bottomMm - region.topMm) * pxPerMm),
                                            style = Stroke(width = 1.5.dp.toPx(), pathEffect = dash),
                                        )
                                    }
                                } else {
                                    draftRegions.forEach { region ->
                                        val isSelected = region.id == selectedRegionId
                                        val topLeft = Offset(region.leftMm * pxPerMm, region.topMm * pxPerMm)
                                        val rectSize = Size(
                                            (region.rightMm - region.leftMm) * pxPerMm,
                                            (region.bottomMm - region.topMm) * pxPerMm,
                                        )
                                        val strokeColor = if (isSelected) Color(0xFF2CD3CA) else Color(0xFFFFB74D)
                                        drawRect(
                                            color = if (isSelected) Color(0x182CD3CA) else Color(0x0EFFB74D),
                                            topLeft = topLeft,
                                            size = rectSize,
                                        )
                                        drawRect(
                                            color = strokeColor,
                                            topLeft = topLeft,
                                            size = rectSize,
                                            style = Stroke(width = if (isSelected) 2.5.dp.toPx() else 1.5.dp.toPx()),
                                        )
                                        if (isSelected) {
                                            val handles = listOf(
                                                topLeft,
                                                topLeft + Offset(rectSize.width, 0f),
                                                topLeft + Offset(0f, rectSize.height),
                                                topLeft + Offset(rectSize.width, rectSize.height),
                                                topLeft + Offset(rectSize.width / 2f, 0f),
                                                topLeft + Offset(rectSize.width / 2f, rectSize.height),
                                                topLeft + Offset(0f, rectSize.height / 2f),
                                                topLeft + Offset(rectSize.width, rectSize.height / 2f),
                                            )
                                            val r = 6.dp.toPx()
                                            handles.forEach { handlePos ->
                                                drawCircle(Color.White, r, handlePos)
                                                drawCircle(Color(0xFF0E6C68), r, handlePos, style = Stroke(1.5.dp.toPx()))
                                            }
                                        }
                                    }
                                    sketchRegion?.let { draft ->
                                        drawRect(
                                            color = Color(0x282CD3CA),
                                            topLeft = Offset(draft.leftMm * pxPerMm, draft.topMm * pxPerMm),
                                            size = Size((draft.rightMm - draft.leftMm) * pxPerMm, (draft.bottomMm - draft.topMm) * pxPerMm),
                                        )
                                        drawRect(
                                            color = Color(0xFF2CD3CA),
                                            topLeft = Offset(draft.leftMm * pxPerMm, draft.topMm * pxPerMm),
                                            size = Size((draft.rightMm - draft.leftMm) * pxPerMm, (draft.bottomMm - draft.topMm) * pxPerMm),
                                            style = Stroke(2.dp.toPx()),
                                        )
                                    }
                                }
                            }

                            if (scope == TonerStudioScope.Regions && draftRegions.isEmpty() && sketchRegion == null) {
                                Surface(
                                    modifier = Modifier.align(Alignment.Center).padding(16.dp),
                                    color = Color(0xCC161A22),
                                    shape = RoundedCornerShape(14.dp),
                                ) {
                                    Text(
                                        text = "Drag on the page to mark a region",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Status + Hold-to-Compare strip right below preview
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val statusText = when {
                    showOriginal -> "Showing original (before)"
                    isImageTarget -> "Live edited preview"
                    scope == TonerStudioScope.Regions && selectedRegionId != null -> {
                        val idx = draftRegions.indexOfFirst { it.id == selectedRegionId } + 1
                        "Region $idx of ${draftRegions.size} · Drag handles to adjust"
                    }
                    scope == TonerStudioScope.Regions -> "Drag on page to mark an area"
                    else -> "Live edited preview"
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (showOriginal) MaterialTheme.colorScheme.primary else Color(0xFFA7B0C0),
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                )

                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = if (showOriginal) MaterialTheme.colorScheme.primary else Color(0xFF232732),
                    contentColor = if (showOriginal) MaterialTheme.colorScheme.onPrimary else Color.White,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("toner_hold_compare_button")
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                showOriginal = true
                                try {
                                    waitForUpOrCancellation()
                                } finally {
                                    showOriginal = false
                                }
                            }
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Icons.Default.Compare, contentDescription = "Hold to view before", modifier = Modifier.size(18.dp))
                        Text(
                            text = if (showOriginal) "Showing before" else "Hold to compare",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            // Bottom control deck
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 3.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    when {
                        isImageTarget -> {
                            FadeSliderRow(
                                fadePercent = draftImageProcessing.fadePercent,
                                onFadeChange = { draftImageProcessing = draftImageProcessing.copy(fadePercent = it) },
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Image opacity", style = MaterialTheme.typography.labelLarge)
                                Text("$draftOpacity%", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            }
                            Slider(
                                value = draftOpacity.toFloat(),
                                onValueChange = { draftOpacity = it.roundToInt().coerceIn(0, 100) },
                                valueRange = 0f..100f,
                            )
                            ProcessingToggleRow(
                                invert = draftImageProcessing.invert,
                                onInvertChange = { draftImageProcessing = draftImageProcessing.copy(invert = it) },
                                scanEnhance = draftImageProcessing.scanEnhance,
                                onScanEnhanceChange = { draftImageProcessing = draftImageProcessing.copy(scanEnhance = it) },
                            )
                        }

                        scope == TonerStudioScope.FullPage -> {
                            FadeSliderRow(
                                fadePercent = draftPageProcessing.fadePercent,
                                onFadeChange = { draftPageProcessing = draftPageProcessing.copy(fadePercent = it) },
                            )
                            ProcessingToggleRow(
                                invert = draftPageProcessing.invert,
                                onInvertChange = { draftPageProcessing = draftPageProcessing.copy(invert = it) },
                                scanEnhance = draftPageProcessing.scanEnhance,
                                onScanEnhanceChange = { draftPageProcessing = draftPageProcessing.copy(scanEnhance = it) },
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .minimumInteractiveComponentSize()
                                    .clickable { applyAllPages = !applyAllPages },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = applyAllPages,
                                    onCheckedChange = { applyAllPages = it },
                                    modifier = Modifier.testTag("toner_apply_all_checkbox"),
                                )
                                Text("Apply to all pages", style = MaterialTheme.typography.bodyMedium)
                            }
                        }

                        else -> {
                            // Regions scope
                            if (draftRegions.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    LazyRow(
                                        modifier = Modifier.weight(1f),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        itemsIndexed(draftRegions) { index, region ->
                                            val isSelected = region.id == selectedRegionId
                                            FilterChip(
                                                selected = isSelected,
                                                onClick = { selectedRegionId = region.id },
                                                label = { Text("Area ${index + 1}") },
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = {
                                            val id = selectedRegionId ?: return@IconButton
                                            val idx = draftRegions.indexOfFirst { it.id == id }
                                            val next = draftRegions.filterNot { it.id == id }
                                            draftRegions = next
                                            draftRegionProcessing = draftRegionProcessing - id
                                            selectedRegionId = next.getOrNull(idx.coerceAtMost(next.lastIndex))?.id
                                        },
                                        enabled = selectedRegionId != null,
                                        modifier = Modifier.minimumInteractiveComponentSize().testTag("toner_delete_region"),
                                    ) {
                                        Icon(Icons.Default.DeleteOutline, contentDescription = "Delete selected region")
                                    }
                                    IconButton(
                                        onClick = {
                                            draftRegions = emptyList()
                                            draftRegionProcessing = emptyMap()
                                            selectedRegionId = null
                                        },
                                        modifier = Modifier.minimumInteractiveComponentSize().testTag("toner_clear_regions"),
                                    ) {
                                        Icon(Icons.Default.ClearAll, contentDescription = "Clear all regions")
                                    }
                                }
                            }

                            val activeRegionId = selectedRegionId
                            val activeParams = activeRegionId?.let { draftRegionProcessing[it] } ?: ProcessingParameters()
                            FadeSliderRow(
                                fadePercent = activeParams.fadePercent,
                                enabled = activeRegionId != null,
                                onFadeChange = { nextFade ->
                                    activeRegionId?.let { id ->
                                        val updated = activeParams.copy(fadePercent = nextFade)
                                        draftRegionProcessing = draftRegionProcessing + (id to updated)
                                    }
                                },
                            )
                            ProcessingToggleRow(
                                invert = activeParams.invert,
                                onInvertChange = { nextInvert ->
                                    activeRegionId?.let { id ->
                                        val updated = activeParams.copy(invert = nextInvert)
                                        draftRegionProcessing = draftRegionProcessing + (id to updated)
                                    }
                                },
                                scanEnhance = activeParams.scanEnhance,
                                onScanEnhanceChange = { nextScan ->
                                    activeRegionId?.let { id ->
                                        val updated = activeParams.copy(scanEnhance = nextScan)
                                        draftRegionProcessing = draftRegionProcessing + (id to updated)
                                    }
                                },
                                enabled = activeRegionId != null,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScopeTabButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else Color(0xFFCBD2E0),
        shape = RoundedCornerShape(10.dp),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun FadeSliderRow(
    fadePercent: Int,
    onFadeChange: (Int) -> Unit,
    enabled: Boolean = true,
) {
    val clamped = fadePercent.coerceIn(0, 100)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Toner saver · Fade",
            style = MaterialTheme.typography.titleSmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
        )
        Text(
            text = "$clamped%",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
        )
    }
    Slider(
        value = clamped.toFloat(),
        onValueChange = { onFadeChange(it.roundToInt().coerceIn(0, 100)) },
        valueRange = 0f..100f,
        enabled = enabled,
        modifier = Modifier.testTag("toner_fade_slider"),
    )
}

@Composable
private fun ProcessingToggleRow(
    invert: Boolean,
    onInvertChange: (Boolean) -> Unit,
    scanEnhance: Boolean,
    onScanEnhanceChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .clickable(enabled = enabled) { onScanEnhanceChange(!scanEnhance) }
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 4.dp)) {
                Text(
                    text = "Scan enhance",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
                )
                Text(
                    text = "Pure white paper",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 0.8f else 0.4f),
                )
            }
            Switch(
                checked = scanEnhance,
                onCheckedChange = onScanEnhanceChange,
                enabled = enabled,
                modifier = Modifier.testTag("toner_scan_enhance_switch"),
            )
        }
        Row(
            modifier = Modifier
                .weight(0.9f)
                .clip(RoundedCornerShape(10.dp))
                .clickable(enabled = enabled) { onInvertChange(!invert) }
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Invert",
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
            Switch(
                checked = invert,
                onCheckedChange = onInvertChange,
                enabled = enabled,
                modifier = Modifier.testTag("toner_invert_switch"),
            )
        }
    }
}
