package com.romm.androidtv.together

import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.ceil

enum class TogetherMode { COOP, LINK }

/** What the host tells a guest about the running game. */
@JsonClass(generateAdapter = false)
data class GameHello(
    val version: Int = VERSION,
    val mode: TogetherMode = TogetherMode.COOP,
    /** Core and build that must match, because both devices compute the same game. */
    val core: String = "",
    /** SHA-1 of the game file; with a link cable of both, the host's first. */
    val sha1: String = "",
    val game: String = "",
    val player: String = "",
) {
    fun toBytes(): ByteArray = adapter.toJson(this).toByteArray()

    companion object {
        /** Raise whenever a change would let two app versions compute different games. */
        const val VERSION = 1
        private val adapter = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build().adapter(GameHello::class.java)
        fun parse(bytes: ByteArray): GameHello? = runCatching { adapter.fromJson(String(bytes)) }.getOrNull()
    }
}

/** The running emulator, as far as playing together needs it. */
interface TogetherEngine {
    fun hold()
    fun start(player: Int, delay: Int, generation: Int)
    fun stop()
    fun take(timeoutMs: Int): ByteArray?
    fun receive(packets: ByteArray): Boolean
    fun desynced(): Boolean
    fun capture(): ByteArray?
    fun apply(state: ByteArray): Boolean
    /** Link cable only: this player's battery save, or the other player's when given. */
    fun ownSave(): ByteArray?
    fun otherSave(save: ByteArray): Boolean
}

enum class TogetherEnd { LEFT, LOST, DIFFERENT_VERSION, STATE_FAILED }

/**
 * One game with one other player, from the first message to the last.
 * [runHost]/[runGuest] block until it is over.
 */
class TogetherSession(
    private val engine: TogetherEngine,
    private val channel: RoomChannel,
    private val mode: TogetherMode,
    private val listener: Listener,
) {
    interface Listener {
        fun onPlaying()
        fun onOtherPaused(paused: Boolean)
    }

    @Volatile private var ended: TogetherEnd? = null
    @Volatile private var lastHeard = System.nanoTime()

    /** Tells the other player that this game is paused, so waiting is not a mystery. */
    fun setPaused(paused: Boolean) {
        channel.send(PAUSE, byteArrayOf(if (paused) 1 else 0))
    }

    fun leave() {
        channel.send(BYE)
        end(TogetherEnd.LEFT)
    }

    fun runHost(): TogetherEnd = guarded {
        val ready = await(READY) ?: return@guarded
        if (mode == TogetherMode.LINK && (ready.body.isNotEmpty() && !engine.otherSave(ready.body))) {
            channel.send(REFUSE)
            return@guarded end(TogetherEnd.STATE_FAILED)
        }
        val delay = measureDelay()
        var generation = 1
        if (!sync(delay, generation)) return@guarded
        pump {
            if (engine.desynced()) sync(delay, ++generation)
        }
    }

    fun runGuest(hello: GameHello, mine: GameHello): TogetherEnd = guarded {
        val fits = hello.version == mine.version && hello.mode == mine.mode && hello.core == mine.core &&
            hello.sha1.equals(mine.sha1, ignoreCase = true)
        if (!fits) {
            channel.send(REFUSE)
            return@guarded end(TogetherEnd.DIFFERENT_VERSION)
        }
        channel.send(READY, if (mode == TogetherMode.LINK) engine.ownSave() ?: ByteArray(0) else ByteArray(0))
        pump { }
    }

    /** Puts both devices on the exact same state and starts them together. */
    private fun sync(delay: Int, generation: Int): Boolean {
        engine.hold()
        val state = engine.capture()
        // The host loads its own state too: a core may keep details outside the
        // state, and both sides must lose them the same way.
        if (state == null || !engine.apply(state)) {
            channel.send(REFUSE)
            end(TogetherEnd.STATE_FAILED)
            return false
        }
        channel.send(STATE, gzip(state))
        await(LOADED) ?: return false
        engine.start(0, delay, generation)
        channel.send(GO, byteArrayOf(delay.toByte(), generation.toByte()))
        listener.onPlaying()
        return true
    }

    /** Presses need about half a round trip; a little reserve hides Wi-Fi hiccups. */
    private fun measureDelay(): Int {
        val times = (1..8).mapNotNull {
            val sent = System.nanoTime()
            channel.send(PING, byteArrayOf(it.toByte()))
            await(PONG)?.let { (System.nanoTime() - sent) / 1_000_000.0 }
        }.sorted()
        return delayFor(times)
    }

    private fun await(type: Char): RoomMessage? {
        while (ended == null) {
            val message = next() ?: continue
            if (message.type == type) return message
            handle(message)
        }
        return null
    }

    private fun next(): RoomMessage? {
        val message = channel.receive(250)
        if (message != null) {
            lastHeard = System.nanoTime()
        } else if (System.nanoTime() - lastHeard > SILENCE_NS) {
            end(TogetherEnd.LOST)
        }
        return message
    }

    private fun pump(everySecond: () -> Unit) {
        var nextCheck = System.nanoTime()
        while (ended == null) {
            next()?.let(::handle)
            if (ended == null && System.nanoTime() >= nextCheck) {
                nextCheck = System.nanoTime() + 1_000_000_000
                everySecond()
            }
        }
    }

    private fun handle(message: RoomMessage) {
        when (message.type) {
            INPUT -> engine.receive(message.body)
            PING -> channel.send(PONG, message.body)
            PAUSE -> listener.onOtherPaused(message.body.firstOrNull() == 1.toByte())
            STATE -> {
                engine.hold()
                val state = runCatching { gunzip(message.body) }.getOrNull()
                if (state != null && engine.apply(state)) {
                    channel.send(LOADED)
                } else {
                    channel.send(REFUSE)
                    end(TogetherEnd.STATE_FAILED)
                }
            }
            GO -> if (message.body.size == 2) {
                engine.start(1, message.body[0].toInt(), message.body[1].toInt() and 0xFF)
                listener.onPlaying()
            }
            REFUSE -> end(TogetherEnd.DIFFERENT_VERSION)
            BYE, RelayChannel.PEER_LEFT -> end(TogetherEnd.LEFT)
        }
    }

    private fun guarded(run: () -> Unit): TogetherEnd {
        val sender = Thread({
            var nextPing = 0L
            while (ended == null) {
                engine.take(100)?.let { channel.send(INPUT, it) }
                if (System.nanoTime() >= nextPing) {
                    // Keeps a paused game from looking like a lost connection.
                    nextPing = System.nanoTime() + 1_000_000_000
                    channel.send(ALIVE)
                }
            }
        }, "together-send").apply { isDaemon = true }
        sender.start()
        try {
            run()
        } catch (_: IOException) {
            end(TogetherEnd.LOST)
        }
        engine.stop()
        sender.join(1_000)
        return ended ?: TogetherEnd.LOST
    }

    private fun end(reason: TogetherEnd) {
        if (ended == null) ended = reason
    }

    companion object {
        private const val READY = 'R'
        private const val STATE = 'T'
        private const val LOADED = 'L'
        private const val GO = 'G'
        private const val INPUT = 'I'
        private const val PAUSE = 'P'
        private const val PING = 'q'
        private const val PONG = 'p'
        private const val ALIVE = 'a'
        private const val REFUSE = 'X'
        private const val BYE = 'B'
        private const val SILENCE_NS = 12_000_000_000L
        private const val FRAME_MS = 1000.0 / 60

        internal fun delayFor(roundTripsMs: List<Double>): Int {
            if (roundTripsMs.isEmpty()) return 6
            val sorted = roundTripsMs.sorted()
            val typical = sorted[sorted.size * 3 / 4]
            return (ceil(typical / 2 / FRAME_MS).toInt() + 1).coerceIn(2, 12)
        }

        internal fun gzip(bytes: ByteArray): ByteArray =
            ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

        internal fun gunzip(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    if (out.size() > 4 * RoomChannel.MAX_MESSAGE) throw IOException("state too large")
                }
            }
            return out.toByteArray()
        }
    }
}
