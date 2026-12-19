package com.romm.androidtv.together

import java.net.InetAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(40)
class TogetherTest {
    private class FakeEngine(private val state: ByteArray, private val save: ByteArray? = null) : TogetherEngine {
        val log = CopyOnWriteArrayList<String>()
        val received = CopyOnWriteArrayList<Byte>()
        @Volatile var loaded: ByteArray? = null
        @Volatile var diverged = false
        @Volatile var acceptState = true
        @Volatile var outgoing: ByteArray? = null
        override fun hold() { log += "hold" }
        override fun start(player: Int, delay: Int, generation: Int) { log += "start $player $generation"; diverged = false }
        override fun stop() { log += "stop" }
        override fun take(timeoutMs: Int): ByteArray? { Thread.sleep(5); return outgoing.also { outgoing = null } }
        override fun receive(packets: ByteArray) = received.addAll(packets.toList())
        override fun desynced() = diverged
        override fun capture() = state
        override fun apply(state: ByteArray): Boolean { loaded = state; return acceptState }
        override fun ownSave() = save
        override fun otherSave(save: ByteArray): Boolean { log += "save ${save.size}"; return true }
    }

    private class Events : TogetherSession.Listener {
        val playing = CompletableFuture<Unit>()
        val paused = CompletableFuture<Boolean>()
        override fun onPlaying() { playing.complete(Unit) }
        override fun onOtherPaused(paused: Boolean) { this.paused.complete(paused) }
    }

    private val hello = GameHello(core = "Snes9x", sha1 = "ab", game = "Secret of Mana", player = "Nils")
    private val local = { listOf(InetAddress.getLoopbackAddress()) }

    private fun <T> async(run: () -> T): CompletableFuture<T> = CompletableFuture.supplyAsync(run) { Thread(it).start() }

    @Test
    fun `two players find each other, share the state and exchange presses`() {
        val hostEngine = FakeEngine(ByteArray(300_000) { (it % 7).toByte() })
        val guestEngine = FakeEngine(ByteArray(1))
        val hostEvents = Events()
        val guestEvents = Events()
        val hostEnd = CompletableFuture<TogetherEnd>()
        val code = RoomCode.create()
        val host = RoomHost(code, "", hello::toBytes, {
            hostEnd.complete(TogetherSession(hostEngine, it, TogetherMode.COOP, hostEvents).runHost())
        }, port = 0)
        host.start()
        try {
            val look = RoomGuest.join(Invite(code), "", JoinPurpose.LOOK, broadcast = local)!!
            assertThat(GameHello.parse(look.hello)).isEqualTo(hello)
            look.channel.close()

            val joined = RoomGuest.join(Invite(code), "", JoinPurpose.PLAY, broadcast = local)!!
            val session = TogetherSession(guestEngine, joined.channel, TogetherMode.COOP, guestEvents)
            val guestEnd = async { session.runGuest(GameHello.parse(joined.hello)!!, hello.copy(player = "Gast")) }
            hostEvents.playing.get(10, TimeUnit.SECONDS)
            guestEvents.playing.get(10, TimeUnit.SECONDS)
            assertThat(guestEngine.loaded).isEqualTo(hostEngine.loaded).hasSize(300_000)
            assertThat(hostEngine.log).contains("start 0 1")
            assertThat(guestEngine.log).contains("start 1 1")

            guestEngine.outgoing = byteArrayOf(1, 2, 3)
            waitFor { hostEngine.received.size == 3 }

            hostEngine.diverged = true
            waitFor { "start 1 2" in guestEngine.log }

            session.setPaused(true)
            assertThat(hostEvents.paused.get(5, TimeUnit.SECONDS)).isTrue()
            session.leave()
            assertThat(guestEnd.get(5, TimeUnit.SECONDS)).isEqualTo(TogetherEnd.LEFT)
            assertThat(hostEnd.get(5, TimeUnit.SECONDS)).isEqualTo(TogetherEnd.LEFT)
            assertThat(hostEngine.log.last()).isEqualTo("stop")
        } finally {
            host.close()
        }
    }

    @Test
    fun `a different game version is refused before anything is changed`() {
        val engine = FakeEngine(ByteArray(10))
        val hostEnd = CompletableFuture<TogetherEnd>()
        val code = RoomCode.create()
        val host = RoomHost(code, "", hello::toBytes, {
            hostEnd.complete(TogetherSession(engine, it, TogetherMode.COOP, Events()).runHost())
        }, port = 0)
        host.start()
        try {
            val joined = RoomGuest.join(Invite(code), "", JoinPurpose.PLAY, broadcast = local)!!
            val guest = TogetherSession(FakeEngine(ByteArray(1)), joined.channel, TogetherMode.COOP, Events())
            assertThat(guest.runGuest(hello, hello.copy(sha1 = "cd"))).isEqualTo(TogetherEnd.DIFFERENT_VERSION)
            assertThat(hostEnd.get(5, TimeUnit.SECONDS)).isEqualTo(TogetherEnd.DIFFERENT_VERSION)
            assertThat(engine.log).doesNotContain("hold")
        } finally {
            host.close()
        }
    }

    @Test
    fun `link cable sends the guest's own save`() {
        val engine = FakeEngine(ByteArray(10))
        val events = Events()
        val link = hello.copy(mode = TogetherMode.LINK)
        val code = RoomCode.create()
        val host = RoomHost(code, "", link::toBytes, {
            TogetherSession(engine, it, TogetherMode.LINK, events).runHost()
        }, port = 0)
        host.start()
        try {
            val joined = RoomGuest.join(Invite(code), "", JoinPurpose.PLAY, broadcast = local)!!
            val guest = TogetherSession(FakeEngine(ByteArray(1), ByteArray(8192)), joined.channel, TogetherMode.LINK, Events())
            async { guest.runGuest(link, link) }
            events.playing.get(10, TimeUnit.SECONDS)
            assertThat(engine.log).contains("save 8192")
            guest.leave()
        } finally {
            host.close()
        }
    }

    @Test
    fun `a wrong code gets nothing and locks after five tries`() {
        val code = "ABCDEFGH"
        val host = RoomHost(code, "", hello::toBytes, {}, port = 0)
        host.start()
        try {
            val address = "127.0.0.1:${host.port}"
            repeat(5) {
                assertThat(RoomGuest.join(Invite("HGFEDCBA", address), "", JoinPurpose.LOOK, broadcast = { emptyList() })).isNull()
            }
            assertThat(RoomGuest.join(Invite(code, address), "", JoinPurpose.LOOK, broadcast = { emptyList() })).isNull()
        } finally {
            host.close()
        }
    }

    @Test
    fun `relay carries large messages in parts`() {
        val peers = CopyOnWriteArrayList<WebSocket>()
        val relay = MockWebServer()
        fun side() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { peers += webSocket }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                assertThat(bytes.size).isLessThan(1024 * 1024)
                peers.first { it !== webSocket }.send(bytes)
            }
        })
        relay.enqueue(side())
        relay.enqueue(side())
        relay.start()
        val url = relay.url("/").toString()
        val host = RelayChannel.open(url, "ABCDEFGH", host = true)!!
        val guest = RelayChannel.open(url, "ABCDEFGH", host = false)!!
        waitFor { peers.size == 2 }
        val big = ByteArray(1_700_000) { (it * 31).toByte() }
        host.send('T', big)
        host.send('G', byteArrayOf(4, 1))
        val first = guest.receive(5_000)!!
        assertThat(first.type).isEqualTo('T')
        assertThat(first.body).isEqualTo(big)
        assertThat(guest.receive(5_000)!!.type).isEqualTo('G')
        assertThat(relay.takeRequest().path).isEqualTo("/room/ABCDEFGH?role=host")
        host.close()
        guest.close()
        // The mock server waits for sockets a real relay would simply drop.
        runCatching { relay.shutdown() }
    }

    @Test
    fun `codes survive how people type them`() {
        assertThat(RoomCode.parse(" abcd-efgh ")).isEqualTo("ABCDEFGH")
        assertThat(RoomCode.parse("ABCD-EFG")).isNull()
        assertThat(RoomCode.parse("ABCD-EFG0")).isNull()
        assertThat(RoomCode.parse(RoomCode.display(RoomCode.create()))).isNotNull()
        assertThat(Invite("ABCDEFGH", "100.64.1.2:47830").link("https://x.dev/", "Mana & Co"))
            .isEqualTo("https://x.dev/j/ABCDEFGH#g=Mana+%26+Co&a=100.64.1.2:47830")
        assertThat(Invite.parse("ABCD-EFGH", "evil.example:80")).isEqualTo(Invite("ABCDEFGH", null))
    }

    @Test
    fun `delay follows the connection`() {
        assertThat(TogetherSession.delayFor(List(8) { 4.0 })).isEqualTo(2)
        assertThat(TogetherSession.delayFor(List(8) { 80.0 })).isEqualTo(4)
        assertThat(TogetherSession.delayFor(List(8) { 900.0 })).isEqualTo(12)
    }

    private fun waitFor(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "timed out" }
            Thread.sleep(10)
        }
    }
}
