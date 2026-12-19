package com.romm.androidtv.together

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

class RoomMessage(val type: Char, val body: ByteArray = ByteArray(0))

/** An ordered, reliable message pipe between the two players. */
interface RoomChannel {
    /** Returns false once the connection is gone. Safe from any thread. */
    fun send(type: Char, body: ByteArray = ByteArray(0)): Boolean

    /** Waits for a message; null on timeout. Throws [IOException] once the connection is gone. */
    fun receive(timeoutMs: Long): RoomMessage?
    fun close()

    companion object {
        /** Large enough for a compressed state, small enough to bound a hostile peer. */
        const val MAX_MESSAGE = 24 * 1024 * 1024
    }
}

/** Length-prefixed messages over a socket in the same home network or Tailscale network. */
class SocketChannel(private val socket: Socket) : RoomChannel {
    private val output: OutputStream
    private val inbox = LinkedBlockingQueue<Any>()

    init {
        socket.tcpNoDelay = true
        socket.soTimeout = 0
        output = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream().buffered())
        Thread({
            try {
                while (true) {
                    val size = input.readInt()
                    if (size !in 1..RoomChannel.MAX_MESSAGE) throw IOException("bad message size")
                    val frame = ByteArray(size).also(input::readFully)
                    inbox.put(RoomMessage(frame[0].toInt().toChar(), frame.copyOfRange(1, size)))
                }
            } catch (_: Exception) {
                inbox.put(CLOSED)
            }
        }, "room-read").apply { isDaemon = true }.start()
    }

    override fun send(type: Char, body: ByteArray): Boolean = try {
        val frame = ByteArray(5 + body.size)
        val size = body.size + 1
        for (i in 0..3) frame[i] = (size ushr (24 - 8 * i)).toByte()
        frame[4] = type.code.toByte()
        body.copyInto(frame, 5)
        synchronized(output) { output.write(frame) }
        true
    } catch (_: IOException) {
        close()
        false
    }

    override fun receive(timeoutMs: Long): RoomMessage? = inbox.next(timeoutMs)

    override fun close() {
        runCatching { socket.close() }
    }
}

/**
 * The same messages through the relay, for players who are not in one network.
 * The relay passes binary messages on unread and reports arrivals as text.
 */
class RelayChannel private constructor(private val inbox: LinkedBlockingQueue<Any>) : RoomChannel {
    private lateinit var socket: WebSocket

    override fun send(type: Char, body: ByteArray): Boolean {
        val frame = ByteArray(1 + body.size)
        frame[0] = type.code.toByte()
        body.copyInto(frame, 1)
        // Cloudflare limits a message to 1 MiB, so large states travel in parts.
        if (frame.size <= PART) return socket.send(frame.toByteString())
        var at = 0
        while (at < frame.size) {
            val end = minOf(at + PART, frame.size)
            val part = ByteArray(end - at + 1)
            part[0] = (if (end == frame.size) LAST_PART else MORE_PARTS).code.toByte()
            frame.copyInto(part, 1, at, end)
            if (!socket.send(part.toByteString())) return false
            at = end
        }
        return true
    }

    override fun receive(timeoutMs: Long): RoomMessage? = inbox.next(timeoutMs)

    override fun close() {
        socket.close(1000, null)
    }

    companion object {
        private const val PART = 512 * 1024
        private const val MORE_PARTS = '<'
        private const val LAST_PART = '>'

        /** Synthetic messages about the other player, created from the relay's text notices. */
        const val PEER_JOINED = '+'
        const val PEER_LEFT = '-'

        private val http = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()

        /** Returns null when the relay cannot be reached or the room is taken. */
        fun open(relay: String, code: String, host: Boolean, client: OkHttpClient = http): RelayChannel? {
            val inbox = LinkedBlockingQueue<Any>()
            val opened = LinkedBlockingQueue<Boolean>()
            val parts = java.io.ByteArrayOutputStream()
            val channel = RelayChannel(inbox)
            val url = relay.trimEnd('/') + "/room/$code?role=" + if (host) "host" else "guest"
            channel.socket = client.newWebSocket(
                Request.Builder().url(url).build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) = opened.put(true)

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (bytes.size == 0) return
                        val type = bytes[0].toInt().toChar()
                        if (type != MORE_PARTS && type != LAST_PART) {
                            inbox.put(RoomMessage(type, bytes.substring(1).toByteArray()))
                            return
                        }
                        if (parts.size() + bytes.size > RoomChannel.MAX_MESSAGE) {
                            webSocket.cancel()
                            return
                        }
                        parts.write(bytes.substring(1).toByteArray())
                        if (type == LAST_PART) {
                            val whole = parts.toByteArray()
                            parts.reset()
                            inbox.put(RoomMessage(whole[0].toInt().toChar(), whole.copyOfRange(1, whole.size)))
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text == "joined") inbox.put(RoomMessage(PEER_JOINED))
                        if (text == "left") inbox.put(RoomMessage(PEER_LEFT))
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        gone()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = gone()

                    private fun gone() {
                        opened.put(false)
                        inbox.put(CLOSED)
                    }
                },
            )
            if (opened.poll(10, TimeUnit.SECONDS) != true) {
                channel.socket.cancel()
                return null
            }
            return channel
        }
    }
}

private val CLOSED = Any()

private fun LinkedBlockingQueue<Any>.next(timeoutMs: Long): RoomMessage? {
    val item = poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return null
    if (item === CLOSED) {
        put(CLOSED) // Every later call must notice as well.
        throw IOException("connection closed")
    }
    return item as RoomMessage
}
