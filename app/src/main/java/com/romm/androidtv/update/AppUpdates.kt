package com.romm.androidtv.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.romm.androidtv.BuildConfig
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** What the feed file says about the newest version. */
@JsonClass(generateAdapter = false)
data class AppUpdate(
    val versionCode: Int,
    val versionName: String,
    val minSdk: Int = 25,
    /** File name next to the feed, or a full https address. */
    val file: String,
    val size: Long,
    val sha256: String,
    val notes: Map<String, String> = emptyMap(),
) {
    fun notesFor(language: String): String = notes[language] ?: notes["en"] ?: notes.values.firstOrNull().orEmpty()
}

/**
 * Looks for a newer version, downloads it and hands it to Android's installer.
 *
 * The checksum only guards against a broken download. That an update really comes from the same
 * author is checked by Android itself: it refuses a package signed with another key.
 */
class AppUpdates(
    private val feed: String,
    private val currentVersion: Int,
    private val sdk: Int,
    private val folder: File,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build(),
) {
    /** The newer version, null if this one is the newest. Throws without a connection. */
    fun find(): AppUpdate? {
        val body = client.newCall(Request.Builder().url(feed).header("Cache-Control", "no-cache").build()).execute().use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            it.body?.string().orEmpty()
        }
        val update = runCatching { adapter.fromJson(body) }.getOrNull() ?: throw IOException("unreadable feed")
        return update.takeIf { it.versionCode > currentVersion && it.minSdk <= sdk }
    }

    /** Downloads into the app's own cache; a complete earlier download is used again. */
    fun download(update: AppUpdate, progress: (Float) -> Unit): File {
        folder.mkdirs()
        val target = File(folder, "AndROMeda-${update.versionCode}.apk")
        if (target.length() == update.size && sha256(target) == update.sha256.lowercase()) return target
        folder.listFiles()?.forEach { it.delete() }
        val part = File(folder, "download.part")
        val url = feed.toHttpUrl().resolve(update.file) ?: throw IOException("bad address")
        val digest = MessageDigest.getInstance("SHA-256")
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val input = response.body?.byteStream() ?: throw IOException("empty")
            part.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var done = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    done += count
                    if (done > update.size) throw IOException("too long")
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    progress(done.toFloat() / update.size)
                }
            }
        }
        if (digest.digest().hex() != update.sha256.lowercase()) {
            part.delete()
            throw IOException("checksum")
        }
        if (!part.renameTo(target)) throw IOException("rename")
        return target
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().hex()
    }

    companion object {
        private val adapter = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build().adapter(AppUpdate::class.java)
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

        fun create(context: Context) = AppUpdates(
            feed = BuildConfig.UPDATE_FEED,
            currentVersion = BuildConfig.VERSION_CODE,
            sdk = Build.VERSION.SDK_INT,
            folder = File(context.cacheDir, "update"),
        )

        /** Since Android 8 every app needs its own permission to start an installation. */
        fun mayInstall(context: Context) =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

        fun openInstallPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
            val page = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            return runCatching { context.startActivity(page) }.isSuccess
        }

        fun install(context: Context, apk: File): Boolean {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.update", apk)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching { context.startActivity(intent) }.isSuccess
        }
    }
}
