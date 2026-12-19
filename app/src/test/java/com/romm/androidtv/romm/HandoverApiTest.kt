package com.romm.androidtv.romm

import com.romm.androidtv.together.LibraryTogether
import java.time.Duration
import java.time.Instant
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class HandoverApiTest {
    @Test
    fun `names survive the server and other states are ignored`() {
        val server = MockWebServer()
        val name = HandoverApi.fileName("Pokémon: Rote Edition?", "Nils' 2. Fire TV", "gambatte", 32, 1_800_000_000_000)
        // RomM drops or replaces these characters in file names.
        assertThat(name).doesNotContainAnyWhitespaces().doesNotContainPattern("[\\\\/:|*?\"<>%]")
        server.enqueue(MockResponse().setBody("""[{"id":9,"rom_id":4,"file_name":"$name","emulator":"rommulus-handover"},
            {"id":8,"rom_id":4,"file_name":"quick.state","emulator":"snes9x"},
            {"id":7,"rom_id":4,"file_name":"broken.state","emulator":"rommulus-handover"}]"""))
        server.enqueue(MockResponse().setBody("[]"))
        server.enqueue(MockResponse().setBody("""{"id":77,"igdb_id":5,"name":"x"}"""))
        server.enqueue(MockResponse().setResponseCode(404))
        server.start()
        val api = HandoverApi(OkHttpClient()) { server.url("/").toString() }

        val found = api.list().single()
        assertThat(found.game).isEqualTo("Pokémon: Rote Edition?")
        assertThat(found.device).isEqualTo("Nils' 2. Fire TV")
        assertThat(found.fits(64)).isTrue()
        assertThat(found.copy(coreId = "pcsx_rearmed").fits(64)).isFalse()
        assertThat(found.copy(coreId = "pcsx_rearmed").fits(32)).isTrue()
        assertThat(server.takeRequest().path).isEqualTo("/api/states")

        api.delete(listOf(9))
        val deletion = server.takeRequest()
        assertThat(deletion.path).isEqualTo("/api/states/delete")
        assertThat(deletion.body.readUtf8()).isEqualTo("""{"states":[9]}""")

        assertThat(api.romIdBySha1("ab")).isEqualTo(77)
        assertThat(api.romIdBySha1("cd")).isNull()
        server.shutdown()
    }

    @Test
    fun `sending replaces an older handover of the same game`() {
        val server = MockWebServer()
        val old = HandoverApi.fileName("Mana", "Handy", "snes9x", 64, 1_800_000_000_000)
        server.enqueue(MockResponse().setBody("""[{"id":3,"rom_id":4,"file_name":"$old","emulator":"rommulus-handover"}]"""))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("[3]"))
        server.start()
        HandoverApi(OkHttpClient()) { server.url("/").toString() }.send(4, "Mana", "Handy", "snes9x", 64, byteArrayOf(1, 2, 3))
        server.takeRequest()
        val upload = server.takeRequest()
        assertThat(upload.path).isEqualTo("/api/states?rom_id=4&emulator=rommulus-handover")
        assertThat(upload.body.readUtf8()).contains("name=\"stateFile\"; filename=\"snes9x~64~")
        assertThat(server.takeRequest().body.readUtf8()).isEqualTo("""{"states":[3]}""")
        server.shutdown()
    }

    @Test
    fun `offers go to the other device first`() {
        val now = Instant.now()
        val mine = Handover(1, 1, "Mana", "Handy", "snes9x", 64, now.minusSeconds(30))
        assertThat(LibraryTogether.isForThisDevice(mine, "Fire TV", now)).isTrue()
        assertThat(LibraryTogether.isForThisDevice(mine, "Handy", now)).isFalse()
        assertThat(LibraryTogether.isForThisDevice(mine, "Handy", now.plus(Duration.ofMinutes(10)))).isTrue()
        assertThat(LibraryTogether.isForThisDevice(mine, "Fire TV", now.plus(Duration.ofDays(20)))).isFalse()
    }
}
