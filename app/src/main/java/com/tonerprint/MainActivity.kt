package com.tonerprint

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : ComponentActivity() {
    private val document = EditorDocument()
    private var sourcePdf: File? = null
    private var selectedPage by mutableIntStateOf(0)
    private var rendered by mutableStateOf<Bitmap?>(null)
    private var message by mutableStateOf<String?>(null)
    private var showMargins by mutableStateOf(true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TonerPrintTheme {
                val importPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) importDocument(uri)
                }
                val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { uris ->
                    if (uris.isNotEmpty()) importImages(uris)
                }
                val imageFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
                    if (uris.isNotEmpty()) importImages(uris)
                }
                EditorScreen(
                    document = document, selectedPage = selectedPage, preview = rendered,
                    showMargins = showMargins, message = message,
                    onImportPdf = { importPdf.launch(arrayOf("application/pdf")) },
                    onPickGallery = { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    onPickFiles = { imageFiles.launch(arrayOf("image/*")) },
                    onSelectPage = { selectPage(it) },
                    onPrevious = { if (selectedPage > 0) selectPage(selectedPage - 1) },
                    onNext = { if (selectedPage < document.pages.lastIndex) selectPage(selectedPage + 1) },
                    onAddPage = {
                        val before = document.snapshot()
                        document.pages.add(selectedPage + 1, PageModel())
                        document.record(before)
                        selectPage(selectedPage + 1)
                    },
                    onDeletePage = { deletePage() },
                    onMargins = { showMargins = !showMargins },
                    onClearMessage = { message = null }
                )
            }
        }
    }

    private fun selectPage(index: Int) {
        selectedPage = index.coerceIn(0, document.pages.lastIndex)
        renderPage()
    }

    private fun deletePage() {
        if (document.pages.size <= 1) return
        val before = document.snapshot()
        document.pages.removeAt(selectedPage)
        document.record(before)
        selectPage(selectedPage.coerceAtMost(document.pages.lastIndex))
    }

    private fun importDocument(uri: Uri) {
        lifecycleScope.launch {
            var imported: File? = null
            try {
                imported = withContext(Dispatchers.IO) { PdfPageStore.importPdf(uri, contentResolver, cacheDir) }
                val count = withContext(Dispatchers.IO) { PdfPageStore.pageCount(imported!!) }
                require(count > 0) { "This PDF has no pages." }
                sourcePdf?.takeIf { it != imported }?.delete()
                sourcePdf = imported
                val displayName = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Imported PDF"
                document.replaceWithPdf(count, displayName)
                selectedPage = 0
                renderPage()
                message = "Imported $count pages. Original pages stay as fixed backgrounds."
            } catch (e: Exception) {
                imported?.takeIf { it != sourcePdf }?.delete()
                message = "Could not import PDF: ${e.message ?: "unsupported or damaged file"}"
            }
        }
    }

    private fun renderPage() {
        val index = selectedPage
        val file = sourcePdf
        val sourcePage = document.pages.getOrNull(index)?.sourcePage
        lifecycleScope.launch {
            rendered = if (file == null || sourcePage == null) null else try {
                withContext(Dispatchers.IO) { PdfPageStore.render(file, sourcePage) }
            } catch (e: Exception) { message = "Page preview failed: ${e.message}"; null }
        }
    }

    private fun importImages(uris: List<Uri>) {
        val targetPage = selectedPage
        lifecycleScope.launch {
            val imported = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    var file: File? = null
                    try {
                        file = ImageAssetStore.copyFromUri(uri, contentResolver, File(filesDir, "images"))
                        val dimensions = ImageAssetStore.dimensions(file)
                        Triple(file, dimensions.width, dimensions.height)
                    } catch (error: Exception) {
                        file?.delete()
                        null
                    }
                }
            }
            imported.forEachIndexed { index, (file, width, height) ->
                val aspect = width.toFloat() / height.coerceAtLeast(1)
                val objectWidth = min(86f, 100f * aspect).coerceAtLeast(28f)
                val objectHeight = (objectWidth / aspect).coerceAtMost(105f)
                val finalWidth = objectHeight * aspect
                val existingCount = document.pages.getOrNull(targetPage)?.objects?.size ?: 0
                val cascade = (existingCount % 7) * 7f + index * 5f
                document.addObject(
                    targetPage,
                    ImageObject(
                        assetPath = file.absolutePath, sourceWidth = width, sourceHeight = height,
                        xMm = (12f + cascade).coerceAtMost(A4_WIDTH_MM - finalWidth - 5),
                        yMm = (18f + cascade).coerceAtMost(A4_HEIGHT_MM - objectHeight - 5),
                        widthMm = finalWidth, heightMm = objectHeight
                    )
                )
            }
            message = if (imported.isEmpty()) "No supported images were imported." else "Added ${imported.size} image${if (imported.size == 1) "" else "s"} to page ${targetPage + 1}."
        }
    }

}
@Composable
private fun TonerPrintTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(
        primary = Color(0xFFB6C7FF), secondary = Color(0xFF92D3C3),
        background = Color(0xFF111318), surface = Color(0xFF1B1E24), surfaceVariant = Color(0xFF292D35)
    ), content = content)
}

@Composable
private fun EditorScreen(
    document: EditorDocument, selectedPage: Int, preview: Bitmap?, showMargins: Boolean, message: String?,
    onImportPdf: () -> Unit, onPickGallery: () -> Unit, onPickFiles: () -> Unit,
    onSelectPage: (Int) -> Unit, onPrevious: () -> Unit, onNext: () -> Unit,
    onAddPage: () -> Unit, onDeletePage: () -> Unit, onMargins: () -> Unit, onClearMessage: () -> Unit
) {
    var showImageSource by remember { mutableStateOf(false) }
    var selectMode by remember { mutableStateOf(false) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var showCropDialog by remember { mutableStateOf<ImageObject?>(null) }
    var showTextDialog by remember { mutableStateOf<TextObject?>(null) }
    val selectedIds = remember { mutableStateListOf<String>() }
    LaunchedEffect(selectedPage) { selectedIds.clear() }
    val page = document.pages.getOrNull(selectedPage) ?: PageModel()
    val chosen = page.objects.filter { it.id in selectedIds }
    val oneImage = chosen.singleOrNull() as? ImageObject

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
            Row(Modifier.fillMaxWidth().height(58.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("TONERPRINT", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, letterSpacing = 1.5.sp)
                    Text(document.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                IconButton(onClick = { if (document.canUndo) { document.undo(); selectedIds.clear() } }, enabled = document.canUndo) { Icon(Icons.Default.Undo, "Undo") }
                IconButton(onClick = { if (document.canRedo) { document.redo(); selectedIds.clear() } }, enabled = document.canRedo) { Icon(Icons.Default.Redo, "Redo") }
                IconButton(onClick = onMargins) { Icon(Icons.Default.CropFree, "Toggle printable margins") }
                IconButton(onClick = onImportPdf) { Icon(Icons.Default.FolderOpen, "Import PDF") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                listOf("Pages", "Images", "Adjust · soon", "Select", "Print · soon").forEachIndexed { index, label ->
                    Surface(color = if (index == 0) MaterialTheme.colorScheme.primary.copy(alpha = .16f) else MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(18.dp), modifier = Modifier.weight(1f)) {
                        Text(label, Modifier.padding(vertical = 8.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall,
                            color = if (index == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .75f))
                    }
                }
            }

            if (selectedIds.isNotEmpty()) {
                ObjectToolbar(
                    image = oneImage, selectedCount = selectedIds.size,
                    onCrop = { oneImage?.let { showCropDialog = it } },
                    onRotate = { EditorCommands.rotate(document, selectedPage, selectedIds) },
                    onDuplicate = {
                        val copies = EditorCommands.duplicate(document, selectedPage, selectedIds)
                        if (copies.isNotEmpty()) { selectedIds.clear(); selectedIds.addAll(copies) }
                    },
                    onDelete = { EditorCommands.delete(document, selectedPage, selectedIds); selectedIds.clear() },
                    onFront = { EditorCommands.reorder(document, selectedPage, selectedIds, front = true) },
                    onBack = { EditorCommands.reorder(document, selectedPage, selectedIds, front = false) },
                    onAlign = { EditorCommands.alignLeft(document, selectedPage, selectedIds) },
                    onEditText = { chosen.filterIsInstance<TextObject>().singleOrNull()?.let { showTextDialog = it } },
                    onGroupEnlarge = { EditorCommands.scaleGroup(document, selectedPage, selectedIds, 1.1f) },
                    onGroupShrink = { EditorCommands.scaleGroup(document, selectedPage, selectedIds, .9f) }
                )
            }

            Row(Modifier.fillMaxWidth().height(30.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("A4 · ${"%.0f".format(zoom * 100)}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Slider(value = zoom, onValueChange = { zoom = it }, valueRange = .65f..1.5f, modifier = Modifier.weight(1f).padding(horizontal = 12.dp))
                IconButton(onClick = { zoom = 1f; pan = Offset.Zero }, modifier = Modifier.size(28.dp)) { Icon(Icons.Default.CenterFocusStrong, "Fit page", modifier = Modifier.size(18.dp)) }
            }

            BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF24272E)),
                contentAlignment = Alignment.Center
            ) {
                val pageWidth = min(maxWidth.value, maxHeight.value * A4_WIDTH_MM / A4_HEIGHT_MM).coerceAtLeast(1f)
                val pageHeight = pageWidth * A4_HEIGHT_MM / A4_WIDTH_MM
                val scaleDpPerMm = pageWidth / A4_WIDTH_MM
                Box(
                    Modifier.width(pageWidth.dp).height(pageHeight.dp)
                        .graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y }
                        .clip(RoundedCornerShape(2.dp)).background(Color.White)
                        .pointerInput(Unit) {
                            detectTransformGestures { _, delta, zoomChange, _ ->
                                pan += delta
                                zoom = (zoom * zoomChange).coerceIn(.65f, 1.5f)
                            }
                        },
                    contentAlignment = Alignment.TopStart
                ) {
                    PageBackground(preview, showMargins, Modifier.fillMaxSize())
                    page.objects.forEach { obj ->
                        EditableObjectItem(
                            obj = obj, selected = obj.id in selectedIds, image = obj as? ImageObject,
                            document = document, pageIndex = selectedPage, scaleDpPerMm = scaleDpPerMm,
                            stageZoom = zoom, selectedIds = selectedIds.toSet(),
                            onClick = {
                                if (selectMode) {
                                    if (obj.id in selectedIds) selectedIds.remove(obj.id) else selectedIds.add(obj.id)
                                } else {
                                    selectedIds.clear(); selectedIds.add(obj.id)
                                }
                            },
                            onResizeStart = { document.snapshot() },
                            onResizeCommit = { before -> document.record(before) }
                        )
                    }
                    if (showMargins) {
                        Canvas(Modifier.fillMaxSize()) {
                            val x = size.width * .095f; val y = size.height * .075f
                            drawRect(Color(0x55808A9C), Offset(x, y), androidx.compose.ui.geometry.Size(size.width - x * 2, size.height - y * 2), style = Stroke(1.dp.toPx()))
                        }
                    }
                }
                Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = .96f), shape = RoundedCornerShape(24.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp)) {
                            IconButton(onClick = onPrevious, enabled = selectedPage > 0) { Icon(Icons.Default.ChevronLeft, "Previous page") }
                            Text("${selectedPage + 1} / ${document.pages.size}", style = MaterialTheme.typography.labelLarge)
                            IconButton(onClick = onNext, enabled = selectedPage < document.pages.lastIndex) { Icon(Icons.Default.ChevronRight, "Next page") }
                        }
                    }
                }
            }

            LazyRow(Modifier.fillMaxWidth().height(88.dp).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                itemsIndexed(document.pages) { index, model ->
                    Surface(color = if (selectedPage == index) MaterialTheme.colorScheme.primary.copy(alpha = .24f) else MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(10.dp), modifier = Modifier.width(54.dp).fillMaxHeight().clickable { onSelectPage(index); selectedIds.clear() }) {
                        Box(contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(if (model.sourcePage == null) Icons.Default.Description else Icons.Default.PictureAsPdf, null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("${index + 1}", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                ActionButton("Image", Icons.Default.AddPhotoAlternate, { showImageSource = true })
                ActionButton("Add text", Icons.Default.TextFields, {
                    val obj = TextObject(text = "Tap to edit", xMm = 30f, yMm = 35f)
                    document.addObject(selectedPage, obj)
                    selectedIds.clear(); selectedIds.add(obj.id)
                    showTextDialog = obj
                })
                ActionButton("Crop", Icons.Default.Crop, { oneImage?.let { showCropDialog = it } }, enabled = oneImage != null)
                ActionButton(if (selectMode) "Select on" else "Select", Icons.Default.SelectAll, { selectMode = !selectMode; if (!selectMode) selectedIds.clear() })
                ActionButton("Add page", Icons.Default.NoteAdd, onAddPage)
                ActionButton("Delete page", Icons.Default.DeleteOutline, onDeletePage, enabled = document.pages.size > 1)
            }
            if (selectMode) Text("Multi-select: tap objects, then drag or pinch any selected object to transform the group.", Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
            if (message != null) {
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        IconButton(onClick = onClearMessage, modifier = Modifier.size(30.dp)) { Icon(Icons.Default.Close, "Dismiss", modifier = Modifier.size(18.dp)) }
                    }
                }
            }
        }
    }

    if (showImageSource) AlertDialog(
        onDismissRequest = { showImageSource = false },
        title = { Text("Add images") },
        text = { Text("Choose one or more images from your gallery, or browse image files.") },
        confirmButton = { TextButton(onClick = { showImageSource = false; onPickGallery() }) { Text("Photo picker") } },
        dismissButton = { TextButton(onClick = { showImageSource = false; onPickFiles() }) { Text("Browse files") } }
    )
    showCropDialog?.let { image ->
        CropEditorDialog(image, onCancel = { showCropDialog = null }, onApply = { crop ->
            val before = document.snapshot()
            document.updateObject(selectedPage, image.id) { (it as ImageObject).copy(crop = crop.constrained()) }
            document.record(before)
            showCropDialog = null
        })
    }
    showTextDialog?.let { text ->
        TextEditorDialog(text, onCancel = { showTextDialog = null }, onApply = { updated ->
            val before = document.snapshot()
            document.updateObject(selectedPage, text.id) { updated }
            document.record(before)
            showTextDialog = null
        })
    }
}

@Composable
private fun PageBackground(bitmap: Bitmap?, margins: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier.background(Color.White)) {
        bitmap?.let {
            val ratio = min(size.width / it.width, size.height / it.height)
            val w = it.width * ratio; val h = it.height * ratio
            drawImage(it.asImageBitmap(), dstOffset = IntOffset(((size.width - w) / 2).toInt(), ((size.height - h) / 2).toInt()), dstSize = IntSize(w.toInt(), h.toInt()))
        }
    }
}

@Composable
private fun EditableObjectItem(
    obj: EditableObject, selected: Boolean, image: ImageObject?, document: EditorDocument,
    pageIndex: Int, scaleDpPerMm: Float, stageZoom: Float, selectedIds: Set<String>,
    onClick: () -> Unit, onResizeStart: () -> DocumentSnapshot, onResizeCommit: (DocumentSnapshot) -> Unit
) {
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    var selectionStart by remember(obj.id) { mutableStateOf<DocumentSnapshot?>(null) }
    val width = (obj.widthMm * scaleDpPerMm).coerceAtLeast(8f)
    val height = (obj.heightMm * scaleDpPerMm).coerceAtLeast(8f)
    Box(
        Modifier.offset(obj.xMm.times(scaleDpPerMm).dp, obj.yMm.times(scaleDpPerMm).dp)
            .size(width.dp, height.dp)
            .graphicsLayer { rotationZ = obj.rotationDegrees }
            .pointerInput(obj.id, pageIndex, selectedIds, stageZoom, scaleDpPerMm) {
                awaitEachGesture {
                    val firstDown = awaitFirstDown(requireUnconsumed = false)
                    if (selected && firstDown.position.x >= size.width - 24.dp.toPx() && firstDown.position.y >= size.height - 24.dp.toPx()) {
                        return@awaitEachGesture
                    }
                    val before = document.snapshot()
                    val groupIds = if (obj.id in selectedIds && selectedIds.size > 1) selectedIds else setOf(obj.id)
                    var previousPoints: Map<Long, Offset> = mapOf(firstDown.id.value to firstDown.position)
                    var changed = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val current = event.changes.filter { it.pressed }.sortedBy { it.id.value }
                        if (current.isEmpty()) break
                        val points = current.associate { it.id.value to it.position }
                        if (previousPoints.isNotEmpty()) {
                            val commonIds = points.keys.intersect(previousPoints.keys).sorted()
                            if (commonIds.isNotEmpty()) {
                                val deltas = commonIds.map { points.getValue(it) - previousPoints.getValue(it) }
                                val panPx = Offset(deltas.sumOf { it.x.toDouble() }.toFloat() / deltas.size, deltas.sumOf { it.y.toDouble() }.toFloat() / deltas.size)
                                val panMm = panPx / (density * scaleDpPerMm * stageZoom)
                                var zoomFactor = 1f
                                var rotationDelta = 0f
                                if (commonIds.size >= 2) {
                                    val a = points.getValue(commonIds[0]); val b = points.getValue(commonIds[1])
                                    val pa = previousPoints.getValue(commonIds[0]); val pb = previousPoints.getValue(commonIds[1])
                                    val beforeDistance = hypot((pb.x - pa.x).toDouble(), (pb.y - pa.y).toDouble()).toFloat().coerceAtLeast(1f)
                                    val afterDistance = hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
                                    zoomFactor = (afterDistance / beforeDistance).coerceIn(.8f, 1.25f)
                                    val oldAngle = Math.toDegrees(atan2((pb.y - pa.y).toDouble(), (pb.x - pa.x).toDouble()))
                                    val newAngle = Math.toDegrees(atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble()))
                                    rotationDelta = (newAngle - oldAngle).toFloat()
                                }
                                val currentObjects = document.pages.getOrNull(pageIndex)?.objects.orEmpty()
                                val group = currentObjects.filter { it.id in groupIds }
                                if (group.isNotEmpty()) {
                                    val centerX = group.map { it.xMm + it.widthMm / 2 }.average().toFloat()
                                    val centerY = group.map { it.yMm + it.heightMm / 2 }.average().toFloat()
                                    val radians = Math.toRadians(rotationDelta.toDouble())
                                    group.forEach { member ->
                                        val dx = (member.xMm + member.widthMm / 2 - centerX) * zoomFactor
                                        val dy = (member.yMm + member.heightMm / 2 - centerY) * zoomFactor
                                        val rx = dx * kotlin.math.cos(radians).toFloat() - dy * kotlin.math.sin(radians).toFloat()
                                        val ry = dx * kotlin.math.sin(radians).toFloat() + dy * kotlin.math.cos(radians).toFloat()
                                        document.updateObject(pageIndex, member.id) {
                                            it.withBounds(
                                                x = (centerX + panMm.x + rx - it.widthMm * zoomFactor / 2).coerceIn(0f, (A4_WIDTH_MM - it.widthMm * zoomFactor).coerceAtLeast(0f)),
                                                y = (centerY + panMm.y + ry - it.heightMm * zoomFactor / 2).coerceIn(0f, (A4_HEIGHT_MM - it.heightMm * zoomFactor).coerceAtLeast(0f)),
                                                width = (it.widthMm * zoomFactor).coerceIn(8f, A4_WIDTH_MM),
                                                height = (it.heightMm * zoomFactor).coerceIn(8f, A4_HEIGHT_MM),
                                                rotation = it.rotationDegrees + rotationDelta
                                            )
                                        }
                                        changed = true
                                    }
                                }
                            }
                        }
                        previousPoints = points
                        event.changes.forEach { it.consume() }
                    }
                    if (changed) document.record(before) else onClick()
                }
            }
            .then(if (selected) Modifier.border(1.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        when (obj) {
            is ImageObject -> {
                val bitmap by produceState<Bitmap?>(initialValue = null, key1 = obj.assetPath) {
                    value = withContext(Dispatchers.IO) { ImageAssetStore.decodeForPreview(obj.assetPath) }
                }
                if (bitmap != null) {
                    val crop = obj.crop.constrained()
                    Canvas(Modifier.fillMaxSize()) {
                        val left = (bitmap!!.width * crop.left).roundToInt()
                        val top = (bitmap!!.height * crop.top).roundToInt()
                        val right = (bitmap!!.width * crop.right).roundToInt()
                        val bottom = (bitmap!!.height * crop.bottom).roundToInt()
                        drawImage(bitmap!!.asImageBitmap(), srcOffset = IntOffset(left, top), srcSize = IntSize((right - left).coerceAtLeast(1), (bottom - top).coerceAtLeast(1)), dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium)
                    }
                } else Box(Modifier.fillMaxSize().background(Color.LightGray))
            }
            is TextObject -> Text(
                obj.text, Modifier.fillMaxSize().padding(2.dp),
                style = TextStyle(color = Color(obj.colorArgb.toInt()), fontSize = obj.fontSizeSp.sp, textAlign = when (obj.alignment) { TextAlignment.Start -> TextAlign.Start; TextAlignment.Center -> TextAlign.Center; TextAlignment.End -> TextAlign.End })
            )
        }
        if (selected) {
            Box(Modifier.align(Alignment.BottomEnd).offset(7.dp, 7.dp).size(16.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary)
                .pointerInput(obj.id) {
                    detectDragGestures(onDragStart = { selectionStart = onResizeStart() }, onDragEnd = { selectionStart?.let(onResizeCommit); selectionStart = null }) { change, drag ->
                        change.consume()
                        val deltaMm = drag.x / (density * scaleDpPerMm * stageZoom)
                        document.updateObject(pageIndex, obj.id) { item ->
                            val aspect = (item.widthMm / item.heightMm).coerceAtLeast(.1f)
                            val newWidth = (item.widthMm + deltaMm).coerceIn(12f, A4_WIDTH_MM)
                            item.withBounds(width = newWidth, height = newWidth / aspect)
                        }
                    }
                })
        }
    }
}

@Composable
private fun ObjectToolbar(
    image: ImageObject?, selectedCount: Int, onCrop: () -> Unit, onRotate: () -> Unit,
    onDuplicate: () -> Unit, onDelete: () -> Unit, onFront: () -> Unit, onBack: () -> Unit,
    onAlign: () -> Unit, onEditText: () -> Unit, onGroupEnlarge: () -> Unit, onGroupShrink: () -> Unit
) {
    LazyRow(Modifier.fillMaxWidth().height(52.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        item { SmallTool("Duplicate", Icons.Default.ContentCopy, onDuplicate) }
        item { SmallTool("Rotate", Icons.Default.RotateRight, onRotate) }
        if (image != null) item { SmallTool("Crop", Icons.Default.Crop, onCrop) }
        if (selectedCount == 1) item { SmallTool("Edit text", Icons.Default.Edit, onEditText) }
        if (selectedCount > 1) {
            item { SmallTool("Align left", Icons.Default.AlignHorizontalLeft, onAlign) }
            item { SmallTool("Group −", Icons.Default.Remove, onGroupShrink) }
            item { SmallTool("Group +", Icons.Default.Add, onGroupEnlarge) }
        }
        item { SmallTool("Front", Icons.Default.VerticalAlignTop, onFront) }
        item { SmallTool("Back", Icons.Default.VerticalAlignBottom, onBack) }
        item { SmallTool("Delete", Icons.Default.DeleteOutline, onDelete) }
    }
}

@Composable
private fun SmallTool(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 9.dp, vertical = 5.dp), modifier = Modifier.height(38.dp)) {
        Icon(icon, null, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun CropEditorDialog(image: ImageObject, onCancel: () -> Unit, onApply: (CropRect) -> Unit) {
    var left by remember(image.id) { mutableFloatStateOf(image.crop.left) }
    var top by remember(image.id) { mutableFloatStateOf(image.crop.top) }
    var right by remember(image.id) { mutableFloatStateOf(image.crop.right) }
    var bottom by remember(image.id) { mutableFloatStateOf(image.crop.bottom) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Crop image") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Adjust each crop edge. The original image stays untouched.", style = MaterialTheme.typography.bodySmall)
                CropPreview(image, CropRect(left, top, right, bottom), Modifier.fillMaxWidth().height(150.dp).padding(top = 10.dp, bottom = 6.dp))
                CropSlider("Left", left) { left = it.coerceAtMost(right - .1f) }
                CropSlider("Top", top) { top = it.coerceAtMost(bottom - .1f) }
                CropSlider("Right", right) { right = it.coerceAtLeast(left + .1f) }
                CropSlider("Bottom", bottom) { bottom = it.coerceAtLeast(top + .1f) }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(CropRect(left, top, right, bottom).constrained()) }) { Text("Apply crop") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } }
    )
}

@Composable
private fun CropPreview(image: ImageObject, crop: CropRect, modifier: Modifier = Modifier) {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = image.assetPath) {
        value = withContext(Dispatchers.IO) { ImageAssetStore.decodeForPreview(image.assetPath, 900) }
    }
    Canvas(modifier.clip(RoundedCornerShape(6.dp)).background(Color.White)) {
        bitmap?.let {
            drawImage(it.asImageBitmap(), dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium)
            val l = size.width * crop.left; val t = size.height * crop.top
            val r = size.width * crop.right; val b = size.height * crop.bottom
            val shade = Color(0x99000000)
            drawRect(shade, Offset.Zero, androidx.compose.ui.geometry.Size(size.width, t))
            drawRect(shade, Offset(0f, t), androidx.compose.ui.geometry.Size(l, b - t))
            drawRect(shade, Offset(r, t), androidx.compose.ui.geometry.Size(size.width - r, b - t))
            drawRect(shade, Offset(0f, b), androidx.compose.ui.geometry.Size(size.width, size.height - b))
            drawRect(Color(0xFFB6C7FF), Offset(l, t), androidx.compose.ui.geometry.Size(r - l, b - t), style = Stroke(2.dp.toPx()))
            val handle = 5.dp.toPx()
            listOf(Offset(l, t), Offset(r, t), Offset(l, b), Offset(r, b)).forEach { drawCircle(Color.White, handle, it) }
        }
    }
}

@Composable
private fun CropSlider(label: String, value: Float, onValue: (Float) -> Unit) {
    Column {
        Text("$label · ${(value * 100).roundToInt()}%", style = MaterialTheme.typography.labelSmall)
        Slider(value = value, onValueChange = onValue, valueRange = 0f..1f)
    }
}

@Composable
private fun TextEditorDialog(text: TextObject, onCancel: () -> Unit, onApply: (TextObject) -> Unit) {
    var content by remember(text.id) { mutableStateOf(text.text) }
    var fontSize by remember(text.id) { mutableFloatStateOf(text.fontSizeSp) }
    var color by remember(text.id) { mutableLongStateOf(text.colorArgb) }
    var alignment by remember(text.id) { mutableStateOf(text.alignment) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Edit text box") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                BasicTextField(content, onValueChange = { content = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp).background(Color(0xFF292D35), RoundedCornerShape(8.dp)).padding(12.dp), textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontSize = 16.sp))
                Text("Font size · ${fontSize.roundToInt()} sp", modifier = Modifier.padding(top = 10.dp), style = MaterialTheme.typography.labelMedium)
                Slider(value = fontSize, onValueChange = { fontSize = it }, valueRange = 8f..48f)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Alignment", style = MaterialTheme.typography.labelMedium)
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { alignment = TextAlignment.Start }) { Text("Left") }
                    TextButton(onClick = { alignment = TextAlignment.Center }) { Text("Center") }
                    TextButton(onClick = { alignment = TextAlignment.End }) { Text("Right") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf(0xFF202124L, 0xFF1D4ED8L, 0xFFB91C1CL, 0xFF15803DL).forEach { swatch ->
                        Box(Modifier.size(30.dp).clip(CircleShape).background(Color(swatch.toInt())).clickable { color = swatch }.then(if (color == swatch) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier))
                    }
                    Text("Color", style = MaterialTheme.typography.labelSmall)
                }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(text.copy(text = content, fontSizeSp = fontSize, colorArgb = color, alignment = alignment)) }) { Text("Done") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } }
    )
}

@Composable
private fun ActionButton(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit, enabled: Boolean = true) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(enabled = enabled, onClick = onClick).padding(horizontal = 6.dp)) {
        Icon(icon, label, tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = .35f))
        Spacer(Modifier.height(3.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .35f))
    }
}
