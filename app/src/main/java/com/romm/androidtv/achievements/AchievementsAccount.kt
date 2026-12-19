package com.romm.androidtv.achievements

import android.content.Context
import com.romm.androidtv.romm.ClientToken
import com.romm.androidtv.romm.ClientTokenStore
import com.squareup.moshi.Moshi
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** The player's RetroAchievements login. Only the token is kept, encrypted; never the password. */
class AchievementsAccount(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("achievements", Context.MODE_PRIVATE)
    private val tokens = ClientTokenStore(context)

    val user: String? get() = prefs.getString("user", null)
    val token: String? get() = user?.let { tokens.getToken(SERVER, it)?.raw }

    fun save(user: String, token: String): Boolean {
        val stored = tokens.setToken(SERVER, user, ClientToken(token))
        if (stored != com.romm.androidtv.auth.TokenPersistResult.Success) return false
        prefs.edit().putString("user", user).apply()
        return true
    }

    fun forget() {
        user?.let { tokens.clearToken(SERVER, it) }
        prefs.edit().remove("user").apply()
    }

    companion object {
        const val SERVER = "https://retroachievements.org"
    }
}

sealed interface AchievementsLogin {
    data class Success(val user: String, val token: String) : AchievementsLogin
    data object Refused : AchievementsLogin
    data object Offline : AchievementsLogin
}

object AchievementsApi {
    private val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    private val json = Moshi.Builder().build().adapter(Map::class.java)

    /** Exchanges the password for a token; runs on the calling thread. */
    fun login(
        user: String,
        password: String,
        agent: String,
        url: HttpUrl = "${AchievementsAccount.SERVER}/dorequest.php".toHttpUrl(),
    ): AchievementsLogin = try {
        val form = FormBody.Builder().add("r", "login2").add("u", user).add("p", password).build()
        client.newCall(Request.Builder().url(url).header("User-Agent", agent).post(form).build()).execute().use { response ->
            val answer = runCatching { json.fromJson(response.body?.string().orEmpty()) }.getOrNull()
            val token = answer?.get("Token") as? String
            when {
                answer?.get("Success") == true && !token.isNullOrBlank() ->
                    AchievementsLogin.Success(answer["User"] as? String ?: user, token)
                response.code in 400..499 || answer?.get("Success") == false -> AchievementsLogin.Refused
                else -> AchievementsLogin.Offline
            }
        }
    } catch (_: IOException) {
        AchievementsLogin.Offline
    }
}
