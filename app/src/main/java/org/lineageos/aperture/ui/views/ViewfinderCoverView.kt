/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.aperture.ui.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.view.isVisible

/**
 * Covers the viewfinder while the camera is reconfigured, moving the last frame to its new
 * place and fading out once the new stream is running.
 */
class ViewfinderCoverView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private var snapshot: Bitmap? = null
    private val snapshotSrc = Rect()
    private val fromRect = RectF()
    private val toRect = RectF()
    private val boundsRect = RectF()
    private val drawRect = RectF()
    private var progress = 1f

    private var moveAnimator: ValueAnimator? = null

    /**
     * Whether the cover is fully shown and not about to fade out.
     */
    var isHolding = false
        private set

    init {
        setBackgroundColor(Color.BLACK)
    }

    /**
     * Show a plain black cover.
     */
    fun showBlack() {
        reset()
        snapshot = null
        invalidate()
    }

    /**
     * Show [bitmap]'s [src] region drawn at [rect].
     */
    fun showSnapshot(bitmap: Bitmap?, src: Rect, rect: RectF) {
        reset()
        snapshot = bitmap
        snapshotSrc.set(src)
        fromRect.set(rect)
        toRect.set(rect)
        progress = 1f
        invalidate()
    }

    /**
     * Move the snapshot so it fills [rect].
     * @return the duration of the move in milliseconds
     */
    fun moveTo(rect: RectF): Long {
        if (snapshot == null || snapshotSrc.isEmpty) {
            return 0L
        }

        currentRect(fromRect)
        toRect.set(rect)
        if (fromRect == toRect) {
            return 0L
        }

        moveAnimator?.cancel()
        moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MOVE_DURATION
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }

        return MOVE_DURATION
    }

    /**
     * Fade the cover out after [delay] milliseconds.
     */
    fun hide(delay: Long = 0L) {
        if (!isVisible) {
            return
        }

        isHolding = false
        animate().cancel()
        animate().alpha(0f).setStartDelay(delay).setDuration(FADE_DURATION).withEndAction {
            isVisible = false
            moveAnimator?.cancel()
            snapshot = null
        }.start()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val bitmap = snapshot
        if (bitmap == null || snapshotSrc.isEmpty) {
            return
        }

        currentRect(boundsRect)
        fill(boundsRect, drawRect)
        canvas.save()
        canvas.clipRect(boundsRect)
        canvas.drawBitmap(bitmap, snapshotSrc, drawRect, paint)
        canvas.restore()
    }

    private fun reset() {
        animate().cancel()
        animate().startDelay = 0L
        moveAnimator?.cancel()
        alpha = 1f
        isVisible = true
        isHolding = true
    }

    private fun currentRect(out: RectF) {
        out.set(
            lerp(fromRect.left, toRect.left),
            lerp(fromRect.top, toRect.top),
            lerp(fromRect.right, toRect.right),
            lerp(fromRect.bottom, toRect.bottom),
        )
    }

    private fun lerp(from: Float, to: Float) = from + (to - from) * progress

    private fun fill(bounds: RectF, out: RectF) {
        val aspect = snapshotSrc.width().toFloat() / snapshotSrc.height()
        var width = bounds.width()
        var height = width / aspect
        if (height < bounds.height()) {
            height = bounds.height()
            width = height * aspect
        }

        out.set(
            bounds.centerX() - width / 2f,
            bounds.centerY() - height / 2f,
            bounds.centerX() + width / 2f,
            bounds.centerY() + height / 2f,
        )
    }

    companion object {
        private const val MOVE_DURATION = 300L
        private const val FADE_DURATION = 250L
    }
}
