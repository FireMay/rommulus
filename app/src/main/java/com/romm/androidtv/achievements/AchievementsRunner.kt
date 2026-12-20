package com.romm.androidtv.achievements

import com.romm.androidtv.BuildConfig
import com.romm.androidtv.emulation.nativehost.NativeLibretroHost
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class Achievement(
    val unlocked: Boolean,
    val title: String,
    val description: String,
    val points: Int,
    val progress: String,
    val badgeUrl: String,
) {
    companion object {
        internal fun parseList(text: String): List<Achievement> = text.lineSequence().mapNotNull { line ->
            val f = line.split('\u001f')
            if (f.size < 6) null else Achievement(f[0] == "1", f[1], f[2], f[3].toIntOrNull() ?: 0, f[4], f[5])
        }.toList()
    }
}

/** Something to show over the game. */
sealed interface AchievementNews {
    data class Unlocked(val title: String, val description: String, val points: Int, val badgeUrl: String) : AchievementNews
    data class Loaded(val unlocked: Int, val total: Int) : AchievementNews
    data class Completed(val game: String) : AchievementNews
    data object LoginNeeded : AchievementNews

    companion object {
        internal fun parse(event: String): AchievementNews? {
            val f = event.split('\u001f')
            return when (f[0]) {
                "unlocked" -> if (f.size < 5) null else Unlocked(f[1], f[2], f[3].toIntOrNull() ?: 0, f[4])
                "loaded" -> if (f.size < 4) null else Loaded(f[2].toIntOrNull() ?: 0, f[3].toIntOrNull() ?: 0)
                "completed" -> Completed(f.getOrElse(1) { "" })
                "login" -> LoginNeeded
                // No achievements for this game, or no internet: nothing the player must do now.
                else -> null
            }
        }
    }
}

/** Connects the native achievements runtime with the network and the screen. */
class AchievementsRunner(private val native: NativeLibretroHost) {
    private val _news = MutableStateFlow<AchievementNews?>(null)
    val news: StateFlow<AchievementNews?> = _news.asStateFlow()
    private val _available = MutableStateFlow(false)
    /** True once the game was recognized and has achievements. */
    val available: StateFlow<Boolean> = _available.asStateFlow()

    private val client = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
    private val requests = Executors.newFixedThreadPool(3)
    @Volatile private var closed = false
    private var pump: Thread? = null

    fun start(user: String, token: String, gamePath: String) {
        pump = Thread({
            native.nativeAchievementsStart(user, token, gamePath)
            val agent = "AndROMeda/${BuildConfig.VERSION_NAME} " + String(native.nativeAchievementsUserAgent())
            var shownUntil = 0L
            while (!closed) {
                native.nativeAchievementsTakeRequest(200)?.let { request -> runCatching { requests.execute { send(request, agent) } } }
                if (native.nativeIsPaused()) native.nativeAchievementsIdle()
                val now = System.currentTimeMillis()
                if (now < shownUntil) continue
                // One message after the other, each long enough to read.
                val next = AchievementNews.parse(String(native.nativeAchievementsTakeEvent()))
                if (next is AchievementNews.Loaded) _available.value = true
                _news.value = next
                if (next != null) shownUntil = now + SHOW_MS
            }
        }, "achievements").apply { isDaemon = true; start() }
    }

    private fun send(request: Array<String>, agent: String) {
        val (id, url, form, type) = request
        val (status, body) = try {
            val builder = Request.Builder().url(url).header("User-Agent", agent)
            if (form.isNotEmpty()) builder.post(form.toByteArray().toRequestBody(type.ifEmpty { FORM }.toMediaType()))
            client.newCall(builder.build()).execute().use { it.code to (it.body?.bytes() ?: ByteArray(0)) }
        } catch (_: Exception) {
            0 to ByteArray(0)
        }
        if (!closed) native.nativeAchievementsRespond(id.toInt(), status, body)
    }

    fun list(): List<Achievement> = Achievement.parseList(String(native.nativeAchievementsList()))

    /** Call before the core is unloaded. */
    fun close() {
        closed = true
        requests.shutdownNow()
        runCatching { requests.awaitTermination(2, TimeUnit.SECONDS) }
        pump?.join(2_000)
    }

    private companion object {
        const val SHOW_MS = 4_500L
        const val FORM = "application/x-www-form-urlencoded"
    }
}
