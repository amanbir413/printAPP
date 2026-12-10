package com.tonerprint

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.BorderColor
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
internal fun DrawStrokesCanvas(
    strokes: List<DrawStroke>,
    activeTool: StrokeTool,
    activeThicknessMm: Float,
    activePoints: List<StrokePoint>,
    pageWidthMm: Float,
    pageHeightMm: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val sx = size.width / pageWidthMm.coerceAtLeast(1f)
        val sy = size.height / pageHeightMm.coerceAtLeast(1f)

        fun renderStroke(tool: StrokeTool, thicknessMm: Float, colorArgb: Long, points: List<StrokePoint>) {
            if (points.isEmpty()) return
            val baseGray = Color(ImageProcessingEngine.grayscaleArgb(colorArgb.toInt()))
            val isHighlighter = tool == StrokeTool.Highlighter
            val drawColor = if (isHighlighter) baseGray.copy(alpha = 0.30f) else baseGray
            val blend = if (isHighlighter) BlendMode.Multiply else BlendMode.SrcOver
            val strokePx = (thicknessMm * sx).coerceAtLeast(1.5f)
            if (points.size == 1) {
                drawCircle(
                    color = drawColor,
                    radius = strokePx / 2f,
                    center = Offset(points[0].xMm * sx, points[0].yMm * sy),
                    blendMode = blend,
                )
            } else {
                val path = Path().apply {
                    moveTo(points[0].xMm * sx, points[0].yMm * sy)
                    for (i in 1 until points.size) {
                        lineTo(points[i].xMm * sx, points[i].yMm * sy)
                    }
                }
                drawPath(
                    path = path,
                    color = drawColor,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    blendMode = blend,
                )
            }
        }

        strokes.forEach { stroke ->
            renderStroke(stroke.tool, stroke.thicknessMm, stroke.colorArgb, stroke.points)
        }
        if (activePoints.isNotEmpty()) {
            val activeColor = if (activeTool == StrokeTool.Highlighter) 0xFFD97706L else 0xFF15171AL
            renderStroke(activeTool, activeThicknessMm, activeColor, activePoints)
        }
    }
}

@Composable
internal fun PageOverlaysLayer(
    page: PageModel,
    pageNumber1Based: Int,
    pageNumberConfig: PageNumberConfig,
    scaleDpPerMm: Float,
    modifier: Modifier = Modifier,
) {
    val overlays = remember(page.headerText, page.footerText, page.headerFooterFontSizeSp, page.widthMm, page.heightMm, pageNumber1Based, pageNumberConfig) {
        resolvePageOverlayTextObjects(page, pageNumber1Based, pageNumberConfig)
    }
    Box(modifier) {
        overlays.forEach { overlay ->
            val grayArgb = ImageProcessingEngine.grayscaleArgb(overlay.colorArgb.toInt())
            val processed = page.pageProcessing?.let { ImageProcessingEngine.transformPixel(grayArgb, it) } ?: grayArgb
            Box(
                modifier = Modifier
                    .offset(
                        x = (overlay.xMm * scaleDpPerMm).dp,
                        y = (overlay.yMm * scaleDpPerMm).dp,
                    )
                    .size(
                        width = (overlay.widthMm * scaleDpPerMm).coerceAtLeast(16f).dp,
                        height = (overlay.heightMm * scaleDpPerMm).coerceAtLeast(10f).dp,
                    ),
                contentAlignment = Alignment.TopCenter,
            ) {
                Text(
                    text = overlay.text,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 1,
                    style = TextStyle(
                        color = Color(processed),
                        fontSize = (overlay.fontSizeSp * scaleDpPerMm * 25.4f / 160f * 0.9f).coerceAtLeast(7f).sp,
                        textAlign = when (overlay.alignment) {
                            TextAlignment.Start -> TextAlign.Start
                            TextAlignment.Center -> TextAlign.Center
                            TextAlignment.End -> TextAlign.End
                        },
                    ),
                )
            }
        }
        val activeWatermark = page.watermark?.takeIf { it.isActive }
        if (activeWatermark != null) {
            val textMeasurer = rememberTextMeasurer()
            val baseGray = ImageProcessingEngine.grayscaleArgb(activeWatermark.colorArgb.toInt())
            val processedGray = page.pageProcessing?.let { ImageProcessingEngine.transformPixel(baseGray, it) } ?: baseGray
            val alpha = activeWatermark.opacityPercent.coerceIn(5, 65) / 100f
            val wmColor = Color(processedGray).copy(alpha = alpha)
            Canvas(Modifier.fillMaxSize()) {
                val sx = size.width / page.widthMm.coerceAtLeast(1f)
                val fontPx = activeWatermark.fontSizePt.coerceIn(16f, 120f) * (25.4f / 72f) * sx
                val measured = textMeasurer.measure(
                    text = activeWatermark.text.trim(),
                    style = TextStyle(
                        color = wmColor,
                        fontSize = fontPx.toSp(),
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 2,
                    constraints = Constraints(maxWidth = (size.width * 1.35f).roundToInt().coerceAtLeast(10)),
                )
                rotate(degrees = activeWatermark.rotationDegrees, pivot = center) {
                    drawText(
                        textLayoutResult = measured,
                        topLeft = Offset(
                            center.x - measured.size.width / 2f,
                            center.y - measured.size.height / 2f,
                        ),
                        blendMode = BlendMode.Multiply,
                    )
                }
            }
        }
    }
}

@Composable
internal fun DrawToolbar(
    selectedTool: StrokeTool,
    selectedThicknessMm: Float,
    hasStrokes: Boolean,
    canUndo: Boolean,
    onSelectTool: (StrokeTool) -> Unit,
    onSelectThickness: (Float) -> Unit,
    onUndo: () -> Unit,
    onClearAll: () -> Unit,
    onDone: () -> Unit,
) {
    BackHandler(onBack = onDone)
    val thicknessPresets = if (selectedTool == StrokeTool.Pen) {
        listOf(0.55f to 5.dp, 1.0f to 8.dp, 1.8f to 11.dp, 3.0f to 15.dp)
    } else {
        listOf(3.0f to 8.dp, 5.0f to 11.dp, 7.5f to 15.dp, 10.5f to 19.dp)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 6.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = selectedTool == StrokeTool.Pen,
                    onClick = { onSelectTool(StrokeTool.Pen) },
                    label = { Text("Pen") },
                    leadingIcon = { Icon(Icons.Default.Draw, null, Modifier.size(16.dp)) },
                    modifier = Modifier.testTag("draw_tool_pen"),
                )
                FilterChip(
                    selected = selectedTool == StrokeTool.Highlighter,
                    onClick = { onSelectTool(StrokeTool.Highlighter) },
                    label = { Text("Highlighter") },
                    leadingIcon = { Icon(Icons.Default.BorderColor, null, Modifier.size(16.dp)) },
                    modifier = Modifier.testTag("draw_tool_highlighter"),
                )
                Spacer(Modifier.weight(1f))
                IconButton(
                    onClick = onUndo,
                    enabled = canUndo,
                    modifier = Modifier.minimumInteractiveComponentSize().testTag("draw_undo_button"),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo stroke")
                }
                IconButton(
                    onClick = onClearAll,
                    enabled = hasStrokes,
                    modifier = Modifier.minimumInteractiveComponentSize().testTag("draw_clear_button"),
                ) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = "Clear all drawings")
                }
                Button(
                    onClick = onDone,
                    modifier = Modifier.heightIn(min = 42.dp).testTag("draw_done_button"),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text("Done")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Thickness",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    thicknessPresets.forEach { (mm, dotSize) ->
                        val active = kotlin.math.abs(selectedThicknessMm - mm) < 0.15f
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else MaterialTheme.colorScheme.surfaceVariant)
                                .border(
                                    width = if (active) 2.dp else 0.dp,
                                    color = if (active) MaterialTheme.colorScheme.primary else Color.Transparent,
                                    shape = CircleShape,
                                )
                                .clickable { onSelectThickness(mm) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(dotSize)
                                    .clip(CircleShape)
                                    .background(
                                        if (selectedTool == StrokeTool.Highlighter) Color(0xFF9CA3AF) else Color.White
                                    ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PageNumberDialog(
    current: PageNumberConfig,
    onDismiss: () -> Unit,
    onApply: (PageNumberConfig) -> Unit,
) {
    var vertical by remember(current) { mutableStateOf(current.vertical) }
    var horizontal by remember(current) { mutableStateOf(current.horizontal) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Page numbering") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Choose where page numbers appear. Numbers update automatically when pages are added or deleted.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Vertical position", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(VerticalPlacement.Top to "Top", VerticalPlacement.Bottom to "Bottom").forEach { (value, label) ->
                            FilterChip(
                                selected = vertical == value,
                                onClick = { vertical = value },
                                label = { Text(label) },
                                leadingIcon = if (vertical == value) { { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) } } else null,
                            )
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Horizontal side", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            HorizontalPlacement.Left to "Left",
                            HorizontalPlacement.Center to "Center",
                            HorizontalPlacement.Right to "Right",
                        ).forEach { (value, label) ->
                            FilterChip(
                                selected = horizontal == value,
                                onClick = { horizontal = value },
                                label = { Text(label) },
                                leadingIcon = if (horizontal == value) { { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) } } else null,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onApply(current.copy(enabled = true, vertical = vertical, horizontal = horizontal))
                },
                modifier = Modifier.testTag("page_number_apply"),
            ) {
                Text("Apply")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (current.enabled) {
                    TextButton(
                        onClick = { onApply(current.copy(enabled = false)) },
                        modifier = Modifier.testTag("page_number_remove"),
                    ) {
                        Text("Turn off", color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

@Composable
internal fun HeaderFooterDialog(
    initialHeader: String,
    initialFooter: String,
    onDismiss: () -> Unit,
    onApply: (header: String, footer: String, applyAllPages: Boolean) -> Unit,
) {
    var editingHeader by remember { mutableStateOf(true) }
    var headerDraft by remember(initialHeader) { mutableStateOf(initialHeader) }
    var footerDraft by remember(initialFooter) { mutableStateOf(initialFooter) }
    var applyAllPages by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Header / Footer") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = editingHeader,
                        onClick = { editingHeader = true },
                        label = { Text("Header") },
                        leadingIcon = if (editingHeader) { { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) } } else null,
                        modifier = Modifier.testTag("hf_tab_header"),
                    )
                    FilterChip(
                        selected = !editingHeader,
                        onClick = { editingHeader = false },
                        label = { Text("Footer") },
                        leadingIcon = if (!editingHeader) { { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) } } else null,
                        modifier = Modifier.testTag("hf_tab_footer"),
                    )
                }

                val activeValue = if (editingHeader) headerDraft else footerDraft
                OutlinedTextField(
                    value = activeValue,
                    onValueChange = { next ->
                        if (editingHeader) headerDraft = next else footerDraft = next
                    },
                    label = { Text(if (editingHeader) "Header text" else "Footer text") },
                    placeholder = { Text(if (editingHeader) "Type header text..." else "Type footer text...") },
                    singleLine = true,
                    trailingIcon = {
                        if (activeValue.isNotEmpty()) {
                            IconButton(onClick = {
                                if (editingHeader) headerDraft = "" else footerDraft = ""
                            }) {
                                Icon(Icons.Default.Close, contentDescription = "Clear text")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("hf_input"),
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
                        modifier = Modifier.testTag("hf_apply_all_checkbox"),
                    )
                    Text("Apply to all pages", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onApply(headerDraft.trim(), footerDraft.trim(), applyAllPages) },
                modifier = Modifier.testTag("hf_apply"),
            ) {
                Text("Apply")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
internal fun WatermarkDialog(
    initial: WatermarkConfig?,
    onDismiss: () -> Unit,
    onApply: (WatermarkConfig?, applyAllPages: Boolean) -> Unit,
) {
    val startConfig = initial ?: WatermarkConfig()
    var text by remember(initial) { mutableStateOf(startConfig.text) }
    var opacityPercent by remember(initial) { mutableIntStateOf(startConfig.opacityPercent.coerceIn(5, 60)) }
    var fontSizePt by remember(initial) { mutableFloatStateOf(startConfig.fontSizePt.coerceIn(24f, 96f)) }
    var diagonal by remember(initial) { mutableStateOf(kotlin.math.abs(startConfig.rotationDegrees) > 1f) }
    var applyAllPages by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Watermark") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Adds light translucent text so original PDF text stays crisp and visible underneath.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Watermark text") },
                    placeholder = { Text("e.g. CONFIDENTIAL or DRAFT") },
                    singleLine = true,
                    trailingIcon = {
                        if (text.isNotEmpty()) {
                            IconButton(onClick = { text = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "Clear watermark text")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("watermark_input"),
                )

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Angle", style = MaterialTheme.typography.labelLarge)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = diagonal,
                            onClick = { diagonal = true },
                            label = { Text("Diagonal") },
                            leadingIcon = if (diagonal) { { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) } } else null,
                        )
                        FilterChip(
                            selected = !diagonal,
                            onClick = { diagonal = false },
                            label = { Text("Horizontal") },
                            leadingIcon = if (!diagonal) { { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) } } else null,
                        )
                    }
                }

                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Visibility", style = MaterialTheme.typography.labelLarge)
                        Text("$opacityPercent%", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = opacityPercent.toFloat(),
                        onValueChange = { opacityPercent = it.roundToInt().coerceIn(8, 50) },
                        valueRange = 8f..50f,
                        modifier = Modifier.testTag("watermark_opacity_slider"),
                    )
                }

                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Text size", style = MaterialTheme.typography.labelLarge)
                        Text("${fontSizePt.roundToInt()} pt", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = fontSizePt,
                        onValueChange = { fontSizePt = it.coerceIn(28f, 96f) },
                        valueRange = 28f..96f,
                        modifier = Modifier.testTag("watermark_size_slider"),
                    )
                }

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
                        modifier = Modifier.testTag("watermark_apply_all_checkbox"),
                    )
                    Text("Apply to all pages", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmed = text.trim()
                    val next = if (trimmed.isEmpty()) null else WatermarkConfig(
                        enabled = true,
                        text = trimmed,
                        opacityPercent = opacityPercent,
                        fontSizePt = fontSizePt,
                        rotationDegrees = if (diagonal) -45f else 0f,
                    )
                    onApply(next, applyAllPages)
                },
                modifier = Modifier.testTag("watermark_apply"),
            ) {
                Text("Apply")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (initial?.isActive == true) {
                    TextButton(
                        onClick = { onApply(null, applyAllPages) },
                        modifier = Modifier.testTag("watermark_remove"),
                    ) {
                        Text("Turn off", color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

