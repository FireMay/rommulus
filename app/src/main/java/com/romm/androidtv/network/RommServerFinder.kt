package com.romm.androidtv.network

import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import okhttp3.OkHttpClient
import okhttp3.Request

data class FoundRommServer(val origin: String, val version: String)

/**
 * Looks for RomM servers in the home network. RomM does not announce itself, so
 * this tries the usual ports of the local /24 network and keeps only addresses
 * whose public heartbeat really is RomM's. No credentials are ever sent.
 */
class RommServerFinder(
    private val hosts: () -> List<String> = ::homeNetworkHosts,
    private val ports: List<Int> = DEFAULT_PORTS,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    /** Emits each server as soon as it answers and completes when the search is done. */
    fun search(): Flow<FoundRommServer> = channelFlow {
        val targets = hosts()
        val limit = Semaphore(PARALLEL)
        // Port by port, so the most likely addresses of every device come first.
        for (port in ports) for (host in targets) {
            limit.acquire()
            launch {
                try {
                    probe(host, port)
                } finally {
                    limit.release()
                }
            }
        }
    }.flowOn(dispatcher)

    private suspend fun ProducerScope<FoundRommServer>.probe(host: String, port: Int) {
        val open = runCatching {
            Socket().use { it.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS) }
        }.isSuccess
        if (!open) return
        val origin = if (port == 80) "http://$host" else "http://$host:$port"
        val version = runCatching {
            http.newCall(Request.Builder().url("$origin/api/heartbeat").build()).execute().use { response ->
                if (!response.isSuccessful) null else rommVersion(response.peekBody(MAX_BODY_BYTES).string())
            }
        }.getOrNull() ?: return
        send(FoundRommServer(origin, version))
    }

    companion object {
        /** RomM's own default first, then ports people commonly map it to. */
        internal val DEFAULT_PORTS = listOf(8080, 80, 8095, 8998, 3000, 8081, 8082, 8085, 8088, 8090, 5000, 8000)
        private const val PARALLEL = 48
        private const val CONNECT_TIMEOUT_MS = 400
        private const val MAX_BODY_BYTES = 256L * 1024

        internal fun rommVersion(body: String): String? {
            // Other apps also offer /api/heartbeat; only RomM has these sections.
            if ("\"SYSTEM\"" !in body || "\"FRONTEND\"" !in body) return null
            return HeartbeatParser.parse(body).response?.version?.takeIf { it.isNotBlank() }
        }

        /** Wi-Fi and cable only: never scans a mobile provider's network or a VPN. */
        internal fun homeNetworkHosts(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
                .filter { it.name.startsWith("wlan") || it.name.startsWith("eth") }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && it.isSiteLocalAddress }
                .mapNotNull { it.hostAddress }
                .flatMap(::neighbours)
                .distinct()
        }.getOrDefault(emptyList())

        internal fun neighbours(address: String): List<String> {
            val prefix = address.substringBeforeLast('.')
            return (1..254).map { "$prefix.$it" }
        }
    }
}
