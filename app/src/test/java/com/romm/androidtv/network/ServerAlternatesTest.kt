package com.romm.androidtv.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ServerAlternatesTest {
    private val other = MockWebServer()
    private val map = mutableMapOf<String, String>()
    // A private address nobody listens on: the "home" address while away.
    private val home = "http://127.0.0.1:1"

    @BeforeEach fun setUp() {
        other.start()
        ServerAlternates.useStore(object : ServerAlternates.Store {
            override fun get(key: String) = map[key]
            override fun put(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
            override fun keys() = map.keys.toSet()
        })
    }

    @AfterEach fun tearDown() { runCatching { other.shutdown() } }

    private fun tailscale() = other.url("/").toString().trimEnd('/')
    private val client = OkHttpClient.Builder().addInterceptor(ServerAlternates.Rewriter()).build()

    @Test fun `without further addresses nothing changes`() {
        assertThat(ServerAlternates.alternates(home)).isEmpty()
        val url = okhttp3.HttpUrl.Builder().scheme("http").host("127.0.0.1").port(1).build()
        assertThat(ServerAlternates.primaryFor(url)).isNull()
    }

    @Test fun `the list keeps valid new addresses only`() {
        assertThat(ServerAlternates.add(home, tailscale())).isTrue()
        assertThat(ServerAlternates.add(home, tailscale())).isFalse()
        assertThat(ServerAlternates.add(home, home)).isFalse()
        assertThat(ServerAlternates.add(home, "kein server")).isFalse()
        ServerAlternates.remove(home, ServerAlternates.alternates(home).single())
        assertThat(ServerAlternates.alternates(home)).isEmpty()
    }

    @Test fun `requests for the saved address go to the one that answers`() {
        ServerAlternates.add(home, tailscale())
        other.enqueue(MockResponse().setBody("{}")) // heartbeat
        other.enqueue(MockResponse().setBody("games"))
        val response = client.newCall(Request.Builder().url("$home/api/roms?x=1").build()).execute()
        assertThat(response.body!!.string()).isEqualTo("games")
        other.takeRequest()
        assertThat(other.takeRequest().path).isEqualTo("/api/roms?x=1")
        assertThat(ServerAlternates.current(home)).isEqualTo(ServerAlternates.alternates(home).single())
    }

    @Test fun `cookies are filed under the saved address`() {
        ServerAlternates.add(home, tailscale())
        other.enqueue(MockResponse().setBody("{}"))
        ServerAlternates.probe(home)
        val moved = okhttp3.HttpUrl.Builder().scheme("http").host(other.hostName).port(other.port).encodedPath("/api/x").build()
        assertThat(ServerAlternates.toPrimary(moved).toString()).isEqualTo("$home/api/x")
    }
}
