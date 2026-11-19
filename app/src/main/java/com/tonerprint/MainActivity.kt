package com.tonerprint

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min

class MainActivity : ComponentActivity() {
    private val pages = mutableStateListOf<PageModel>()
    private var sourcePdf: File? = null
    private var selectedPage by mutableIntStateOf(0)
    private var rendered by mutableStateOf<Bitmap?>(null)
    private var documentTitle by mutableStateOf("Untitled document")
    private var message by mutableStateOf<String?>(null)
    private var showMargins by mutableStateOf(true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pages += PageModel()
        setContent {
            TonerPrintTheme {
                val importPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) importDocument(uri)
                }
                TonerPrintScreen(
                    title = documentTitle, pages = pages, selected = selectedPage, preview = rendered,
                    margins = showMargins, toast = message,
                    onImport = { importPdf.launch(arrayOf("application/pdf")) },
                    onSelect = { selectedPage = it; renderPage() },
                    onPrevious = { if (selectedPage > 0) { selectedPage--; renderPage() } },
                    onNext = { if (selectedPage < pages.lastIndex) { selectedPage++; renderPage() } },
                    onAddPage = { pages.add(selectedPage + 1, PageModel()); selectedPage++; renderPage() },
                    onDeletePage = { if (pages.size > 1) { pages.removeAt(selectedPage); selectedPage = selectedPage.coerceAtMost(pages.lastIndex); renderPage() } },
                    onMargins = { showMargins = !showMargins },
                    onClearMessage = { message = null }
                )
            }
        }
    }

    private fun importDocument(uri: Uri) {
        lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    PdfPageStore.importPdf(uri, contentResolver, cacheDir)
                }
                val count = withContext(Dispatchers.IO) { PdfPageStore.pageCount(file) }
                require(count > 0) { "This PDF has no pages." }
                sourcePdf?.takeIf { it != file }?.delete()
                sourcePdf = file
                pages.clear()
                repeat(count) { pages += PageModel(sourcePage = it) }
                selectedPage = 0
                documentTitle = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "Imported PDF"
                renderPage()
                message = "Imported $count pages. Original pages stay as fixed backgrounds."
            } catch (e: Exception) {
                message = "Could not import PDF: ${e.message ?: "unsupported or damaged file"}"
            }
        }
    }

    private fun renderPage() {
        val index = selectedPage
        val file = sourcePdf
        val sourcePage = pages.getOrNull(index)?.sourcePage
        lifecycleScope.launch {
            rendered = if (file == null || sourcePage == null) null else try {
                withContext(Dispatchers.IO) { PdfPageStore.render(file, sourcePage) }
            } catch (e: Exception) { message = "Page preview failed: ${e.message}"; null }
        }
    }
}

data class PageModel(val sourcePage: Int? = null)

@Composable
private fun TonerPrintTheme(content: @Composable () -> Unit) {
    val colors = darkColorScheme(
        primary = androidx.compose.ui.graphics.Color(0xFFB6C7FF),
        secondary = androidx.compose.ui.graphics.Color(0xFF92D3C3),
        background = androidx.compose.ui.graphics.Color(0xFF111318),
        surface = androidx.compose.ui.graphics.Color(0xFF1B1E24),
        surfaceVariant = androidx.compose.ui.graphics.Color(0xFF292D35)
    )
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
private fun TonerPrintScreen(
    title: String, pages: List<PageModel>, selected: Int, preview: Bitmap?, margins: Boolean,
    toast: String?, onImport: () -> Unit, onSelect: (Int) -> Unit,
    onPrevious: () -> Unit, onNext: () -> Unit, onAddPage: () -> Unit,
    onDeletePage: () -> Unit, onMargins: () -> Unit, onClearMessage: () -> Unit
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("TONERPRINT", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, letterSpacing = 1.5.sp)
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                IconButton(onClick = onMargins) { Icon(Icons.Default.CropFree, "Toggle page margins") }
                IconButton(onClick = onImport) { Icon(Icons.Default.FolderOpen, "Import PDF") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 10.dp)) {
                listOf("Pages", "Images · soon", "Adjust · soon", "Select · soon", "Print · soon").forEachIndexed { i, label ->
                    Surface(color = if (i == 0) MaterialTheme.colorScheme.primary.copy(alpha = .16f) else MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(18.dp), modifier = Modifier.weight(1f)) {
                        Text(label, Modifier.padding(vertical = 9.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            style = MaterialTheme.typography.labelSmall, color = if (i == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .72f))
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(androidx.compose.ui.graphics.Color(0xFF24272E)), contentAlignment = Alignment.Center) {
                A4Preview(preview, margins, Modifier.fillMaxHeight(.94f).aspectRatio(210f / 297f))
                Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = .94f), shape = RoundedCornerShape(24.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 10.dp)) {
                            IconButton(onClick = onPrevious, enabled = selected > 0) { Icon(Icons.Default.ChevronLeft, "Previous page") }
                            Text("${selected + 1} / ${pages.size}", style = MaterialTheme.typography.labelLarge)
                            IconButton(onClick = onNext, enabled = selected < pages.lastIndex) { Icon(Icons.Default.ChevronRight, "Next page") }
                        }
                    }
                }
            }
            LazyRow(Modifier.fillMaxWidth().height(106.dp).padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(pages) { index, _ ->
                    Surface(color = if (selected == index) MaterialTheme.colorScheme.primary.copy(alpha = .24f) else MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(10.dp), modifier = Modifier.width(58.dp).fillMaxHeight().clickable { onSelect(index) }) {
                        Box(contentAlignment = Alignment.Center) { Text("${index + 1}", color = if (selected == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                ActionButton("Import PDF", Icons.Default.PictureAsPdf, onImport)
                ActionButton("Add page", Icons.Default.NoteAdd, onAddPage)
                ActionButton("Delete", Icons.Default.DeleteOutline, onDeletePage, enabled = pages.size > 1)
                ActionButton("Margins", Icons.Default.CropFree, onMargins)
            }
            if (toast != null) {
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(toast, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        IconButton(onClick = onClearMessage, modifier = Modifier.size(30.dp)) { Icon(Icons.Default.Close, "Dismiss", modifier = Modifier.size(18.dp)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun A4Preview(bitmap: Bitmap?, margins: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier.clip(RoundedCornerShape(2.dp)).background(androidx.compose.ui.graphics.Color.White)) {
        bitmap?.let {
            val ratio = min(size.width / it.width, size.height / it.height)
            val w = it.width * ratio; val h = it.height * ratio
            drawImage(it.asImageBitmap(), dstOffset = androidx.compose.ui.unit.IntOffset(((size.width - w) / 2).toInt(), ((size.height - h) / 2).toInt()), dstSize = androidx.compose.ui.unit.IntSize(w.toInt(), h.toInt()))
        }
        if (margins) {
            val padX = size.width * .095f; val padY = size.height * .075f
            drawRect(androidx.compose.ui.graphics.Color(0x33808A9C), Offset(padX, padY), androidx.compose.ui.geometry.Size(size.width - padX * 2, size.height - padY * 2), style = Stroke(1.dp.toPx()))
        }
    }
}

@Composable
private fun ActionButton(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit, enabled: Boolean = true) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(enabled = enabled, onClick = onClick).padding(horizontal = 8.dp)) {
        Icon(icon, label, tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = .35f))
        Spacer(Modifier.height(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .35f))
    }
}
