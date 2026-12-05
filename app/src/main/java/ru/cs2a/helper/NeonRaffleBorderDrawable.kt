package ru.cs2a.helper

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.os.SystemClock

/** Animated neon outline for raffle rows. */
class NeonRaffleBorderDrawable(density: Float) : Drawable() {
    private val stroke = 1.8f * density
    private val radius = 13f * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5.2f * density
        maskFilter = android.graphics.BlurMaskFilter(7f * density, android.graphics.BlurMaskFilter.Blur.NORMAL)
    }
    private val matrix = Matrix()
    private var gradient: SweepGradient? = null
    private val frame = Runnable { invalidateSelf() }

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        gradient = SweepGradient(bounds.exactCenterX(), bounds.exactCenterY(),
            intArrayOf(Color.TRANSPARENT, Color.rgb(67,117,255), Color.rgb(183,89,255), Color.rgb(77,220,255), Color.TRANSPARENT),
            floatArrayOf(0f, 0.28f, 0.56f, 0.78f, 1f))
    }
    override fun draw(canvas: Canvas) {
        val b = bounds
        val shader = gradient ?: return
        val angle = (SystemClock.uptimeMillis() % 5200L) * 360f / 5200f
        matrix.setRotate(angle, b.exactCenterX(), b.exactCenterY())
        shader.setLocalMatrix(matrix)
        paint.shader = shader
        glow.shader = shader
        val rect = RectF(b).apply { inset(stroke, stroke) }
        canvas.drawRoundRect(rect, radius, radius, glow)
        canvas.drawRoundRect(rect, radius, radius, paint)
        scheduleSelf(frame, SystemClock.uptimeMillis() + 32L)
    }
    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        if (!visible) unscheduleSelf(frame)
        val changed = super.setVisible(visible, restart)
        if (visible) invalidateSelf()
        return changed
    }
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}
