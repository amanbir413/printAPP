package com.tonerprint

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

internal object ImageAssetStore {
    data class Dimensions(val width: Int, val height: Int)
    private val previewCache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun copyFromUri(uri: Uri, resolver: ContentResolver, assetsDirectory: File): File {
        if (!assetsDirectory.exists()) check(assetsDirectory.mkdirs()) { "Could not create image storage." }
        val target = File(assetsDirectory, "${UUID.randomUUID()}.image")
        val partial = File(assetsDirectory, "${target.name}.partial")
        try {
            resolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Could not open the selected image." }
                FileOutputStream(partial).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            check(partial.renameTo(target)) { "Could not save the selected image." }
            return target
        } catch (error: Exception) {
            partial.delete()
            target.delete()
            throw error
        }
    }

    fun dimensions(file: File): Dimensions {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        require(options.outWidth > 0 && options.outHeight > 0) { "Unsupported or damaged image." }
        return Dimensions(options.outWidth, options.outHeight)
    }

    fun decodeForPreview(path: String, maxDimension: Int = 1800): Bitmap? {
        val cacheKey = "$path@$maxDimension"
        previewCache.get(cacheKey)?.let { return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longestSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (longestSide / sample > maxDimension) sample *= 2
        val decoded = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 })
        if (decoded != null) previewCache.put(cacheKey, decoded)
        return decoded
    }

    /**
     * Decodes only the cropped region at the target print resolution using BitmapRegionDecoder
     * when supported, avoiding full-image allocations and preview cache eviction.
     */
    fun decodeRegionForPrint(
        path: String,
        crop: CropRect,
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidthPx: Int,
        targetHeightPx: Int,
        maxDimension: Int = 6000,
    ): Bitmap? {
        val file = File(path)
        if (!file.isFile) return null
        val safeW = sourceWidth.coerceAtLeast(1)
        val safeH = sourceHeight.coerceAtLeast(1)
        val cropBounds = crop.pixelBounds(safeW, safeH)
        val isFullImage = cropBounds.left == 0 && cropBounds.top == 0 &&
            cropBounds.right == safeW && cropBounds.bottom == safeH
        val cappedTargetW = targetWidthPx.coerceIn(1, maxDimension)
        val cappedTargetH = targetHeightPx.coerceIn(1, maxDimension)
        var sample = 1
        while (cropBounds.width / (sample * 2) >= cappedTargetW &&
            cropBounds.height / (sample * 2) >= cappedTargetH
        ) {
            sample *= 2
        }
        while (maxOf(cropBounds.width, cropBounds.height) / sample > maxDimension) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        if (isFullImage) {
            return BitmapFactory.decodeFile(path, options)
        }
        val regionRect = android.graphics.Rect(cropBounds.left, cropBounds.top, cropBounds.right, cropBounds.bottom)
        val regionBitmap = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    android.graphics.BitmapRegionDecoder.newInstance(pfd)?.let { decoder ->
                        try {
                            decoder.decodeRegion(regionRect, options)
                        } finally {
                            decoder.recycle()
                        }
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                android.graphics.BitmapRegionDecoder.newInstance(path, false)?.let { decoder ->
                    try {
                        decoder.decodeRegion(regionRect, options)
                    } finally {
                        decoder.recycle()
                    }
                }
            }
        }.getOrNull()
        if (regionBitmap != null) return regionBitmap

        // Fallback for image formats not supported by BitmapRegionDecoder.
        val full = BitmapFactory.decodeFile(path, options) ?: return null
        return try {
            val sx = full.width.toFloat() / safeW
            val sy = full.height.toFloat() / safeH
            val l = (cropBounds.left * sx).toInt().coerceIn(0, full.width - 1)
            val t = (cropBounds.top * sy).toInt().coerceIn(0, full.height - 1)
            val w = ((cropBounds.width * sx).toInt()).coerceIn(1, full.width - l)
            val h = ((cropBounds.height * sy).toInt()).coerceIn(1, full.height - t)
            val cropped = Bitmap.createBitmap(full, l, t, w, h)
            if (cropped !== full && !full.isRecycled) full.recycle()
            cropped
        } catch (error: Throwable) {
            if (!full.isRecycled) full.recycle()
            null
        }
    }
}

/** Resolves either a raster image asset or a rendered page from a retained source PDF. */
internal object EditableImageAssetStore {
    fun decode(image: ImageObject, maxDimension: Int = 1800): Bitmap? = when (val page = image.sourcePdfPageIndex) {
        null -> ImageAssetStore.decodeForPreview(image.assetPath, maxDimension)
        else -> PdfPageStore.render(File(image.assetPath), page, maxDimension)
    }
}
