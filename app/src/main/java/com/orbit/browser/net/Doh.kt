package com.orbit.browser.net

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.net.IDN
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * DNS-over-HTTPS (RFC 8484, wire format). Off = system DNS.
 * If the DoH server cannot be reached, system DNS is used; an authoritative "no such name"
 * (e.g. a blocking resolver) is never retried on system DNS.
 */
object Doh : Dns {

    const val OFF = 0
    const val CUSTOM = 4

    private class Provider(val url: String, val bootstrap: List<String>)

    private val providers = mapOf(
        1 to Provider("https://cloudflare-dns.com/dns-query", listOf("1.1.1.1", "1.0.0.1")),
        2 to Provider("https://dns.quad9.net/dns-query", listOf("9.9.9.9", "149.112.112.112")),
        3 to Provider("https://dns.adguard-dns.com/dns-query", listOf("94.140.14.14", "94.140.15.15"))
    )

    private class Entry(val addresses: List<InetAddress>, val expires: Long)

    /** One per setting, so a late answer from the old server never enters the new cache. */
    private class State(val key: String, val url: HttpUrl, val client: OkHttpClient) {
        val cache = ConcurrentHashMap<String, Entry>()
        val inflight = ConcurrentHashMap<String, FutureTask<List<InetAddress>>>()
        @Volatile var backoffUntil = 0L
    }

    /** [addresses] empty = the server says there are none; [blocked] = it refused the name. */
    private class Answer(val addresses: List<InetAddress>, val ttl: Long, val blocked: Boolean = false)

    @Volatile private var state: State? = null

    val active: Boolean get() = state != null

    fun isValidUrl(url: String): Boolean = url.trim().toHttpUrlOrNull()?.isHttps == true

    @Synchronized
    fun configure(mode: Int, customUrl: String) {
        val provider = providers[mode]
        val raw = if (mode == CUSTOM) customUrl.trim() else provider?.url.orEmpty()
        val url = raw.toHttpUrlOrNull()?.takeIf { it.isHttps }
        if (url == null) {
            state = null
            return
        }
        if (state?.key == raw) return
        // The server's own name: fixed addresses for the built-in ones, system DNS otherwise.
        val bootstrap = provider?.bootstrap.orEmpty().map { InetAddress.getByName(it) }
        val client = OkHttpClient.Builder()
            .callTimeout(5, TimeUnit.SECONDS)
            .dns(object : Dns {
                override fun lookup(hostname: String) =
                    if (bootstrap.isNotEmpty() && hostname == url.host) bootstrap
                    else Dns.SYSTEM.lookup(hostname)
            })
            .build()
        client.dispatcher.maxRequests = 64
        client.dispatcher.maxRequestsPerHost = 64
        state = State(raw, url, client)
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val s = state ?: return Dns.SYSTEM.lookup(hostname)
        val host = hostname.trimEnd('.').lowercase()
        if (isLocal(host)) return Dns.SYSTEM.lookup(hostname)

        val now = System.nanoTime() / 1_000_000
        val cached = s.cache[host]
        if (cached != null && now < cached.expires) return cached.addresses
        // Server unreachable: an answer up to an hour old beats asking system DNS.
        val stale = cached?.takeIf { now < it.expires + 3_600_000 }?.addresses
        // Did not resolve a moment ago (no such name, or blocked): answer the same without asking again.
        if (RequestPolicy.dns.waitMs(host) > 0) throw UnknownHostException(hostname)
        if (now < s.backoffUntil) return stale ?: Dns.SYSTEM.lookup(hostname)

        // Requests for the same host share one query.
        val task = FutureTask { resolve(s, host, hostname, stale) }
        val running = s.inflight.putIfAbsent(host, task) ?: task.also {
            try {
                it.run()
            } finally {
                s.inflight.remove(host)
            }
        }
        return try {
            running.get()
        } catch (e: ExecutionException) {
            throw e.cause as? UnknownHostException ?: UnknownHostException(hostname)
        }
    }

    private fun resolve(s: State, host: String, hostname: String, stale: List<InetAddress>?): List<InetAddress> {
        val lock = Object()
        val answers = arrayOfNulls<Answer>(2) // A, AAAA
        var finished = 0

        fun addresses() = answers.filterNotNull().flatMap { it.addresses }
        fun store() {
            val useful = answers.filterNotNull().filter { it.addresses.isNotEmpty() }
            if (useful.isEmpty()) return
            if (s.cache.size > 500) s.cache.clear()
            val ttl = useful.minOf { it.ttl }.coerceIn(60, 600)
            s.cache[host] = Entry(addresses(), System.nanoTime() / 1_000_000 + ttl * 1000)
        }

        listOf(1, 28).forEachIndexed { index, type ->
            fun finish(answer: Answer?) = synchronized(lock) {
                answers[index] = answer
                finished++
                store() // a late answer still completes the cache entry
                lock.notifyAll()
            }
            val request = request(s, host, type)
            if (request == null) {
                finish(null)
            } else {
                s.client.newCall(request).enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = finish(null)
                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) =
                        finish(runCatching { read(response, type) }.getOrNull())
                })
            }
        }

        synchronized(lock) {
            val deadline = System.nanoTime() / 1_000_000 + 6_000
            var grace = 0L
            while (finished < 2) {
                val now = System.nanoTime() / 1_000_000
                // Once one family has addresses, give the other only 150 ms more.
                if (grace == 0L && addresses().isNotEmpty()) grace = now + 150
                val wait = (if (grace == 0L) deadline else minOf(grace, deadline)) - now
                if (wait <= 0) break
                lock.wait(wait)
            }
            val found = addresses()
            if (found.isNotEmpty()) {
                RequestPolicy.dns.ok(host)
                return found
            }
            if (answers.any { it != null && (it === answers[0] || it.blocked) }) {
                s.cache.remove(host)
                RequestPolicy.dns.fail(host)
                throw UnknownHostException(hostname)
            }
        }
        s.backoffUntil = System.nanoTime() / 1_000_000 + 30_000
        return stale ?: Dns.SYSTEM.lookup(hostname)
    }

    /** IP literals and LAN names stay on system DNS. */
    private fun isLocal(host: String) =
        ':' in host || host.all { it.isDigit() || it == '.' } || '.' !in host ||
            host.endsWith(".local") || host.endsWith(".lan") ||
            host.endsWith(".localhost") || host.endsWith(".home.arpa")

    private fun request(s: State, host: String, type: Int): Request? {
        val query = runCatching { encode(host, type) }.getOrNull() ?: return null
        return Request.Builder()
            .url(s.url)
            .header("Accept", "application/dns-message")
            .post(query.toRequestBody("application/dns-message".toMediaType()))
            .build()
    }

    private fun read(response: okhttp3.Response, type: Int): Answer? = response.use {
        if (!it.isSuccessful) null else decode(it.body!!.bytes(), type)
    }

    private fun encode(host: String, type: Int): ByteArray {
        val out = ByteArrayOutputStream()
        // id 0, recursion desired, one question
        out.write(byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in IDN.toASCII(host, IDN.ALLOW_UNASSIGNED).split('.')) {
            require(label.length in 1..63)
            out.write(label.length)
            out.write(label.toByteArray(Charsets.US_ASCII))
        }
        out.write(byteArrayOf(0, 0, type.toByte(), 0, 1))
        return out.toByteArray()
    }

    /** null = unusable reply (server error). */
    private fun decode(m: ByteArray, type: Int): Answer? {
        fun u8(i: Int) = m[i].toInt() and 0xFF
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        fun skipName(start: Int): Int {
            var i = start
            while (true) {
                val n = u8(i)
                if (n == 0) return i + 1
                if (n and 0xC0 == 0xC0) return i + 2
                i += n + 1
            }
        }
        if (m.size < 12 || u8(2) and 0x80 == 0) return null
        val rcode = u8(3) and 0x0F
        if (rcode == 3) return Answer(emptyList(), 0, true)
        if (rcode != 0) return null

        var i = 12
        repeat(u16(4)) { i = skipName(i) + 4 }
        val addresses = ArrayList<InetAddress>()
        var ttl = 600L
        var blocked = false
        repeat(u16(6)) {
            i = skipName(i)
            val recordType = u16(i)
            val recordTtl = (u16(i + 4).toLong() shl 16) or u16(i + 6).toLong()
            val length = u16(i + 8)
            i += 10
            if (recordType == type && length == if (type == 1) 4 else 16) {
                val address = InetAddress.getByAddress(m.copyOfRange(i, i + length))
                if (address.isAnyLocalAddress) {
                    blocked = true
                } else {
                    addresses.add(address)
                    ttl = minOf(ttl, recordTtl)
                }
            }
            i += length
        }
        return Answer(addresses, ttl, blocked && addresses.isEmpty())
    }
}
