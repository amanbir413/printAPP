package com.tonerprint

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ProcessingPanelDialog(
    targetLabel: String,
    preview: Bitmap?,
    imageAssetPath: String?,
    imagePdfPageIndex: Int? = null,
    initial: ProcessingParameters,
    initialOpacity: Int = 100,
    regions: List<NormalizedRect> = emptyList(),
    allowApplyAllPages: Boolean,
    onDismiss: () -> Unit,
    onApply: (ProcessingParameters, Int, Boolean, Boolean) -> Unit,
) {
    var parameters by remember(targetLabel) { mutableStateOf(initial) }
    var opacity by remember(targetLabel) { mutableIntStateOf(initialOpacity.coerceIn(0, 100)) }
    var applyAll by remember(targetLabel, allowApplyAllPages) { mutableStateOf(allowApplyAllPages) }
    var reset by remember(targetLabel) { mutableStateOf(false) }
    val source by produceState<Bitmap?>(preview, imageAssetPath, imagePdfPageIndex, preview) {
        value = if (imageAssetPath == null) preview else withContext(Dispatchers.IO) {
            if (imagePdfPageIndex == null) ImageAssetStore.decodeForPreview(imageAssetPath)
            else PdfPageStore.render(java.io.File(imageAssetPath), imagePdfPageIndex, 1200)
        }
    }
    var processed by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(source, parameters, regions) {
        processed = source?.let { ImageProcessingEngine.processBitmap(it, parameters, regions, maxDimension = 700) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Toner saver · $targetLabel") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Toner Saver / Fade", style = MaterialTheme.typography.titleSmall)
                    Text("${parameters.fadePercent.coerceIn(0, 100)}%", color = MaterialTheme.colorScheme.primary)
                }
                Slider(
                    value = parameters.fadePercent.coerceIn(0, 100).toFloat(),
                    onValueChange = { parameters = parameters.copy(fadePercent = it.toInt()); reset = false },
                    valueRange = 0f..100f,
                    steps = 99,
                )
                if (imageAssetPath != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Image transparency", style = MaterialTheme.typography.labelMedium)
                        Text("$opacity%", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Slider(value = opacity.toFloat(), onValueChange = { opacity = it.toInt() }, valueRange = 0f..100f, steps = 99)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Invert colours", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = parameters.invert, onCheckedChange = { parameters = parameters.copy(invert = it); reset = false })
                }
                Text("Grayscale is always on for document content.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                if (allowApplyAllPages) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(checked = applyAll, onCheckedChange = { applyAll = it })
                        Text("Apply to all pages")
                    }
                }
                source?.let { original ->
                    Text("Live preview", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PreviewPane("Before", original, Modifier.weight(1f), if (imageAssetPath != null) initialOpacity / 100f else 1f)
                        PreviewPane("After", processed ?: original, Modifier.weight(1f), if (imageAssetPath != null) opacity / 100f else 1f)
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { reset = true; parameters = ProcessingParameters() }) { Text("Reset") }
                TextButton(onClick = { /* The preview is recalculated live from the source image. */ }) { Text("Preview") }
                TextButton(onClick = { onApply(parameters, opacity, applyAll && allowApplyAllPages, reset) }) { Text("Apply") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun PreviewPane(label: String, bitmap: Bitmap, modifier: Modifier = Modifier, alpha: Float = 1f) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelSmall)
        Image(bitmap.asImageBitmap(), null, Modifier.fillMaxWidth().height(120.dp).graphicsLayer { this.alpha = alpha }, contentScale = ContentScale.Fit)
    }
}
