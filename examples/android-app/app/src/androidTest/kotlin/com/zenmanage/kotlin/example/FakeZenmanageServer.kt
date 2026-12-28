package com.zenmanage.kotlin.example

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

data class RecordedRequest(val method: String, val path: String, val headers: Map<String, String>) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]
}

/**
 * Just enough of the Zenmanage API and CDN to run the SDK on a device without a network or a real
 * key: the rules metadata call, the rules payload, and the usage endpoint.
 */
class FakeZenmanageServer(@Volatile var rules: String) : Closeable {
    // Plain HTTP on the device's loopback only: a stand-in for the API that tests need no certificate for.
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) // nosemgrep: kotlin.lang.security.unencrypted-socket.unencrypted-socket
    private val usageRequests = LinkedBlockingQueue<RecordedRequest>()

    /** How many times the rules payload was asked for. */
    val rulesRequests = AtomicInteger()

    /** Runs when half of the rules payload is on its way. */
    @Volatile
    var halfwayThroughTheRules: () -> Unit = {}

    val endpoint: String = "http://127.0.0.1:${socket.localPort}"

    init {
        thread(isDaemon = true, name = "fake-zenmanage-server") {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: continue
                thread(isDaemon = true) { runCatching { client.use(::handle) } }
            }
        }
    }

    fun awaitUsageRequest(): RecordedRequest? = usageRequests.poll(10, TimeUnit.SECONDS)

    override fun close() {
        socket.close()
    }

    private fun handle(client: Socket) {
        val input = BufferedInputStream(client.getInputStream())
        val requestLine = readLine(input).split(" ")
        val headers = generateSequence { readLine(input).takeIf { it.isNotEmpty() } }
            .associate { line ->
                line.substringBefore(':').lowercase(Locale.ROOT) to line.substringAfter(':').trim()
            }
        val request = RecordedRequest(requestLine[0], requestLine[1], headers)

        val body = when {
            request.path == "/v1/flag-json" -> """{"data":{"cdn":"$endpoint","path":"/rules.json"}}"""
            request.path == "/rules.json" -> {
                rulesRequests.incrementAndGet()
                rules
            }
            request.path.endsWith("/usage") -> {
                usageRequests.put(request)
                "{}"
            }
            else -> null
        }

        val bytes = (body ?: "{}").toByteArray(Charsets.UTF_8)
        val status = if (body == null) "404 Not Found" else "200 OK"
        val head = "HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(head.toByteArray(Charsets.US_ASCII))
            write(bytes, 0, bytes.size / 2)
            flush()
            if (request.path == "/rules.json") {
                halfwayThroughTheRules()
            }
            // The rest comes in pieces, so that the client has to read more than once after the hook.
            for (start in bytes.size / 2 until bytes.size step PIECE_BYTES) {
                write(bytes, start, minOf(PIECE_BYTES, bytes.size - start))
                flush()
                Thread.sleep(1)
            }
        }
    }

    private fun readLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next < 0 || next == '\n'.code) break
            if (next != '\r'.code) line.write(next)
        }
        return line.toString("US-ASCII")
    }

    private companion object {
        const val PIECE_BYTES = 100
    }
}
