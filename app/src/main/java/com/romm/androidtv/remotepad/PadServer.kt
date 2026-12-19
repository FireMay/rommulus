package com.romm.androidtv.remotepad

import com.romm.androidtv.controller.LibretroPadState
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import okio.ByteString.Companion.toByteString

/**
 * Small HTTP + WebSocket server that accepts phones as controllers while a game
 * is running. It serves exactly one page and one socket, only to private
 * addresses, and a socket needs the QR token, a remembered app token or the
 * code shown on screen.
 */
internal class PadServer(
    private val config: Config,
    private val listener: Listener,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    class Config(
        val name: String,
        val deviceId: String,
        val appToken: String,
        val coreId: String,
        val playerCount: Int,
        val layoutJson: String,
        val page: () -> ByteArray,
        val port: Int = PadProtocol.DEFAULT_PORT,
        val discoveryPort: Int = PadProtocol.DISCOVERY_PORT,
    )

    interface Listener {
        /** Ports that already belong to a physical controller. */
        fun occupiedPorts(): Set<Int>
        fun onState(port: Int, state: LibretroPadState)
        fun onMenu()
        fun onPlayersChanged(players: Map<Int, String>)
        fun onLeft(port: Int)
    }

    val sessionToken: String = randomToken()
    val code: String = "%04d".format(SecureRandom().nextInt(10_000))

    private val seats = PadSeats()
    private val clients = ConcurrentHashMap<String, Client>()
    private val threads = Executors.newCachedThreadPool { Thread(it, "pad-server").apply { isDaemon = true } }
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "pad-writer").apply { isDaemon = true } }
    private val openSockets = AtomicInteger()
    private var server: ServerSocket? = null
    private var discovery: DatagramSocket? = null
    private var wrongCodes = 0
    private var lockedUntil = 0L
    @Volatile private var running = false
    @Volatile private var menuOpen = false

    /** Starts listening and returns the port, or null when no port is available. */
    @Synchronized
    fun start(): Int? {
        val socket = bind(config.port) ?: bind(0) ?: return null
        server = socket
        running = true
        threads.execute { acceptLoop(socket) }
        discovery = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(config.discoveryPort))
            }
        }.getOrNull()?.also { udp -> threads.execute { discoveryLoop(udp, socket.localPort) } }
        return socket.localPort
    }

    private fun bind(port: Int): ServerSocket? = runCatching {
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port), 16)
        }
    }.getOrNull()

    @Synchronized
    fun stop() {
        running = false
        runCatching { server?.close() }
        runCatching { discovery?.close() }
        clients.values.forEach { runCatching { it.socket.close() } }
        writer.shutdown()
        threads.shutdown()
    }

    fun setMenuOpen(open: Boolean) {
        if (menuOpen == open) return
        menuOpen = open
        val message = menuMessage()
        clients.values.forEach { it.send(message) }
    }

    private fun menuMessage() = if (menuOpen) "P|1" else "P|0"

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val connection = try { socket.accept() } catch (_: IOException) { break }
            if (!PadProtocol.isPrivate(connection.inetAddress) || openSockets.get() >= MAX_SOCKETS) {
                runCatching { connection.close() }
                continue
            }
            openSockets.incrementAndGet()
            try {
                threads.execute {
                    try {
                        connection.use(::handle)
                    } catch (_: IOException) {
                        // The phone went away.
                    } finally {
                        openSockets.decrementAndGet()
                    }
                }
            } catch (_: RejectedExecutionException) {
                runCatching { connection.close() }
            }
        }
    }

    private fun discoveryLoop(udp: DatagramSocket, port: Int) {
        val buffer = ByteArray(128)
        val reply = PadProtocol.encodeAnnouncement(
            PadProtocol.Announcement(port, config.deviceId, config.name),
        ).toByteArray()
        while (running) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                udp.receive(packet)
                val text = String(packet.data, 0, packet.length)
                if (text == PadProtocol.DISCOVERY_REQUEST && PadProtocol.isPrivate(packet.address)) {
                    udp.send(DatagramPacket(reply, reply.size, packet.socketAddress))
                }
            } catch (_: IOException) {
                if (udp.isClosed) break
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.tcpNoDelay = true
        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val request = readLine(input)?.split(' ') ?: return
        if (request.size < 3 || request[0] != "GET") return respond(output, 405, "Method Not Allowed")
        val headers = HashMap<String, String>()
        var complete = false
        for (index in 0 until MAX_HEADERS) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) {
                complete = true
                break
            }
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        if (!complete) return respond(output, 431, "Request Header Fields Too Large")
        val path = request[1].substringBefore('?')
        when (path) {
            "/" -> respond(output, 200, "OK", config.page(), "text/html; charset=utf-8")
            "/ws" -> openPad(socket, input, output, headers, parseQuery(request[1].substringAfter('?', "")))
            else -> respond(output, 404, "Not Found")
        }
    }

    private fun openPad(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        headers: Map<String, String>,
        query: Map<String, String>,
    ) {
        val key = headers["sec-websocket-key"] ?: return respond(output, 400, "Bad Request")
        when (authorize(query)) {
            Access.DENIED -> return respond(output, 403, "Forbidden")
            Access.LOCKED -> return respond(output, 429, "Too Many Requests")
            Access.GRANTED -> Unit
        }
        val clientId = query["id"]?.takeIf { ID.matches(it) } ?: return respond(output, 400, "Bad Request")
        val accept = MessageDigest.getInstance("SHA-1").digest((key + WEBSOCKET_GUID).toByteArray())
            .toByteString().base64()
        output.write(
            ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(),
        )
        output.flush()

        clients.remove(clientId)?.let { runCatching { it.socket.close() } }
        val port = seats.join(clientId, config.playerCount, listener.occupiedPorts())
        val isApp = query["app"] == "1"
        val client = Client(socket, output, port ?: -1, query["n"].orEmpty().take(40))
        if (port == null) {
            client.writeNow("F")
            return
        }
        clients[clientId] = client
        try {
            client.writeNow(
                PadProtocol.encodeWelcome(
                    PadProtocol.Welcome(port + 1, config.coreId, if (isApp) config.appToken else "", config.name),
                ),
            )
            if (!isApp) client.writeNow("L|" + config.layoutJson)
            client.writeNow(menuMessage())
            notifyPlayers()
            socket.soTimeout = SILENCE_TIMEOUT_MS
            readFrames(input, client, port)
        } finally {
            // A newer connection of the same phone keeps the seat.
            if (clients.remove(clientId, client)) {
                seats.leave(clientId)
                listener.onLeft(port)
                notifyPlayers()
            }
        }
    }

    private fun notifyPlayers() = listener.onPlayersChanged(clients.values.associate { it.port to it.name })

    private fun readFrames(input: InputStream, client: Client, port: Int) {
        while (running) {
            val first = input.read()
            val second = input.read()
            if (first < 0 || second < 0) return
            // Browsers and OkHttp always mask, and pad messages are tiny.
            if (second and 0x80 == 0 || first and 0x80 == 0) return
            var length = second and 0x7f
            if (length == 127) return
            if (length == 126) length = (readByte(input) shl 8) or readByte(input)
            if (length > MAX_MESSAGE) return
            val mask = ByteArray(4).also { readFully(input, it) }
            val payload = ByteArray(length).also { readFully(input, it) }
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            when (first and 0x0f) {
                0x1 -> {
                    val text = String(payload)
                    if (text == "M") listener.onMenu()
                    else PadProtocol.decodeState(text)?.let { listener.onState(port, it) }
                }
                0x8 -> return
                0x9 -> client.send(payload, 0xA)
            }
        }
    }

    private enum class Access { GRANTED, DENIED, LOCKED }

    @Synchronized
    private fun authorize(query: Map<String, String>): Access {
        query["t"]?.let { token ->
            val valid = same(token, sessionToken) || same(token, config.appToken)
            return if (valid) Access.GRANTED else Access.DENIED
        }
        val entered = query["c"] ?: return Access.DENIED
        if (now() < lockedUntil) return Access.LOCKED
        if (same(entered, code)) {
            wrongCodes = 0
            return Access.GRANTED
        }
        if (++wrongCodes >= MAX_WRONG_CODES) {
            wrongCodes = 0
            lockedUntil = now() + LOCK_MS
        }
        return Access.DENIED
    }

    private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private inner class Client(val socket: Socket, private val output: OutputStream, val port: Int, val name: String) {
        fun send(text: String) = send(text.toByteArray(), 0x1)

        fun send(payload: ByteArray, opcode: Int) {
            try {
                writer.execute { runCatching { write(payload, opcode) } }
            } catch (_: RejectedExecutionException) {
                // Server is stopping.
            }
        }

        fun writeNow(text: String) = write(text.toByteArray(), 0x1)

        @Synchronized
        private fun write(payload: ByteArray, opcode: Int) {
            val frame = ByteArrayOutputStream(payload.size + 4)
            frame.write(0x80 or opcode)
            if (payload.size < 126) {
                frame.write(payload.size)
            } else {
                frame.write(126)
                frame.write(payload.size shr 8)
                frame.write(payload.size and 0xff)
            }
            frame.write(payload)
            output.write(frame.toByteArray())
            output.flush()
        }
    }

    companion object {
        private const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val HANDSHAKE_TIMEOUT_MS = 5_000
        /** Phones repeat their state every second; silence means the connection is gone. */
        private const val SILENCE_TIMEOUT_MS = 4_000
        private const val MAX_SOCKETS = 16
        private const val MAX_HEADERS = 64
        private const val MAX_LINE = 4_096
        private const val MAX_MESSAGE = 256
        private const val MAX_WRONG_CODES = 5
        private const val LOCK_MS = 30_000L
        private val ID = Regex("[A-Za-z0-9-]{8,64}")

        fun randomToken(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.toByteString().hex()

        private fun respond(
            output: OutputStream,
            status: Int,
            reason: String,
            body: ByteArray = reason.toByteArray(),
            type: String = "text/plain; charset=utf-8",
        ) {
            output.write(
                ("HTTP/1.1 $status $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                    "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(),
            )
            output.write(body)
            output.flush()
        }

        private fun readLine(input: InputStream): String? {
            val line = ByteArrayOutputStream()
            while (line.size() < MAX_LINE) {
                when (val value = input.read()) {
                    -1 -> return null
                    '\n'.code -> return line.toString("UTF-8").trimEnd('\r')
                    else -> line.write(value)
                }
            }
            return null
        }

        private fun readByte(input: InputStream): Int = input.read().also { if (it < 0) throw IOException("closed") }

        private fun readFully(input: InputStream, target: ByteArray) {
            var offset = 0
            while (offset < target.size) {
                val count = input.read(target, offset, target.size - offset)
                if (count < 0) throw IOException("closed")
                offset += count
            }
        }

        private fun parseQuery(query: String): Map<String, String> = query.split('&').mapNotNull { part ->
            val separator = part.indexOf('=')
            if (separator <= 0) return@mapNotNull null
            runCatching {
                part.substring(0, separator) to URLDecoder.decode(part.substring(separator + 1), "UTF-8")
            }.getOrNull()
        }.toMap()
    }
}
