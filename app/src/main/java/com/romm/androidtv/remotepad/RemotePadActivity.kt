package com.romm.androidtv.remotepad

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.romm.androidtv.R
import com.romm.androidtv.config.SettingsRepository
import com.romm.androidtv.controller.LibretroPadMapper
import com.romm.androidtv.controller.config.CoreControllerProfiles
import com.romm.androidtv.controller.model.LogicalControl
import com.romm.androidtv.emulation.touch.TouchControllerOverlay
import com.romm.androidtv.emulation.touch.TouchControllerState
import com.romm.androidtv.emulation.touch.TouchLayoutRepository
import com.romm.androidtv.emulation.touch.supportsJoystickDpad
import com.romm.androidtv.library.RommTheme
import com.romm.androidtv.library.ui.RommTvColors
import com.romm.androidtv.library.ui.RommTvTheme
import com.romm.androidtv.library.ui.TvButton
import com.romm.androidtv.library.ui.applyTheme
import com.romm.androidtv.library.ui.localizedMessage
import java.net.InetAddress
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Turns this phone into a controller for a game running on another device, usually the TV. */
class RemotePadActivity : ComponentActivity() {
    private sealed interface Screen {
        data object Search : Screen
        data class EnterCode(val target: PadTarget) : Screen
        data class Connecting(val name: String) : Screen
        data class Playing(val player: Int, val coreId: String, val name: String, val menuOpen: Boolean) : Screen
    }

    private var screen by mutableStateOf<Screen>(Screen.Search)
    private var targets by mutableStateOf<List<PadTarget>>(emptyList())
    private var notice by mutableStateOf<Int?>(null)

    private val prefs by lazy { getSharedPreferences("remote_pad_client", Context.MODE_PRIVATE) }
    private val clientId by lazy {
        prefs.getString("client_id", null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("client_id", it).apply() }
    }
    private val touch = TouchControllerState()
    private var target: PadTarget? = null
    /** Reconnect to the last TV on its own until the player chooses otherwise. */
    private var autoConnect = true
    private var work: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val client = RemotePadClient(
        object : RemotePadClient.Listener {
            override fun onWelcome(welcome: PadProtocol.Welcome) = runOnUiThread { welcomed(welcome) }
            override fun onMenuOpen(open: Boolean) = runOnUiThread {
                (screen as? Screen.Playing)?.let { screen = it.copy(menuOpen = open) }
            }
            override fun onFull() = runOnUiThread { search(R.string.pad_full, retry = false) }
            override fun onClosed(reason: RemotePadClient.Closed) = runOnUiThread { closed(reason) }
        },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val settings = getSharedPreferences(SettingsRepository.PREFS_NAME, MODE_PRIVATE)
        val preferences = SettingsRepository(settings, com.romm.androidtv.BuildConfig.ROMM_ORIGIN)
        applyTheme(RommTheme.fromStorage(preferences.theme()))
        val layouts = TouchLayoutRepository(settings)
        setContent {
            RommTvTheme {
                Surface(Modifier.fillMaxSize(), color = RommTvColors.NightLo) {
                    when (val current = screen) {
                        Screen.Search -> SearchContent()
                        is Screen.EnterCode -> CodeContent(current.target)
                        is Screen.Connecting -> WaitingContent(current.name)
                        is Screen.Playing -> PlayingContent(current, layouts, preferences)
                    }
                }
            }
        }
        if (savedInstanceState == null) openLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openLink(intent)
    }

    /** `andromeda://pad?h=address&p=port&t=token` from the browser pad's "open in app" link. */
    private fun openLink(intent: Intent?) {
        val link = intent?.data?.takeIf { it.scheme == "andromeda" && it.host == "pad" } ?: return
        val host = link.getQueryParameter("h").orEmpty()
        val port = link.getQueryParameter("p")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return
        val token = link.getQueryParameter("t")?.takeIf { Regex("[0-9a-f]{32}").matches(it) } ?: return
        if (!isPrivateLiteral(host)) return
        connect(PadTarget(host, port, "", host), token = token)
    }

    override fun onStart() {
        super.onStart()
        holdWifi()
        work = lifecycleScope.launch {
            launch {
                while (isActive) {
                    delay(1_000)
                    withContext(Dispatchers.IO) { client.keepAlive() }
                }
            }
            while (isActive) {
                if (screen == Screen.Search) {
                    val found = withContext(Dispatchers.IO) { discoverPadTargets() }
                    targets = found
                    if (autoConnect && screen == Screen.Search) {
                        found.firstOrNull { token(it.deviceId) != null }?.let { connect(it, token = token(it.deviceId)) }
                    }
                }
                delay(1_200)
            }
        }
    }

    override fun onStop() {
        work?.cancel()
        client.disconnect()
        touch.reset()
        if (screen !is Screen.EnterCode) screen = Screen.Search
        wifiLock?.let { if (it.isHeld) it.release() }
        super.onStop()
    }

    override fun onDestroy() {
        client.close()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive(screen is Screen.Playing) else if (screen is Screen.Playing) {
            touch.reset()
            push()
        }
    }

    /** Volume keys double as shoulder buttons while playing. */
    @Suppress("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (screen is Screen.Playing) {
            val shoulder = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> LogicalControl.BUTTON_LB
                KeyEvent.KEYCODE_VOLUME_UP -> LogicalControl.BUTTON_RB
                else -> null
            }
            if (shoulder != null) {
                touch.setButton(shoulder, event.action == KeyEvent.ACTION_DOWN)
                push()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun token(deviceId: String): String? =
        deviceId.takeIf { it.isNotEmpty() }?.let { prefs.getString("token_$it", null) }

    private fun connect(to: PadTarget, token: String? = null, code: String? = null) {
        target = to
        notice = null
        autoConnect = true
        screen = Screen.Connecting(to.name)
        client.connect(to.host, to.port, clientId, phoneName(), token, code)
    }

    private fun welcomed(welcome: PadProtocol.Welcome) {
        if (welcome.token.isNotEmpty()) {
            val known = target?.deviceId.orEmpty()
            if (known.isNotEmpty()) {
                prefs.edit().putString("token_$known", welcome.token).apply()
            } else {
                rememberLinkedDevice(welcome.token)
            }
        }
        touch.reset()
        screen = Screen.Playing(welcome.player, welcome.coreId, welcome.name, menuOpen = false)
        immersive(true)
    }

    /** A scanned link carries no device id, so look it up to reconnect without a code next time. */
    private fun rememberLinkedDevice(token: String) {
        val host = target?.host ?: return
        lifecycleScope.launch {
            val id = withContext(Dispatchers.IO) { discoverPadTargets() }.firstOrNull { it.host == host }?.deviceId
            if (id != null) prefs.edit().putString("token_$id", token).apply()
        }
    }

    private fun closed(reason: RemotePadClient.Closed) {
        val to = target
        when (reason) {
            RemotePadClient.Closed.WRONG_CODE -> {
                val hadToken = to != null && token(to.deviceId) != null
                if (hadToken) prefs.edit().remove("token_${to!!.deviceId}").apply()
                notice = if (hadToken) R.string.pad_code_needed else R.string.pad_wrong_code
                if (to == null || to.deviceId.isEmpty()) search(R.string.pad_link_expired) else screen = Screen.EnterCode(to)
            }
            RemotePadClient.Closed.LOCKED -> {
                notice = R.string.pad_locked
                if (to == null) search(R.string.pad_locked) else screen = Screen.EnterCode(to)
            }
            RemotePadClient.Closed.LOST -> search(R.string.pad_lost)
        }
        immersive(false)
    }

    private fun search(message: Int?, retry: Boolean = true) {
        client.disconnect()
        autoConnect = retry
        notice = message
        targets = emptyList()
        screen = Screen.Search
        immersive(false)
    }

    private fun push() = client.send(LibretroPadMapper.map(touch.snapshot()))

    private fun phoneName(): String =
        runCatching { android.provider.Settings.Global.getString(contentResolver, "device_name") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL

    @Suppress("DEPRECATION")
    private fun holdWifi() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        val lock = wifiLock ?: wifi.createWifiLock(mode, "rommulus:pad").also {
            it.setReferenceCounted(false)
            wifiLock = it
        }
        runCatching { lock.acquire() }
    }

    private fun immersive(active: Boolean) {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (active) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    @Composable
    private fun Page(content: @Composable () -> Unit) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.widthIn(max = 560.dp).padding(24.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) { content() }
        }
    }

    @Composable
    private fun SearchContent() = Page {
        Text(
            stringResource(R.string.pad_title),
            color = RommTvColors.TextPrimary,
            style = MaterialTheme.typography.headlineSmall,
        )
        notice?.let { Text(stringResource(it), color = RommTvColors.Romm300) }
        if (targets.isEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(26.dp), color = RommTvColors.Romm300)
                Text(stringResource(R.string.pad_searching), color = RommTvColors.TextSecondary)
            }
        }
        targets.forEach { found ->
            Text(
                found.name,
                color = RommTvColors.TextPrimary,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(RommTvColors.Romm600.copy(alpha = 0.4f))
                    .clickable { choose(found) }
                    .padding(18.dp),
            )
        }
        var showAddress by rememberSaveable { mutableStateOf(false) }
        if (!showAddress) {
            TextButton(onClick = { showAddress = true }) { Text(stringResource(R.string.pad_enter_address)) }
        } else {
            var address by rememberSaveable { mutableStateOf("") }
            val open = {
                if (isPrivateLiteral(address.trim())) {
                    val host = address.trim()
                    choose(PadTarget(host, PadProtocol.DEFAULT_PORT, "address-$host", host))
                } else {
                    notice = R.string.pad_bad_address
                }
            }
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                singleLine = true,
                label = { Text(stringResource(R.string.pad_address_label)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { open() }),
            )
            TvButton(onClick = open) { Text(stringResource(R.string.pad_connect)) }
        }
    }

    private fun choose(found: PadTarget) {
        val token = token(found.deviceId)
        if (token != null) connect(found, token = token) else {
            notice = null
            screen = Screen.EnterCode(found)
        }
    }

    @Composable
    private fun CodeContent(to: PadTarget) = Page {
        var code by remember { mutableStateOf("") }
        Text(to.name, color = RommTvColors.TextPrimary, style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.pad_enter_code), color = RommTvColors.TextSecondary)
        notice?.let { Text(stringResource(it), color = RommTvColors.Romm300) }
        OutlinedTextField(
            value = code,
            onValueChange = { typed ->
                code = typed.filter(Char::isDigit).take(4)
                if (code.length == 4) connect(to, code = code)
            },
            singleLine = true,
            label = { Text(stringResource(R.string.pad_code_label)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        TextButton(onClick = { search(null, retry = false) }) { Text(stringResource(R.string.pad_other_device)) }
    }

    @Composable
    private fun WaitingContent(name: String) = Page {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(26.dp), color = RommTvColors.Romm300)
            Text(stringResource(R.string.pad_connecting, name), color = RommTvColors.TextPrimary)
        }
    }

    @Composable
    private fun PlayingContent(playing: Screen.Playing, layouts: TouchLayoutRepository, preferences: SettingsRepository) {
        val profile = CoreControllerProfiles.byCoreId(playing.coreId)
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (profile == null) {
                Page { Text(stringResource(R.string.pad_update_app), color = RommTvColors.TextPrimary) }
                return@Box
            }
            val stick by preferences.touchStickFlow.collectAsState()
            val override = remember(playing.coreId) { layouts.load(playing.coreId) ?: dedicatedPadLayout(playing.coreId) }
            Column(
                Modifier.align(Alignment.Center).padding(bottom = 40.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    stringResource(R.string.pad_player, playing.player.toString()),
                    color = RommTvColors.Romm300,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(localizedMessage(profile.consoleName), color = RommTvColors.TextSecondary)
                if (playing.menuOpen) {
                    Text(stringResource(R.string.pad_menu_open), color = RommTvColors.TextSecondary)
                }
            }
            TouchControllerOverlay(
                profile = profile,
                onButtonChange = { control, pressed ->
                    touch.setButton(control, pressed)
                    push()
                },
                onAxisChange = { control, value ->
                    touch.setAxis(control, value)
                    push()
                },
                onPause = { client.menu() },
                hapticsEnabled = true,
                layoutOverride = override,
                dpadAsStick = stick,
                stickScale = 1.3f,
            )
            // Above the controls, so it stays tappable. Shown only while the menu is open on the TV.
            if (playing.menuOpen && supportsJoystickDpad(playing.coreId)) {
                TvButton(
                    onClick = {
                        preferences.setTouchStickEnabled(!stick)
                        touch.reset()
                        push()
                    },
                    modifier = Modifier.align(Alignment.Center).padding(top = 84.dp),
                ) {
                    Text(stringResource(if (stick) R.string.pad_use_cross else R.string.pad_use_stick))
                }
            }
        }
    }

    companion object {
        /** Accepts only literal private addresses, so nothing is looked up or leaves the network. */
        internal fun isPrivateLiteral(host: String): Boolean {
            if (!Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(host)) return false
            return runCatching { PadProtocol.isPrivate(InetAddress.getByName(host)) }.getOrDefault(false)
        }
    }
}
