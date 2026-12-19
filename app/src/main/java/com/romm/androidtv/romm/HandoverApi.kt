package com.romm.androidtv.romm

import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A running game parked on the RomM server for another device. */
data class Handover(
    val stateId: Long,
    val romId: Long,
    val game: String,
    val device: String,
    val coreId: String,
    /** Pointer size of the device that wrote the state: 32 or 64. */
    val bits: Int,
    val createdAt: Instant,
) {
    /** Some cores write states only their own processor type can read back. */
    fun fits(deviceBits: Int): Boolean = bits == deviceBits || coreId in PORTABLE_CORES

    companion object {
        /** Verified to continue bit-identically between 32- and 64-bit ARM. */
        val PORTABLE_CORES = setOf("snes9x", "fceumm", "gambatte", "mgba")
    }
}

/**
 * Moves a running game between devices through RomM's own state storage, so
 * both directions work the same and the devices need not be on at once.
 */
class HandoverApi(private val client: OkHttpClient, private val origin: () -> String) {
    @JsonClass(generateAdapter = false)
    internal data class StateJson(
        val id: Long,
        val rom_id: Long,
        val file_name: String = "",
        val emulator: String? = null,
        val created_at: String? = null,
    )

    private val adapter = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        .adapter<List<StateJson>>(Types.newParameterizedType(List::class.java, StateJson::class.java))

    /** Uploads the state and removes older handovers of the same game. */
    @Throws(IOException::class)
    fun send(romId: Long, game: String, device: String, coreId: String, bits: Int, state: ByteArray) {
        val older = list().filter { it.romId == romId }
        val url = url("states")?.addQueryParameter("rom_id", romId.toString())
            ?.addQueryParameter("emulator", EMULATOR)?.build() ?: throw IOException("no server")
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart(
                "stateFile",
                fileName(game, device, coreId, bits, System.currentTimeMillis()),
                state.toRequestBody("application/octet-stream".toMediaType()),
            ).build()
        execute(Request.Builder().url(url).post(body).build())
        runCatching { delete(older.map { it.stateId }) }
    }

    @Throws(IOException::class)
    fun list(): List<Handover> {
        val url = url("states")?.build() ?: return emptyList()
        val states = adapter.fromJson(String(execute(Request.Builder().url(url).build()))).orEmpty()
        return states.filter { it.emulator == EMULATOR }.mapNotNull(::parse).sortedByDescending { it.createdAt }
    }

    @Throws(IOException::class)
    fun download(handover: Handover): ByteArray {
        val url = url("states/${handover.stateId}/content")?.build() ?: throw IOException("no server")
        return execute(Request.Builder().url(url).build())
    }

    @Throws(IOException::class)
    fun delete(ids: List<Long>) {
        if (ids.isEmpty()) return
        val url = url("states/delete")?.build() ?: return
        val body = """{"states":[${ids.joinToString(",")}]}""".toRequestBody("application/json".toMediaType())
        execute(Request.Builder().url(url).post(body).build())
    }

    /** The library entry with exactly this file, or null when this RomM does not have it. */
    @Throws(IOException::class)
    fun romIdBySha1(sha1: String): Long? {
        val url = url("roms/by-hash")?.addQueryParameter("sha1_hash", sha1)?.build() ?: return null
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            return Regex("\"id\"\\s*:\\s*(\\d+)").find(response.body?.string().orEmpty())?.groupValues?.get(1)?.toLongOrNull()
        }
    }

    private fun url(path: String): HttpUrl.Builder? = "${origin().trimEnd('/')}/api/$path".toHttpUrlOrNull()?.newBuilder()

    private fun execute(request: Request): ByteArray = client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
        response.body?.bytes() ?: ByteArray(0)
    }

    companion object {
        /** Marks our states, so ordinary save states of other programs are never touched. */
        const val EMULATOR = "rommulus-handover"

        /** RomM keeps only the file name, so everything the other device must know goes in there. */
        internal fun fileName(game: String, device: String, coreId: String, bits: Int, time: Long): String =
            listOf(coreId, bits.toString(), time.toString(), pack(device.take(24)), pack(game.take(60)))
                .joinToString("~") + ".state"

        internal fun parse(json: StateJson): Handover? {
            val parts = json.file_name.removeSuffix(".state").split("~")
            if (parts.size != 5) return null
            val time = parts[2].toLongOrNull()?.let(Instant::ofEpochMilli)
                ?: runCatching { OffsetDateTime.parse(json.created_at).toInstant() }.getOrNull() ?: return null
            return Handover(
                json.id, json.rom_id, unpack(parts[4]), unpack(parts[3]), parts[0], parts[1].toIntOrNull() ?: return null, time,
            )
        }

        // Percent signs and other special characters may be cleaned away by the server.
        private fun pack(text: String) = URLEncoder.encode(text, "UTF-8").replace("*", "%2A").replace("_", "%5F").replace("%", "_")
        private fun unpack(text: String) = runCatching { URLDecoder.decode(text.replace("_", "%"), "UTF-8") }.getOrDefault("")
    }
}
