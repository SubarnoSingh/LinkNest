package com.linknest.app.data.metadata

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Keeps a downscaled copy of each preview image on the device, so previews work offline and
 * survive sites such as Instagram whose image URLs expire after a few days.
 */
class PreviewImageStore(
    private val directory: File,
    private val download: suspend (String) -> Result<ByteArray>
) {
    private val memory = object : LruCache<String, ImageBitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    fun cached(url: String): ImageBitmap? = memory[url]

    suspend fun load(url: String): ImageBitmap? = memory[url] ?: withContext(Dispatchers.IO) {
        val file = File(directory, fileName(url))
        val bitmap = runCatching { file.readBytes() }.getOrNull()?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            ?: download(url).getOrNull()?.let { bytes ->
                runCatching { decodeScaled(bytes) }.getOrNull()?.also { save(it, file) }
            }
        bitmap?.asImageBitmap()?.also { memory.put(url, it) }
    }

    /** Removes images that no saved link uses any more. */
    suspend fun prune(usedUrls: List<String>) = withContext(Dispatchers.IO) {
        val used = usedUrls.mapTo(mutableSetOf(), ::fileName)
        directory.listFiles().orEmpty().filter { it.name !in used }.forEach { it.delete() }
    }

    private fun decodeScaled(bytes: ByteArray): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val longestSide = maxOf(options.outWidth, options.outHeight)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (longestSide / (options.inSampleSize * 2) >= MAX_SIDE) options.inSampleSize *= 2
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val ratio = MAX_SIDE.toFloat() / maxOf(bitmap.width, bitmap.height)
        if (ratio >= 1f) return bitmap
        return bitmap.scale((bitmap.width * ratio).toInt().coerceAtLeast(1), (bitmap.height * ratio).toInt().coerceAtLeast(1))
    }

    private fun save(bitmap: Bitmap, file: File) {
        // Failing to store only costs a re-download later. Write then rename so readers never see half a file.
        runCatching {
            directory.mkdirs()
            val temporary = File.createTempFile("preview", null, directory)
            @Suppress("DEPRECATION") // WEBP_LOSSY needs API 30; this keeps transparency on API 26+.
            temporary.outputStream().use { bitmap.compress(Bitmap.CompressFormat.WEBP, 85, it) }
            temporary.renameTo(file)
        }
    }

    private fun fileName(url: String): String =
        MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val MAX_SIDE = 960
    }
}
