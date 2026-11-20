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
}

/** Resolves either a raster image asset or a rendered page from a retained source PDF. */
internal object EditableImageAssetStore {
    fun decode(image: ImageObject, maxDimension: Int = 1800): Bitmap? = when (val page = image.sourcePdfPageIndex) {
        null -> ImageAssetStore.decodeForPreview(image.assetPath, maxDimension)
        else -> PdfPageStore.render(File(image.assetPath), page, maxDimension)
    }
}
