package com.tonerprint

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ProcessingPanelDialog(
    targetLabel: String,
    preview: Bitmap?,
    imageAssetPath: String?,
    initial: ProcessingParameters,
    initialOpacity: Int = 100,
    regions: List<NormalizedRect> = emptyList(),
    protectedRegions: List<NormalizedRect> = emptyList(),
    detectedRegions: List<DetectedTextRegion> = emptyList(),
    excludedDetectedIds: Set<String> = emptySet(),
    manualRegions: List<NormalizedRect> = emptyList(),
    allowApplyAllPages: Boolean,
    textProtectionNotice: String? = null,
    onDismiss: () -> Unit,
    onApply: (ProcessingParameters, Int, Boolean, Boolean, List<NormalizedRect>, Set<String>, List<DetectedTextRegion>) -> Unit,
) {
    var parameters by remember(targetLabel) { mutableStateOf(initial) }
    var opacity by remember(targetLabel) { mutableIntStateOf(initialOpacity) }
    var applyAll by remember(targetLabel) { mutableStateOf(false) }
    var showPreview by remember(targetLabel) { mutableStateOf(false) }
    var reset by remember(targetLabel) { mutableStateOf(false) }
    val source by produceState<Bitmap?>(preview, imageAssetPath, preview) {
        value = if (imageAssetPath == null) preview else withContext(Dispatchers.IO) { ImageAssetStore.decodeForPreview(imageAssetPath) }
    }
    var imageDetected by remember(imageAssetPath) { mutableStateOf(emptyList<DetectedTextRegion>()) }
    var imageDetectionComplete by remember(imageAssetPath) { mutableStateOf(imageAssetPath == null) }
    var imageDetectionFailed by remember(imageAssetPath) { mutableStateOf(false) }
    LaunchedEffect(source, imageAssetPath) {
        if (imageAssetPath == null || source == null) {
            imageDetectionComplete = imageAssetPath == null
        } else {
            imageDetectionComplete = false
            val detection = runCatching { TextProtectionDetector.fromRaster(source!!) }
            imageDetected = detection.getOrDefault(emptyList())
            imageDetectionFailed = detection.isFailure
            imageDetectionComplete = true
        }
    }
    val activeDetections = if (imageAssetPath != null) imageDetected else detectedRegions
    val locallyExcluded = remember(targetLabel) { androidx.compose.runtime.mutableStateSetOf<String>().apply { addAll(excludedDetectedIds) } }
    val manualMasks = remember(targetLabel) { androidx.compose.runtime.mutableStateListOf<NormalizedRect>().apply { addAll(manualRegions) } }
    val activeExcluded = locallyExcluded
    val activeProtected = activeDetections.filterNot { it.id in activeExcluded }.map { it.bounds } + manualMasks + protectedRegions
    val fullModeLabel = when {
        imageAssetPath != null -> "Image — Include Text"
        targetLabel.contains("regions", ignoreCase = true) -> "Full Region — Include Text"
        else -> "Full Page — Include Text"
    }
    var processed by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(source, parameters, regions, activeProtected, showPreview, reset) {
        val base = source
        processed = if (base == null || !showPreview || reset) base else ImageProcessingEngine.processBitmap(
            base, parameters, regions, if (parameters.imageOnly) activeProtected else emptyList(), maxDimension = 700
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Adjust · $targetLabel") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    FilterChip(selected = parameters.imageOnly, onClick = { parameters = parameters.copy(imageOnly = true); reset = false }, label = { Text("Image Only — Preserve Text") })
                    FilterChip(selected = !parameters.imageOnly, onClick = { parameters = parameters.copy(imageOnly = false); reset = false }, label = { Text(fullModeLabel) })
                }
                if (parameters.imageOnly) Text("Text darkness stays at 100% and detected/manual text masks are protected.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                if (parameters.invert) Text("Inversion reverses every pixel and can increase toner consumption.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                (if (imageAssetPath != null && !imageDetectionComplete) "Scanning this image locally for text…"
                else if (imageAssetPath != null && imageDetectionFailed) "Image text detection failed. Add manual masks or inspect the preview before applying Image Only."
                else if (imageAssetPath != null && imageDetected.isEmpty()) "No text regions were returned. Add manual masks or inspect the preview before applying Image Only."
                else textProtectionNotice)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
                if (activeDetections.isNotEmpty() || manualMasks.isNotEmpty() || imageAssetPath != null) {
                    Text("Text protection review", style = MaterialTheme.typography.titleSmall)
                    if (activeDetections.isNotEmpty()) TextButton(onClick = {
                        val allExcluded = activeDetections.all { it.id in locallyExcluded }
                        if (allExcluded) locallyExcluded.clear() else locallyExcluded.addAll(activeDetections.map { it.id })
                    }, contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp)) {
                        Text(if (activeDetections.all { it.id in locallyExcluded }) "Restore all automatic masks" else "Remove all automatic masks")
                    }
                    if (activeDetections.size > 100) Text("Reviewing the first 100 of ${activeDetections.size} automatic regions.", style = MaterialTheme.typography.bodySmall)
                    activeDetections.take(100).forEachIndexed { index, region ->
                        TextButton(onClick = {
                            if (region.id in locallyExcluded) locallyExcluded.remove(region.id) else locallyExcluded.add(region.id)
                        }, contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp)) {
                            Text("${if (region.id in activeExcluded) "Add" else "Remove"} detected mask ${index + 1} · ${region.source.name} · review suggested")
                        }
                    }
                    manualMasks.forEachIndexed { index, _ ->
                        TextButton(onClick = { manualMasks.removeAt(index) }, contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp)) { Text("Remove manual mask ${index + 1}") }
                    }
                    if (imageAssetPath != null && source != null) MaskEditor(source!!, manualMasks + activeDetections.filterNot { it.id in activeExcluded }.map { it.bounds }) { manualMasks += it }
                    else Text("Draw additional masks with Protect text on the workspace.", style = MaterialTheme.typography.bodySmall)
                }
                PercentSlider("Darkness", parameters.darknessPercent.toFloat(), 0f..100f, "${parameters.darknessPercent}%", { parameters = parameters.copy(darknessPercent = it.toInt()); reset = false }, { parameters = parameters.copy(darknessPercent = 100); reset = false })
                PercentSlider("Brightness", parameters.brightness.toFloat(), -100f..100f, "${parameters.brightness}%", { parameters = parameters.copy(brightness = it.toInt()); reset = false }, { parameters = parameters.copy(brightness = 0); reset = false })
                PercentSlider("Contrast", parameters.contrastPercent.toFloat(), 0f..200f, "${parameters.contrastPercent}%", { parameters = parameters.copy(contrastPercent = it.toInt()); reset = false }, { parameters = parameters.copy(contrastPercent = 100); reset = false })
                PercentSlider("Sharpness", parameters.sharpnessPercent.toFloat(), 0f..100f, "${parameters.sharpnessPercent}%", { parameters = parameters.copy(sharpnessPercent = it.toInt()); reset = false }, { parameters = parameters.copy(sharpnessPercent = 0); reset = false })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Row { Checkbox(parameters.grayscale, { parameters = parameters.copy(grayscale = it); reset = false }); Text("Grayscale", Modifier.padding(top = 12.dp)) }
                    Row { Checkbox(parameters.invert, { parameters = parameters.copy(invert = it); reset = false }); Text("Invert", Modifier.padding(top = 12.dp)) }
                }
                if (imageAssetPath != null) PercentSlider("Transparency", opacity.toFloat(), 0f..100f, "$opacity%", { opacity = it.toInt(); reset = false }, { opacity = 100; reset = false })
                if (allowApplyAllPages) Row {
                    Checkbox(applyAll, { applyAll = it })
                    Text("Apply to all pages", Modifier.padding(top = 12.dp))
                }
                if (source != null) {
                    Text(if (showPreview) "Before / after preview" else "Preview before applying", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PreviewPane("Before", source!!, Modifier.weight(1f), if (imageAssetPath != null) initialOpacity / 100f else 1f)
                        PreviewPane("After", processed ?: source!!, Modifier.weight(1f), if (imageAssetPath != null) opacity / 100f else 1f)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(parameters, opacity, applyAll, reset, if (reset) emptyList() else manualMasks.toList(), activeExcluded.toSet(), activeDetections) }, enabled = (showPreview || reset) && imageDetectionComplete) { Text("Apply") } },
        dismissButton = {
            Row {
                TextButton(onClick = { parameters = parameters.reset(); opacity = 100; manualMasks.clear(); locallyExcluded.clear(); reset = true; showPreview = true }) { Text("Reset") }
                TextButton(onClick = { showPreview = true; reset = false }) { Text("Preview") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    )
}

@Composable
private fun MaskEditor(bitmap: Bitmap, masks: List<NormalizedRect>, onAdd: (NormalizedRect) -> Unit) {
    var start by remember(bitmap) { mutableStateOf<Offset?>(null) }
    var current by remember(bitmap) { mutableStateOf<Offset?>(null) }
    Text("Drag over image text to add a manual protected mask.", style = MaterialTheme.typography.bodySmall)
    Canvas(Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height).pointerInput(bitmap) {
        detectDragGestures(
            onDragStart = { start = it; current = it },
            onDragEnd = {
                val a = start; val b = current
                if (a != null && b != null) onAdd(NormalizedRect(minOf(a.x, b.x) / size.width, minOf(a.y, b.y) / size.height, maxOf(a.x, b.x) / size.width, maxOf(a.y, b.y) / size.height).constrained())
                start = null; current = null
            },
            onDragCancel = { start = null; current = null },
            onDrag = { change, _ -> current = change.position; change.consume() }
        )
    }) {
        drawImage(bitmap.asImageBitmap(), dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()))
        (masks + listOfNotNull(start?.let { a -> current?.let { b -> NormalizedRect(minOf(a.x, b.x) / size.width, minOf(a.y, b.y) / size.height, maxOf(a.x, b.x) / size.width, maxOf(a.y, b.y) / size.height) } })).forEach { mask ->
            drawRect(Color(0xB339D88F), Offset(mask.left * size.width, mask.top * size.height), androidx.compose.ui.geometry.Size((mask.right - mask.left) * size.width, (mask.bottom - mask.top) * size.height), style = Stroke(2.dp.toPx()))
        }
    }
}

@Composable
private fun PercentSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, valueLabel: String, onChange: (Float) -> Unit, onReset: () -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(valueLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                TextButton(onClick = onReset, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("Reset", style = MaterialTheme.typography.labelSmall) }
            }
        }
        Slider(value = value, onValueChange = onChange, valueRange = range)
    }
}

@Composable
private fun PreviewPane(label: String, bitmap: Bitmap, modifier: Modifier = Modifier, alpha: Float = 1f) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall)
        Image(bitmap.asImageBitmap(), null, Modifier.fillMaxWidth().height(120.dp).graphicsLayer { this.alpha = alpha }, contentScale = ContentScale.Fit)
    }
}
