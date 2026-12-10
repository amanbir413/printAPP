package com.tonerprint

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** Offline, one-page-at-a-time access to an imported PDF kept in app-private cache. */
internal data class PdfPageRenderKey(val sourcePath: String, val pageIndex: Int, val targetWidth: Int)

internal object PdfPageStore {
    private val renderedPages = object : LruCache<PdfPageRenderKey, Bitmap>(40 * 1024) {
        override fun sizeOf(key: PdfPageRenderKey, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun importPdf(uri: Uri, resolver: ContentResolver, cacheDir: File): File {
        if (!cacheDir.exists()) check(cacheDir.mkdirs()) { "Could not create PDF storage." }
        val target = File(cacheDir, "import-${UUID.randomUUID()}.pdf")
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

    fun pageDimensions(file: File, pageIndex: Int): Pair<Int, Int> = openRenderer(file).use { renderer ->
        renderer.openPage(pageIndex).use { page -> page.width to page.height }
    }

    fun allPageDimensions(file: File): List<Pair<Int, Int>> = openRenderer(file).use { renderer ->
        (0 until renderer.pageCount).map { index ->
            renderer.openPage(index).use { page -> page.width to page.height }
        }
    }

    /** PdfRenderer exposes page extents in points; convert the physical size to millimetres. */
    fun allPageGeometryMm(file: File): List<Pair<Float, Float>> = openRenderer(file).use { renderer ->
        (0 until renderer.pageCount).map { index ->
            renderer.openPage(index).use { page ->
                (page.width * (25.4 / 72.0)).toFloat() to (page.height * (25.4 / 72.0)).toFloat()
            }
        }
    }

    fun render(file: File, pageIndex: Int, targetWidth: Int = 1200): Bitmap {
        val cacheKey = PdfPageRenderKey(file.absolutePath, pageIndex, targetWidth)
        renderedPages.get(cacheKey)?.let { return it }
        val rendered = openRenderer(file).use { renderer ->
            renderer.openPage(pageIndex).use { page ->
                val width = targetWidth.coerceAtLeast(1)
                val height = (width * page.height.toFloat() / page.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
        renderedPages.put(cacheKey, rendered)
        return rendered
    }

    /** Uncached print render; PDF backgrounds that need pixel effects use Android's print mode. */
    fun renderForPrint(file: File, pageIndex: Int, targetWidth: Int): Bitmap = openRenderer(file).use { renderer ->
        renderer.openPage(pageIndex).use { page ->
            val width = targetWidth.coerceAtLeast(1)
            val height = (width * page.height.toFloat() / page.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
            }
        }
    }

    /** Renders only the cropped PDF sub-region directly at target print pixel resolution. */
    fun renderRegionForPrint(
        file: File,
        pageIndex: Int,
        crop: CropRect,
        targetWidthPx: Int,
        targetHeightPx: Int,
        maxDimension: Int = 6000,
    ): Bitmap = openRenderer(file).use { renderer ->
        renderer.openPage(pageIndex).use { page ->
            val constrained = crop.constrained()
            val scale = minOf(1f, maxDimension.toFloat() / maxOf(targetWidthPx, targetHeightPx).coerceAtLeast(1))
            val width = (targetWidthPx * scale).toInt().coerceAtLeast(1)
            val height = (targetHeightPx * scale).toInt().coerceAtLeast(1)
            val pageW = page.width.coerceAtLeast(1).toFloat()
            val pageH = page.height.coerceAtLeast(1).toFloat()
            val cropW = (constrained.right - constrained.left).coerceAtLeast(0.001f) * pageW
            val cropH = (constrained.bottom - constrained.top).coerceAtLeast(0.001f) * pageH
            val matrix = android.graphics.Matrix().apply {
                setScale(width / cropW, height / cropH)
                postTranslate(-constrained.left * pageW * (width / cropW), -constrained.top * pageH * (height / cropH))
            }
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, android.graphics.Rect(0, 0, width, height), matrix, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
            }
        }
    }

    fun openRenderer(file: File): PdfRenderer =
        PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
}
