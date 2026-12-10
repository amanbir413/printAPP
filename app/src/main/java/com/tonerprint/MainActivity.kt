package com.tonerprint

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.print.PrintJob
import android.print.PrintManager
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.material.icons.automirrored.filled.AlignHorizontalLeft
import androidx.compose.material.icons.automirrored.filled.BrandingWatermark
import androidx.compose.material.icons.automirrored.filled.FormatAlignLeft
import androidx.compose.material.icons.automirrored.filled.FormatAlignRight
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Constraints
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
import java.io.FileOutputStream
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
    private var activeDuplexPageNumberConfig: PageNumberConfig = PageNumberConfig()
    private var activeDuplexJob: PrintJob? = null
    private var duplexMonitor: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            TonerPrintTheme {
                val importFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) importPickedFile(uri)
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
                    onImportFile = {
                        importFileLauncher.launch(
                            arrayOf(
                                "application/pdf",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                                "application/msword",
                                "application/vnd.ms-powerpoint",
                                "image/*",
                            ),
                        )
                    },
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
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        incoming ?: return
        when (incoming.action) {
            Intent.ACTION_SEND -> {
                val streamUri = readStreamUri(incoming) ?: incoming.data ?: return
                importPickedFile(streamUri, incoming.type)
            }
            Intent.ACTION_VIEW -> {
                val targetUri = incoming.data ?: readStreamUri(incoming) ?: return
                importPickedFile(targetUri, incoming.type)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = readStreamUris(incoming)
                if (uris.isEmpty()) return
                if (uris.size == 1) {
                    importPickedFile(uris.first(), incoming.type)
                } else {
                    val firstMime = incoming.type ?: contentResolver.getType(uris.first())
                    if (firstMime?.startsWith("image/") == true) {
                        importImages(uris)
                    } else {
                        lifecycleScope.launch {
                            val firstDoc = withContext(Dispatchers.IO) {
                                uris.firstOrNull { uri ->
                                    val name = resolveRawFileName(uri)
                                    val mime = contentResolver.getType(uri) ?: incoming.type
                                    val q = detectQuickKind(name, mime)
                                    q == ImportedDocumentKind.Pdf || q == ImportedDocumentKind.Docx || q == ImportedDocumentKind.Pptx
                                }
                            }
                            if (firstDoc != null) {
                                importPickedFile(firstDoc, incoming.type)
                            } else {
                                importImages(uris)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun readStreamUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }

    private fun readStreamUris(intent: Intent): List<Uri> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        }

    private fun detectQuickKind(displayName: String?, mimeType: String?): ImportedDocumentKind {
        val ext = displayName.orEmpty().substringAfterLast('.', "").lowercase()
        val mime = mimeType?.lowercase().orEmpty()
        return when {
            mime == "application/pdf" || ext == "pdf" -> ImportedDocumentKind.Pdf
            mime.contains("wordprocessingml") || mime == "application/msword" || ext == "docx" -> ImportedDocumentKind.Docx
            mime.contains("presentationml") || mime == "application/vnd.ms-powerpoint" || ext == "pptx" -> ImportedDocumentKind.Pptx
            mime.startsWith("image/") || ext in setOf("png", "jpg", "jpeg", "webp", "bmp", "heic", "heif", "gif") -> ImportedDocumentKind.Image
            else -> ImportedDocumentKind.Unknown
        }
    }

    private fun importPickedFile(uri: Uri, hintMimeType: String? = null) {
        lifecycleScope.launch {
            var tempFile: File? = null
            try {
                val rawName = withContext(Dispatchers.IO) { resolveRawFileName(uri) }
                val mime = contentResolver.getType(uri) ?: hintMimeType
                val quick = detectQuickKind(rawName, mime)
                if (quick == ImportedDocumentKind.Pdf) {
                    importPdfPagesAsObjects(uri)
                    return@launch
                }
                if (quick == ImportedDocumentKind.Image) {
                    importImages(listOf(uri))
                    return@launch
                }

                // Copy stream to inspect header/ZIP structure or convert Office document into crisp vector PDF.
                val detected = withContext(Dispatchers.IO) {
                    val dir = File(cacheDir, "office-import").apply { mkdirs() }
                    tempFile = File(dir, "import-${System.nanoTime()}.bin")
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(tempFile!!).use { output -> input.copyTo(output) }
                    } ?: throw IllegalArgumentException("Could not open the selected file.")
                    val kind = OfficeDocumentImporter.detectKind(tempFile!!, rawName, mime)
                    if (kind == ImportedDocumentKind.Docx || kind == ImportedDocumentKind.Pptx) {
                        val mediaDir = File(cacheDir, "office-media-${System.nanoTime()}").apply { mkdirs() }
                        try {
                            val parsed = if (kind == ImportedDocumentKind.Pptx) {
                                OfficeDocumentImporter.parsePptx(tempFile!!, mediaDir)
                            } else {
                                OfficeDocumentImporter.parseDocx(tempFile!!, mediaDir)
                            }
                            val pdfFile = OfficePdfRenderer.renderToPdf(parsed, File(filesDir, "pdf-objects"))
                            val dims = PdfPageStore.allPageDimensions(pdfFile)
                            Triple(kind, pdfFile, dims)
                        } finally {
                            mediaDir.deleteRecursively()
                        }
                    } else {
                        Triple(kind, null, emptyList())
                    }
                }

                val (kind, convertedPdf, convertedDims) = detected
                when (kind) {
                    ImportedDocumentKind.Pdf -> importPdfPagesAsObjects(uri)
                    ImportedDocumentKind.Docx, ImportedDocumentKind.Pptx -> {
                        val pdfFile = requireNotNull(convertedPdf) { "Could not convert document." }
                        require(convertedDims.isNotEmpty()) { "Converted document has no pages." }
                        val title = resolveDisplayName(uri)
                        val previousSource = sourcePdf
                        document.replaceWithPdfObjects(pdfFile.absolutePath, convertedDims, title)
                        sourcePdf = null
                        if (previousSource != null && previousSource != activeDuplexSourcePdf) {
                            previousSource.delete()
                        }
                        selectedPage = 0
                        rendered = null
                        message = null
                    }
                    ImportedDocumentKind.Image -> importImages(listOf(uri))
                    ImportedDocumentKind.Unknown -> {
                        message = "Unsupported file type. Share or open a PDF, DOCX, PPTX, or image."
                    }
                }
            } catch (error: Exception) {
                message = "Could not open file: ${error.message ?: "unsupported or damaged file"}"
            } finally {
                tempFile?.delete()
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
            val numberConfig = document.pageNumberConfig
            manager.print(
                "TonerPrint document",
                TonerPrintDocumentAdapter(
                    context = this,
                    pages = snapshot,
                    sourcePdf = sourcePdf,
                    onFinished = { printJobActive = false },
                    pageNumberConfig = numberConfig,
                    resolvedPageNumbers = snapshot.indices.map { it + 1 },
                ),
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
        activeDuplexPageNumberConfig = document.pageNumberConfig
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
        val pageNumbers = items.map { it.sourcePageNumber }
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
                    pageNumberConfig = activeDuplexPageNumberConfig,
                    resolvedPageNumbers = pageNumbers,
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
                val displayName = resolveDisplayName(uri)
                val previousSource = sourcePdf
                document.replaceWithPdfObjects(imported!!.absolutePath, dimensions, displayName)
                sourcePdf = null
                if (previousSource != null && previousSource != activeDuplexSourcePdf) {
                    previousSource.delete()
                }
                selectedPage = 0
                rendered = null
                message = null
            } catch (error: Exception) {
                imported?.takeIf { it != sourcePdf && document.pages.none { page -> page.objects.any { obj -> (obj as? ImageObject)?.assetPath == it.absolutePath } } }?.delete()
                message = "Could not import PDF: ${error.message ?: "unsupported or damaged file"}"
            }
        }
    }

    private fun resolveRawFileName(uri: Uri): String? {
        val queried = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun resolveDisplayName(uri: Uri): String {
        val raw = resolveRawFileName(uri)
        return raw?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Imported file"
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
            val pageModel = document.pages.getOrNull(targetPage)
            val pageWidthMm = pageModel?.widthMm ?: A4_WIDTH_MM
            val pageHeightMm = pageModel?.heightMm ?: A4_HEIGHT_MM
            imported.forEachIndexed { index, (file, width, height) ->
                val aspect = width.toFloat() / height.coerceAtLeast(1)
                val maxW = (pageWidthMm * 0.6f).coerceAtLeast(28f)
                val maxH = (pageHeightMm * 0.5f).coerceAtLeast(28f)
                var objectWidth = min(86f, 100f * aspect).coerceIn(28f.coerceAtMost(maxW), maxW)
                var objectHeight = objectWidth / aspect
                if (objectHeight > maxH) {
                    objectHeight = maxH
                    objectWidth = (objectHeight * aspect).coerceAtMost(pageWidthMm)
                }
                val existingCount = document.pages.getOrNull(targetPage)?.objects?.size ?: 0
                val cascade = (existingCount % 7) * 7f + index * 5f
                document.addObject(
                    targetPage,
                    ImageObject(
                        assetPath = file.absolutePath, sourceWidth = width, sourceHeight = height,
                        xMm = clampObjectOrigin(12f + cascade, pageWidthMm, objectWidth),
                        yMm = clampObjectOrigin(18f + cascade, pageHeightMm, objectHeight),
                        widthMm = objectWidth, heightMm = objectHeight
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

private data class ActiveTextEdit(
    val objectId: String,
    val isNew: Boolean,
    val initialSnapshot: DocumentSnapshot,
)

@Composable
private fun EditorScreen(
    document: EditorDocument, selectedPage: Int, preview: Bitmap?, message: String?,
    onImportFile: () -> Unit,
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
    var showPrintChoices by remember { mutableStateOf(false) }
    var showDuplexSetup by remember { mutableStateOf(false) }
    var duplexBinding by remember { mutableStateOf(DuplexBinding.LongEdge) }
    var selectMode by remember { mutableStateOf(false) }
    var drawMode by remember { mutableStateOf(false) }
    var strokeTool by remember { mutableStateOf(StrokeTool.Pen) }
    var penThicknessMm by remember { mutableFloatStateOf(1.0f) }
    var highlighterThicknessMm by remember { mutableFloatStateOf(5.0f) }
    val activeStrokePoints = remember { mutableStateListOf<StrokePoint>() }
    var showPageNumberDialog by remember { mutableStateOf(false) }
    var showHeaderFooterDialog by remember { mutableStateOf(false) }
    var showWatermarkDialog by remember { mutableStateOf(false) }
    var adjustmentTarget by remember { mutableStateOf<ProcessingTarget?>(null) }
    var adjustmentImageId by remember { mutableStateOf<String?>(null) }
    val snapGuideState = remember { mutableStateOf<Float?>(null) }
    val snapGuideAngle by snapGuideState
    var showCropDialog by remember { mutableStateOf<ImageObject?>(null) }
    var activeTextEdit by remember { mutableStateOf<ActiveTextEdit?>(null) }
    val selectedIds = remember { mutableStateListOf<String>() }
    LaunchedEffect(selectedPage) {
        selectedIds.clear()
        activeTextEdit = null
        activeStrokePoints.clear()
    }
    val page = document.pages.getOrNull(selectedPage) ?: PageModel()
    val chosen = page.objects.filter { it.id in selectedIds }
    val oneImage = chosen.singleOrNull() as? ImageObject
    val oneHideArea = chosen.singleOrNull() as? HideAreaObject
    val backgroundProcessingKey = remember(page.pageProcessing, page.regions, page.regionProcessing) {
        Triple(page.pageProcessing, page.regions, page.regionProcessing)
    }
    val processedBackground by produceState<Bitmap?>(null, preview, backgroundProcessingKey) {
        value = if (preview != null || page.pageProcessing != null || page.regionProcessing.isNotEmpty()) {
            ProcessingPreviewRenderer.renderBackground(preview, page)
        } else null
    }

    Box(Modifier.fillMaxSize()) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .imePadding()
                    .padding(horizontal = 14.dp),
            ) {
                Row(Modifier.fillMaxWidth().height(58.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("TONERPRINT", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, letterSpacing = 1.5.sp)
                        Text(document.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                    IconButton(onClick = {
                        if (document.canUndo) {
                            document.undo()
                            selectedIds.clear()
                            onSelectPage(selectedPage)
                        }
                    }, enabled = document.canUndo && activeTextEdit == null) { Icon(Icons.AutoMirrored.Filled.Undo, "Undo") }
                    IconButton(onClick = {
                        if (document.canRedo) {
                            document.redo()
                            selectedIds.clear()
                            onSelectPage(selectedPage)
                        }
                    }, enabled = document.canRedo && activeTextEdit == null) { Icon(Icons.AutoMirrored.Filled.Redo, "Redo") }
                    IconButton(onClick = { drawMode = false; onImportFile() }, enabled = activeTextEdit == null) {
                        Icon(Icons.Default.FolderOpen, "Import file")
                    }
                    IconButton(
                        onClick = {
                            drawMode = false
                            if (document.pages.size <= 1) onPrintSingle() else showPrintChoices = true
                        },
                        enabled = duplexWorkflow == null && activeTextEdit == null,
                    ) { Icon(Icons.Default.Print, "Print") }
                }

                BoxWithConstraints(
                    Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF24272E)),
                    contentAlignment = Alignment.Center
                ) {
                    if (maxWidth.value > 1f && maxHeight.value > 1f) {
                        val fittedPage = fitA4PageToWorkspace(maxWidth.value, maxHeight.value, page.widthMm, page.heightMm)
                        val pageWidth = fittedPage.widthDp
                        val pageHeight = fittedPage.heightDp
                        val scaleDpPerMm = fittedPage.dpPerMm
                        val activeStrokeThickness = if (strokeTool == StrokeTool.Pen) penThicknessMm else highlighterThicknessMm
                        Box(
                            Modifier.width(pageWidth.dp).height(pageHeight.dp).clipToBounds().background(Color.White),
                            contentAlignment = Alignment.TopStart
                        ) {
                            PageBackground(processedBackground, Modifier.fillMaxSize())
                            page.objects.forEach { obj -> key(obj.id) {
                                EditableObjectItem(
                                    obj = obj,
                                    page = page,
                                    preview = preview,
                                    selected = !drawMode && obj.id in selectedIds,
                                    scaleDpPerMm = scaleDpPerMm,
                                )
                            } }
                            if (page.strokes.isNotEmpty() || activeStrokePoints.isNotEmpty()) {
                                DrawStrokesCanvas(
                                    strokes = page.strokes,
                                    activeTool = strokeTool,
                                    activeThicknessMm = activeStrokeThickness,
                                    activePoints = activeStrokePoints,
                                    pageWidthMm = page.widthMm,
                                    pageHeightMm = page.heightMm,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            PageOverlaysLayer(
                                page = page,
                                pageNumber1Based = selectedPage + 1,
                                pageNumberConfig = document.pageNumberConfig,
                                scaleDpPerMm = scaleDpPerMm,
                                modifier = Modifier.fillMaxSize(),
                            )
                            if (page.regions.isNotEmpty()) {
                                Canvas(Modifier.fillMaxSize()) {
                                    val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()), 0f)
                                    val pxPerMm = scaleDpPerMm.dp.toPx()
                                    page.regions.forEach { region ->
                                        val at = Offset(region.leftMm * pxPerMm, region.topMm * pxPerMm)
                                        val size = androidx.compose.ui.geometry.Size(
                                            (region.rightMm - region.leftMm) * pxPerMm,
                                            (region.bottomMm - region.topMm) * pxPerMm,
                                        )
                                        drawRect(Color(0x77FFB74D), at, size, style = Stroke(1.2.dp.toPx(), pathEffect = dash))
                                    }
                                }
                            }
                        }
                        if (drawMode) {
                            val latestTool by rememberUpdatedState(strokeTool)
                            val latestThickness by rememberUpdatedState(activeStrokeThickness)
                            Box(
                                Modifier
                                    .align(Alignment.Center)
                                    .width(pageWidth.dp)
                                    .height(pageHeight.dp)
                                    .pointerInput(page.widthMm, page.heightMm, selectedPage, drawMode) {
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = false)
                                            down.consume()
                                            fun toMm(pos: Offset): StrokePoint = StrokePoint(
                                                xMm = (pos.x / size.width.coerceAtLeast(1) * page.widthMm).coerceIn(0f, page.widthMm),
                                                yMm = (pos.y / size.height.coerceAtLeast(1) * page.heightMm).coerceIn(0f, page.heightMm),
                                            )
                                            activeStrokePoints.clear()
                                            activeStrokePoints.add(toMm(down.position))
                                            while (true) {
                                                val event = awaitPointerEvent()
                                                val change = event.changes.firstOrNull { it.id == down.id }
                                                if (change != null && change.pressed) {
                                                    val nextPt = toMm(change.position)
                                                    val lastPt = activeStrokePoints.lastOrNull()
                                                    val dist = if (lastPt == null) 1f else hypot(
                                                        (nextPt.xMm - lastPt.xMm).toDouble(),
                                                        (nextPt.yMm - lastPt.yMm).toDouble(),
                                                    ).toFloat()
                                                    if (dist >= 0.35f) {
                                                        activeStrokePoints.add(nextPt)
                                                    }
                                                    change.consume()
                                                }
                                                if (event.changes.none { it.pressed }) break
                                            }
                                            if (activeStrokePoints.isNotEmpty()) {
                                                val before = document.snapshot()
                                                val colorArgb = if (latestTool == StrokeTool.Highlighter) 0xFFD97706L else 0xFF15171AL
                                                val stroke = DrawStroke(
                                                    tool = latestTool,
                                                    thicknessMm = latestThickness,
                                                    points = activeStrokePoints.toList(),
                                                    colorArgb = colorArgb,
                                                )
                                                document.updatePage(selectedPage) { it.copy(strokes = it.strokes + stroke) }
                                                document.record(before)
                                            }
                                            activeStrokePoints.clear()
                                        }
                                    },
                            )
                            Surface(
                                Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                                color = Color(0xDD172030),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(
                                    text = if (strokeTool == StrokeTool.Pen) "Drawing · Pen" else "Drawing · Highlighter",
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        } else {
                            Box(
                                Modifier.matchParentSize().editorPointerInput(
                                    document = document,
                                    pageIndex = selectedPage,
                                    selectMode = selectMode,
                                    allowSelectionChange = activeTextEdit == null,
                                    recordHistory = activeTextEdit == null,
                                    selectedIds = selectedIds,
                                    snapGuideState = snapGuideState,
                                    pageWidthDp = pageWidth,
                                    pageHeightDp = pageHeight,
                                    pageWidthMm = page.widthMm,
                                    pageHeightMm = page.heightMm,
                                )
                            )
                        }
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
                }

                val currentTextEdit = activeTextEdit
                if (currentTextEdit != null) {
                    val liveText = page.objects.firstOrNull { it.id == currentTextEdit.objectId } as? TextObject
                    if (liveText == null) {
                        LaunchedEffect(currentTextEdit.objectId) { activeTextEdit = null }
                    } else {
                        CompactTextEditorBar(
                            text = liveText,
                            onChange = { updated ->
                                document.updateObject(selectedPage, liveText.id) { updated }
                            },
                            onCancel = {
                                document.restoreSnapshot(currentTextEdit.initialSnapshot)
                                selectedIds.clear()
                                if (!currentTextEdit.isNew) selectedIds.add(currentTextEdit.objectId)
                                activeTextEdit = null
                            },
                            onDone = {
                                if (currentTextEdit.isNew && liveText.text.isBlank()) {
                                    document.restoreSnapshot(currentTextEdit.initialSnapshot)
                                    selectedIds.clear()
                                } else if (document.snapshot() != currentTextEdit.initialSnapshot) {
                                    document.record(currentTextEdit.initialSnapshot)
                                }
                                activeTextEdit = null
                            },
                        )
                    }
                } else if (drawMode) {
                    DrawToolbar(
                        selectedTool = strokeTool,
                        selectedThicknessMm = if (strokeTool == StrokeTool.Pen) penThicknessMm else highlighterThicknessMm,
                        hasStrokes = page.strokes.isNotEmpty(),
                        canUndo = document.canUndo,
                        onSelectTool = { strokeTool = it },
                        onSelectThickness = { nextMm ->
                            if (strokeTool == StrokeTool.Pen) penThicknessMm = nextMm else highlighterThicknessMm = nextMm
                        },
                        onUndo = {
                            if (document.canUndo) {
                                document.undo()
                                onSelectPage(selectedPage)
                            }
                        },
                        onClearAll = {
                            if (page.strokes.isNotEmpty()) {
                                val before = document.snapshot()
                                document.updatePage(selectedPage) { it.copy(strokes = emptyList()) }
                                document.record(before)
                            }
                        },
                        onDone = { drawMode = false },
                    )
                } else {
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
                            image = oneImage,
                            hideArea = oneHideArea,
                            selectedCount = selectedIds.size,
                            canEditText = chosen.singleOrNull() is TextObject,
                            onAdjust = { oneImage?.let { adjustmentImageId = it.id; adjustmentTarget = ProcessingTarget.Image } },
                            onCrop = { oneImage?.let { showCropDialog = it } },
                            onHideStyleChange = { nextStyle ->
                                oneHideArea?.let { target ->
                                    val before = document.snapshot()
                                    document.updateObject(selectedPage, target.id) { (it as HideAreaObject).copy(style = nextStyle) }
                                    document.record(before)
                                }
                            },
                            onRotate = { EditorCommands.rotate(document, selectedPage, selectedIds) },
                            onDuplicate = { val copies = EditorCommands.duplicate(document, selectedPage, selectedIds, page.widthMm, page.heightMm); if (copies.isNotEmpty()) { selectedIds.clear(); selectedIds.addAll(copies) } },
                            onDelete = { EditorCommands.delete(document, selectedPage, selectedIds); selectedIds.clear() },
                            onFront = { EditorCommands.reorder(document, selectedPage, selectedIds, front = true) },
                            onBack = { EditorCommands.reorder(document, selectedPage, selectedIds, front = false) },
                            onAlign = { EditorCommands.alignLeft(document, selectedPage, selectedIds) },
                            onEditText = {
                                (chosen.singleOrNull() as? TextObject)?.let { textObj ->
                                    activeTextEdit = ActiveTextEdit(
                                        objectId = textObj.id,
                                        isNew = false,
                                        initialSnapshot = document.snapshot(),
                                    )
                                }
                            },
                            onGroupEnlarge = { EditorCommands.scaleGroup(document, selectedPage, selectedIds, 1.1f, page.widthMm, page.heightMm) },
                            onGroupShrink = { EditorCommands.scaleGroup(document, selectedPage, selectedIds, .9f, page.widthMm, page.heightMm) },
                            onFitPage = {
                                chosen.singleOrNull()?.let { target ->
                                    EditorCommands.fitToPage(document, selectedPage, target.id, page.widthMm, page.heightMm)
                                }
                            },
                        )
                    }

                    LazyRow(Modifier.fillMaxWidth().height(56.dp).padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        item { ActionButton("Image", Icons.Default.AddPhotoAlternate, { showImageSource = true }) }
                        item {
                            ActionButton("Add text", Icons.Default.TextFields, {
                                val before = document.snapshot()
                                val boxW = min(75f, page.widthMm)
                                val boxH = min(28f, page.heightMm)
                                val obj = TextObject(
                                    text = "",
                                    xMm = clampObjectOrigin(30f, page.widthMm, boxW),
                                    yMm = clampObjectOrigin(35f, page.heightMm, boxH),
                                    widthMm = boxW,
                                    heightMm = boxH,
                                )
                                document.updatePage(selectedPage) { it.copy(objects = it.objects + obj) }
                                selectedIds.clear()
                                selectedIds.add(obj.id)
                                activeTextEdit = ActiveTextEdit(
                                    objectId = obj.id,
                                    isNew = true,
                                    initialSnapshot = before,
                                )
                            })
                        }
                        item {
                            ActionButton("Draw", Icons.Default.Draw, {
                                selectedIds.clear()
                                drawMode = true
                            })
                        }
                        item {
                            ActionButton("Hide area", Icons.Default.VisibilityOff, {
                                val blockW = min(70f, page.widthMm)
                                val blockH = min(22f, page.heightMm)
                                val obj = HideAreaObject(
                                    xMm = clampObjectOrigin(35f, page.widthMm, blockW),
                                    yMm = clampObjectOrigin(48f, page.heightMm, blockH),
                                    widthMm = blockW,
                                    heightMm = blockH,
                                    style = HideAreaStyle.White,
                                )
                                document.addObject(selectedPage, obj)
                                selectedIds.clear()
                                selectedIds.add(obj.id)
                            })
                        }
                        item { ActionButton("Crop", Icons.Default.Crop, { oneImage?.let { showCropDialog = it } }, enabled = oneImage != null) }
                        item { ActionButton(if (selectMode) "Multi on" else "Multi", Icons.Default.SelectAll, { selectMode = !selectMode }) }
                        item { ActionButton("Toner", Icons.Default.InvertColors, { adjustmentTarget = ProcessingTarget.FullPage; adjustmentImageId = null }) }
                        item { ActionButton("Page no.", Icons.Default.FormatListNumbered, { showPageNumberDialog = true }) }
                        item { ActionButton("Header / Footer", Icons.Default.VerticalSplit, { showHeaderFooterDialog = true }) }
                        item { ActionButton("Watermark", Icons.AutoMirrored.Filled.BrandingWatermark, { showWatermarkDialog = true }) }
                        item { ActionButton("Add page", Icons.AutoMirrored.Filled.NoteAdd, onAddPage) }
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
        }

        showCropDialog?.let { image ->
            CropEditorOverlay(
                image = image,
                onCancel = { showCropDialog = null },
                onApply = { crop ->
                    val before = document.snapshot()
                    document.updateObject(selectedPage, image.id) { EditorCommands.cropImage(it as ImageObject, crop, page.widthMm, page.heightMm) }
                    document.record(before)
                    showCropDialog = null
                },
            )
        }

        adjustmentTarget?.let { target ->
            val image = if (target == ProcessingTarget.Image) page.objects.firstOrNull { it.id == adjustmentImageId } as? ImageObject else null
            TonerStudioOverlay(
                target = target,
                page = page,
                pagePreviewBitmap = preview,
                selectedImage = image,
                pageNumber1Based = selectedPage + 1,
                pageNumberConfig = document.pageNumberConfig,
                onDismiss = { adjustmentTarget = null },
                onApplyImage = { params, opacity ->
                    if (image != null) {
                        val before = document.snapshot()
                        document.updateObject(selectedPage, image.id) {
                            (it as ImageObject).copy(
                                processing = params,
                                opacityPercent = opacity,
                            )
                        }
                        if (before != document.snapshot()) document.record(before)
                    }
                    adjustmentTarget = null
                },
                onApplyPage = { pageProcessing, regions, regionProcessing, applyAllPages ->
                    val before = document.snapshot()
                    if (applyAllPages && applyToAllPagesAllowed(ProcessingTarget.FullPage)) {
                        document.pages.indices.forEach { index ->
                            document.updatePage(index) { model ->
                                if (index == selectedPage) {
                                    model.copy(
                                        pageProcessing = pageProcessing,
                                        regions = regions,
                                        regionProcessing = regionProcessing,
                                    )
                                } else {
                                    model.copy(pageProcessing = pageProcessing)
                                }
                            }
                        }
                    } else {
                        document.updatePage(selectedPage) { model ->
                            model.copy(
                                pageProcessing = pageProcessing,
                                regions = regions,
                                regionProcessing = regionProcessing,
                            )
                        }
                    }
                    if (before != document.snapshot()) document.record(before)
                    adjustmentTarget = null
                },
            )
        }
    }

    if (showPageNumberDialog) {
        PageNumberDialog(
            current = document.pageNumberConfig,
            onDismiss = { showPageNumberDialog = false },
            onApply = { nextConfig ->
                document.updatePageNumbers(nextConfig)
                showPageNumberDialog = false
            },
        )
    }

    if (showHeaderFooterDialog) {
        HeaderFooterDialog(
            initialHeader = page.headerText,
            initialFooter = page.footerText,
            onDismiss = { showHeaderFooterDialog = false },
            onApply = { header, footer, applyAll ->
                val before = document.snapshot()
                if (applyAll) {
                    document.pages.indices.forEach { idx ->
                        document.updatePage(idx) { it.copy(headerText = header, footerText = footer) }
                    }
                } else {
                    document.updatePage(selectedPage) { it.copy(headerText = header, footerText = footer) }
                }
                if (before != document.snapshot()) document.record(before)
                showHeaderFooterDialog = false
            },
        )
    }

    if (showWatermarkDialog) {
        WatermarkDialog(
            initial = page.watermark,
            onDismiss = { showWatermarkDialog = false },
            onApply = { watermarkConfig, applyAll ->
                val before = document.snapshot()
                if (applyAll) {
                    document.pages.indices.forEach { idx ->
                        document.updatePage(idx) { it.copy(watermark = watermarkConfig) }
                    }
                } else {
                    document.updatePage(selectedPage) { it.copy(watermark = watermarkConfig) }
                }
                if (before != document.snapshot()) document.record(before)
                showWatermarkDialog = false
            },
        )
    }

    if (showImageSource) AlertDialog(
        onDismissRequest = { showImageSource = false },
        title = { Text("Add images") },
        text = { Text("Choose one or more images from your gallery, or browse image files.") },
        confirmButton = { TextButton(onClick = { showImageSource = false; onPickGallery() }) { Text("Photo picker") } },
        dismissButton = { TextButton(onClick = { showImageSource = false; onPickFiles() }) { Text("Browse files") } }
    )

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
private fun EditableObjectItem(
    obj: EditableObject,
    page: PageModel,
    preview: Bitmap?,
    selected: Boolean,
    scaleDpPerMm: Float,
) {
    val width = (obj.widthMm * scaleDpPerMm).coerceAtLeast(8f)
    val height = (obj.heightMm * scaleDpPerMm).coerceAtLeast(8f)
    Box(
        Modifier
            .layout { measurable, _ ->
                val widthPx = width.dp.roundToPx().coerceAtLeast(1)
                val heightPx = height.dp.roundToPx().coerceAtLeast(1)
                val placeable = measurable.measure(Constraints.fixed(widthPx, heightPx))
                val xPx = (obj.xMm * scaleDpPerMm).dp.roundToPx()
                val yPx = (obj.yMm * scaleDpPerMm).dp.roundToPx()
                layout(0, 0) {
                    placeable.placeWithLayer(xPx, yPx) {
                        rotationZ = obj.rotationDegrees
                    }
                }
            }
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
                    val left = (crop.left.toFloat() * bitmap!!.width / obj.sourceWidth).roundToInt().coerceIn(0, bitmap!!.width - 1)
                    val top = (crop.top.toFloat() * bitmap!!.height / obj.sourceHeight).roundToInt().coerceIn(0, bitmap!!.height - 1)
                    val right = (crop.right.toFloat() * bitmap!!.width / obj.sourceWidth).roundToInt().coerceIn(left + 1, bitmap!!.width)
                    val bottom = (crop.bottom.toFloat() * bitmap!!.height / obj.sourceHeight).roundToInt().coerceIn(top + 1, bitmap!!.height)
                    Canvas(Modifier.fillMaxSize()) {
                        drawImage(
                            bitmap!!.asImageBitmap(),
                            srcOffset = IntOffset(left, top),
                            srcSize = IntSize(right - left, bottom - top),
                            dstSize = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1)),
                            alpha = obj.opacityPercent.coerceIn(0, 100) / 100f,
                            filterQuality = FilterQuality.Medium,
                        )
                    }
                } else Box(Modifier.fillMaxSize().background(Color.LightGray))
            }
            is TextObject -> if (obj.text.isEmpty() && selected) {
                Box(Modifier.fillMaxSize().padding(4.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "Type below...",
                        color = Color(0x8864748B),
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                Text(
                    obj.text,
                    Modifier.fillMaxSize().padding(2.dp),
                    style = TextStyle(
                        color = Color(processTextColor(obj, page)),
                        fontSize = obj.fontSizeSp.sp,
                        textAlign = when (obj.alignment) {
                            TextAlignment.Start -> TextAlign.Start
                            TextAlignment.Center -> TextAlign.Center
                            TextAlignment.End -> TextAlign.End
                        },
                    ),
                )
            }
            is HideAreaObject -> when (obj.style) {
                HideAreaStyle.White -> Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.White)
                        .then(if (!selected) Modifier.border(0.6.dp, Color(0x4464748B)) else Modifier),
                )
                HideAreaStyle.Black -> Box(Modifier.fillMaxSize().background(Color(0xFF0A0A0A)))
                HideAreaStyle.PixelBlur -> {
                    val earlierObjects = remember(page.objects, obj.id) {
                        page.objects.takeWhile { it.id != obj.id }
                    }
                    val pixelMosaic by produceState<Bitmap?>(
                        initialValue = null,
                        key1 = listOf(preview, earlierObjects, obj.xMm, obj.yMm, obj.widthMm, obj.heightMm, page.widthMm, page.heightMm),
                    ) {
                        value = withContext(Dispatchers.Default) {
                            val underlying = ProcessingPreviewRenderer.render(
                                base = preview,
                                page = page.copy(objects = earlierObjects, strokes = emptyList(), headerText = "", footerText = ""),
                                maxWidth = 420,
                            )
                            try {
                                val sx = underlying.width / page.widthMm
                                val sy = underlying.height / page.heightMm
                                val left = (obj.xMm * sx).roundToInt().coerceIn(0, (underlying.width - 1).coerceAtLeast(0))
                                val top = (obj.yMm * sy).roundToInt().coerceIn(0, (underlying.height - 1).coerceAtLeast(0))
                                val right = ((obj.xMm + obj.widthMm) * sx).roundToInt().coerceIn(left + 1, underlying.width)
                                val bottom = ((obj.yMm + obj.heightMm) * sy).roundToInt().coerceIn(top + 1, underlying.height)
                                val cropped = Bitmap.createBitmap(underlying, left, top, right - left, bottom - top)
                                val block = (4.2f * sx).roundToInt().coerceAtLeast(5)
                                ImageProcessingEngine.pixelateBitmapRect(cropped, 0, 0, cropped.width, cropped.height, block)
                                cropped
                            } finally {
                                if (!underlying.isRecycled) underlying.recycle()
                            }
                        }
                    }
                    if (pixelMosaic != null) {
                        Image(
                            bitmap = pixelMosaic!!.asImageBitmap(),
                            contentDescription = "Pixel blurred area",
                            modifier = Modifier
                                .fillMaxSize()
                                .then(if (!selected) Modifier.border(0.6.dp, Color(0x4464748B)) else Modifier),
                            contentScale = ContentScale.FillBounds,
                            filterQuality = FilterQuality.None,
                        )
                    } else {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Color(0xFFD6DAE2))
                                .then(if (!selected) Modifier.border(0.6.dp, Color(0x4464748B)) else Modifier),
                        )
                    }
                }
            }
        }
        if (selected) Box(
            Modifier
                .align(Alignment.BottomEnd)
                .offset((-3).dp, (-3).dp)
                .size(16.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                .border(1.5.dp, Color.White, CircleShape)
        )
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
    allowSelectionChange: Boolean,
    recordHistory: Boolean,
    selectedIds: SnapshotStateList<String>,
    snapGuideState: MutableState<Float?>,
    pageWidthDp: Float,
    pageHeightDp: Float,
    pageWidthMm: Float,
    pageHeightMm: Float,
): Modifier = pointerInput(document, pageIndex, selectMode, allowSelectionChange, recordHistory, pageWidthDp, pageHeightDp, pageWidthMm, pageHeightMm) {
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
        val selectedAtStart = selectedIds.toSet()
        val handleRadiusMm = 22f / (densityScale * pageScale * gestureZoom)
        val resizeHandleHit = hitTestResizeHandle(startPage.objects, selectedAtStart, firstPagePoint, handleRadiusMm)
        val rawTouched = resizeHandleHit ?: hitTestObject(startPage.objects, firstPagePoint)
        val touched = if (!allowSelectionChange && rawTouched?.id !in selectedAtStart) null else rawTouched
        val groupIds = when {
            touched == null -> emptySet()
            touched.id in selectedAtStart && selectedAtStart.size > 1 -> selectedAtStart
            else -> setOf(touched.id)
        }
        val resizing = resizeHandleHit != null
        val before = document.snapshot()
        val resizeStart = if (resizing) touched else null
        var totalResizeDeltaMm = Offset.Zero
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
                    totalResizeDeltaMm += objectPanMm
                    val updated = resizeEditableObjectWithHandle(
                        resizeStart = resizeStart,
                        totalDeltaMm = totalResizeDeltaMm,
                        pageWidthMm = pageWidthMm,
                        pageHeightMm = pageHeightMm,
                    )
                    document.updateObject(pageIndex, resizeStart.id) { updated }
                    changed = changed || totalResizeDeltaMm.getDistance() > .01f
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
                            val widthScale = computePinchObjectScale(member, zoomFactor, pageWidthMm, pageHeightMm)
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

        if (changed && recordHistory) {
            document.record(before)
            if (touched != null && !selectMode && allowSelectionChange) { selectedIds.clear(); selectedIds.add(touched.id) }
        } else if (allowSelectionChange) {
            if (touched != null) {
                if (selectMode) {
                    if (touched.id in selectedIds) selectedIds.remove(touched.id) else selectedIds.add(touched.id)
                } else {
                    selectedIds.clear(); selectedIds.add(touched.id)
                }
            } else if (!selectMode) {
                selectedIds.clear()
            }
        }
        snapGuideState.value = null
    }
}

@Composable
private fun ObjectToolbar(
    image: ImageObject?,
    hideArea: HideAreaObject?,
    selectedCount: Int,
    canEditText: Boolean,
    onAdjust: () -> Unit,
    onCrop: () -> Unit,
    onHideStyleChange: (HideAreaStyle) -> Unit,
    onRotate: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
    onFront: () -> Unit,
    onBack: () -> Unit,
    onAlign: () -> Unit,
    onEditText: () -> Unit,
    onGroupEnlarge: () -> Unit,
    onGroupShrink: () -> Unit,
    onFitPage: () -> Unit,
) {
    LazyRow(Modifier.fillMaxWidth().height(52.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (hideArea != null) {
            item {
                HideStyleChip("White", hideArea.style == HideAreaStyle.White) { onHideStyleChange(HideAreaStyle.White) }
            }
            item {
                HideStyleChip("Black", hideArea.style == HideAreaStyle.Black) { onHideStyleChange(HideAreaStyle.Black) }
            }
            item {
                HideStyleChip("Blur", hideArea.style == HideAreaStyle.PixelBlur) { onHideStyleChange(HideAreaStyle.PixelBlur) }
            }
        }
        item { SmallTool("Duplicate", Icons.Default.ContentCopy, onDuplicate) }
        item { SmallTool("Rotate", Icons.AutoMirrored.Filled.RotateRight, onRotate) }
        if (selectedCount == 1) item { SmallTool("Fit page", Icons.Default.Fullscreen, onFitPage) }
        if (image != null) {
            item { SmallTool("Adjust", Icons.Default.Tune, onAdjust) }
            item { SmallTool("Crop", Icons.Default.Crop, onCrop) }
        }
        if (selectedCount == 1 && canEditText) item { SmallTool("Edit text", Icons.Default.Edit, onEditText) }
        if (selectedCount > 1) {
            item { SmallTool("Align left", Icons.AutoMirrored.Filled.AlignHorizontalLeft, onAlign) }
            item { SmallTool("Group −", Icons.Default.Remove, onGroupShrink) }
            item { SmallTool("Group +", Icons.Default.Add, onGroupEnlarge) }
        }
        item { SmallTool("Front", Icons.Default.VerticalAlignTop, onFront) }
        item { SmallTool("Back", Icons.Default.VerticalAlignBottom, onBack) }
        item { SmallTool("Delete", Icons.Default.DeleteOutline, onDelete) }
    }
}

@Composable
private fun HideStyleChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
        leadingIcon = if (selected) { { Icon(Icons.Default.Check, null, Modifier.size(14.dp)) } } else null,
        modifier = Modifier.height(38.dp),
    )
}

@Composable
private fun SmallTool(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 9.dp, vertical = 5.dp), modifier = Modifier.height(38.dp)) {
        Icon(icon, null, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun CropEditorOverlay(
    image: ImageObject,
    onCancel: () -> Unit,
    onApply: (CropRect) -> Unit,
) {
    BackHandler(onBack = onCancel)
    var crop by remember(image.id) { mutableStateOf(image.crop.constrained()) }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF0E1015),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("crop_cancel_button"),
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Close crop", tint = Color.White)
                }
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        "Crop image",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                    Text(
                        "Drag edges or corners freely",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF9EA5B5),
                    )
                }
                TextButton(
                    onClick = { crop = CropRect() },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("crop_reset_button"),
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Reset")
                }
                Spacer(Modifier.width(4.dp))
                Button(
                    onClick = { onApply(crop.constrained()) },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("crop_apply_button"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text("Apply crop")
                }
            }

            CropPreview(
                image = image,
                crop = crop,
                onCropChange = { crop = it },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun CropPreview(
    image: ImageObject,
    crop: CropRect,
    onCropChange: (CropRect) -> Unit,
    modifier: Modifier = Modifier,
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = listOf(image.assetPath, image.sourcePdfPageIndex)) {
        val source = withContext(Dispatchers.IO) { EditableImageAssetStore.decode(image, 1400) }
        value = source?.let { ImageProcessingEngine.processBitmap(it, maxDimension = 1400) }
    }
    val latestCrop by rememberUpdatedState(crop)
    val dragStartState = remember(image.id) { mutableStateOf<CropRect?>(null) }
    val dragTotalState = remember(image.id) { mutableStateOf(Offset.Zero) }
    val dragHandleState = remember(image.id) { mutableStateOf(CropResizeHandle.Move) }
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val sourceAspect = image.sourceWidth.toFloat() / image.sourceHeight.coerceAtLeast(1)
        val previewWidth = min(maxWidth.value, maxHeight.value * sourceAspect).coerceAtLeast(1f)
        val previewHeight = (previewWidth / sourceAspect).coerceAtLeast(1f)
        Box(
            Modifier.width(previewWidth.dp).height(previewHeight.dp)
                .clip(RoundedCornerShape(8.dp)).background(Color.White)
                .pointerInput(image.id, previewWidth, previewHeight) {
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
                            dragHandleState.value = if (inside && (nearest.first - startPx).getDistance() > 32.dp.toPx()) CropResizeHandle.Move else nearest.second
                        },
                    ) { change, delta ->
                        change.consume()
                        dragTotalState.value += delta
                        val start = dragStartState.value ?: latestCrop
                        val adjusted = resizeCrop(
                            start = start,
                            handle = dragHandleState.value,
                            deltaX = dragTotalState.value.x / size.width,
                            deltaY = dragTotalState.value.y / size.height,
                            sourceWidth = image.sourceWidth,
                            sourceHeight = image.sourceHeight,
                            freeAspect = true,
                            lockedAspect = 1f,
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
                val shade = Color(0x9E000000)
                drawRect(shade, Offset.Zero, androidx.compose.ui.geometry.Size(size.width, t))
                drawRect(shade, Offset(0f, t), androidx.compose.ui.geometry.Size(l, b - t))
                drawRect(shade, Offset(r, t), androidx.compose.ui.geometry.Size(size.width - r, b - t))
                drawRect(shade, Offset(0f, b), androidx.compose.ui.geometry.Size(size.width, size.height - b))
                val thirdW = (r - l) / 3f
                val thirdH = (b - t) / 3f
                val gridColor = Color(0x44FFFFFF)
                drawLine(gridColor, Offset(l + thirdW, t), Offset(l + thirdW, b), 1.dp.toPx())
                drawLine(gridColor, Offset(l + thirdW * 2f, t), Offset(l + thirdW * 2f, b), 1.dp.toPx())
                drawLine(gridColor, Offset(l, t + thirdH), Offset(r, t + thirdH), 1.dp.toPx())
                drawLine(gridColor, Offset(l, t + thirdH * 2f), Offset(r, t + thirdH * 2f), 1.dp.toPx())
                drawRect(Color(0xFFB6C7FF), Offset(l, t), androidx.compose.ui.geometry.Size(r - l, b - t), style = Stroke(2.dp.toPx()))
                val handleRadius = 7.dp.toPx()
                val handles = listOf(
                    Offset(l, t), Offset(r, t), Offset(l, b), Offset(r, b),
                    Offset(l, (t + b) / 2), Offset(r, (t + b) / 2),
                    Offset((l + r) / 2, t), Offset((l + r) / 2, b),
                )
                handles.forEach {
                    drawCircle(Color.White, handleRadius, it)
                    drawCircle(Color(0xFF28375D), handleRadius, it, style = Stroke(1.5.dp.toPx()))
                }
            }
        }
    }
}

@Composable
private fun CompactTextEditorBar(
    text: TextObject,
    onChange: (TextObject) -> Unit,
    onCancel: () -> Unit,
    onDone: () -> Unit,
) {
    BackHandler(onBack = onCancel)
    val focusRequester = remember(text.id) { FocusRequester() }
    LaunchedEffect(text.id) { focusRequester.requestFocus() }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 6.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp, max = 76.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (text.text.isEmpty()) {
                        Text(
                            text = "Type text...",
                            style = TextStyle(color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f), fontSize = 15.sp),
                        )
                    }
                    BasicTextField(
                        value = text.text,
                        onValueChange = { onChange(text.copy(text = it)) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .testTag("text_editor_input"),
                        textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    )
                }
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("text_editor_cancel"),
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Cancel text edit")
                }
                Button(
                    onClick = onDone,
                    modifier = Modifier
                        .heightIn(min = 44.dp)
                        .testTag("text_editor_done"),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text("Done")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    val alignments = listOf(
                        Triple(TextAlignment.Start, Icons.AutoMirrored.Filled.FormatAlignLeft, "Align left"),
                        Triple(TextAlignment.Center, Icons.Default.FormatAlignCenter, "Align center"),
                        Triple(TextAlignment.End, Icons.AutoMirrored.Filled.FormatAlignRight, "Align right"),
                    )
                    alignments.forEach { (value, icon, desc) ->
                        val active = text.alignment == value
                        IconButton(
                            onClick = { onChange(text.copy(alignment = value)) },
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.Transparent),
                        ) {
                            Icon(
                                icon,
                                contentDescription = desc,
                                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf(0xFF202124L, 0xFF1D4ED8L, 0xFFB91C1CL, 0xFF15803DL).forEach { swatch ->
                        val selectedSwatch = text.colorArgb == swatch
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable { onChange(text.copy(colorArgb = swatch)) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(CircleShape)
                                    .background(Color(swatch.toInt()))
                                    .border(
                                        width = if (selectedSwatch) 2.dp else 1.dp,
                                        color = if (selectedSwatch) MaterialTheme.colorScheme.primary else Color(0x44FFFFFF),
                                        shape = CircleShape,
                                    ),
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "${text.fontSizeSp.roundToInt()} sp",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.width(44.dp),
                )
                Slider(
                    value = text.fontSizeSp.coerceIn(8f, 48f),
                    onValueChange = { onChange(text.copy(fontSizeSp = it)) },
                    valueRange = 8f..48f,
                    modifier = Modifier.weight(1f).height(28.dp),
                )
            }
        }
    }
}

@Composable
private fun ActionButton(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit, enabled: Boolean = true) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(enabled = enabled, onClick = onClick).padding(horizontal = 6.dp)) {
        Icon(icon, label, tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = .35f))
        Spacer(Modifier.height(3.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .35f))
    }
}

