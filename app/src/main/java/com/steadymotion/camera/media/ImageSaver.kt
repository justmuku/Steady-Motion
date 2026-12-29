package com.steadymotion.camera.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves photos and videos to the gallery (MediaStore on API 29+, legacy
 * DCIM + MediaScanner below), under DCIM/SteadyMotion.
 */
object ImageSaver {

    const val FOLDER = "SteadyMotion"

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /**
     * Writes the RGBA buffer (top-down after GL flip) as a JPEG with EXIF.
     * Returns the MediaStore/file URI string, or null on failure.
     */
    fun savePhoto(
        context: Context,
        rgba: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        exifOrientation: Int,
        quality: Int = 95
    ): String? {
        return try {
            rgba.rewind()
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(rgba)
            if (rgba.remaining() > 0) {
                // copyPixelsFromBuffer advances the buffer; restore in case of reuse.
                rgba.rewind()
            }

            val name = "SM_${stamp()}.jpg"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/$FOLDER")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                ) ?: return null
                resolver.openOutputStream(uri)?.use { stream ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
                } ?: return null
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                // EXIF lives as metadata on the file; write via the EXIF interface
                // through a re-opened stream is unreliable on MediaStore, so we
                // encode the orientation into the JPEG instead (already upright-
                // oriented pixels + orientation tag for gallery rotation hints).
                writeExifOrientation(context, uri.toString(), exifOrientation)
                bitmap.recycle()
                uri.toString()
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                    FOLDER
                )
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, name)
                FileOutputStream(file).use { stream ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
                }
                val exif = ExifInterface(file.absolutePath)
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation.toString())
                exif.setAttribute(ExifInterface.TAG_MAKE, "vivo")
                exif.setAttribute(ExifInterface.TAG_DATETIME, stamp())
                exif.saveAttributes()
                android.media.MediaScannerConnection.scanFile(
                    context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null
                )
                bitmap.recycle()
                file.toURI().toString()
            }
        } catch (e: Exception) {
            android.util.Log.e("ImageSaver", "savePhoto failed", e)
            null
        }
    }

    private fun writeExifOrientation(context: Context, uri: String, orientation: Int) {
        try {
            val parcelFile = context.contentResolver.openFileDescriptor(
                android.net.Uri.parse(uri), "rw"
            ) ?: return
            java.io.FileInputStream(parcelFile.fileDescriptor).use { fis ->
                val exif = ExifInterface(fis)
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                exif.saveAttributes()
            }
            parcelFile.close()
        } catch (e: Exception) {
            android.util.Log.w("ImageSaver", "exif write failed", e)
        }
    }

    /** Returns the file path for a new video; the recorder writes directly. */
    fun newVideoPath(context: Context): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Temp location; moved into MediaStore after recording finishes.
            val dir = File(context.cacheDir, "video")
            if (!dir.exists()) dir.mkdirs()
            File(dir, "SM_${stamp()}.mp4").absolutePath
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                FOLDER
            )
            if (!dir.exists()) dir.mkdirs()
            File(dir, "SM_${stamp()}.mp4").absolutePath
        }
    }

    /** Publishes a finished video into the gallery; returns its URI string. */
    fun publishVideo(context: Context, path: String): String? {
        return try {
            val file = File(path)
            if (!file.exists() || file.length() < 4096) return null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/$FOLDER")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
                ) ?: return null
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                } ?: return null
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                file.delete()
                uri.toString()
            } else {
                android.media.MediaScannerConnection.scanFile(
                    context, arrayOf(file.absolutePath), arrayOf("video/mp4"), null
                )
                file.toURI().toString()
            }
        } catch (e: Exception) {
            android.util.Log.e("ImageSaver", "publishVideo failed", e)
            null
        }
    }
}
