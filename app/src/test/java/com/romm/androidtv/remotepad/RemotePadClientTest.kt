package com.romm.androidtv.remotepad

import com.romm.androidtv.controller.LibretroPadState
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class RemotePadClientTest {
    private val events = LinkedBlockingQueue<String>()
    private val discoveryPort = DatagramSocket(0).use { it.localPort }
    private val server = PadServer(
        PadServer.Config("TV", "tv-1", "b".repeat(32), "fceumm", 2, "[]", { ByteArray(0) }, 0, discoveryPort),
        object : PadServer.Listener {
            override fun occupiedPorts() = emptySet<Int>()
            override fun onState(port: Int, state: LibretroPadState) { if (state.buttonsMask != 0) events += "state ${state.buttonsMask}" }
            override fun onMenu() { events += "menu" }
            override fun onPlayersChanged(players: Map<Int, String>) = Unit
            override fun onLeft(port: Int) { events += "left" }
        },
    )
    private val client = RemotePadClient(object : RemotePadClient.Listener {
        override fun onWelcome(welcome: PadProtocol.Welcome) { events += "welcome ${welcome.player} ${welcome.coreId} ${welcome.token}" }
        override fun onMenuOpen(open: Boolean) { events += "open $open" }
        override fun onFull() { events += "full" }
        override fun onClosed(reason: RemotePadClient.Closed) { events += "closed $reason" }
    })

    private fun next() = events.poll(6, TimeUnit.SECONDS)

    @AfterEach
    fun tearDown() {
        client.close()
        server.stop()
    }

    @Test
    fun `finds the TV, pairs by code, plays, and notices when the game ends`() {
        server.start()
        val target = discoverPadTargets(port = discoveryPort, destinations = listOf(InetAddress.getLoopbackAddress())).single()
        assertThat(target.name).isEqualTo("TV")

        client.connect(target.host, target.port, "phone-0001", "Nothing Phone (3) & Co", token = null, code = server.code)
        assertThat(next()).isEqualTo("welcome 1 fceumm ${"b".repeat(32)}")
        assertThat(next()).isEqualTo("open false")
        client.send(LibretroPadState(8, 0, 0, 0, 0))
        assertThat(next()).isEqualTo("state 8")
        client.menu()
        assertThat(next()).isEqualTo("menu")
        server.setMenuOpen(true)
        assertThat(next()).isEqualTo("open true")

        server.stop()
        assertThat(listOf(next(), next())).containsExactlyInAnyOrder("left", "closed LOST")
    }

    @Test
    fun `reports a wrong code and accepts the remembered token`() {
        val port = server.start()!!
        client.connect("127.0.0.1", port, "phone-0001", "x", token = null, code = if (server.code == "0000") "1" else "0000")
        assertThat(next()).isEqualTo("closed WRONG_CODE")
        client.connect("127.0.0.1", port, "phone-0001", "x", token = "b".repeat(32), code = null)
        assertThat(next()).startsWith("welcome 1")
    }
}
