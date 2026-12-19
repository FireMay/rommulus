package com.romm.androidtv.emulation.touch

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.hypot

/** Consoles whose own analog stick sits right beside the D-pad keep the cross. */
fun supportsJoystickDpad(coreId: String): Boolean = coreId != "mupen64plus_next"

/** A touched pointer with a stable identity while the finger stays down. */
data class TrackedPoint(val id: Long, val position: TouchPoint)

/**
 * Lets a thumb that started on the joystick wander anywhere, like on a real stick.
 * Held pointers are moved back onto the stick's rim, so the direction stays active
 * and the same thumb cannot press a neighbouring button by accident.
 */
class JoystickCapture {
    private var held: Long? = null
    private var known = emptySet<Long>()

    /** Knob position from -1 to 1 on both axes; null while the stick is released. */
    var knob: TouchPoint? = null
        private set

    fun apply(stick: TouchBounds?, pointers: List<TrackedPoint>): List<TouchPoint> {
        if (pointers.none { it.id == held }) held = null
        if (stick != null && held == null) {
            held = pointers.firstOrNull { it.id !in known && stick.normalized(it.position).length() <= GRAB_RADIUS }?.id
        }
        known = pointers.mapTo(mutableSetOf()) { it.id }
        knob = null
        return pointers.map { pointer ->
            if (stick == null || pointer.id != held) return@map pointer.position
            val raw = stick.normalized(pointer.position)
            val scale = 1f / maxOf(1f, raw.length())
            val limited = TouchPoint(raw.x * scale, raw.y * scale)
            knob = limited
            TouchPoint(
                stick.centerX + limited.x * stick.width / 2f,
                stick.centerY + limited.y * stick.height / 2f,
            )
        }
    }

    private fun TouchPoint.length() = hypot(x, y)

    private companion object {
        const val GRAB_RADIUS = 1.15f
    }
}

/** The D-pad drawn as a thumb stick: a thin ring with a bright knob that follows the thumb. */
@Composable
fun TouchJoystick(knob: TouchPoint?, opacity: Float, modifier: Modifier = Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    Canvas(modifier.fillMaxSize()) {
        val ring = size.minDimension / 2f
        val line = 2.dp.toPx()
        drawCircle(Color.Black.copy(alpha = opacity * 0.35f), ring - line / 2f)
        drawCircle(accent.copy(alpha = if (knob == null) 0.55f else 0.95f), ring - line / 2f, style = Stroke(line))
        val radius = ring * KNOB_SIZE
        val travel = ring - radius
        val at = center + Offset((knob?.x ?: 0f) * travel, (knob?.y ?: 0f) * travel)
        val light = lerp(Color.White, accent, 0.12f)
        val shade = lerp(Color.White, accent, if (knob == null) 0.3f else 0.45f)
        drawCircle(
            Brush.verticalGradient(
                listOf(light.copy(alpha = opacity), shade.copy(alpha = opacity)),
                startY = at.y - radius,
                endY = at.y + radius,
            ),
            radius,
            at,
        )
        drawCircle(Color.White.copy(alpha = opacity), radius - line, at, style = Stroke(line * 2f))
    }
}

private const val KNOB_SIZE = 0.43f
