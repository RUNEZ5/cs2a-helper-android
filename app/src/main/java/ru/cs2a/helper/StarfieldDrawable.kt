package ru.cs2a.helper

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Decorative animated night-sky background.
 * It only draws behind the existing UI and has no interaction with app state.
 */
class StarfieldDrawable : Drawable() {
    private data class Star(
        val x: Float,
        val y: Float,
        val radius: Float,
        val phase: Float,
        val speed: Float,
        val drift: Float,
        val bright: Boolean
    )

    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1f
        strokeCap = Paint.Cap.ROUND
    }
    private val stars = List(92) { index ->
        val random = Random(index * 7919 + 41)
        Star(
            x = random.nextFloat(),
            y = random.nextFloat(),
            radius = 0.55f + random.nextFloat() * if (index % 11 == 0) 1.65f else 0.9f,
            phase = random.nextFloat() * (2f * PI.toFloat()),
            speed = 0.55f + random.nextFloat() * 1.15f,
            drift = 0.5f + random.nextFloat() * 1.1f,
            bright = index % 11 == 0
        )
    }
    private val frame = Runnable { invalidateSelf() }

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        backgroundPaint.shader = LinearGradient(
            0f, 0f, bounds.width().toFloat(), bounds.height().toFloat(),
            intArrayOf(Color.rgb(7, 12, 27), Color.rgb(13, 20, 42), Color.rgb(8, 15, 32)),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val now = SystemClock.uptimeMillis() / 1000f
        canvas.drawRect(b, backgroundPaint)

        val w = b.width().toFloat()
        val h = b.height().toFloat()
        stars.forEach { star ->
            val twinkle = (0.5f + 0.5f * sin(now * star.speed + star.phase)).coerceIn(0f, 1f)
            val alpha = (35f + twinkle * if (star.bright) 205f else 115f).toInt().coerceIn(0, 245)
            val driftX = sin(now * 0.12f + star.phase) * star.drift
            val driftY = sin(now * 0.09f + star.phase * 1.7f) * star.drift
            val x = b.left + star.x * w + driftX
            val y = b.top + star.y * h + driftY

            glowPaint.color = Color.argb((alpha * 0.18f).toInt(), 91, 174, 255)
            canvas.drawCircle(x, y, star.radius * if (star.bright) 4.2f else 2.8f, glowPaint)

            starPaint.color = Color.argb(alpha, 205, 229, 255)
            canvas.drawCircle(x, y, star.radius, starPaint)

            if (star.bright && twinkle > 0.72f) {
                val flareAlpha = ((twinkle - 0.72f) * 650f).toInt().coerceIn(0, 150)
                linePaint.color = Color.argb(flareAlpha, 165, 215, 255)
                canvas.drawLine(x - star.radius * 3.2f, y, x + star.radius * 3.2f, y, linePaint)
                canvas.drawLine(x, y - star.radius * 3.2f, x, y + star.radius * 3.2f, linePaint)
            }
        }
        scheduleSelf(frame, SystemClock.uptimeMillis() + 48L)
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
    override fun getOpacity(): Int = android.graphics.PixelFormat.OPAQUE
}
