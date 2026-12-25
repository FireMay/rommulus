package com.romm.androidtv.network

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Further addresses of the same RomM server, e.g. the home network address and the Tailscale one.
 *
 * The saved address stays the identity of the server: sessions, tokens, caches and save files keep
 * using it. Only on the wire is a request for it sent to whichever address answers right now.
 */
object ServerAlternates {
    private const val PREFS = "server_alternates"
    /** Where the lists are kept: the app's preferences, or a plain map in tests. */
    internal interface Store {
        fun get(key: String): String?
        fun put(key: String, value: String?)
        fun keys(): Set<String>
    }

    private class PrefsStore(private val prefs: SharedPreferences) : Store {
        override fun get(key: String) = prefs.getString(key, null)
        override fun put(key: String, value: String?) {
            prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
        }
        override fun keys(): Set<String> = prefs.all.keys
    }

    @Volatile private var store: Store? = null

    internal fun useStore(store: Store) {
        this.store = store
        inUse.clear()
        probedAt.clear()
    }
    private val inUse = ConcurrentHashMap<String, String>()
    private val probedAt = ConcurrentHashMap<String, Long>()
    private val locks = ConcurrentHashMap<String, Any>()

    private val probeClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun init(context: Context) {
        if (store != null) return
        store = PrefsStore(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
        // A new network (home WLAN, mobile data, a hotspot) usually means another address answers.
        runCatching {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = recheckAll()
                override fun onLost(network: Network) = recheckAll()
            })
        }
    }

    private fun key(origin: String): String? =
        (RommServerAddress.parseAndNormalize(origin) as? ServerAddressResult.Valid)?.origin

    fun alternates(primary: String): List<String> {
        val k = key(primary) ?: return emptyList()
        return store?.get(k)?.split('\n')?.filter { it.isNotBlank() }.orEmpty()
    }

    /** Returns false for an address that is not valid or is the main address itself. */
    fun add(primary: String, address: String): Boolean {
        val k = key(primary) ?: return false
        val a = key(address) ?: return false
        if (a == k || a in alternates(k)) return false
        save(k, alternates(k) + a)
        return true
    }

    fun remove(primary: String, address: String) {
        val k = key(primary) ?: return
        save(k, alternates(k) - address)
        if (inUse[k] == address) inUse.remove(k)
    }

    private fun save(primary: String, list: List<String>) {
        store?.put(primary, list.takeIf { it.isNotEmpty() }?.joinToString("\n"))
        probedAt.remove(primary)
    }

    /** The address requests for [primary] currently go to. */
    fun current(primary: String): String {
        val k = key(primary) ?: return primary
        return inUse[k] ?: k
    }

    private fun primaries(): List<String> = store?.keys()?.toList().orEmpty()

    /** The configured main address that [url] belongs to, if it has further addresses. */
    internal fun primaryFor(url: HttpUrl): String? {
        val uri = url.toUri()
        return primaries().firstOrNull { RommOrigin.parse(it)?.containsUri(uri) == true }
    }

    internal fun move(url: HttpUrl, from: String, to: String): HttpUrl {
        if (from == to) return url
        val a = RommOrigin.parse(from) ?: return url
        val b = RommOrigin.parse(to) ?: return url
        val target = b.toUrl().toHttpUrlOrNull() ?: return url
        val rest = url.encodedPath.removePrefix(a.path)
        return url.newBuilder()
            .scheme(target.scheme)
            .host(target.host)
            .port(target.port)
            .encodedPath(b.path + rest.ifEmpty { "/" })
            .build()
    }

    /** Maps a request sent to an alternative address back to the main address (for cookies). */
    internal fun toPrimary(url: HttpUrl): HttpUrl {
        val uri = url.toUri()
        for ((primary, address) in inUse) {
            if (address != primary && RommOrigin.parse(address)?.containsUri(uri) == true) return move(url, address, primary)
        }
        return url
    }

    private fun recheckAll() {
        for (primary in primaries()) {
            probedAt.remove(primary)
            Thread({ runCatching { probe(primary) } }, "server-alternates").start()
        }
    }

    /**
     * Finds the address that answers, preferring the main address and then the order of the list.
     * Calls that fail at the same moment share one search.
     */
    internal fun probe(primary: String, failed: String? = null, force: Boolean = false): String? = synchronized(locks.getOrPut(primary) { Any() }) {
        val last = probedAt[primary]
        val now = System.currentTimeMillis()
        if (!force && last != null && now - last < 5_000 && inUse[primary] != failed) return inUse[primary] ?: primary
        val candidates = listOf(primary) + alternates(primary)
        // 0 = still waiting, 1 = answered, 2 = no answer
        val result = IntArray(candidates.size)
        val signal = Object()
        fun settle(i: Int, value: Int) = synchronized(signal) { result[i] = value; signal.notifyAll() }
        candidates.forEachIndexed { i, origin ->
            val heartbeat = (origin.trimEnd('/') + "/api/heartbeat").toHttpUrlOrNull()
            if (heartbeat == null) {
                settle(i, 2)
                return@forEachIndexed
            }
            probeClient.newCall(Request.Builder().url(heartbeat).build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = settle(i, 2)
                override fun onResponse(call: Call, response: Response) {
                    val ok = response.isSuccessful
                    response.close()
                    settle(i, if (ok) 1 else 2)
                }
            })
        }
        // Done as soon as the best address that can still win has answered.
        val deadline = now + 5_000
        var found: String? = null
        synchronized(signal) {
            while (true) {
                val first = result.indexOfFirst { it != 2 }
                if (first < 0) break
                if (result[first] == 1) {
                    found = candidates[first]
                    break
                }
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                signal.wait(left)
            }
        }
        probedAt[primary] = System.currentTimeMillis()
        found?.let { inUse[primary] = it }
        found
    }

    /** Sends requests for a main address with alternatives to the one that answers. */
    class Rewriter : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val primary = primaryFor(request.url) ?: return chain.proceed(request)
            val target = inUse[primary] ?: if (probedAt[primary] == null) probe(primary) ?: primary else primary
            try {
                return chain.proceed(request.newBuilder().url(move(request.url, primary, target)).build())
            } catch (e: IOException) {
                if (chain.call().isCanceled()) throw e
                val better = runCatching { probe(primary, failed = target) }.getOrNull()
                if (better == null || better == target) throw e
                return chain.proceed(request.newBuilder().url(move(request.url, primary, better)).build())
            }
        }
    }
}
