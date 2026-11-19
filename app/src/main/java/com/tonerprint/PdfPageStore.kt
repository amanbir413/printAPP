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

    private fun openRenderer(file: File): PdfRenderer =
        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
}
