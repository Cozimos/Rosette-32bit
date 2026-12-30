package com.orbit.browser.net

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Loopback HTTP proxy whose only job is to resolve names with [Doh]; WebView has no DNS hook.
 * HTTPS goes through CONNECT, so TLS stays end to end.
 */
internal class DohProxy {

    private val server = ServerSocket(0, 64, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(null, r, "orbit-doh-proxy", 256 * 1024).apply { isDaemon = true }
    }

    val port: Int get() = server.localPort

    init {
        pool.execute {
            while (!server.isClosed) {
                try {
                    val client = server.accept()
                    pool.execute { handle(client) }
                } catch (_: Throwable) {
                    // One failed accept must not stop all browsing.
                    try { Thread.sleep(100) } catch (_: InterruptedException) {}
                }
            }
        }
    }

    private fun handle(client: Socket) {
        var remote: Socket? = null
        try {
            client.soTimeout = 60_000
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()
            val head = readHead(input) ?: return
            val first = head[0].split(' ')
            if (first.size != 3) return
            val (method, target, version) = first
            val tunnel = method == "CONNECT"

            val authority: String
            var path = ""
            if (tunnel) {
                authority = target
            } else {
                if (!target.startsWith("http://", true)) return
                val rest = target.substring(7)
                val cut = rest.indexOfFirst { it == '/' || it == '?' }
                authority = (if (cut < 0) rest else rest.substring(0, cut)).substringAfterLast('@')
                path = if (cut < 0) "/" else rest.substring(cut).let { if (it[0] == '?') "/$it" else it }
            }
            val colon = authority.lastIndexOf(':')
            val hasPort = colon > authority.lastIndexOf(']')
            val host = (if (hasPort) authority.substring(0, colon) else authority)
                .removeSurrounding("[", "]")
            val port = if (hasPort) authority.substring(colon + 1).toInt() else 80

            remote = try {
                connect(host, port)
            } catch (_: IOException) {
                output.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            client.soTimeout = 0
            client.tcpNoDelay = true
            val up = remote.getOutputStream()
            val down = BufferedInputStream(remote.getInputStream())
            val server = remote

            if (tunnel) {
                output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                pool.execute { pipe(input, up, server, client) }
            } else {
                val upgrade = head.any { it.startsWith("Upgrade:", true) }
                writeHead(up, "$method $path $version", head, upgrade)
                pool.execute { pipe(input, up, server, client) }
                // "Connection: close" on the reply too, so this socket is never reused for another host.
                val reply = readHead(down) ?: return
                writeHead(output, reply[0], reply, upgrade)
            }
            pipe(down, output, client, server)
        } catch (_: Throwable) {
        } finally {
            close(client)
            remote?.let { close(it) }
        }
    }

    /** Happy Eyeballs: a new attempt every 250 ms, the first socket to connect wins. */
    private fun connect(host: String, port: Int): Socket {
        val (v6, v4) = Doh.lookup(host).partition { it.address.size == 16 }
        val order = (0 until maxOf(v4.size, v6.size))
            .flatMap { listOfNotNull(v4.getOrNull(it), v6.getOrNull(it)) }
        val results = LinkedBlockingQueue<Pair<Socket, Boolean>>()
        val attempts = ArrayList<Socket>()
        var winner: Socket? = null
        var started = 0
        var failed = 0
        try {
            while (winner == null && failed < order.size) {
                if (started < order.size) {
                    val address = order[started++]
                    val socket = Socket()
                    attempts.add(socket)
                    pool.execute {
                        val ok = try {
                            socket.connect(InetSocketAddress(address, port), 10_000)
                            true
                        } catch (_: Throwable) {
                            false
                        }
                        results.add(socket to ok)
                    }
                }
                // With addresses left, wait 250 ms; otherwise wait for an attempt to end.
                val wait = if (started < order.size) 250L else 11_000L
                val result = results.poll(wait, TimeUnit.MILLISECONDS)
                if (result == null) {
                    if (started < order.size) continue else break
                }
                if (result.second) winner = result.first else failed++
            }
        } finally {
            attempts.filter { it !== winner }.forEach { close(it) }
        }
        return winner?.apply { tcpNoDelay = true } ?: throw IOException("connect failed")
    }

    /** Request or status line plus headers, without consuming the body. */
    private fun readHead(input: InputStream): List<String>? {
        val bytes = StringBuilder()
        while (!bytes.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0 || bytes.length > 256 * 1024) return null
            bytes.append(b.toChar()) // ISO-8859-1: bytes survive unchanged
        }
        return bytes.toString().removeSuffix("\r\n\r\n").split("\r\n")
    }

    private fun writeHead(out: OutputStream, first: String, head: List<String>, upgrade: Boolean) {
        val text = StringBuilder(first).append("\r\n")
        for (line in head.drop(1)) {
            val name = line.substringBefore(':').trim().lowercase()
            if (name == "proxy-connection" || name == "proxy-authorization") continue
            if (!upgrade && (name == "connection" || name == "keep-alive")) continue
            text.append(line).append("\r\n")
        }
        if (!upgrade) text.append("Connection: close\r\n")
        out.write(text.append("\r\n").toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    /** Copies until EOF, then half-closes [to]; an error closes both sides. */
    private fun pipe(input: InputStream, output: OutputStream, to: Socket, from: Socket) {
        try {
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
                output.flush()
            }
            to.shutdownOutput()
        } catch (_: Throwable) {
            close(to)
            close(from)
        }
    }

    private fun close(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }
}
