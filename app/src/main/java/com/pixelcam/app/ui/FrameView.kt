package com.pixelcam.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** Показывает принятый кадр целиком, с поворотом и по центру. */
class FrameView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val drawMatrix = Matrix()
    private val bounds = RectF()
    private var bitmap: Bitmap? = null
    private var rotationDegrees = 0

    fun show(frame: Bitmap, rotation: Int) {
        bitmap = frame
        rotationDegrees = rotation
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val image = bitmap ?: return
        drawMatrix.reset()
        drawMatrix.postTranslate(-image.width / 2f, -image.height / 2f)
        drawMatrix.postRotate(rotationDegrees.toFloat())
        bounds.set(0f, 0f, image.width.toFloat(), image.height.toFloat())
        drawMatrix.mapRect(bounds)
        val scale = minOf(width / bounds.width(), height / bounds.height())
        drawMatrix.postScale(scale, scale)
        drawMatrix.postTranslate(width / 2f, height / 2f)
        canvas.drawBitmap(image, drawMatrix, paint)
    }
}
