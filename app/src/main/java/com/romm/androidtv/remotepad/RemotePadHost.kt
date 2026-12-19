package com.romm.androidtv.remotepad

import android.app.Instrumentation
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import com.romm.androidtv.controller.LibretroPadState
import com.romm.androidtv.controller.config.CoreControllerProfiles
import com.romm.androidtv.emulation.touch.DefaultTouchLayouts
import com.romm.androidtv.library.ui.localizeMessage
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the "phones as controllers" screen shows. */
data class RemotePadHostState(
    val url: String? = null,
    val address: String? = null,
    val code: String = "",
    /** Zero-based player to the phone's name. */
    val players: Map<Int, String> = emptyMap(),
)

/**
 * Lets phones act as controllers for the running game. Gameplay input goes to
 * [onPadState]; while a menu is open the same buttons become remote key presses.
 */
internal class RemotePadHost(
    private val context: Context,
    private val coreId: String?,
    private val occupiedPorts: () -> Set<Int>,
    private val gameplayActive: () -> Boolean,
    private val connectScreenOpen: () -> Boolean,
    private val onPadState: (port: Int, state: LibretroPadState) -> Unit,
    private val onStartPressed: () -> Unit,
) {
    private val _state = MutableStateFlow(RemotePadHostState())
    val state: StateFlow<RemotePadHostState> = _state
    private val gate = PadInputGate()
    private val instrumentation = Instrumentation()
    private var keys = Executors.newSingleThreadExecutor()
    private var server: PadServer? = null

    val isSupported: Boolean
        get() = coreId != null && DefaultTouchLayouts.forCore(coreId) != null

    @Synchronized
    fun start() {
        if (server != null || !isSupported) return
        val profile = CoreControllerProfiles.byCoreId(coreId ?: return) ?: return
        val prefs = context.getSharedPreferences("remote_pad_host", Context.MODE_PRIVATE)
        fun stored(key: String) = prefs.getString(key, null)
            ?: PadServer.randomToken().also { prefs.edit().putString(key, it).apply() }
        if (keys.isShutdown) keys = Executors.newSingleThreadExecutor()
        val created = PadServer(
            PadServer.Config(
                name = deviceName(),
                deviceId = stored("device_id"),
                appToken = stored("app_token"),
                coreId = profile.coreId,
                playerCount = profile.playerCount,
                layoutJson = padLayoutJson(profile) { localizeMessage(context, it) },
                page = { context.assets.open("pad/index.html").use { it.readBytes() } },
            ),
            listener,
        )
        val port = created.start()
        if (port == null) {
            Log.w(TAG, "no port available for phone controllers")
            return
        }
        server = created
        val address = localAddress()
        _state.value = RemotePadHostState(
            url = address?.let { "http://$it:$port/#t=${created.sessionToken}" },
            address = address,
            code = created.code,
        )
    }

    @Synchronized
    fun stop() {
        server?.stop()
        server = null
        keys.shutdown()
        _state.value = RemotePadHostState()
    }

    fun setMenuOpen(open: Boolean) {
        server?.setMenuOpen(open)
    }

    private val listener = object : PadServer.Listener {
        override fun occupiedPorts() = this@RemotePadHost.occupiedPorts()

        override fun onState(port: Int, state: LibretroPadState) {
            val result = gate.onState(port, state, gameplayActive())
            onPadState(port, result.state)
            padMenuKeys(result.pressed, coreId).forEach { key ->
                when (key) {
                    PadMenuKey.UP -> press(KeyEvent.KEYCODE_DPAD_UP)
                    PadMenuKey.DOWN -> press(KeyEvent.KEYCODE_DPAD_DOWN)
                    PadMenuKey.LEFT -> press(KeyEvent.KEYCODE_DPAD_LEFT)
                    PadMenuKey.RIGHT -> press(KeyEvent.KEYCODE_DPAD_RIGHT)
                    PadMenuKey.CONFIRM -> press(KeyEvent.KEYCODE_DPAD_CENTER)
                    PadMenuKey.BACK -> press(KeyEvent.KEYCODE_BACK)
                    PadMenuKey.START ->
                        if (connectScreenOpen()) onStartPressed() else press(KeyEvent.KEYCODE_DPAD_CENTER)
                }
            }
        }

        override fun onMenu() = press(KeyEvent.KEYCODE_BACK)

        override fun onPlayersChanged(players: Map<Int, String>) {
            _state.value = _state.value.copy(players = players.toSortedMap())
        }

        override fun onLeft(port: Int) {
            gate.clear(port)
            onPadState(port, LibretroPadState.NEUTRAL)
        }
    }

    /** Behaves like the TV remote, so every menu and dialog works unchanged. */
    private fun press(keyCode: Int) {
        try {
            keys.execute {
                try {
                    instrumentation.sendKeyDownUpSync(keyCode)
                } catch (e: RuntimeException) {
                    // Another app's window has focus; the key is not meant for it.
                    Log.d(TAG, "menu key not delivered: ${e.javaClass.simpleName}")
                }
            }
        } catch (_: RejectedExecutionException) {
            // Stopping.
        }
    }

    private fun deviceName(): String =
        runCatching { Settings.Global.getString(context.contentResolver, "device_name") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL

    companion object {
        private const val TAG = "RemotePadHost"

        /** The home network address phones can reach, never a VPN one. */
        internal fun localAddress(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && !it.isVirtual }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()
    }
}
