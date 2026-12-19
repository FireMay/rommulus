package com.romm.androidtv.emulation.touch

import com.romm.androidtv.controller.model.LogicalControl
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class JoystickCaptureTest {
    private val bounds = TouchBounds(100f, 100f, 100f, 100f)
    private val dpad = TouchHitRegion.Dpad(
        bounds, LogicalControl.DPAD_UP, LogicalControl.DPAD_DOWN, LogicalControl.DPAD_LEFT, LogicalControl.DPAD_RIGHT,
    )
    private val button = TouchHitRegion.Button(
        TouchBounds(300f, 100f, 40f, 40f), LogicalControl.BUTTON_A, TouchControlShape.CIRCLE,
    )
    private val capture = JoystickCapture()

    private fun press(vararg points: TrackedPoint) =
        resolveTouchGestureFrame(listOf(dpad, button), capture.apply(bounds, points.toList())).buttons

    private fun at(id: Long, x: Float, y: Float) = TrackedPoint(id, TouchPoint(x, y))

    @Test
    fun `thumb keeps steering far outside the stick without pressing other buttons`() {
        assertThat(press(at(1, 100f, 100f))).isEmpty()
        assertThat(press(at(1, 300f, 100f))).containsExactly(LogicalControl.DPAD_RIGHT)
        assertThat(capture.knob).isEqualTo(TouchPoint(1f, 0f))
        assertThat(press(at(1, 100f, -200f))).containsExactly(LogicalControl.DPAD_UP)
        assertThat(press(at(1, 200f, 200f)))
            .containsExactlyInAnyOrder(LogicalControl.DPAD_RIGHT, LogicalControl.DPAD_DOWN)
        assertThat(press()).isEmpty()
        assertThat(capture.knob).isNull()
    }

    @Test
    fun `second finger presses buttons while the stick is held`() {
        press(at(1, 100f, 100f))
        assertThat(press(at(1, 20f, 100f), at(2, 300f, 100f)))
            .containsExactlyInAnyOrder(LogicalControl.DPAD_LEFT, LogicalControl.BUTTON_A)
        assertThat(press(at(2, 300f, 100f))).containsExactly(LogicalControl.BUTTON_A)
    }

    @Test
    fun `finger that started elsewhere is not captured`() {
        press(at(1, 300f, 100f))
        press(at(1, 140f, 100f))
        assertThat(capture.knob).isNull()
    }

    @Test
    fun `without a stick pointers pass through unchanged`() {
        assertThat(capture.apply(null, listOf(at(1, 500f, 5f)))).containsExactly(TouchPoint(500f, 5f))
    }
}
