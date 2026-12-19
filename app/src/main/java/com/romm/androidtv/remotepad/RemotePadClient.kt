package com.romm.androidtv.remotepad

import com.romm.androidtv.controller.LibretroPadState
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** A device with a running game that accepts phones as controllers. */
internal data class PadTarget(val host: String, val port: Int, val deviceId: String, val name: String)

/** Asks the home network which devices are waiting. Blocking; call from a worker thread. */
internal fun discoverPadTargets(
    timeoutMs: Int = 900,
    port: Int = PadProtocol.DISCOVERY_PORT,
    destinations: List<InetAddress> = broadcastAddresses(),
): List<PadTarget> {
    val found = LinkedHashMap<String, PadTarget>()
    try {
        DatagramSocket().use { socket ->
            socket.broadcast = true
            val request = PadProtocol.DISCOVERY_REQUEST.toByteArray()
            destinations.forEach { address ->
                runCatching { socket.send(DatagramPacket(request, request.size, InetSocketAddress(address, port))) }
            }
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            val buffer = ByteArray(256)
            while (true) {
                val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                if (left <= 0) break
                socket.soTimeout = left
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    break
                }
                val host = packet.address.hostAddress ?: continue
                if (!PadProtocol.isPrivate(packet.address)) continue
                PadProtocol.decodeAnnouncement(String(packet.data, 0, packet.length))?.let {
                    found[it.deviceId] = PadTarget(host, it.port, it.deviceId, it.name)
                }
            }
        }
    } catch (_: IOException) {
        // No network: nothing found.
    }
    return found.values.toList()
}

private fun broadcastAddresses(): List<InetAddress> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
        .flatMap { it.interfaceAddresses }
        .mapNotNull { it.broadcast }
        .distinct()
}.getOrDefault(emptyList())

/** One controller connection. Callbacks arrive on network threads. */
internal class RemotePadClient(private val listener: Listener) {
    interface Listener {
        fun onWelcome(welcome: PadProtocol.Welcome)
        fun onMenuOpen(open: Boolean)
        fun onFull()
        fun onClosed(reason: Closed)
    }

    enum class Closed { WRONG_CODE, LOCKED, LOST }

    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .pingInterval(2, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()
    @Volatile private var socket: WebSocket? = null
    /** Set before connecting, so an early answer is never mistaken for a stale one. */
    @Volatile private var active: Events? = null
    private var last = LibretroPadState.NEUTRAL

    fun connect(host: String, port: Int, clientId: String, name: String, token: String?, code: String?) {
        disconnect()
        val url = HttpUrl.Builder().scheme("http").host(host).port(port).addPathSegment("ws")
            .addQueryParameter("app", "1")
            .addQueryParameter("id", clientId)
            .addQueryParameter("n", name)
            .apply {
                if (token != null) addQueryParameter("t", token) else addQueryParameter("c", code.orEmpty())
            }
            .build()
        val events = Events()
        active = events
        socket = http.newWebSocket(Request.Builder().url(url).build(), events)
    }

    @Synchronized
    fun send(state: LibretroPadState) {
        if (state == last) return
        last = state
        socket?.send(PadProtocol.encodeState(state))
    }

    /** Repeats the current state so the player notices within seconds when a phone vanishes. */
    @Synchronized
    fun keepAlive() {
        socket?.send(PadProtocol.encodeState(last))
    }

    fun menu() {
        socket?.send("M")
    }

    @Synchronized
    fun disconnect() {
        last = LibretroPadState.NEUTRAL
        active = null
        val old = socket
        socket = null
        old?.close(1000, null)
        old?.cancel()
    }

    fun close() {
        disconnect()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private inner class Events : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if (active !== this) return
            when {
                text == "F" -> {
                    disconnect()
                    listener.onFull()
                }
                text.startsWith("P|") -> listener.onMenuOpen(text == "P|1")
                else -> PadProtocol.decodeWelcome(text)?.let(listener::onWelcome)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (active !== this) return
            disconnect()
            listener.onClosed(
                when (response?.code) {
                    403 -> Closed.WRONG_CODE
                    429 -> Closed.LOCKED
                    else -> Closed.LOST
                },
            )
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (active !== this) return
            disconnect()
            listener.onClosed(Closed.LOST)
        }
    }
}
