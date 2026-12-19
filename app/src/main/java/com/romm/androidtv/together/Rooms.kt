package com.romm.androidtv.together

import com.romm.androidtv.remotepad.PadProtocol
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom

/** Why the guest connects: only to learn which game is played, or to play. */
enum class JoinPurpose(val wire: Char) { LOOK('K'), PLAY('J') }

/**
 * Waits for one other player: in the home network, over a private address such
 * as Tailscale's, and through the relay when one is configured.
 */
class RoomHost(
    private val code: String,
    private val relay: String,
    /** Describes the game; sent to whoever proves to know the code. */
    private val hello: () -> ByteArray,
    /** Called on a background thread with the player who wants to play. */
    private val onGuest: (RoomChannel) -> Unit,
    port: Int = PORT,
    private val allowed: (InetAddress) -> Boolean = PadProtocol::isPrivate,
) {
    private val server = runCatching { ServerSocket(port) }.getOrElse { ServerSocket(0) }
    private var discovery: DatagramSocket? = null
    private var relayChannel: RoomChannel? = null
    @Volatile private var closed = false
    private var wrong = 0
    private var lockedUntil = 0L

    val port: Int get() = server.localPort

    fun start() {
        thread("room-accept") {
            while (!closed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread("room-greet") { greet(socket) }
            }
        }
        thread("room-discovery") { answerDiscovery() }
        if (relay.isNotBlank()) thread("room-relay") { waitAtRelay() }
    }

    fun close() {
        closed = true
        runCatching { server.close() }
        runCatching { discovery?.close() }
        runCatching { relayChannel?.close() }
    }

    private fun greet(socket: Socket) {
        try {
            if (!allowed(socket.inetAddress) || isLocked()) return socket.close()
            socket.soTimeout = 5_000
            val nonce = ByteArray(16).also(SecureRandom()::nextBytes)
            socket.getOutputStream().write(nonce)
            val proof = ByteArray(32)
            java.io.DataInputStream(socket.getInputStream()).readFully(proof)
            if (!MessageDigest.isEqual(proof, RoomCode.proof(nonce, code))) {
                countWrong()
                return socket.close()
            }
            val channel = SocketChannel(socket)
            val purpose = channel.receive(5_000)?.type
            channel.send(HELLO, hello())
            // The guest closes after a look; closing here could cut off the answer.
            if (purpose == JoinPurpose.PLAY.wire) onGuest(channel)
        } catch (_: Exception) {
            runCatching { socket.close() }
        }
    }

    @Synchronized private fun isLocked() = System.currentTimeMillis() < lockedUntil

    @Synchronized private fun countWrong() {
        if (++wrong >= 5) {
            wrong = 0
            lockedUntil = System.currentTimeMillis() + 30_000
        }
    }

    private fun answerDiscovery() {
        val socket = runCatching { DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(DISCOVERY_PORT)) } }
            .getOrNull() ?: return
        discovery = socket
        val expected = "$DISCOVERY ${RoomCode.fingerprint(code)}"
        val buffer = ByteArray(128)
        while (!closed) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                if (!allowed(packet.address) || String(buffer, 0, packet.length) != expected) continue
                val answer = "$expected $port".toByteArray()
                socket.send(DatagramPacket(answer, answer.size, packet.socketAddress))
            } catch (_: IOException) {
                if (!closed) runCatching { Thread.sleep(200) }
            }
        }
    }

    private fun waitAtRelay() {
        while (!closed) {
            val channel = RelayChannel.open(relay, code, host = true)
            if (channel == null) {
                Thread.sleep(3_000)
                continue
            }
            relayChannel = channel
            try {
                while (!closed) {
                    when (channel.receive(1_000)?.type) {
                        JoinPurpose.LOOK.wire -> channel.send(HELLO, hello())
                        JoinPurpose.PLAY.wire -> {
                            channel.send(HELLO, hello())
                            onGuest(channel) // Returns when the player left; then wait for the next.
                        }
                    }
                }
            } catch (_: IOException) {
                // Connection to the relay dropped: open the room again.
            }
            channel.close()
        }
    }

    companion object {
        const val PORT = 47830
        const val DISCOVERY_PORT = 47831
        const val HELLO = 'H'
        internal const val DISCOVERY = "ROMMULUS-ROOM-1"

        /** A Tailscale-style address (100.64.0.0/10), which also works away from home. */
        fun tailscaleAddress(): String? = addresses().firstOrNull {
            val octets = it.address
            octets[0].toInt() == 100 && (octets[1].toInt() and 0xC0) == 64
        }?.hostAddress

        internal fun addresses(): List<Inet4Address> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
        }.getOrDefault(emptyList())
    }
}

/** A connection to the host together with its description of the game. */
class Joined(val channel: RoomChannel, val hello: ByteArray)

object RoomGuest {
    /** Tries the home network, then the address from the invite, then the relay. */
    fun join(
        invite: Invite,
        relay: String,
        purpose: JoinPurpose,
        discoveryPort: Int = RoomHost.DISCOVERY_PORT,
        broadcast: () -> List<InetAddress> = ::broadcastAddresses,
    ): Joined? {
        find(invite.code, discoveryPort, broadcast())?.let { found ->
            connect(found, invite.code, purpose)?.let { return it }
        }
        invite.address?.let { text ->
            val host = text.substringBefore(':')
            val port = text.substringAfter(':').toIntOrNull()?.takeIf { it in 1..65535 }
            val address = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (port != null && address != null && PadProtocol.isPrivate(address)) {
                connect(InetSocketAddress(address, port), invite.code, purpose)?.let { return it }
            }
        }
        if (relay.isBlank()) return null
        val channel = RelayChannel.open(relay, invite.code, host = false) ?: return null
        channel.send(purpose.wire)
        return greeted(channel)
    }

    private fun connect(to: InetSocketAddress, code: String, purpose: JoinPurpose): Joined? {
        val socket = Socket()
        return try {
            socket.connect(to, 2_500)
            socket.soTimeout = 5_000
            val nonce = ByteArray(16)
            java.io.DataInputStream(socket.getInputStream()).readFully(nonce)
            socket.getOutputStream().write(RoomCode.proof(nonce, code))
            val channel = SocketChannel(socket)
            channel.send(purpose.wire)
            greeted(channel)
        } catch (_: IOException) {
            runCatching { socket.close() }
            null
        }
    }

    private fun greeted(channel: RoomChannel): Joined? {
        val hello = runCatching {
            val end = System.currentTimeMillis() + 8_000
            var answer: RoomMessage? = null
            while (answer?.type != RoomHost.HELLO && System.currentTimeMillis() < end) answer = channel.receive(1_000)
            answer?.takeIf { it.type == RoomHost.HELLO }
        }.getOrNull()
        if (hello == null) {
            channel.close()
            return null
        }
        return Joined(channel, hello.body)
    }

    private fun find(code: String, port: Int, targets: List<InetAddress>): InetSocketAddress? = runCatching {
        DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 400
            val question = "${RoomHost.DISCOVERY} ${RoomCode.fingerprint(code)}"
            val bytes = question.toByteArray()
            val buffer = ByteArray(128)
            repeat(3) {
                targets.forEach { runCatching { socket.send(DatagramPacket(bytes, bytes.size, it, port)) } }
                try {
                    while (true) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val answer = String(buffer, 0, packet.length)
                        val found = answer.removePrefix("$question ").toIntOrNull()
                        if (answer.startsWith(question) && found != null && found in 1..65535) {
                            return InetSocketAddress(packet.address, found)
                        }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    // Ask again: a single broadcast is easily lost on Wi-Fi.
                }
            }
            null
        }
    }.getOrNull()

    private fun broadcastAddresses(): List<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast } + InetAddress.getByName("255.255.255.255")
    }.getOrDefault(emptyList())
}

private fun thread(name: String, run: () -> Unit) = Thread(run, name).apply { isDaemon = true }.start()
