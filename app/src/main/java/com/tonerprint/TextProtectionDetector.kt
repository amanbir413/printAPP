package com.tonerprint

import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.Build
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** On-device text bounds for digital PDFs (API 35+) and local OCR for scanned pages. */
internal object TextProtectionDetector {
    fun fromPdfText(page: PdfRenderer.Page): List<DetectedTextRegion> {
        if (Build.VERSION.SDK_INT < 35) return emptyList()
        return runCatching {
            page.textContents.flatMap { content ->
                content.bounds.mapNotNull { rect -> normalize(rect, page.width.toFloat(), page.height.toFloat(), TextDetectionSource.PdfText) }
            }
        }.getOrDefault(emptyList())
    }

    suspend fun fromRaster(bitmap: Bitmap): List<DetectedTextRegion> = suspendCancellableCoroutine { continuation ->
        val recognizer = TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        continuation.invokeOnCancellation { recognizer.close() }
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result ->
                val regions = result.textBlocks.mapNotNull { block ->
                    block.boundingBox?.let { normalize(RectF(it), bitmap.width.toFloat(), bitmap.height.toFloat(), TextDetectionSource.OnDeviceOcr) }
                }
                recognizer.close()
                if (continuation.isActive) continuation.resume(regions)
            }
            .addOnFailureListener { error ->
                recognizer.close()
                if (continuation.isActive) continuation.resumeWithException(error)
            }
    }

    private fun normalize(rect: RectF, width: Float, height: Float, source: TextDetectionSource): DetectedTextRegion? {
        if (width <= 0 || height <= 0) return null
        val padX = 2f / width
        val padY = 2f / height
        val bounds = NormalizedRect(
            (rect.left / width - padX).coerceAtLeast(0f), (rect.top / height - padY).coerceAtLeast(0f),
            (rect.right / width + padX).coerceAtMost(1f), (rect.bottom / height + padY).coerceAtMost(1f),
        )
        if (bounds.right <= bounds.left || bounds.bottom <= bounds.top) return null
        return DetectedTextRegion(bounds, source)
    }
}
