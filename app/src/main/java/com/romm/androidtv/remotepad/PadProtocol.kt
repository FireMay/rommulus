package com.romm.androidtv.remotepad

import com.romm.androidtv.controller.LibretroPadState
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Wire format between a phone and the device running the game.
 *
 * Phone to player: `S mask lx ly rx ry` carries the complete pad state, so a
 * lost or repeated message can never leave a button stuck. `M` is the menu key.
 *
 * Player to phone: `W|player|coreId|token|name`, `L|layout json` (browser pad),
 * `P|0` or `P|1` (menu open) and `F` (no free player).
 */
internal object PadProtocol {
    const val DEFAULT_PORT = 47820
    const val DISCOVERY_PORT = 47821
    const val DISCOVERY_REQUEST = "ROMMULUS-PAD?1"
    private const val DISCOVERY_REPLY = "ROMMULUS-PAD!1"
    private const val ANALOG_LIMIT = 32767

    fun encodeState(state: LibretroPadState): String =
        "S ${state.buttonsMask} ${state.leftX} ${state.leftY} ${state.rightX} ${state.rightY}"

    fun decodeState(message: String): LibretroPadState? {
        val parts = message.split(' ')
        if (parts.size != 6 || parts[0] != "S") return null
        val values = parts.drop(1).map { it.toIntOrNull() ?: return null }
        fun axis(index: Int) = values[index].coerceIn(-ANALOG_LIMIT, ANALOG_LIMIT)
        return LibretroPadState(values[0] and 0xffff, axis(1), axis(2), axis(3), axis(4))
    }

    data class Welcome(val player: Int, val coreId: String, val token: String, val name: String)

    fun encodeWelcome(welcome: Welcome): String =
        "W|${welcome.player}|${welcome.coreId}|${welcome.token}|${clean(welcome.name)}"

    fun decodeWelcome(message: String): Welcome? {
        val parts = message.split('|')
        if (parts.size != 5 || parts[0] != "W") return null
        return Welcome(parts[1].toIntOrNull() ?: return null, parts[2], parts[3], parts[4])
    }

    data class Announcement(val port: Int, val deviceId: String, val name: String)

    fun encodeAnnouncement(value: Announcement): String =
        "$DISCOVERY_REPLY|${value.port}|${value.deviceId}|${clean(value.name)}"

    fun decodeAnnouncement(message: String): Announcement? {
        val parts = message.split('|')
        if (parts.size != 4 || parts[0] != DISCOVERY_REPLY) return null
        val port = parts[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return Announcement(port, parts[2], parts[3])
    }

    private fun clean(text: String) = text.replace(Regex("[|\\p{Cntrl}]"), " ").take(40)

    /** The pad is for the home network and Tailscale only, never for the internet. */
    fun isPrivate(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
        val bytes = address.address
        return if (address is Inet4Address) {
            (bytes[0].toInt() and 0xff) == 100 && (bytes[1].toInt() and 0xc0) == 64
        } else {
            (bytes[0].toInt() and 0xfe) == 0xfc
        }
    }
}

/** Hands out player numbers. A returning phone gets its previous player back. */
internal class PadSeats {
    private val seats = LinkedHashMap<String, Int>()
    private val active = HashSet<String>()

    @Synchronized
    fun join(clientId: String, playerCount: Int, occupied: Set<Int>): Int? {
        val taken = occupied + seats.filterKeys { it in active && it != clientId }.values
        val previous = seats[clientId]?.takeIf { it < playerCount && it !in taken }
        val port = previous ?: (0 until playerCount).firstOrNull { it !in taken } ?: return null
        seats[clientId] = port
        active += clientId
        return port
    }

    @Synchronized
    fun leave(clientId: String) {
        active -= clientId
    }
}

/**
 * Splits incoming pad state between the game and the menus. Buttons that were
 * already held while a menu was open do not reach the game until released, so
 * confirming "Resume" never triggers a jump.
 */
internal class PadInputGate {
    private val previous = HashMap<Int, Int>()
    private val suppressed = HashMap<Int, Int>()

    /** [state] is for the game, [pressed] holds buttons newly pressed for a menu. */
    data class Result(val state: LibretroPadState, val pressed: Int)

    @Synchronized
    fun onState(port: Int, state: LibretroPadState, gameplayActive: Boolean): Result {
        val before = previous[port] ?: 0
        val mask = state.buttonsMask
        previous[port] = mask
        if (!gameplayActive) {
            suppressed[port] = mask
            return Result(LibretroPadState.NEUTRAL, mask and before.inv())
        }
        val blocked = (suppressed[port] ?: 0) and mask
        suppressed[port] = blocked
        return Result(state.copy(buttonsMask = mask and blocked.inv()), 0)
    }

    @Synchronized
    fun clear(port: Int) {
        previous.remove(port)
        suppressed.remove(port)
    }
}

internal enum class PadMenuKey { UP, DOWN, LEFT, RIGHT, CONFIRM, BACK, START }

/** RetroPad bits to menu keys. On PlayStation the lower button confirms. */
internal fun padMenuKeys(pressed: Int, coreId: String?): List<PadMenuKey> {
    val lowerConfirms = coreId == "pcsx_rearmed"
    return buildList {
        fun on(bit: Int, key: PadMenuKey) { if (pressed and (1 shl bit) != 0) add(key) }
        on(4, PadMenuKey.UP)
        on(5, PadMenuKey.DOWN)
        on(6, PadMenuKey.LEFT)
        on(7, PadMenuKey.RIGHT)
        on(8, if (lowerConfirms) PadMenuKey.BACK else PadMenuKey.CONFIRM)
        on(0, if (lowerConfirms) PadMenuKey.CONFIRM else PadMenuKey.BACK)
        on(3, PadMenuKey.START)
    }
}
