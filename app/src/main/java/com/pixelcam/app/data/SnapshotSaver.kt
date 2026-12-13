package com.pixelcam.app.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.pixelcam.app.net.Frame
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Сохраняет кадр в галерею (Pictures/PixelCam). Вызывать не из главного потока. */
object SnapshotSaver {

    fun save(context: Context, frame: Frame): Boolean {
        val source = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size) ?: return false
        val matrix = Matrix().apply { postRotate(frame.rotationDegrees.toFloat()) }
        val bitmap = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        val name = "PixelCam_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".jpg"
        return try {
            if (Build.VERSION.SDK_INT >= 29) saveModern(context, bitmap, name) else saveLegacy(context, bitmap, name)
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    private fun saveModern(context: Context, bitmap: Bitmap, name: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            // Значение MediaStore.MediaColumns.RELATIVE_PATH (Android 10+).
            put("relative_path", Environment.DIRECTORY_PICTURES + "/PixelCam")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        val saved = resolver.openOutputStream(uri)?.use { write(bitmap, it) } ?: false
        if (!saved) resolver.delete(uri, null, null)
        return saved
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(context: Context, bitmap: Bitmap, name: String): Boolean {
        val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val folder = File(pictures, "PixelCam")
        if (!folder.isDirectory && !folder.mkdirs()) return false
        val file = File(folder, name)
        val saved = file.outputStream().use { write(bitmap, it) }
        if (saved) MediaScannerConnection.scanFile(context, arrayOf(file.path), arrayOf("image/jpeg"), null)
        return saved
    }

    private fun write(bitmap: Bitmap, out: OutputStream): Boolean =
        bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
}
