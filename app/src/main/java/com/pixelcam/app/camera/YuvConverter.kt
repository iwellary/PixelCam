package com.pixelcam.app.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import java.io.ByteArrayOutputStream

/** Переводит кадр YUV_420_888 в JPEG. Буферы переиспользуются между кадрами. */
class YuvConverter {
    private var nv21 = ByteArray(0)
    private var row = ByteArray(0)
    private val output = ByteArrayOutputStream()

    fun toJpeg(image: Image, quality: Int): ByteArray {
        val width = image.width
        val height = image.height
        val size = width * height * 3 / 2
        if (nv21.size != size) nv21 = ByteArray(size)

        val planes = image.planes
        copyPlane(planes[0], width, height, 0, 1)
        // NV21: после яркости идут пары V, U.
        copyPlane(planes[2], width / 2, height / 2, width * height, 2)
        copyPlane(planes[1], width / 2, height / 2, width * height + 1, 2)

        output.reset()
        YuvImage(nv21, ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), quality, output)
        return output.toByteArray()
    }

    private fun copyPlane(plane: Image.Plane, width: Int, height: Int, offset: Int, step: Int) {
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val length = (width - 1) * pixelStride + 1
        if (row.size < length) row = ByteArray(length)
        var out = offset
        for (y in 0 until height) {
            buffer.position(y * rowStride)
            buffer.get(row, 0, length)
            var x = 0
            for (i in 0 until width) {
                nv21[out] = row[x]
                out += step
                x += pixelStride
            }
        }
    }
}
