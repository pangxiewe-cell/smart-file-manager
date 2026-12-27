package me.insitu.files.core.ui.component

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.io.InputStream

private const val CACHE_SIZE_BYTES = 16 * 1024 * 1024

/** In-memory thumbnail cache keyed by path + requested edge; never touches network or external services. */
internal val localImageLruCache: LruCache<String, ImageBitmap> =
    object : LruCache<String, ImageBitmap>(CACHE_SIZE_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            return (value.width * value.height * 4).coerceAtLeast(1)
        }
    }

internal fun computeInSampleSize(width: Int, height: Int, maxEdgePx: Int): Int {
    if (width <= 0 || height <= 0 || maxEdgePx <= 0) return 1
    var sample = 1
    while (maxOf(width, height) / sample > maxEdgePx && sample < 128) {
        sample *= 2
    }
    return sample.coerceAtLeast(1)
}

internal fun isLocalImageReadable(path: String): Boolean {
    if (path.isBlank() || path.startsWith("content://")) return false
    return runCatching {
        val file = File(path)
        file.isFile && file.canRead() && file.length() > 0L
    }.getOrDefault(false)
}

/** Decodes a downsampled local bitmap with max edge <= maxEdgePx * 2 safety bound. Caller must run on Dispatchers.IO. */
internal fun decodeLocalImageBitmap(path: String, maxEdgePx: Int): ImageBitmap? {
    if (!isLocalImageReadable(path)) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxEdgePx)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeFile(path, options)?.asImageBitmap()
    }.getOrNull()
}

/** Decodes a downsampled content:// image via ContentResolver streams. Caller must run on Dispatchers.IO. */
internal fun decodeContentImageBitmap(context: Context, uriString: String, maxEdgePx: Int): ImageBitmap? {
    return runCatching {
        val uri = Uri.parse(uriString)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openContentStream(context, uri)?.use { stream: InputStream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxEdgePx)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        openContentStream(context, uri)?.use { stream: InputStream ->
            BitmapFactory.decodeStream(stream, null, options)?.asImageBitmap()
        }
    }.getOrNull()
}

private fun openContentStream(context: Context, uri: Uri): InputStream? {
    return context.contentResolver.openInputStream(uri)
}
