package com.romm.androidtv.remotepad

import com.romm.androidtv.controller.LibretroPadMapper
import com.romm.androidtv.controller.config.CoreControllerProfile
import com.romm.androidtv.controller.model.GamepadSnapshot
import com.romm.androidtv.controller.model.LogicalControl
import com.romm.androidtv.emulation.touch.DefaultTouchLayouts
import com.romm.androidtv.emulation.touch.NormalizedSize
import com.romm.androidtv.emulation.touch.ResolvedTouchControl
import com.romm.androidtv.emulation.touch.TOUCH_LAYOUT_SCHEMA_VERSION
import com.romm.androidtv.emulation.touch.TouchControlDefinition
import com.romm.androidtv.emulation.touch.TouchControlShape
import com.romm.androidtv.emulation.touch.TouchLayoutOverride
import com.romm.androidtv.emulation.touch.TouchLayoutOverrideDocument
import com.romm.androidtv.emulation.touch.resolve
import com.romm.androidtv.emulation.touch.supportsJoystickDpad

/** Describes the console's default touch layout for the browser pad. */
internal fun padLayoutJson(profile: CoreControllerProfile, localize: (String) -> String): String =
    DefaultTouchLayouts.forProfile(profile).controls.filter { it.visible }.joinToString(",", "[", "]") { control ->
        val place = "\"x\":${control.center.x},\"y\":${control.center.y}," +
            "\"w\":${control.size.width},\"h\":${control.size.height}"
        when (val resolved = control.resolve(profile)) {
            is ResolvedTouchControl.Button -> {
                val label = localize(resolved.definition.displayLabel ?: resolved.descriptor.label)
                val round = resolved.definition.shape == TouchControlShape.CIRCLE
                "{\"k\":\"b\",$place,\"b\":${padMask(resolved.descriptor.target)}," +
                    "\"l\":\"${escape(label)}\",\"c\":$round}"
            }
            is ResolvedTouchControl.Dpad ->
                "{\"k\":\"d\",$place,\"u\":${padMask(resolved.up.target)},\"n\":${padMask(resolved.down.target)}," +
                    "\"e\":${padMask(resolved.left.target)},\"r\":${padMask(resolved.right.target)}," +
                    "\"j\":${supportsJoystickDpad(profile.coreId)}}"
            is ResolvedTouchControl.Stick ->
                "{\"k\":\"s\",$place,\"a\":${if (resolved.xAxis.target == LogicalControl.AXIS_RX) 2 else 0}}"
            is ResolvedTouchControl.Menu -> "{\"k\":\"m\",$place}"
        }
    }

/**
 * In-game layouts stay small and see-through so the picture remains visible. A
 * dedicated controller has no picture to protect: larger face buttons, fully opaque.
 */
internal fun dedicatedPadLayout(coreId: String): TouchLayoutOverrideDocument? {
    val layout = DefaultTouchLayouts.forCore(coreId) ?: return null
    return TouchLayoutOverrideDocument(
        schemaVersion = TOUCH_LAYOUT_SCHEMA_VERSION,
        layoutId = layout.layoutId,
        coreId = coreId,
        controls = layout.controls.associate { control ->
            val faceButton = control is TouchControlDefinition.Button &&
                control.shape == TouchControlShape.CIRCLE && control.size.width > 0.07f
            control.visualId to TouchLayoutOverride(
                size = if (faceButton) {
                    NormalizedSize(control.size.width * 1.25f, control.size.height * 1.25f)
                } else {
                    null
                },
                opacity = 1f,
            )
        },
    )
}

/** The RetroPad bit a button control sets, or 0 for controls without one. */
internal fun padMask(control: LogicalControl): Int {
    if (control.type != LogicalControl.Type.BUTTON) return 0
    val buttons = FloatArray(16).also { it[control.index] = 1f }
    return LibretroPadMapper.map(GamepadSnapshot(buttons = buttons, axes = FloatArray(6))).buttonsMask
}

private fun escape(text: String): String = buildString {
    text.forEach { char ->
        if (char == '"' || char == '\\' || char < ' ' || char == '<') append("\\u%04x".format(char.code)) else append(char)
    }
}
