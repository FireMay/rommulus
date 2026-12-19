package com.romm.androidtv.achievements

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class AchievementsTest {
    private val s = '\u001f'

    @Test
    fun `reads news and the list`() {
        assertThat(AchievementNews.parse("unlocked${s}Erster Ärger${s}Ein Feind$s" + "5${s}https://x/b.png"))
            .isEqualTo(AchievementNews.Unlocked("Erster Ärger", "Ein Feind", 5, "https://x/b.png"))
        assertThat(AchievementNews.parse("loaded${s}Mana${s}3${s}40")).isEqualTo(AchievementNews.Loaded(3, 40))
        assertThat(AchievementNews.parse("login")).isEqualTo(AchievementNews.LoginNeeded)
        assertThat(AchievementNews.parse("offline")).isNull()
        assertThat(AchievementNews.parse("")).isNull()
        val list = Achievement.parseList("1${s}A${s}a${s}5$s${s}u\n0${s}B${s}b${s}10${s}3/7${s}v\n")
        assertThat(list.map { it.unlocked to it.progress }).containsExactly(true to "", false to "3/7")
    }

    @Test
    fun `login sends the password only in the body and tells refusal from no network`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"Success":true,"User":"Nils","Token":"abc"}"""))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"Success":false,"Error":"Invalid"}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        server.start()
        val url = server.url("/dorequest.php")
        assertThat(AchievementsApi.login("nils", "ge heim", "RomMulus/1", url)).isEqualTo(AchievementsLogin.Success("Nils", "abc"))
        val request = server.takeRequest()
        assertThat(request.path).isEqualTo("/dorequest.php")
        assertThat(request.body.readUtf8()).contains("r=login2", "p=ge%20heim")
        assertThat(AchievementsApi.login("nils", "x", "a", url)).isEqualTo(AchievementsLogin.Refused)
        assertThat(AchievementsApi.login("nils", "x", "a", url)).isEqualTo(AchievementsLogin.Offline)
        server.shutdown()
    }
}
