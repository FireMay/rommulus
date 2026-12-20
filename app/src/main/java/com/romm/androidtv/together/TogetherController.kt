package com.romm.androidtv.together

import android.util.Log
import com.romm.androidtv.BuildConfig
import com.romm.androidtv.emulation.nativehost.NativeLibretroHost
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class TogetherPhase { OFF, WAITING, CONNECTING, PLAYING, ENDED }

data class TogetherUi(
    val phase: TogetherPhase = TogetherPhase.OFF,
    val code: String = "",
    /** What the QR code holds and what is shared; a web link once a relay exists. */
    val link: String = "",
    val otherName: String = "",
    val otherPaused: Boolean = false,
    /** Why the last game together ended; shown briefly or, for a guest, as the final screen. */
    val end: TogetherEnd? = null,
)

/** Runs a game with another player inside the emulation process. */
class TogetherController(
    private val native: NativeLibretroHost,
    private val mode: TogetherMode,
    private val core: String,
    private val contents: List<File>,
    private val game: String,
    private val playerName: String,
    private val ownSave: () -> ByteArray?,
    private val otherSaveFile: File,
    private val relay: String = BuildConfig.TOGETHER_RELAY,
) {
    private val _ui = MutableStateFlow(TogetherUi())
    val ui: StateFlow<TogetherUi> = _ui.asStateFlow()

    private var room: RoomHost? = null
    @Volatile private var session: TogetherSession? = null
    @Volatile private var closed = false
    private val playing = Any()

    private val hello by lazy {
        GameHello(mode = mode, core = core, sha1 = contents.joinToString("+") { sha1(it) }, game = game, player = playerName)
    }

    private val engine = object : TogetherEngine {
        override fun hold() {
            waitForFirstFrames()
            native.nativeNetplayHold()
        }
        override fun start(player: Int, delay: Int, generation: Int) {
            Log.i(TAG, "start player=$player delay=$delay generation=$generation")
            native.nativeNetplayStart(player, delay, generation)
        }
        override fun stop() = native.nativeNetplayStop()
        override fun take(timeoutMs: Int) = native.nativeNetplayTake(timeoutMs)
        override fun receive(packets: ByteArray) = native.nativeNetplayReceive(packets)
        override fun desynced() = native.nativeNetplayDesynced()
        override fun capture() = native.nativeCaptureState()
        override fun apply(state: ByteArray) = native.nativeApplyState(state)
        override fun ownSave() = this@TogetherController.ownSave()
        override fun otherSave(save: ByteArray): Boolean = try {
            otherSaveFile.writeBytes(save)
            native.nativeRestoreLinkedSaveRam(1, otherSaveFile.absolutePath)
        } finally {
            otherSaveFile.delete()
        }
    }

    private val events = object : TogetherSession.Listener {
        override fun onPlaying() = _ui.update { it.copy(phase = TogetherPhase.PLAYING, end = null) }
        override fun onOtherPaused(paused: Boolean) = _ui.update { it.copy(otherPaused = paused) }
    }

    /** Opens the room. The game goes on normally until somebody joins. */
    fun host(code: String = RoomCode.create()) {
        if (room != null) return
        _ui.value = TogetherUi(TogetherPhase.WAITING, code)
        background("together-host") {
            val opened = RoomHost(code, relay, { hello.toBytes() }, ::welcome)
            synchronized(this) {
                if (closed) return@background opened.close()
                room = opened
            }
            opened.start()
            val invite = Invite(code, RoomHost.tailscaleAddress()?.let { "$it:${opened.port}" })
            val link = if (relay.isNotBlank()) {
                invite.link(relay, game)
            } else {
                "andromeda://join?c=$code" + invite.address?.let { "&a=$it" }.orEmpty()
            }
            _ui.update { it.copy(link = link) }
        }
    }

    private fun welcome(channel: RoomChannel) {
        // One guest at a time: a second one is told to leave instead of waiting forever.
        if (session != null) return channel.close()
        synchronized(playing) {
            _ui.update { it.copy(phase = TogetherPhase.CONNECTING) }
            val current = TogetherSession(engine, channel, mode, events).also { session = it }
            val end = current.runHost()
            Log.i(TAG, "host session ended: $end")
            session = null
            channel.close()
            if (closed || room == null) return
            // Alone, a linked console pair is of no use; a co-op game simply goes on.
            val phase = if (mode == TogetherMode.LINK) TogetherPhase.ENDED else TogetherPhase.WAITING
            _ui.update { it.copy(phase = phase, end = end, otherPaused = false) }
        }
    }

    /** Closes the room and goes on alone; [host] may open a new one later. */
    fun stopHosting() {
        val old = room
        room = null
        _ui.value = TogetherUi()
        background("together-stop") {
            session?.leave()
            old?.close()
        }
    }

    /** Joins as second player. [patienceMs] covers a host that is still loading its game. */
    fun join(invite: Invite, patienceMs: Long) {
        _ui.value = TogetherUi(TogetherPhase.CONNECTING, invite.code)
        background("together-guest") {
            engine.hold()
            val giveUp = System.currentTimeMillis() + patienceMs
            var joined: Joined? = null
            while (joined == null && !closed) {
                joined = RoomGuest.join(invite, relay, JoinPurpose.PLAY)
                if (joined == null && System.currentTimeMillis() > giveUp) break
                if (joined == null) Thread.sleep(700)
            }
            val theirs = joined?.let { GameHello.parse(it.hello) }
            val end = if (joined == null || theirs == null) {
                TogetherEnd.LOST
            } else {
                _ui.update { it.copy(otherName = theirs.player) }
                val current = TogetherSession(engine, joined.channel, mode, events).also { session = it }
                current.runGuest(theirs, hello).also {
                    session = null
                    // Lets a last message reach the host before the connection closes.
                    Thread.sleep(200)
                    joined.channel.close()
                }
            }
            Log.i(TAG, "guest session ended: $end")
            if (!closed) _ui.update { it.copy(phase = TogetherPhase.ENDED, end = end, otherPaused = false) }
        }
    }

    fun setPaused(paused: Boolean) {
        val current = session ?: return
        background("together-pause") { current.setPaused(paused) }
    }

    fun dismissEnd() = _ui.update { it.copy(end = null) }

    /** Ends everything; call off the main thread and before the core is unloaded. */
    fun close() {
        synchronized(this) { closed = true }
        session?.leave()
        room?.close()
        native.nativeNetplayStop()
        // The session threads use the core; wait until they let go of it.
        val end = System.currentTimeMillis() + 2_000
        while (session != null && System.currentTimeMillis() < end) Thread.sleep(10)
    }

    private fun waitForFirstFrames() {
        // SameBoy can only save its state after it ran once.
        val end = System.currentTimeMillis() + 3_000
        while (!closed && native.nativeGetDiagnostics()[0] < 2 && System.currentTimeMillis() < end) Thread.sleep(10)
    }

    private fun background(name: String, run: () -> Unit) =
        Thread({ runCatching(run).onFailure { Log.w(TAG, "$name failed", it) } }, name).apply { isDaemon = true }.start()

    companion object {
        private const val TAG = "Together"

        /** Cores proven to compute bit-identical games on 32- and 64-bit devices. */
        fun supportsCoop(coreId: String?) = coreId == "snes9x" || coreId == "fceumm"
        fun supportsLink(coreId: String?) = coreId == "gambatte"
        const val LINK_CORE = "sameboy"

        fun sha1(file: File): String {
            val digest = MessageDigest.getInstance("SHA-1")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
