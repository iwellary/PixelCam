package com.pixelcam.app.ui

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import android.view.View

/** SurfaceView, сохраняющий пропорции превью камеры в любой ориентации. */
class AutoFitSurfaceView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    SurfaceView(context, attrs) {

    private var longSide = 4
    private var shortSide = 3

    fun setAspectRatio(width: Int, height: Int) {
        longSide = maxOf(width, height)
        shortSide = minOf(width, height)
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = View.MeasureSpec.getSize(widthMeasureSpec)
        val maxHeight = View.MeasureSpec.getSize(heightMeasureSpec)
        val landscape = maxWidth > maxHeight
        val ratioWidth = if (landscape) longSide else shortSide
        val ratioHeight = if (landscape) shortSide else longSide
        if (maxWidth * ratioHeight <= maxHeight * ratioWidth) {
            setMeasuredDimension(maxWidth, maxWidth * ratioHeight / ratioWidth)
        } else {
            setMeasuredDimension(maxHeight * ratioWidth / ratioHeight, maxHeight)
        }
    }
}
