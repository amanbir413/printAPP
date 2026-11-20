package com.tonerprint

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileOutputStream

/** Offline, one-page-at-a-time access to an imported PDF kept in app-private cache. */
internal object PdfPageStore {
    fun importPdf(uri: Uri, resolver: ContentResolver, cacheDir: File): File {
        val target = File(cacheDir, "import-${System.currentTimeMillis()}.pdf")
        val partial = File(cacheDir, "${target.name}.partial")
        try {
            resolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Could not open this PDF." }
                FileOutputStream(partial).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            check(partial.renameTo(target)) { "Could not finish copying the PDF." }
            return target
        } catch (error: Exception) {
            partial.delete()
            target.delete()
            throw error
        }
    }

    fun pageCount(file: File): Int = openRenderer(file).use { it.pageCount }

    fun render(file: File, pageIndex: Int, targetWidth: Int = 1200): Bitmap = openRenderer(file).use { renderer ->
        renderer.openPage(pageIndex).use { page ->
            val width = targetWidth.coerceAtLeast(1)
            val height = (width * page.height.toFloat() / page.width).toInt().coerceAtLeast(1)
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }

    suspend fun detectText(file: File, pageIndex: Int, renderedPage: Bitmap, composedPage: Bitmap): List<DetectedTextRegion> {
        val digitalText = runCatching {
            openRenderer(file).use { renderer -> renderer.openPage(pageIndex).use(TextProtectionDetector::fromPdfText) }
        }.getOrDefault(emptyList())
        val ocrText = TextProtectionDetector.fromRaster(composedPage)
        val pageAspect = renderedPage.width.toFloat() / renderedPage.height
        val a4Aspect = A4_WIDTH_MM / A4_HEIGHT_MM
        val widthFraction = if (pageAspect > a4Aspect) 1f else pageAspect / a4Aspect
        val heightFraction = if (pageAspect > a4Aspect) a4Aspect / pageAspect else 1f
        val xOffset = (1f - widthFraction) / 2f
        val yOffset = (1f - heightFraction) / 2f
        val mappedDigital = digitalText.map { region ->
            val bounds = region.bounds
            region.copy(bounds = NormalizedRect(
                xOffset + bounds.left * widthFraction,
                yOffset + bounds.top * heightFraction,
                xOffset + bounds.right * widthFraction,
                yOffset + bounds.bottom * heightFraction,
            ).constrained())
        }
        return mappedDigital + ocrText.filterNot { ocr -> mappedDigital.any { digital -> overlapRatio(ocr.bounds, digital.bounds) > .2f } }
    }

    private fun overlapRatio(a: NormalizedRect, b: NormalizedRect): Float {
        val width = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0f)
        val height = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0f)
        val intersection = width * height
        val smaller = minOf((a.right - a.left) * (a.bottom - a.top), (b.right - b.left) * (b.bottom - b.top))
        return if (smaller <= 0f) 0f else intersection / smaller
    }

    private fun openRenderer(file: File): PdfRenderer =
        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
}
