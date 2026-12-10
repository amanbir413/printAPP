package com.tonerprint

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal class TonerPrintDocumentAdapter(
    private val context: Context,
    private val pages: List<PageModel>,
    private val sourcePdf: File?,
    private val onFinished: () -> Unit = {},
    private val pageRotationsDegrees: List<Float> = emptyList(),
    private val requireAllPages: Boolean = false,
    private val printLabel: String = "TonerPrint.pdf",
    private val pageNumberConfig: PageNumberConfig = PageNumberConfig(),
    private val resolvedPageNumbers: List<Int?> = emptyList(),
) : PrintDocumentAdapter() {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    override fun onLayout(oldAttributes: PrintAttributes?, newAttributes: PrintAttributes, cancellationSignal: CancellationSignal, callback: LayoutResultCallback, extras: android.os.Bundle?) {
        if (cancellationSignal.isCanceled) { callback.onLayoutCancelled(); return }
        callback.onLayoutFinished(
            PrintDocumentInfo.Builder(printLabel).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(pages.size).build(), oldAttributes != newAttributes,
        )
    }

    override fun onWrite(pageRanges: Array<out PageRange>, destination: ParcelFileDescriptor, cancellationSignal: CancellationSignal, callback: WriteResultCallback) {
        executor.execute {
            try {
                val requested = requestedPrintPages(pages.size, pageRanges.map { it.start..it.end })
                if (requireAllPages && !isCompletePrintPageSelection(pages.size, pageRanges.map { it.start..it.end })) {
                    throw IllegalArgumentException("Manual double-sided printing requires the complete document page range.")
                }
                if (cancellationSignal.isCanceled) throw InterruptedException("Print cancelled")
                // PrintDocumentAdapter destinations are spooler-provided pipes, not regular files.
                // fsync() is unsupported for these descriptors and throws "Sync failed" after writeTo.
                FileOutputStream(destination.fileDescriptor).use { output ->
                    HybridPrintPdfWriter.write(
                        context = context,
                        pages = requested.map(pages::get),
                        sourcePdf = sourcePdf,
                        pageRotationsDegrees = requested.map { pageRotationsDegrees.getOrNull(it) ?: 0f },
                        cancellationRequested = { cancellationSignal.isCanceled },
                        output = output,
                        pageNumberConfig = pageNumberConfig,
                        resolvedPageNumbers = requested.map { idx ->
                            if (idx in resolvedPageNumbers.indices) resolvedPageNumbers[idx] else idx + 1
                        },
                    )
                }
                callback.onWriteFinished(requested.map { PageRange(it, it) }.toTypedArray())
            } catch (error: Exception) {
                callback.onWriteFailed(if (cancellationSignal.isCanceled) "Printing cancelled" else error.message ?: "Could not render this document for printing.")
            } finally {
                runCatching { destination.close() }
            }
        }
    }

    override fun onFinish() { executor.shutdownNow(); onFinished(); super.onFinish() }
}
