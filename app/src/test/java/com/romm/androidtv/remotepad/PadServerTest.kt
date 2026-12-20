package com.romm.androidtv.remotepad

import com.romm.androidtv.controller.LibretroPadState
import com.romm.androidtv.controller.config.CoreControllerProfiles
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class PadServerTest {
    private val http = OkHttpClient()
    private val events = LinkedBlockingQueue<String>()
    @Volatile private var occupied = emptySet<Int>()
    private var clock = 0L
    private lateinit var server: PadServer
    private var port = 0
    private val discoveryPort = DatagramSocket(0).use { it.localPort }

    @BeforeEach
    fun setUp() {
        val profile = CoreControllerProfiles.byCoreId("snes9x")!!
        server = PadServer(
            PadServer.Config(
                name = "Wohnzimmer|TV", deviceId = "tv-1", appToken = "a".repeat(32), coreId = "snes9x",
                playerCount = 2, layoutJson = padLayoutJson(profile) { it },
                page = { File("src/main/assets/pad/index.html").readBytes() }, port = 0, discoveryPort = discoveryPort,
            ),
            object : PadServer.Listener {
                override fun occupiedPorts() = occupied
                override fun onState(port: Int, state: LibretroPadState) { events += "state $port ${state.buttonsMask} ${state.leftX}" }
                override fun onMenu() { events += "menu" }
                override fun onPlayersChanged(players: Map<Int, String>) { events += "players ${players.keys.sorted()}" }
                override fun onLeft(port: Int) { events += "left $port" }
            },
            now = { clock },
        )
        port = server.start()!!
    }

    @AfterEach
    fun tearDown() {
        server.stop()
        http.dispatcher.executorService.shutdown()
    }

    private inner class Phone(query: String) : WebSocketListener() {
        val inbox = LinkedBlockingQueue<String>()
        val socket: WebSocket = http.newWebSocket(Request.Builder().url("http://127.0.0.1:$port/ws?$query").build(), this)
        override fun onMessage(webSocket: WebSocket, text: String) { inbox += text }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { inbox += "failed ${response?.code}" }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        fun next(): String = inbox.poll(5, TimeUnit.SECONDS) ?: error("no message")
    }

    private fun event(): String = events.poll(6, TimeUnit.SECONDS) ?: error("no event")

    @Test
    fun `two phones get two players and the third is told it is full`() {
        val first = Phone("t=${server.sessionToken}&id=phone-0001")
        assertThat(first.next()).isEqualTo("W|1|snes9x||Wohnzimmer TV")
        assertThat(first.next()).startsWith("L|[{")
        assertThat(first.next()).isEqualTo("P|0")
        val second = Phone("c=${server.code}&app=1&id=phone-0002")
        assertThat(PadProtocol.decodeWelcome(second.next())!!.let { it.player to it.token }).isEqualTo(2 to "a".repeat(32))
        assertThat(Phone("t=${server.sessionToken}&id=phone-0003").next()).isEqualTo("F")
    }

    @Test
    fun `input and menu key arrive and a closed phone releases its player`() {
        val phone = Phone("t=${server.sessionToken}&id=phone-0001")
        phone.next()
        assertThat(event()).isEqualTo("players [0]")
        phone.socket.send(PadProtocol.encodeState(LibretroPadState(257, -32767, 0, 0, 0)))
        assertThat(event()).isEqualTo("state 0 257 -32767")
        phone.socket.send("M")
        assertThat(event()).isEqualTo("menu")
        phone.socket.close(1000, null)
        assertThat(event()).isEqualTo("left 0")
        assertThat(event()).isEqualTo("players []")
    }

    @Test
    fun `a silent phone is dropped so no button stays pressed`() {
        Phone("t=${server.sessionToken}&id=phone-0001").next()
        assertThat(event()).isEqualTo("players [0]")
        assertThat(event()).isEqualTo("left 0")
    }

    @Test
    fun `reconnecting keeps the player and physical controllers are skipped`() {
        occupied = setOf(0)
        assertThat(Phone("t=${server.sessionToken}&id=phone-0001").next()).startsWith("W|2|")
        occupied = emptySet()
        assertThat(Phone("t=${server.sessionToken}&id=phone-0001").next()).startsWith("W|2|")
        assertThat(generateSequence { events.poll(300, TimeUnit.MILLISECONDS) }.toList()).doesNotContain("left 1")
    }

    @Test
    fun `wrong token and missing credentials are refused`() {
        assertThat(Phone("t=nope&id=phone-0001").next()).isEqualTo("failed 403")
        assertThat(Phone("id=phone-0001").next()).isEqualTo("failed 403")
    }

    @Test
    fun `guessing the code locks it for a while`() {
        val wrong = if (server.code == "0000") "0001" else "0000"
        repeat(5) { assertThat(Phone("c=$wrong&id=phone-0001").next()).isEqualTo("failed 403") }
        assertThat(Phone("c=${server.code}&id=phone-0001").next()).isEqualTo("failed 429")
        clock += 31_000
        assertThat(Phone("c=${server.code}&id=phone-0001").next()).startsWith("W|1|")
    }

    @Test
    fun `serves only the pad page`() {
        fun get(path: String) = http.newCall(Request.Builder().url("http://127.0.0.1:$port$path").build()).execute()
        get("/").use { assertThat(it.body!!.string()).contains("AndROMeda Controller") }
        get("/../../etc/passwd").use { assertThat(it.code).isEqualTo(404) }
    }

    @Test
    fun `answers discovery`() {
        DatagramSocket().use { socket ->
            socket.soTimeout = 3_000
            val request = PadProtocol.DISCOVERY_REQUEST.toByteArray()
            socket.send(DatagramPacket(request, request.size, InetAddress.getLoopbackAddress(), discoveryPort))
            val packet = DatagramPacket(ByteArray(256), 256).also(socket::receive)
            assertThat(PadProtocol.decodeAnnouncement(String(packet.data, 0, packet.length)))
                .isEqualTo(PadProtocol.Announcement(port, "tv-1", "Wohnzimmer TV"))
        }
    }
}
