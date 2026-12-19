package com.romm.androidtv.network

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RommServerFinderTest {
    private val heartbeat = """{"SYSTEM":{"VERSION":"5.4.1","SHOW_SETUP_WIZARD":false},"FRONTEND":{"DISABLE_USERPASS_LOGIN":false}}"""

    private fun server(response: MockResponse) = MockWebServer().apply { enqueue(response); start() }

    @Test
    fun `finds RomM and ignores everything else`() {
        val romm = server(MockResponse().setBody(heartbeat))
        val other = server(MockResponse().setBody("""{"version":"1.0"}"""))
        val redirect = server(MockResponse().setResponseCode(302).setHeader("Location", "https://example.com"))
        val closed = java.net.ServerSocket(0).use { it.localPort }
        val finder = RommServerFinder(
            hosts = { listOf("127.0.0.1") },
            ports = listOf(closed, other.port, redirect.port, romm.port),
        )

        val found = runBlocking { finder.search().toList() }

        assertThat(found).containsExactly(FoundRommServer("http://127.0.0.1:${romm.port}", "5.4.1"))
        val request = romm.takeRequest()
        assertThat(request.path).isEqualTo("/api/heartbeat")
        assertThat(request.getHeader("Authorization")).isNull()
        listOf(romm, other, redirect).forEach { it.shutdown() }
    }

    @Test
    fun `searches only the own network`() {
        val hosts = RommServerFinder.neighbours("192.168.178.64")
        assertThat(hosts).hasSize(254).contains("192.168.178.1", "192.168.178.254").allMatch { it.startsWith("192.168.178.") }
    }
}
