/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.aperture.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Paints black around [hole], hiding the parts of a zoomed SurfaceView preview that would
 * otherwise spill out of the viewfinder area.
 */
class ViewfinderMaskView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    private val paint = Paint().apply { color = Color.BLACK }
    private val hole = RectF()
    private var hasHole = false

    fun setHole(rect: RectF?) {
        if (rect == null) {
            if (!hasHole) return
            hasHole = false
        } else {
            if (hasHole && hole == rect) return
            hole.set(rect)
            hasHole = true
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!hasHole) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (hole.top > 0f) canvas.drawRect(0f, 0f, w, hole.top, paint)
        if (hole.bottom < h) canvas.drawRect(0f, hole.bottom, w, h, paint)
        if (hole.left > 0f) canvas.drawRect(0f, hole.top, hole.left, hole.bottom, paint)
        if (hole.right < w) canvas.drawRect(hole.right, hole.top, w, hole.bottom, paint)
    }
}
