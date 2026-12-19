package com.romm.androidtv.remotepad

import com.romm.androidtv.controller.LibretroPadState
import com.romm.androidtv.controller.config.CoreControllerProfiles
import com.romm.androidtv.controller.model.LogicalControl
import com.romm.androidtv.emulation.touch.DefaultTouchLayouts
import java.net.InetAddress
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class PadProtocolTest {
    private fun pad(mask: Int) = LibretroPadState(mask, 0, 0, 0, 0)

    @Test
    fun `state survives the round trip and bad input is rejected`() {
        val state = LibretroPadState(0x8101, -32767, 12, 0, 32767)
        assertThat(PadProtocol.decodeState(PadProtocol.encodeState(state))).isEqualTo(state)
        assertThat(PadProtocol.decodeState("S 1 2 3")).isNull()
        assertThat(PadProtocol.decodeState("S x 0 0 0 0")).isNull()
        assertThat(PadProtocol.decodeState("S 0 99999 0 0 0")!!.leftX).isEqualTo(32767)
    }

    @Test
    fun `only home network and Tailscale addresses count as private`() {
        listOf("192.168.178.64", "10.0.0.2", "127.0.0.1", "100.100.1.1", "fd7a:115c:a1e0::1", "fe80::1")
            .forEach { assertThat(PadProtocol.isPrivate(InetAddress.getByName(it))).describedAs(it).isTrue() }
        listOf("8.8.8.8", "100.128.0.1", "2a02:8108::1")
            .forEach { assertThat(PadProtocol.isPrivate(InetAddress.getByName(it))).describedAs(it).isFalse() }
    }

    @Test
    fun `buttons held while leaving a menu do not reach the game until released`() {
        val gate = PadInputGate()
        assertThat(gate.onState(0, pad(0b1000), gameplayActive = false).pressed).isEqualTo(0b1000)
        assertThat(gate.onState(0, pad(0b1000), gameplayActive = false).pressed).isZero()
        assertThat(gate.onState(0, pad(0b1001), gameplayActive = true).state.buttonsMask).isEqualTo(0b0001)
        assertThat(gate.onState(0, pad(0), gameplayActive = true).state.buttonsMask).isZero()
        assertThat(gate.onState(0, pad(0b1000), gameplayActive = true).state.buttonsMask).isEqualTo(0b1000)
    }

    @Test
    fun `menu confirm follows the console`() {
        assertThat(padMenuKeys(1 shl 8, "snes9x")).containsExactly(PadMenuKey.CONFIRM)
        assertThat(padMenuKeys(1, "pcsx_rearmed")).containsExactly(PadMenuKey.CONFIRM)
    }

    @Test
    fun `every console has a complete browser layout`() {
        DefaultTouchLayouts.all.map { CoreControllerProfiles.byCoreId(it.coreId)!! }.forEach { profile ->
            val json = padLayoutJson(profile) { it }
            assertThat(json).describedAs(profile.coreId).contains("\"k\":\"d\"").contains("\"k\":\"m\"").doesNotContain("\"b\":0,")
            val pad = DefaultTouchLayouts.forProfile(profile, dedicatedPadLayout(profile.coreId))
            assertThat(pad.controls).allMatch { it.opacity == 1f }
            assertThat(json.length).isLessThan(60_000)
        }
        assertThat(padMask(LogicalControl.BUTTON_A)).isEqualTo(1 shl 8)
    }
}
