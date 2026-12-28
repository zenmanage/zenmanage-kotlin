package com.zenmanage.kotlin.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.zenmanage.kotlin.config.Logger
import com.zenmanage.kotlin.context.Attribute
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.errors.FetchRulesException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** How requests go over the wire: methods, headers, statuses, redirects, and threading. */
class ApiClientTransportTest {
    private data class Seen(val method: String, val path: String, val headers: Map<String, String>) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private lateinit var server: HttpServer
    private lateinit var endpoint: String
    private val seen = CopyOnWriteArrayList<Seen>()
    private val usage = LinkedBlockingQueue<Seen>()
    private val debugMessages = LinkedBlockingQueue<String>()
    private val warnings = CopyOnWriteArrayList<String>()
    private val serverThreads = Executors.newCachedThreadPool()

    private val logger = object : Logger {
        override fun debug(message: String) {
            debugMessages.put(message)
        }

        override fun info(message: String) = Unit

        override fun warn(message: String) {
            warnings += message
        }

        override fun error(message: String, throwable: Throwable) = Unit
    }

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = serverThreads
        endpoint = "http://127.0.0.1:${server.address.port}"
        server.start()
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
        serverThreads.shutdownNow()
    }

    @Test
    fun usageReportIsAPostThatAnnouncesAnEmptyBody() {
        serve("/v1/flags/") { respond(it, 200) }

        client().reportUsage("new-ui", null)

        val request = usage.poll(5, TimeUnit.SECONDS)!!
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.path).isEqualTo("/v1/flags/new-ui/usage")
        assertThat(request.header("Content-Length")).isEqualTo("0")
        assertThat(request.header("Content-Type")).isEqualTo("application/json")
        assertThat(request.header("X-ZEN-API-KEY")).isEqualTo("srv_test")
        assertThat(request.header("X-ZEN-CLIENT-AGENT")).isEqualTo("zenmanage-kotlin/1.2.3")
    }

    @Test
    fun nonAsciiContextAndDefaultArriveIntactAsAsciiJson() {
        serve("/v1/flags/") { respond(it, 200) }
        val context = Context.single("user", "u-1", "Zoë 日本 🚀").addAttribute(Attribute("city", listOf("Köln")))

        client().reportUsage("greeting", context, "héllo")

        val request = usage.poll(5, TimeUnit.SECONDS)!!
        val contextHeader = request.header("X-ZEN-CONTEXT")!!
        val defaultHeader = request.header("X-ZEN-DEFAULT-VALUE")!!
        assertThat((contextHeader + defaultHeader).all { it.code in 32..126 }).isTrue()
        val mapper = jacksonObjectMapper()
        assertThat(mapper.readValue(contextHeader, Map::class.java)).isEqualTo(context.toMap())
        assertThat(mapper.readValue(defaultHeader, Map::class.java)).isEqualTo(mapOf("greeting" to "héllo"))
    }

    @Test
    fun reportUsageReturnsWithoutWaitingForTheServer() {
        val release = CountDownLatch(1)
        val answered = CountDownLatch(1)
        serve("/v1/flags/") {
            release.await(10, TimeUnit.SECONDS)
            respond(it, 200)
            answered.countDown()
        }

        client().reportUsage("new-ui", null)

        assertThat(answered.count).isEqualTo(1L)
        release.countDown()
        assertThat(answered.await(5, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun failedUsageReportIsLoggedAndNotThrown() {
        serve("/v1/flags/") { respond(it, 500, "nope") }

        client().reportUsage("new-ui", null)

        assertThat(debugMessages.poll(5, TimeUnit.SECONDS)).isEqualTo("Failed to report usage: status 500")
    }

    @Test
    fun aUsageReportThatGetsNoAnswerTimesOut() {
        val release = CountDownLatch(1)
        serve("/v1/flags/") {
            release.await(20, TimeUnit.SECONDS)
            respond(it, 200)
        }

        client().reportUsage("new-ui", null)

        // The usage timeout is 5 seconds, well inside the server's 20.
        assertThat(debugMessages.poll(10, TimeUnit.SECONDS)).startsWith("Failed to report usage: ")
        release.countDown()
    }

    @Test
    fun usageReportsBeyondTheQueueLimitAreRejected() {
        val executor = newUsageExecutor(1, 1)
        val release = CountDownLatch(1)
        executor.execute { release.await(10, TimeUnit.SECONDS) }
        executor.execute { }

        assertThrows<RejectedExecutionException> { executor.execute { } }

        release.countDown()
        executor.shutdown()
    }

    @Test
    fun flagKeyThatCannotBeAUrlIsLoggedAndNotThrown() {
        client().reportUsage("not a url", null)

        assertThat(debugMessages.poll(5, TimeUnit.SECONDS)).startsWith("Failed to report usage: ")
    }

    @Test
    fun a401IsNotRetried() = assertRejectedAtOnce(401)

    @Test
    fun a403IsNotRetried() = assertRejectedAtOnce(403)

    @Test
    fun a404IsNotRetried() = assertRejectedAtOnce(404)

    @Test
    fun a401FromTheCdnIsNotRetried() = assertRejectedByTheCdnAtOnce(401)

    @Test
    fun a403FromTheCdnIsNotRetried() = assertRejectedByTheCdnAtOnce(403)

    @Test
    fun a404FromTheCdnIsNotRetried() = assertRejectedByTheCdnAtOnce(404)

    @Test
    fun a429IsTriedThreeTimes() = assertTriedThreeTimes(429)

    @Test
    fun a500IsTriedThreeTimes() = assertTriedThreeTimes(500)

    @Test
    fun aRejectionAfterAServerErrorStopsThere() {
        serve("/v1/flag-json") { respond(it, if (seen.size == 1) 500 else 401) }

        val error = assertThrows<FetchRulesException> { client().getRules() }

        assertThat(error.statusCode).isEqualTo(401)
        assertThat(seen).hasSize(2)
    }

    @Test
    fun aFailureWithoutAnAnswerHasNoStatus() {
        server.stop(0)

        val error = assertThrows<FetchRulesException> { client().getRules() }

        assertThat(error.statusCode).isNull()
        assertThat(error.cause).isNotNull()
    }

    private fun assertRejectedAtOnce(status: Int) {
        serve("/v1/flag-json") { respond(it, status, """{"message":"No."}""") }

        val error = assertThrows<FetchRulesException> { client().getRules() }

        assertThat(error.statusCode).isEqualTo(status)
        assertThat((error.cause as FetchRulesException).statusCode).isEqualTo(status)
        assertThat(error.message).isEqualTo("Failed to fetch rules: API metadata request failed with status $status")
        assertThat(seen).hasSize(1)
        assertThat(warnings)
            .containsExactly("Failed to fetch rules, not retrying: API metadata request failed with status $status")
    }

    private fun assertRejectedByTheCdnAtOnce(status: Int) {
        serve("/v1/flag-json") { respond(it, 200, """{"data":{"cdn":"$endpoint","path":"/rules.json"}}""") }
        serve("/rules.json") { respond(it, status) }

        val error = assertThrows<FetchRulesException> { client().getRules() }

        assertThat(error.statusCode).isEqualTo(status)
        assertThat(seen.map { it.path }).containsExactly("/v1/flag-json", "/rules.json")
    }

    private fun assertTriedThreeTimes(status: Int) {
        serve("/v1/flag-json") { respond(it, status) }

        val error = assertThrows<FetchRulesException> { client().getRules() }

        assertThat(error.statusCode).isEqualTo(status)
        assertThat((error.cause as FetchRulesException).statusCode).isEqualTo(status)
        assertThat(seen).hasSize(3)
    }

    @Test
    fun aLoggerThatThrowsDoesNotEndTheAttempts() {
        serve("/v1/flag-json") { respond(it, 500) }
        serve("/v1/flags/") { respond(it, 200) }
        val broken = object : Logger {
            override fun debug(message: String) = throw IllegalStateException("no disk")
            override fun info(message: String) = throw IllegalStateException("no disk")
            override fun warn(message: String) = throw IllegalStateException("no disk")
            override fun error(message: String, throwable: Throwable) = throw IllegalStateException("no disk")
        }

        val error = assertThrows<FetchRulesException> { client(broken).getRules() }

        assertThat(error.statusCode).isEqualTo(500)
        assertThat(seen).hasSize(3)
    }

    @Test
    fun anInterruptedThreadMakesNoRequest() {
        serve("/v1/flag-json") { respond(it, 500) }

        Thread.currentThread().interrupt()
        val error = assertThrows<FetchRulesException> { client().getRules() }

        assertThat(Thread.interrupted()).isTrue()
        assertThat(error.cause).isInstanceOf(InterruptedException::class.java)
        assertThat(seen).isEmpty()
        assertThat(warnings).isEmpty()
    }

    /** HttpURLConnection goes on with the request, so the interrupt counts once that is done. */
    @Test
    fun anInterruptDuringARequestEndsTheLoadAfterIt() {
        val caller = Thread.currentThread()
        serve("/v1/flag-json") {
            caller.interrupt()
            respond(it, 200, """{"data":{"cdn":"$endpoint","path":"/rules.json"}}""")
        }
        serve("/rules.json") { respond(it, 200, """{"version":"1","flags":[]}""") }

        val error = assertThrows<FetchRulesException> { client().getRules() }

        assertThat(Thread.interrupted()).isTrue()
        assertThat(error.cause).isInstanceOf(InterruptedException::class.java)
        assertThat(seen.map { it.path }).containsExactly("/v1/flag-json")
    }

    @Test
    fun anInterruptDuringAFailedResponseIsNotRetried() {
        val caller = Thread.currentThread()
        serve("/v1/flag-json") {
            caller.interrupt()
            respond(it, 500, "x".repeat(100_000))
        }

        val error = assertThrows<FetchRulesException> { client().getRules() }

        assertThat(Thread.interrupted()).isTrue()
        assertThat(error.cause).isInstanceOf(InterruptedException::class.java)
        assertThat(seen).hasSize(1)
    }

    @Test
    fun anInterruptDuringTheLastRequestDoesNotCostTheRules() {
        val caller = Thread.currentThread()
        serve("/v1/flag-json") { respond(it, 200, """{"data":{"cdn":"$endpoint","path":"/rules.json"}}""") }
        serve("/rules.json") {
            caller.interrupt()
            respond(it, 200, """{"version":"1","flags":[]}""")
        }

        assertThat(client().getRules().version).isEqualTo("1")
        assertThat(Thread.interrupted()).isTrue()
    }

    @Test
    fun redirectsAreNotFollowedSoTheKeyStaysPut() {
        serve("/v1/flag-json") {
            it.responseHeaders.add("Location", "$endpoint/elsewhere")
            respond(it, 302)
        }
        serve("/elsewhere") { respond(it, 200, "{}") }

        val error = assertThrows<FetchRulesException> { client().getRules() }

        assertThat((error.cause as FetchRulesException).statusCode).isEqualTo(302)
        assertThat(seen.map { it.path }).containsOnly("/v1/flag-json")
    }

    @Test
    fun theApiKeyIsNotSentToTheCdn() {
        serve("/v1/flag-json") { respond(it, 200, """{"data":{"cdn":"$endpoint","path":"/rules.json"}}""") }
        serve("/rules.json") { respond(it, 200, """{"version":"1","flags":[]}""") }

        client().getRules()

        assertThat(seen.single { it.path == "/v1/flag-json" }.header("X-ZEN-API-KEY")).isEqualTo("srv_test")
        assertThat(seen.single { it.path == "/rules.json" }.header("X-ZEN-API-KEY")).isNull()
    }

    private fun client(logger: Logger = this.logger) = ApiClient("srv_test", endpoint, logger, true, "1.2.3", "zenmanage-kotlin")

    private fun serve(path: String, handler: (HttpExchange) -> Unit) {
        server.createContext(path) { exchange ->
            val request = Seen(
                exchange.requestMethod,
                exchange.requestURI.path,
                exchange.requestHeaders.entries.associate { it.key to it.value.first() }
            )
            seen.add(request)
            if (request.path.endsWith("/usage")) {
                usage.put(request)
            }
            handler(exchange)
        }
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String = "") {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1L else bytes.size.toLong())
        if (bytes.isNotEmpty()) {
            exchange.responseBody.write(bytes)
        }
        exchange.close()
    }
}
