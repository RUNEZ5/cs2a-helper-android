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
    private val stroke = 2f * density
    private val radius = 15f * density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val matrix = Matrix()
    private var gradient: SweepGradient? = null
    private val frame = Runnable { invalidateSelf() }

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        gradient = SweepGradient(
            bounds.exactCenterX(), bounds.exactCenterY(),
            intArrayOf(
                Color.rgb(68, 210, 255),
                Color.rgb(95, 116, 255),
                Color.rgb(190, 92, 255),
                Color.rgb(75, 235, 220),
                Color.rgb(68, 210, 255)
            ),
            floatArrayOf(0f, 0.25f, 0.52f, 0.78f, 1f)
        )
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val shader = gradient ?: return
        val angle = (SystemClock.uptimeMillis() % 6200L) * 360f / 6200f
        matrix.setRotate(angle, b.exactCenterX(), b.exactCenterY())
        shader.setLocalMatrix(matrix)
        paint.shader = shader
        paint.alpha = 245
        val rect = RectF(b).apply { inset(stroke / 2f, stroke / 2f) }
        canvas.drawRoundRect(rect, radius, radius, paint)
        scheduleSelf(frame, SystemClock.uptimeMillis() + 50L)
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
