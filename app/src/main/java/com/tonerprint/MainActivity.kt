package com.tonerprint

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.print.PrintJob
import android.print.PrintManager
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.MutableState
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.roundToInt
import kotlin.math.cos

class MainActivity : ComponentActivity() {
    private val document = EditorDocument()
    private var sourcePdf: File? = null
    private var selectedPage by mutableIntStateOf(0)
    private var rendered by mutableStateOf<Bitmap?>(null)
    private var message by mutableStateOf<String?>(null)
    private var printJobActive = false
    private var duplexWorkflow by mutableStateOf<DuplexWorkflowUi?>(null)
    private var activeDuplexPlan: ManualDuplexPlan? = null
    private var activeDuplexSourcePdf: File? = null
    private var activeDuplexJob: PrintJob? = null
    private var duplexMonitor: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TonerPrintTheme {
                val importPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) importDocument(uri)
                }
                val importPdfObjects = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) importPdfPagesAsObjects(uri)
                }
                val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { uris ->
                    if (uris.isNotEmpty()) importImages(uris)
                }
                val imageFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
                    if (uris.isNotEmpty()) importImages(uris)
                }
                EditorScreen(
                    document = document, selectedPage = selectedPage, preview = rendered,
                    message = message,
                    onOpenPdfDocument = { importPdf.launch(arrayOf("application/pdf")) },
                    onImportPdfObjects = { importPdfObjects.launch(arrayOf("application/pdf")) },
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
                    onClearMessage = { message = null },
                    onPrintSingle = { startPrint() },
                    onStartManualDuplex = { startManualDuplex(it) },
                    onContinueManualDuplex = { continueManualDuplex() },
                    onCancelManualDuplex = { cancelManualDuplex() },
                    duplexWorkflow = duplexWorkflow,
                )
            }
        }
    }

    private fun selectPage(index: Int) {
        selectedPage = index.coerceIn(0, document.pages.lastIndex)
        renderPage()
    }

    private fun startPrint() {
        if (printJobActive) return
        if (document.pages.isEmpty()) { message = "There are no pages to print."; return }
        try {
            val manager = getSystemService(PRINT_SERVICE) as PrintManager
            val snapshot = document.pages.toList()
            manager.print(
                "TonerPrint document",
                TonerPrintDocumentAdapter(this, snapshot, sourcePdf, onFinished = { printJobActive = false }),
                null,
            )
            printJobActive = true
        } catch (error: Exception) {
            message = "Could not open Android printing: ${error.message ?: "print service unavailable"}"
        }
    }

    private fun startManualDuplex(config: ManualDuplexConfig) {
        if (printJobActive || duplexWorkflow != null) return
        val snapshot = document.pages.toList()
        if (snapshot.isEmpty()) { message = "There are no pages to print."; return }
        activeDuplexPlan = try { planManualDuplex(snapshot, config) }
        catch (error: Exception) { message = "Could not prepare manual double-sided printing: ${error.message}"; return }
        activeDuplexSourcePdf = sourcePdf
        duplexWorkflow = DuplexWorkflowUi(DuplexUiStage.FrontPrinting, config, snapshot.size, activeDuplexPlan!!.physicalSheetCount)
        submitDuplexPass(DuplexPass.Front)
    }

    private fun continueManualDuplex() {
        val workflow = duplexWorkflow ?: return
        if (workflow.stage != DuplexUiStage.Reinsertion || printJobActive) return
        // Move the state before submitting so repeated taps cannot enqueue a duplicate pass.
        duplexWorkflow = workflow.copy(stage = DuplexUiStage.ReversePrinting)
        submitDuplexPass(DuplexPass.Reverse)
    }

    private fun submitDuplexPass(pass: DuplexPass) {
        if (printJobActive) return
        val plan = activeDuplexPlan ?: return
        val items = if (pass == DuplexPass.Front) plan.frontPass else plan.reversePass
        val pages = items.map { it.page }
        val rotations = items.map { it.rotationDegrees }
        val label = if (pass == DuplexPass.Front) "TonerPrint · Front sides" else "TonerPrint · Reverse sides"
        try {
            printJobActive = true
            val manager = getSystemService(PRINT_SERVICE) as PrintManager
            val job = manager.print(
                label,
                TonerPrintDocumentAdapter(
                    context = this,
                    pages = pages,
                    sourcePdf = activeDuplexSourcePdf,
                    onFinished = { printJobActive = false },
                    pageRotationsDegrees = rotations,
                    requireAllPages = true,
                    printLabel = label,
                ),
                null,
            )
            activeDuplexJob = job
            duplexMonitor?.cancel()
            duplexMonitor = lifecycleScope.launch {
                while (activeDuplexJob === job) {
                    val copies = runCatching { job.info.copies }.getOrDefault(1)
                    if (copies != 1) {
                        job.cancel()
                        finishDuplexPass(pass, DuplexJobOutcome.Failed, "Manual double-sided printing supports one copy. The print job was cancelled.")
                        return@launch
                    }
                    val outcome = when {
                        job.isCompleted -> DuplexJobOutcome.Completed
                        job.isFailed -> DuplexJobOutcome.Failed
                        job.isCancelled -> DuplexJobOutcome.Cancelled
                        else -> DuplexJobOutcome.Running
                    }
                    if (outcome != DuplexJobOutcome.Running) {
                        finishDuplexPass(pass, outcome)
                        return@launch
                    }
                    delay(350)
                }
            }
        } catch (error: Exception) {
            printJobActive = false
            activeDuplexJob = null
            finishDuplexPass(pass, DuplexJobOutcome.Failed, " ${error.message ?: "Android could not create the print job."}")
        }
    }

    private fun finishDuplexPass(pass: DuplexPass, outcome: DuplexJobOutcome, detail: String = "") {
        if (outcome == DuplexJobOutcome.Completed && pass == DuplexPass.Front) {
            printJobActive = false
            activeDuplexJob = null
            duplexWorkflow = duplexWorkflow?.copy(stage = DuplexUiStage.Reinsertion)
            return
        }
        printJobActive = false
        activeDuplexJob = null
        duplexMonitor?.cancel()
        duplexMonitor = null
        if (outcome == DuplexJobOutcome.Completed) {
            message = "Manual double-sided printing completed."
        } else {
            message = duplexPassFailureMessage(pass, outcome) + detail
        }
        duplexWorkflow = null
        activeDuplexPlan = null
        activeDuplexSourcePdf = null
    }

    private fun cancelManualDuplex() {
        if (duplexWorkflow == null) return
        val job = activeDuplexJob
        if (job != null && printJobActive) {
            job.cancel()
            return
        }
        duplexMonitor?.cancel()
        duplexMonitor = null
        activeDuplexPlan = null
        activeDuplexSourcePdf = null
        activeDuplexJob = null
        duplexWorkflow = null
        message = "Manual double-sided printing was cancelled."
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
                val pageGeometry = withContext(Dispatchers.IO) { PdfPageStore.allPageGeometryMm(imported!!) }
                require(pageGeometry.isNotEmpty()) { "This PDF has no pages." }
                sourcePdf?.takeIf { it != imported }?.delete()
                sourcePdf = imported
                val displayName = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Imported PDF"
                document.replaceWithPdf(displayName, pageGeometry)
                selectedPage = 0
                renderPage()
                message = null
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
            if (file == null || sourcePage == null) {
                rendered = null
                return@launch
            }
            rendered = try {
                val bitmap = withContext(Dispatchers.IO) { PdfPageStore.render(file, sourcePage) }
                if (index != selectedPage || file != sourcePdf || document.pages.getOrNull(index)?.sourcePage != sourcePage) return@launch
                bitmap
            } catch (e: Exception) { message = "Page preview failed: ${e.message}"; null }
        }
    }

    private fun importPdfPagesAsObjects(uri: Uri) {
        lifecycleScope.launch {
            var imported: File? = null
            try {
                imported = withContext(Dispatchers.IO) {
                    PdfPageStore.importPdf(uri, contentResolver, File(filesDir, "pdf-objects"))
                }
                val dimensions = withContext(Dispatchers.IO) { PdfPageStore.allPageDimensions(imported!!) }
                require(dimensions.isNotEmpty()) { "This PDF has no pages." }
                val displayName = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Imported PDF"
                val previousSource = sourcePdf
                document.replaceWithPdfObjects(imported!!.absolutePath, dimensions, displayName)
                sourcePdf = null
                previousSource?.delete()
                selectedPage = 0
                rendered = null
                message = null
            } catch (error: Exception) {
                imported?.takeIf { it != sourcePdf && document.pages.none { page -> page.objects.any { obj -> (obj as? ImageObject)?.assetPath == it.absolutePath } } }?.delete()
                message = "Could not import PDF pages as objects: ${error.message ?: "unsupported or damaged file"}"
            }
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
            message = if (imported.isEmpty()) "No supported images were imported." else null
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
    document: EditorDocument, selectedPage: Int, preview: Bitmap?, message: String?,
    onOpenPdfDocument: () -> Unit, onImportPdfObjects: () -> Unit,
    onPickGallery: () -> Unit, onPickFiles: () -> Unit,
    onSelectPage: (Int) -> Unit, onPrevious: () -> Unit, onNext: () -> Unit,
    onAddPage: () -> Unit, onDeletePage: () -> Unit, onClearMessage: () -> Unit,
    onPrintSingle: () -> Unit,
    onStartManualDuplex: (ManualDuplexConfig) -> Unit,
    onContinueManualDuplex: () -> Unit,
    onCancelManualDuplex: () -> Unit,
    duplexWorkflow: DuplexWorkflowUi?,
) {
    var showImageSource by remember { mutableStateOf(false) }
    var showPdfImportOptions by remember { mutableStateOf(false) }
    var showPrintChoices by remember { mutableStateOf(false) }
    var showDuplexSetup by remember { mutableStateOf(false) }
    var duplexBinding by remember { mutableStateOf(DuplexBinding.LongEdge) }
    var selectMode by remember { mutableStateOf(false) }
    var regionMode by remember { mutableStateOf(false) }
    var adjustmentTarget by remember { mutableStateOf<ProcessingTarget?>(null) }
    var adjustmentImageId by remember { mutableStateOf<String?>(null) }
    val selectedRegionIds = remember { mutableStateListOf<String>() }
    val draftRegion = remember { mutableStateOf<ProcessingRegion?>(null) }
    val snapGuideState = remember { mutableStateOf<Float?>(null) }
    val snapGuideAngle by snapGuideState
    var showCropDialog by remember { mutableStateOf<ImageObject?>(null) }
    var showTextDialog by remember { mutableStateOf<TextObject?>(null) }
    val selectedIds = remember { mutableStateListOf<String>() }
    LaunchedEffect(selectedPage) { selectedIds.clear() }
    val page = document.pages.getOrNull(selectedPage) ?: PageModel()
    val chosen = page.objects.filter { it.id in selectedIds }
    val oneImage = chosen.singleOrNull() as? ImageObject
    val selectedRegions = page.regions.filter { it.id in selectedRegionIds }
    val backgroundProcessingKey = remember(page.pageProcessing, page.regions, page.regionProcessing) {
        Triple(page.pageProcessing, page.regions, page.regionProcessing)
    }
    val processedBackground by produceState<Bitmap?>(null, preview, backgroundProcessingKey) {
        value = if (preview != null || page.pageProcessing != null || page.regionProcessing.isNotEmpty()) {
            ProcessingPreviewRenderer.renderBackground(preview, page)
        } else null
    }
    val adjustmentPreview by produceState<Bitmap?>(null, preview, page, adjustmentTarget) {
        value = if (adjustmentTarget == null || adjustmentTarget == ProcessingTarget.Image) null else ProcessingPreviewRenderer.render(preview, page)
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
            Row(Modifier.fillMaxWidth().height(58.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("TONERPRINT", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, letterSpacing = 1.5.sp)
                    Text(document.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                IconButton(onClick = { if (document.canUndo) { document.undo(); selectedIds.clear() } }, enabled = document.canUndo) { Icon(Icons.Default.Undo, "Undo") }
                IconButton(onClick = { if (document.canRedo) { document.redo(); selectedIds.clear() } }, enabled = document.canRedo) { Icon(Icons.Default.Redo, "Redo") }
                IconButton(onClick = { showPdfImportOptions = true }) { Icon(Icons.Default.FolderOpen, "PDF options") }
                IconButton(onClick = { showPrintChoices = true }, enabled = duplexWorkflow == null) { Icon(Icons.Default.Print, "Print") }
            }

            BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF24272E)),
                contentAlignment = Alignment.Center
            ) {
                val fittedPage = fitA4PageToWorkspace(maxWidth.value, maxHeight.value, page.widthMm, page.heightMm)
                val pageWidth = fittedPage.widthDp
                val pageHeight = fittedPage.heightDp
                val scaleDpPerMm = fittedPage.dpPerMm
                Box(
                    Modifier.width(pageWidth.dp).height(pageHeight.dp).background(Color.White),
                    contentAlignment = Alignment.TopStart
                ) {
                    PageBackground(processedBackground, Modifier.fillMaxSize())
                    page.objects.forEach { obj -> key(obj.id) {
                        EditableObjectItem(obj = obj, page = page, selected = obj.id in selectedIds, scaleDpPerMm = scaleDpPerMm)
                    } }
                    Canvas(Modifier.fillMaxSize()) {
                        if (adjustmentTarget == ProcessingTarget.FullPage) {
                            drawRect(Color(0x105A90FF), Offset.Zero, size)
                            drawRect(Color(0xFF5A90FF), Offset.Zero, size, style = Stroke(2.dp.toPx()))
                        }
                        fun rect(left: Float, top: Float, right: Float, bottom: Float) = androidx.compose.ui.geometry.Offset(left * scaleDpPerMm.dp.toPx(), top * scaleDpPerMm.dp.toPx()) to androidx.compose.ui.geometry.Size((right - left) * scaleDpPerMm.dp.toPx(), (bottom - top) * scaleDpPerMm.dp.toPx())
                        page.regions.forEach { region ->
                            val color = if (region.id in selectedRegionIds) Color(0xFF39D4CB) else Color(0xFFFFC857)
                            val (at, size) = rect(region.leftMm, region.topMm, region.rightMm, region.bottomMm)
                            drawRect(color, at, size, style = Stroke(if (region.id in selectedRegionIds) 2.dp.toPx() else 1.dp.toPx()))
                            if (region.id in selectedRegionIds) listOf(at, at + Offset(size.width, 0f), at + Offset(0f, size.height), at + Offset(size.width, size.height)).forEach { drawCircle(Color.White, 5.dp.toPx(), it) }
                        }
                        draftRegion.value?.let { draft ->
                            val at = Offset(draft.leftMm * scaleDpPerMm.dp.toPx(), draft.topMm * scaleDpPerMm.dp.toPx())
                            val size = androidx.compose.ui.geometry.Size((draft.rightMm - draft.leftMm) * scaleDpPerMm.dp.toPx(), (draft.bottomMm - draft.topMm) * scaleDpPerMm.dp.toPx())
                            drawRect(Color(0xFF39D4CB), at, size, style = Stroke(2.dp.toPx()))
                        }
                    }
                }
                Box(
                    Modifier.matchParentSize().editorPointerInput(
                        document = document, pageIndex = selectedPage, selectMode = selectMode,
                        regionMode = regionMode,
                        selectedRegionIds = selectedRegionIds, draftRegion = draftRegion,
                        selectedIds = selectedIds,
                        snapGuideState = snapGuideState, pageWidthDp = pageWidth, pageHeightDp = pageHeight,
                        pageWidthMm = page.widthMm, pageHeightMm = page.heightMm
                    )
                )
                if (snapGuideAngle != null) {
                    Canvas(Modifier.align(Alignment.Center).width(pageWidth.dp).height(pageHeight.dp)) {
                        val angle = normalizeDegrees(snapGuideAngle!!)
                        val vertical = angle == 0f || angle == 180f
                        if (vertical) drawLine(Color(0xFF18A7A1), Offset(size.width / 2f, 0f), Offset(size.width / 2f, size.height), 2.dp.toPx())
                        else drawLine(Color(0xFF18A7A1), Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), 2.dp.toPx())
                    }
                    Surface(Modifier.align(Alignment.TopCenter).padding(top = 8.dp), color = Color(0xDD172B2B), shape = RoundedCornerShape(12.dp)) {
                        Text("Aligned · ${normalizeDegrees(snapGuideAngle!!).toInt()}°", Modifier.padding(horizontal = 10.dp, vertical = 5.dp), color = Color.White, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            LazyRow(Modifier.fillMaxWidth().height(42.dp).padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(document.pages) { index, _ ->
                    Surface(color = if (selectedPage == index) MaterialTheme.colorScheme.primary.copy(alpha = .26f) else MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(6.dp), modifier = Modifier.widthIn(min = 38.dp).fillMaxHeight().clickable { onSelectPage(index); selectedIds.clear() }) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp)) {
                            Text("${index + 1}", style = MaterialTheme.typography.labelLarge,
                                color = if (selectedPage == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            }

            Box(Modifier.fillMaxWidth().height(54.dp), contentAlignment = Alignment.CenterStart) {
            if (selectedIds.isNotEmpty()) ObjectToolbar(
                image = oneImage, selectedCount = selectedIds.size,
                canEditText = chosen.singleOrNull() is TextObject,
                onAdjust = { oneImage?.let { adjustmentImageId = it.id; adjustmentTarget = ProcessingTarget.Image } },
                onCrop = { oneImage?.let { showCropDialog = it } },
                onRotate = { EditorCommands.rotate(document, selectedPage, selectedIds) },
                onDuplicate = { val copies = EditorCommands.duplicate(document, selectedPage, selectedIds, page.widthMm, page.heightMm); if (copies.isNotEmpty()) { selectedIds.clear(); selectedIds.addAll(copies) } },
                onDelete = { EditorCommands.delete(document, selectedPage, selectedIds); selectedIds.clear() },
                onFront = { EditorCommands.reorder(document, selectedPage, selectedIds, front = true) },
                onBack = { EditorCommands.reorder(document, selectedPage, selectedIds, front = false) },
                onAlign = { EditorCommands.alignLeft(document, selectedPage, selectedIds) },
                onEditText = { (chosen.singleOrNull() as? TextObject)?.let { showTextDialog = it } },
                onGroupEnlarge = { EditorCommands.scaleGroup(document, selectedPage, selectedIds, 1.1f, page.widthMm, page.heightMm) },
                onGroupShrink = { EditorCommands.scaleGroup(document, selectedPage, selectedIds, .9f, page.widthMm, page.heightMm) }
            )
            else if (selectedRegions.isNotEmpty()) LazyRow(Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                item { SmallTool("Adjust ${selectedRegions.size} regions", Icons.Default.Tune, { adjustmentTarget = ProcessingTarget.Regions; adjustmentImageId = null }) }
                item { SmallTool("Delete regions", Icons.Default.DeleteOutline, { EditorCommands.deleteRegions(document, selectedPage, selectedRegionIds.toList()); selectedRegionIds.clear() }) }
                item { SmallTool("Clear all", Icons.Default.ClearAll, { val before = document.snapshot(); document.updatePage(selectedPage) { it.copy(regions = emptyList(), regionProcessing = emptyMap()) }; document.record(before); selectedRegionIds.clear() }) }
            }
            }

            LazyRow(Modifier.fillMaxWidth().height(56.dp).padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                item { ActionButton("Image", Icons.Default.AddPhotoAlternate, { showImageSource = true }) }
                item { ActionButton("Add text", Icons.Default.TextFields, {
                    val obj = TextObject(text = "Tap to edit", xMm = 30f, yMm = 35f)
                    document.addObject(selectedPage, obj)
                    selectedIds.clear(); selectedIds.add(obj.id)
                    showTextDialog = obj
                }) }
                item { ActionButton("Crop", Icons.Default.Crop, { oneImage?.let { showCropDialog = it } }, enabled = oneImage != null) }
                item { ActionButton(if (regionMode) "Region on" else "Regions", Icons.Default.CropFree, { regionMode = !regionMode; selectMode = false; if (!regionMode) selectedRegionIds.clear() }) }
                item { ActionButton("Toner", Icons.Default.InvertColors, { adjustmentTarget = ProcessingTarget.FullPage; adjustmentImageId = null; regionMode = false }) }
                item { ActionButton("Add page", Icons.Default.NoteAdd, onAddPage) }
                item { ActionButton("Delete page", Icons.Default.DeleteOutline, onDeletePage, enabled = document.pages.size > 1) }
            }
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

    if (showPdfImportOptions) AlertDialog(
        onDismissRequest = { showPdfImportOptions = false },
        title = { Text("Choose PDF action") },
        text = { Text("Open every PDF page as a fixed document background, or import every page as an editable object on its own A4 page.") },
        confirmButton = { TextButton(onClick = { showPdfImportOptions = false; onOpenPdfDocument() }) { Text("Open PDF as document") } },
        dismissButton = { TextButton(onClick = { showPdfImportOptions = false; onImportPdfObjects() }) { Text("Import all pages as objects") } }
    )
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
            document.updateObject(selectedPage, image.id) { EditorCommands.cropImage(it as ImageObject, crop, page.widthMm, page.heightMm) }
            document.record(before)
            showCropDialog = null
        })
    }
    adjustmentTarget?.let { target ->
        val image = if (target == ProcessingTarget.Image) page.objects.firstOrNull { it.id == adjustmentImageId } as? ImageObject else null
        val targetLabel = when (target) {
            ProcessingTarget.Image -> "Selected image"
            ProcessingTarget.Regions -> "${selectedRegionIds.size} selected regions"
            ProcessingTarget.FullPage -> "Full page"
        }
        val initialParameters = when (target) {
            ProcessingTarget.Image -> image?.processing ?: ProcessingParameters()
            ProcessingTarget.Regions -> selectedRegionIds.firstNotNullOfOrNull { page.regionProcessing[it] } ?: ProcessingParameters()
            ProcessingTarget.FullPage -> page.pageProcessing ?: ProcessingParameters()
        }
        ProcessingPanelDialog(
            targetLabel = targetLabel, preview = if (target == ProcessingTarget.Image) null else adjustmentPreview,
            imageAssetPath = image?.assetPath, imagePdfPageIndex = image?.sourcePdfPageIndex,
            initial = initialParameters, initialOpacity = image?.opacityPercent ?: 100,
            regions = if (target == ProcessingTarget.Regions) selectedRegions.map { it.normalized(page.widthMm, page.heightMm) } else emptyList(),
            allowApplyAllPages = applyToAllPagesAllowed(target),
            onDismiss = { adjustmentTarget = null },
            onApply = { params, opacity, applyAll, reset ->
                val before = document.snapshot()
                when (target) {
                    ProcessingTarget.Image -> if (image != null) {
                        document.updateObject(selectedPage, image.id) { (it as ImageObject).copy(
                            processing = if (reset) ProcessingParameters() else params,
                            opacityPercent = opacity,
                        ) }
                    }
                    ProcessingTarget.Regions -> document.updatePage(selectedPage) { model ->
                        val next = if (reset) model.regionProcessing - selectedRegionIds.toSet() else model.regionProcessing + selectedRegionIds.associateWith { params }
                        model.copy(regionProcessing = next)
                    }
                    ProcessingTarget.FullPage -> {
                        val targets = if (applyAll) document.pages.indices.toList() else listOf(selectedPage)
                        targets.forEach { index ->
                            document.updatePage(index) { model -> model.copy(
                                pageProcessing = if (reset) null else params,
                            ) }
                        }
                    }
                }
                if (before != document.snapshot()) document.record(before)
                adjustmentTarget = null
            }
        )
    }
    showTextDialog?.let { text ->
        TextEditorDialog(text, onCancel = { showTextDialog = null }, onApply = { updated ->
            val before = document.snapshot()
            document.updateObject(selectedPage, text.id) { updated }
            document.record(before)
            showTextDialog = null
        })
    }

    if (showPrintChoices) AlertDialog(
        onDismissRequest = { showPrintChoices = false },
        title = { Text("Print") },
        text = { Text("Choose how TonerPrint should send this document to Android's print service.") },
        confirmButton = { TextButton(onClick = { showPrintChoices = false; onPrintSingle() }) { Text("Single-sided") } },
        dismissButton = { TextButton(onClick = { showPrintChoices = false; showDuplexSetup = true }) { Text("Double-sided (manual)") } },
    )

    if (showDuplexSetup) AlertDialog(
        onDismissRequest = { showDuplexSetup = false },
        title = { Text("Manual double-sided setup") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Choose the page binding style.", style = MaterialTheme.typography.bodySmall)
                DuplexSettingChoice("Long-edge flip · book style", duplexBinding == DuplexBinding.LongEdge) { duplexBinding = DuplexBinding.LongEdge }
                DuplexSettingChoice("Short-edge flip · calendar style", duplexBinding == DuplexBinding.ShortEdge) { duplexBinding = DuplexBinding.ShortEdge }
                Text("Manual duplex is limited to one copy and the complete document. Set Copies to 1 in Android's print screen. TonerPrint will stop if Android reports multiple copies or a partial page range.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                showDuplexSetup = false
                onStartManualDuplex(ManualDuplexConfig(binding = duplexBinding))
            }) { Text("Print front sides") }
        },
        dismissButton = { TextButton(onClick = { showDuplexSetup = false }) { Text("Cancel") } },
    )

    duplexWorkflow?.let { workflow ->
        val isReinsert = workflow.stage == DuplexUiStage.Reinsertion
        AlertDialog(
            onDismissRequest = {},
            title = {
                Text(when (workflow.stage) {
                    DuplexUiStage.FrontPrinting -> "Printing front sides"
                    DuplexUiStage.Reinsertion -> "Reinsert the printed paper"
                    DuplexUiStage.ReversePrinting -> "Printing reverse sides"
                })
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (isReinsert) {
                        Text("The first print job is complete.", style = MaterialTheme.typography.titleSmall)
                        Text("Collect the printed paper from the printer and put it back into the printer in the EXACT same way. Do not flip, rotate, or change the orientation of the paper. Tap Continue when it is back in the tray.", style = MaterialTheme.typography.bodyMedium)
                    } else {
                        Text("Wait for the Android print job to finish. TonerPrint will enable the paper reinsertion step only after this pass completes.")
                        Text("Use one copy and print the complete page range in Android's print screen.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                if (isReinsert) TextButton(onClick = onContinueManualDuplex) { Text("Continue to reverse sides") }
            },
            dismissButton = { TextButton(onClick = onCancelManualDuplex) { Text("Cancel duplex") } },
        )
    }
}

@Composable
private fun PageBackground(bitmap: Bitmap?, modifier: Modifier = Modifier) {
    Canvas(modifier.background(Color.White)) {
        bitmap?.let {
            val ratio = min(size.width / it.width, size.height / it.height)
            val w = it.width * ratio; val h = it.height * ratio
            drawImage(it.asImageBitmap(), dstOffset = IntOffset(((size.width - w) / 2).toInt(), ((size.height - h) / 2).toInt()), dstSize = IntSize(w.toInt(), h.toInt()))
        }
    }

}

@Composable
private fun DuplexSettingChoice(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onSelect).padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun EditableObjectItem(obj: EditableObject, page: PageModel, selected: Boolean, scaleDpPerMm: Float) {
    val width = (obj.widthMm * scaleDpPerMm).coerceAtLeast(8f)
    val height = (obj.heightMm * scaleDpPerMm).coerceAtLeast(8f)
    Box(
        Modifier.offset(obj.xMm.times(scaleDpPerMm).dp, obj.yMm.times(scaleDpPerMm).dp)
            .size(width.dp, height.dp)
            .graphicsLayer { rotationZ = obj.rotationDegrees }
            .then(if (selected) Modifier.border(1.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        when (obj) {
            is ImageObject -> {
                val regionTransformKey = if (page.regionProcessing.isEmpty()) null else listOf(obj.xMm, obj.yMm, obj.widthMm, obj.heightMm, obj.rotationDegrees, obj.crop)
                val bitmap by produceState<Bitmap?>(initialValue = null, key1 = listOf(obj.assetPath, obj.sourcePdfPageIndex, obj.processing, page.pageProcessing, page.regionProcessing, page.regions, regionTransformKey)) {
                    val original = withContext(Dispatchers.IO) { EditableImageAssetStore.decode(obj, maxDimension = 1800) }
                    var output = original?.let { ImageProcessingEngine.processBitmap(it, obj.processing, maxDimension = 1800) }
                    if (output != null) {
                        page.pageProcessing?.let { output = ImageProcessingEngine.processBitmap(output!!, it, maxDimension = 1800) }
                        page.regionProcessing.entries.groupBy({ it.value }, { it.key }).forEach { (parameters, ids) ->
                            val targets = page.regions.filter { it.id in ids }.map { it.normalized(page.widthMm, page.heightMm) }
                            if (targets.isNotEmpty()) output = ImageProcessingEngine.processObjectRegions(output!!, obj, parameters, targets, page.widthMm, page.heightMm)
                        }
                    }
                    value = output
                }
                if (bitmap != null) {
                    val crop = obj.crop.pixelBounds(obj.sourceWidth, obj.sourceHeight)
                    val left = (crop.left.toFloat() * bitmap!!.width / obj.sourceWidth).roundToInt()
                    val top = (crop.top.toFloat() * bitmap!!.height / obj.sourceHeight).roundToInt()
                    val right = (crop.right.toFloat() * bitmap!!.width / obj.sourceWidth).roundToInt()
                    val bottom = (crop.bottom.toFloat() * bitmap!!.height / obj.sourceHeight).roundToInt()
                    Canvas(Modifier.fillMaxSize()) {
                        drawImage(bitmap!!.asImageBitmap(), srcOffset = IntOffset(left, top), srcSize = IntSize((right - left).coerceAtLeast(1), (bottom - top).coerceAtLeast(1)), dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), alpha = obj.opacityPercent.coerceIn(0, 100) / 100f, filterQuality = FilterQuality.Medium)
                    }
                } else Box(Modifier.fillMaxSize().background(Color.LightGray))
            }
            is TextObject -> Text(
                obj.text, Modifier.fillMaxSize().padding(2.dp),
                style = TextStyle(color = Color(processTextColor(obj, page)), fontSize = obj.fontSizeSp.sp, textAlign = when (obj.alignment) { TextAlignment.Start -> TextAlign.Start; TextAlignment.Center -> TextAlign.Center; TextAlignment.End -> TextAlign.End })
            )
        }
        if (selected) Box(Modifier.align(Alignment.BottomEnd).offset(7.dp, 7.dp).size(16.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
    }
}

private fun processTextColor(text: TextObject, page: PageModel): Int {
    var color = ImageProcessingEngine.grayscaleArgb(text.colorArgb.toInt())
    page.pageProcessing?.let { color = ImageProcessingEngine.transformPixel(color, it) }
    val centerX = text.xMm + text.widthMm / 2f
    val centerY = text.yMm + text.heightMm / 2f
    page.regionProcessing.entries.groupBy({ it.value }, { it.key }).forEach { (parameters, ids) ->
        if (page.regions.filter { it.id in ids }.any { region ->
                val bounds = region.normalized(page.widthMm, page.heightMm)
                centerX >= bounds.left * page.widthMm && centerX < bounds.right * page.widthMm &&
                    centerY >= bounds.top * page.heightMm && centerY < bounds.bottom * page.heightMm
            }) color = ImageProcessingEngine.transformPixel(color, parameters)
    }
    return color
}

private fun Modifier.editorPointerInput(
    document: EditorDocument,
    pageIndex: Int,
    selectMode: Boolean,
    regionMode: Boolean,
    selectedRegionIds: SnapshotStateList<String>,
    draftRegion: MutableState<ProcessingRegion?>,
    selectedIds: SnapshotStateList<String>,
    snapGuideState: MutableState<Float?>,
    pageWidthDp: Float,
    pageHeightDp: Float,
    pageWidthMm: Float,
    pageHeightMm: Float,
): Modifier = pointerInput(document, pageIndex, selectMode, regionMode, pageWidthDp, pageHeightDp, pageWidthMm, pageHeightMm) {
    val densityScale = density
    val pageScale = pageWidthDp / pageWidthMm
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.isConsumed) return@awaitEachGesture

        val gestureZoom = 1f
        val viewport = PageViewportTransform(size.width.toFloat(), size.height.toFloat(), pageWidthDp, pageHeightDp, densityScale, zoom = 1f, panPx = Offset.Zero, pageWidthMm, pageHeightMm)
        val firstPagePoint = viewport.screenToDocument(down.position)
        if (firstPagePoint.x !in 0f..pageWidthMm || firstPagePoint.y !in 0f..pageHeightMm) return@awaitEachGesture

        val startPage = document.pages.getOrNull(pageIndex) ?: return@awaitEachGesture
        if (regionMode) {
            val before = document.snapshot()
            val radiusMm = 18f / (densityScale * pageScale * gestureZoom)
            val hit = hitTestRegion(startPage.regions, selectedRegionIds.toSet(), firstPagePoint, radiusMm)
            var lastPagePoint = firstPagePoint
            var changed = false
            while (true) {
                val event = awaitPointerEvent()
                val current = event.changes.firstOrNull { it.id == down.id }
                if (current != null) lastPagePoint = viewport.screenToDocument(current.position)
                if (hit != null && current != null && current.pressed) {
                    val updated = resizeRegion(hit.region, hit.handle, lastPagePoint - firstPagePoint, pageWidthMm, pageHeightMm)
                    document.updatePage(pageIndex) { model -> model.copy(regions = model.regions.map { if (it.id == hit.region.id) updated else it }) }
                    changed = changed || (lastPagePoint - firstPagePoint).getDistance() > .02f
                } else if (hit == null && current != null && current.pressed) {
                    draftRegion.value = regionFromPoints(firstPagePoint, lastPagePoint, pageWidthMm, pageHeightMm)
                    changed = changed || (lastPagePoint - firstPagePoint).getDistance() > .5f
                }
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            draftRegion.value = null
            if (hit == null && changed) {
                val region = regionFromPoints(firstPagePoint, lastPagePoint, pageWidthMm, pageHeightMm)
                document.updatePage(pageIndex) { it.copy(regions = it.regions + region) }
                document.record(before)
                selectedRegionIds.clear(); selectedRegionIds.add(region.id)
            } else if (hit != null && changed) {
                document.record(before)
                if (hit.region.id !in selectedRegionIds) selectedRegionIds.add(hit.region.id)
            } else if (hit != null && regionMode) {
                if (hit.region.id in selectedRegionIds) selectedRegionIds.remove(hit.region.id) else selectedRegionIds.add(hit.region.id)
            }
            return@awaitEachGesture
        }
        val selectedAtStart = selectedIds.toSet()
        val handleRadiusMm = 22f / (densityScale * pageScale * gestureZoom)
        val resizeHandleHit = hitTestResizeHandle(startPage.objects, selectedAtStart, firstPagePoint, handleRadiusMm)
        val touched = resizeHandleHit ?: hitTestObject(startPage.objects, firstPagePoint)
        val groupIds = when {
            touched == null -> emptySet()
            touched.id in selectedAtStart && selectedAtStart.size > 1 -> selectedAtStart
            else -> setOf(touched.id)
        }
        val localTouch = touched?.let { objectLocalPositionMm(it, firstPagePoint) }
        val resizing = resizeHandleHit != null
        val before = document.snapshot()
        val resizeStart = if (resizing) touched else null
        var resizeDeltaMm = 0f
        var previousPoints: Map<Long, Offset> = mapOf(down.id.value to down.position)
        val rawRotations = startPage.objects.filter { it.id in groupIds }.associate { it.id to it.rotationDegrees }.toMutableMap()
        val rotationSnappers = groupIds.associateWith { RotationSnapper() }
        var changed = false
        var snappedAngle: Float? = null

        while (true) {
            val event = awaitPointerEvent()
            val current = event.changes.filter { it.pressed }.sortedBy { it.id.value }
            if (current.isEmpty()) break
            val points = current.associate { it.id.value to it.position }
            val commonIds = points.keys.intersect(previousPoints.keys).sorted()
            if (commonIds.isNotEmpty()) {
                val deltas = commonIds.map { points.getValue(it) - previousPoints.getValue(it) }
                val panPx = Offset(
                    deltas.sumOf { it.x.toDouble() }.toFloat() / deltas.size,
                    deltas.sumOf { it.y.toDouble() }.toFloat() / deltas.size,
                )
                val objectPanMm = panPx / (densityScale * pageScale * gestureZoom)
                var zoomFactor = 1f
                var rotationChange = 0f
                if (commonIds.size >= 2) {
                    val a = points.getValue(commonIds[0]); val b = points.getValue(commonIds[1])
                    val priorA = previousPoints.getValue(commonIds[0]); val priorB = previousPoints.getValue(commonIds[1])
                    val beforeVector = priorB - priorA
                    val afterVector = b - a
                    val beforeDistance = hypot(beforeVector.x.toDouble(), beforeVector.y.toDouble()).toFloat().coerceAtLeast(1f)
                    val afterDistance = hypot(afterVector.x.toDouble(), afterVector.y.toDouble()).toFloat()
                    zoomFactor = (afterDistance / beforeDistance).coerceIn(.75f, 1.35f)
                    rotationChange = rotationDeltaDegrees(beforeVector, afterVector)
                }

                if (touched == null) {
                    // The fitted A4 workspace is fixed; gestures on blank paper never pan or zoom it.
                } else if (resizing && resizeStart != null) {
                    val radians = Math.toRadians(resizeStart.rotationDegrees.toDouble())
                    resizeDeltaMm += objectPanMm.x * cos(radians).toFloat() + objectPanMm.y * sin(radians).toFloat()
                    val aspect = (resizeStart.widthMm / resizeStart.heightMm).coerceAtLeast(.01f)
                    var width = (resizeStart.widthMm + resizeDeltaMm).coerceIn(12f, pageWidthMm)
                    var height = width / aspect
                    if (height > pageHeightMm) { height = pageHeightMm; width = height * aspect }
                    document.updateObject(pageIndex, resizeStart.id) {
                        it.withBounds(
                            x = clampRotatedObjectOrigin(resizeStart.xMm, pageWidthMm, width, height, resizeStart.rotationDegrees, horizontal = true),
                            y = clampRotatedObjectOrigin(resizeStart.yMm, pageHeightMm, width, height, resizeStart.rotationDegrees, horizontal = false),
                            width = width, height = height,
                        )
                    }
                    changed = changed || abs(resizeDeltaMm) > .01f
                } else {
                    val currentObjects = document.pages.getOrNull(pageIndex)?.objects.orEmpty()
                    val group = currentObjects.filter { it.id in groupIds }
                    if (group.isNotEmpty()) {
                        val centerX = group.map { it.xMm + it.widthMm / 2f }.average().toFloat()
                        val centerY = group.map { it.yMm + it.heightMm / 2f }.average().toFloat()
                        val rotationRadians = Math.toRadians(rotationChange.toDouble())
                        group.forEach { member ->
                            val offsetX = (member.xMm + member.widthMm / 2f - centerX) * zoomFactor
                            val offsetY = (member.yMm + member.heightMm / 2f - centerY) * zoomFactor
                            val rotatedX = offsetX * cos(rotationRadians).toFloat() - offsetY * sin(rotationRadians).toFloat()
                            val rotatedY = offsetX * sin(rotationRadians).toFloat() + offsetY * cos(rotationRadians).toFloat()
                            val widthScale = minOf(zoomFactor, pageWidthMm / member.widthMm, pageHeightMm / member.heightMm)
                            val width = (member.widthMm * widthScale).coerceAtLeast(8f)
                            val height = (member.heightMm * widthScale).coerceAtLeast(8f)
                            val raw = (rawRotations[member.id] ?: member.rotationDegrees) + rotationChange
                            rawRotations[member.id] = raw
                            val snapper = rotationSnappers[member.id]!!
                            val rotation = if (abs(rotationChange) > .001f || snapper.snappedAngle != null) snapper.resolve(raw) else member.rotationDegrees
                            if (snapper.snappedAngle != null && snappedAngle == null) snappedAngle = snapper.snappedAngle
                            document.updateObject(pageIndex, member.id) {
                                it.withBounds(
                                     x = clampRotatedObjectOrigin(centerX + objectPanMm.x + rotatedX - width / 2f, pageWidthMm, width, height, rotation, horizontal = true),
                                     y = clampRotatedObjectOrigin(centerY + objectPanMm.y + rotatedY - height / 2f, pageHeightMm, width, height, rotation, horizontal = false),
                                    width = width, height = height, rotation = rotation,
                                )
                            }
                        }
                        changed = changed || objectPanMm.getDistance() > .001f || abs(zoomFactor - 1f) > .001f || abs(rotationChange) > .001f
                    }
                    snapGuideState.value = snappedAngle
                }
            }
            previousPoints = points
            event.changes.forEach { it.consume() }
        }

        if (changed) {
            document.record(before)
            if (touched != null && !selectMode) { selectedIds.clear(); selectedIds.add(touched.id) }
        } else if (touched != null) {
            if (selectMode) {
                if (touched.id in selectedIds) selectedIds.remove(touched.id) else selectedIds.add(touched.id)
            } else {
                selectedIds.clear(); selectedIds.add(touched.id)
            }
        } else if (!selectMode) {
            selectedIds.clear()
        }
        snapGuideState.value = null
    }
}

@Composable
private fun ObjectToolbar(
    image: ImageObject?, selectedCount: Int, canEditText: Boolean, onAdjust: () -> Unit, onCrop: () -> Unit, onRotate: () -> Unit,
    onDuplicate: () -> Unit, onDelete: () -> Unit, onFront: () -> Unit, onBack: () -> Unit,
    onAlign: () -> Unit, onEditText: () -> Unit, onGroupEnlarge: () -> Unit, onGroupShrink: () -> Unit
) {
    LazyRow(Modifier.fillMaxWidth().height(52.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        item { SmallTool("Duplicate", Icons.Default.ContentCopy, onDuplicate) }
        item { SmallTool("Rotate", Icons.Default.RotateRight, onRotate) }
        if (image != null) {
            item { SmallTool("Adjust", Icons.Default.Tune, onAdjust) }
            item { SmallTool("Crop", Icons.Default.Crop, onCrop) }
        }
        if (selectedCount == 1 && canEditText) item { SmallTool("Edit text", Icons.Default.Edit, onEditText) }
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
    var crop by remember(image.id) { mutableStateOf(image.crop.constrained()) }
    var freeAspect by remember(image.id) { mutableStateOf(false) }
    var lockedAspect by remember(image.id) {
        mutableFloatStateOf(cropWidthAspect(crop, image.sourceWidth, image.sourceHeight))
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Crop image") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Drag inside the frame to move it. Drag a handle to resize. The source image remains untouched.", style = MaterialTheme.typography.bodySmall)
                CropPreview(
                    image = image, crop = crop, freeAspect = freeAspect, lockedAspect = lockedAspect,
                    onCropChange = { crop = it },
                    modifier = Modifier.fillMaxWidth().height(230.dp).padding(top = 10.dp, bottom = 6.dp)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Enable Free Aspect Ratio", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = freeAspect, onCheckedChange = { enabled ->
                        if (!enabled) lockedAspect = cropWidthAspect(crop, image.sourceWidth, image.sourceHeight)
                        freeAspect = enabled
                    })
                }
                Text(if (freeAspect) "Crop width and height adjust independently." else "Crop keeps a ${"%.2f".format(lockedAspect)}:1 source ratio.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = {
                    crop = CropRect()
                    if (!freeAspect) lockedAspect = image.sourceWidth.toFloat() / image.sourceHeight.coerceAtLeast(1)
                }) { Text("Reset crop") }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(crop.constrained()) }) { Text("Apply crop") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } }
    )
}

private fun cropWidthAspect(crop: CropRect, sourceWidth: Int, sourceHeight: Int): Float =
    crop.pixelBounds(sourceWidth, sourceHeight).aspectRatio

@Composable
private fun CropPreview(
    image: ImageObject,
    crop: CropRect,
    freeAspect: Boolean,
    lockedAspect: Float,
    onCropChange: (CropRect) -> Unit,
    modifier: Modifier = Modifier,
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = listOf(image.assetPath, image.sourcePdfPageIndex)) {
        val source = withContext(Dispatchers.IO) { EditableImageAssetStore.decode(image, 900) }
        value = source?.let { ImageProcessingEngine.processBitmap(it, maxDimension = 900) }
    }
    val latestCrop by rememberUpdatedState(crop)
    val dragStartState = remember(image.id) { mutableStateOf<CropRect?>(null) }
    val dragTotalState = remember(image.id) { mutableStateOf(Offset.Zero) }
    val dragHandleState = remember(image.id) { mutableStateOf(CropResizeHandle.Move) }
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val sourceAspect = image.sourceWidth.toFloat() / image.sourceHeight.coerceAtLeast(1)
        val previewWidth = min(maxWidth.value, maxHeight.value * sourceAspect)
        val previewHeight = previewWidth / sourceAspect
        Box(
            Modifier.width(previewWidth.dp).height(previewHeight.dp)
                .clip(RoundedCornerShape(6.dp)).background(Color.White)
                .pointerInput(image.id, freeAspect, lockedAspect, previewWidth, previewHeight) {
                    detectDragGestures(
                        onDragStart = { startPx ->
                            val currentCrop = latestCrop.constrained()
                            val rect = currentCrop.pixelBounds(image.sourceWidth, image.sourceHeight)
                            val left = rect.left.toFloat() / image.sourceWidth * size.width
                            val top = rect.top.toFloat() / image.sourceHeight * size.height
                            val right = rect.right.toFloat() / image.sourceWidth * size.width
                            val bottom = rect.bottom.toFloat() / image.sourceHeight * size.height
                            val corners = listOf(
                                Offset(left, top) to CropResizeHandle.TopLeft,
                                Offset(right, top) to CropResizeHandle.TopRight,
                                Offset(left, bottom) to CropResizeHandle.BottomLeft,
                                Offset(right, bottom) to CropResizeHandle.BottomRight,
                            )
                            val edges = listOf(
                                Offset(left, (top + bottom) / 2) to CropResizeHandle.Left,
                                Offset(right, (top + bottom) / 2) to CropResizeHandle.Right,
                                Offset((left + right) / 2, top) to CropResizeHandle.Top,
                                Offset((left + right) / 2, bottom) to CropResizeHandle.Bottom,
                            )
                            val nearest = (corners + edges).minBy { (point, _) -> (point - startPx).getDistance() }
                            val inside = startPx.x in left..right && startPx.y in top..bottom
                            dragStartState.value = currentCrop
                            dragTotalState.value = Offset.Zero
                            dragHandleState.value = if (inside && (nearest.first - startPx).getDistance() > 30.dp.toPx()) CropResizeHandle.Move else nearest.second
                        },
                    ) { change, delta ->
                        change.consume()
                        dragTotalState.value += delta
                        val start = dragStartState.value ?: latestCrop
                        val adjusted = resizeCrop(
                            start, dragHandleState.value,
                            dragTotalState.value.x / size.width, dragTotalState.value.y / size.height,
                            image.sourceWidth, image.sourceHeight,
                            freeAspect, lockedAspect,
                        )
                        onCropChange(adjusted)
                    }
                }
        ) {
            Canvas(Modifier.fillMaxSize()) {
                bitmap?.let { drawImage(it.asImageBitmap(), dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium) }
                val bounds = crop.pixelBounds(image.sourceWidth, image.sourceHeight)
                val l = bounds.left.toFloat() / image.sourceWidth * size.width
                val t = bounds.top.toFloat() / image.sourceHeight * size.height
                val r = bounds.right.toFloat() / image.sourceWidth * size.width
                val b = bounds.bottom.toFloat() / image.sourceHeight * size.height
                val shade = Color(0x99000000)
                drawRect(shade, Offset.Zero, androidx.compose.ui.geometry.Size(size.width, t))
                drawRect(shade, Offset(0f, t), androidx.compose.ui.geometry.Size(l, b - t))
                drawRect(shade, Offset(r, t), androidx.compose.ui.geometry.Size(size.width - r, b - t))
                drawRect(shade, Offset(0f, b), androidx.compose.ui.geometry.Size(size.width, size.height - b))
                drawRect(Color(0xFFB6C7FF), Offset(l, t), androidx.compose.ui.geometry.Size(r - l, b - t), style = Stroke(2.dp.toPx()))
                val handleRadius = 6.dp.toPx()
                val handles = listOf(
                    Offset(l, t), Offset(r, t), Offset(l, b), Offset(r, b),
                    Offset(l, (t + b) / 2), Offset(r, (t + b) / 2),
                    Offset((l + r) / 2, t), Offset((l + r) / 2, b),
                )
                handles.forEach { drawCircle(Color.White, handleRadius, it); drawCircle(Color(0xFF394B78), handleRadius, it, style = Stroke(1.dp.toPx())) }
            }
        }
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

