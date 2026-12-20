package com.romm.androidtv.update

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AppUpdatesTest {
    @TempDir lateinit var tmp: File
    private val server = MockWebServer()
    private val apk = ByteArray(300_000) { (it * 7).toByte() }
    private val sum = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }

    @AfterEach fun stop() { runCatching { server.shutdown() } }

    private fun updates(version: Int = 10100, sdk: Int = 25) =
        AppUpdates(server.url("/x/update.json").toString(), version, sdk, File(tmp, "update"))

    private fun feed(version: Int, sha: String = sum, minSdk: Int = 25) = server.enqueue(
        MockResponse().setBody(
            """{"versionCode":$version,"versionName":"1.2.0","minSdk":$minSdk,"file":"App.apk","size":${apk.size},"sha256":"$sha","notes":{"de":"Neu","en":"New"}}""",
        ),
    )

    @Test fun `only a newer version that fits counts`() {
        feed(10100)
        assertThat(updates().find()).isNull()
        feed(10200, minSdk = 30)
        assertThat(updates().find()).isNull()
        feed(10200)
        val found = updates().find()!!
        assertThat(found.versionName).isEqualTo("1.2.0")
        assertThat(found.notesFor("de")).isEqualTo("Neu")
        assertThat(found.notesFor("fr")).isEqualTo("New")
    }

    @Test fun `no feed is an error and not up to date`() {
        server.enqueue(MockResponse().setResponseCode(404))
        assertThrows(IOException::class.java) { updates().find() }
        server.enqueue(MockResponse().setBody("<html>"))
        assertThrows(IOException::class.java) { updates().find() }
    }

    @Test fun `downloads next to the feed once`() {
        feed(10200)
        val update = updates().find()!!
        server.takeRequest()
        server.enqueue(MockResponse().setBody(Buffer().write(apk)))
        var progress = 0f
        val file = updates().download(update) { progress = it }
        assertThat(server.takeRequest().path).isEqualTo("/x/App.apk")
        assertThat(file.readBytes()).isEqualTo(apk)
        assertThat(progress).isEqualTo(1f)
        updates().download(update) {}
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test fun `a broken download is thrown away`() {
        feed(10200, sha = "0".repeat(64))
        val update = updates().find()!!
        server.enqueue(MockResponse().setBody(Buffer().write(apk)))
        assertThrows(IOException::class.java) { updates().download(update) {} }
        assertThat(File(tmp, "update").listFiles()!!.toList()).isEmpty()
    }
}
