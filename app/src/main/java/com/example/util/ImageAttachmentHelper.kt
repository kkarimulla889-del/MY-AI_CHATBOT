package com.example.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Log
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

private const val TAG = "ImageAttachmentHelper"
private const val MAX_IMAGE_DIMENSION = 1280
private const val JPEG_QUALITY = 85

object ImageAttachmentHelper {
    suspend fun savePickedImage(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        try {
            val bitmap = decodeScaledBitmapFromUri(context, uri) ?: return@withContext null
            val dir = File(context.filesDir, "attachments").apply { mkdirs() }
            val outFile = File(dir, "img_${UUID.randomUUID()}.jpg")
            FileOutputStream(outFile).use { stream ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
            }
            bitmap.recycle()
            outFile.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist picked image", e)
            null
        }
    }

    suspend fun loadBitmapFromPath(path: String?): Bitmap? = withContext(Dispatchers.IO) {
        if (path.isNullOrBlank()) return@withContext null
        try {
            val file = File(path)
            if (!file.exists()) return@withContext null
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decode image from $path", e)
            null
        }
    }

    fun deleteFileQuietly(path: String?) {
        if (path.isNullOrBlank()) return
        try {
            File(path).delete()
        } catch (_: Exception) {
        }
    }

    private fun decodeScaledBitmapFromUri(context: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        val origWidth = bounds.outWidth
        val origHeight = bounds.outHeight
        if (origWidth <= 0 || origHeight <= 0) return null

        var sampleSize = 1
        while (origWidth / sampleSize > MAX_IMAGE_DIMENSION * 2 ||
            origHeight / sampleSize > MAX_IMAGE_DIMENSION * 2
        ) {
            sampleSize *= 2
        }

        val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        } ?: return null

        val maxSide = maxOf(decoded.width, decoded.height)
        if (maxSide <= MAX_IMAGE_DIMENSION) {
            return decoded
        }

        val scaleFactor = MAX_IMAGE_DIMENSION.toFloat() / maxSide.toFloat()
        val targetW = (decoded.width * scaleFactor).toInt().coerceAtLeast(1)
        val targetH = (decoded.height * scaleFactor).toInt().coerceAtLeast(1)
        val scaled = decoded.scale(targetW, targetH, filter = true)
        if (scaled != decoded) {
            decoded.recycle()
        }
        return scaled
    }
}
