package ru.cs2a.helper

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.SystemClock
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Animated warp-speed starfield. Stars start near the vanishing point,
 * accelerate visually towards the screen edges, and leave short light trails.
 */
class StarfieldDrawable : Drawable() {
    private data class Star(
        var directionX: Float,
        var directionY: Float,
        var depth: Float,
        val speed: Float,
        val phase: Float
    )

    private val random = Random(240519)
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val stars = MutableList(175) { createStar(randomDepth = random.nextFloat()) }
    private var lastFrame = 0L
    private val frame = Runnable { invalidateSelf() }

    private fun createStar(randomDepth: Float = 1f): Star {
        var dx = random.nextFloat() * 2f - 1f
        var dy = random.nextFloat() * 2f - 1f
        val length = hypot(dx, dy).coerceAtLeast(0.001f)
        dx /= length
        dy /= length
        return Star(
            directionX = dx,
            directionY = dy,
            depth = 0.08f + randomDepth * 0.92f,
            speed = 0.28f + random.nextFloat() * 0.62f,
            phase = random.nextFloat() * 6.28f
        )
    }

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        backgroundPaint.shader = LinearGradient(
            0f, 0f, bounds.width().toFloat(), bounds.height().toFloat(),
            intArrayOf(Color.rgb(4, 7, 20), Color.rgb(10, 17, 39), Color.rgb(5, 10, 27)),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        lastFrame = 0L
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val now = SystemClock.uptimeMillis()
        val delta = if (lastFrame == 0L) 0.016f
            else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrame = now

        canvas.drawRect(b, backgroundPaint)
        val centerX = b.exactCenterX()
        val centerY = b.exactCenterY()
        val maxDistance = hypot(b.width().toFloat(), b.height().toFloat()) * 0.78f

        for (star in stars) {
            val oldDepth = star.depth
            star.depth -= star.speed * delta
            if (star.depth <= 0.035f) {
                val replacement = createStar()
                star.directionX = replacement.directionX
                star.directionY = replacement.directionY
                star.depth = 1f
                continue
            }

            val oldScale = (1f - oldDepth).coerceAtLeast(0f)
            val newScale = (1f - star.depth).coerceAtLeast(0f)
            val oldX = centerX + star.directionX * maxDistance * oldScale
            val oldY = centerY + star.directionY * maxDistance * oldScale
            val x = centerX + star.directionX * maxDistance * newScale
            val y = centerY + star.directionY * maxDistance * newScale
            val size = (0.55f + newScale * 3.2f).coerceAtMost(4.2f)
            val alpha = (55f + newScale * 195f).toInt().coerceIn(0, 245)
            val twinkle = 0.82f + 0.18f * kotlin.math.sin(now / 430f + star.phase)
            val finalAlpha = (alpha * twinkle).toInt().coerceIn(0, 245)

            if (newScale > 0.035f) {
                trailPaint.color = Color.argb((finalAlpha * 0.78f).toInt(), 112, 190, 255)
                trailPaint.strokeWidth = (0.6f + newScale * 2.4f).coerceAtMost(3.2f)
                canvas.drawLine(oldX, oldY, x, y, trailPaint)
            }
            starPaint.color = Color.argb(finalAlpha, 218, 239, 255)
            canvas.drawCircle(x, y, size, starPaint)
        }
        scheduleSelf(frame, now + 16L)
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        if (!visible) unscheduleSelf(frame)
        val changed = super.setVisible(visible, restart)
        if (visible) {
            lastFrame = 0L
            invalidateSelf()
        }
        return changed
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.OPAQUE
}
