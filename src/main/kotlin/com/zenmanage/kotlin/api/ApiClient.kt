package com.zenmanage.kotlin.api

import com.fasterxml.jackson.core.json.JsonWriteFeature
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.zenmanage.kotlin.config.Logger
import com.zenmanage.kotlin.config.safely
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.errors.FetchRulesException
import com.zenmanage.kotlin.errors.InvalidRulesException
import com.zenmanage.kotlin.flags.RulesResponse
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Talks to the Zenmanage API and CDN over [HttpURLConnection], which both the JVM and Android
 * provide. `java.net.http` doesn't exist on Android.
 *
 * [getRules] blocks the calling thread, so on Android call it (and anything that loads rules) off
 * the main thread. [reportUsage] returns immediately and sends in the background.
 */
public open class ApiClient(
    environmentToken: String,
    private val apiEndpoint: String,
    private val logger: Logger,
    private val usageReportingEnabled: Boolean,
    sdkVersion: String,
    clientAgent: String,
    private val objectMapper: ObjectMapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
) {
    private val baseHeaders: Map<String, String> = mapOf(
        "Accept" to "application/json",
        "Content-Type" to "application/json",
        "X-ZEN-API-KEY" to environmentToken,
        "X-ZEN-CLIENT-AGENT" to "$clientAgent/$sdkVersion"
    )

    /**
     * Fetches the rules: the API says where the rules file is, then the file is downloaded from there.
     * A 401, 403 or 404 from either request fails at once. Other failures get 3 attempts.
     *
     * @throws FetchRulesException with the HTTP status of the last attempt, if it got one. If the thread is interrupted,
     *     its cause is an [InterruptedException]. A request in progress is finished first.
     */
    public open fun getRules(): RulesResponse {
        var lastException: Exception? = null

        for (index in 0 until MAX_RETRIES) {
            try {
                if (index > 0) {
                    val delay = BASE_RETRY_DELAY_MS * (1 shl (index - 1))
                    Thread.sleep(delay.toLong())
                }

                val cdnHeaders = mapOf(
                    "Accept" to "application/json",
                    "X-ZEN-CLIENT-AGENT" to baseHeaders.getValue("X-ZEN-CLIENT-AGENT")
                )
                val body = get(getCdnRulesUrl(), cdnHeaders, "CDN request")

                val rules = objectMapper.readValue(body, RulesResponse::class.java)
                if (rules.version == null || rules.flags == null) {
                    throw InvalidRulesException("Invalid rules response format from CDN")
                }

                return rules
            } catch (exception: Exception) {
                if (isInterrupt(exception)) {
                    Thread.currentThread().interrupt()
                    throw FetchRulesException("Interrupted while fetching rules", asInterrupt(exception))
                }
                lastException = exception
                if (isRejection(exception)) {
                    logger.safely { warn("Failed to fetch rules, not retrying: ${exception.message}") }
                    break
                }
                logger.safely { warn("Failed to fetch rules attempt ${index + 1}/$MAX_RETRIES") }
            }
        }

        val cause = lastException ?: RuntimeException("Unknown error")
        val message = if (isRejection(cause)) "Failed to fetch rules: ${cause.message}" else "Failed to fetch rules after retries"
        throw FetchRulesException(message, (cause as? FetchRulesException)?.statusCode, cause)
    }

    /** A bad key, a suspended account or a missing file: asking again can't change the answer. */
    private fun isRejection(exception: Exception): Boolean =
        exception is FetchRulesException && exception.statusCode in REJECTION_STATUSES

    /**
     * Whether an attempt ended because the thread was interrupted. On the JVM a request goes on until it is done. On
     * Android, reading it can end in an [InterruptedIOException] that has cleared the thread's interrupt flag. The same
     * class also reports timeouts, which are failures like any other.
     */
    private fun isInterrupt(exception: Exception): Boolean = when (exception) {
        is InterruptedException -> true
        is InterruptedIOException -> Thread.currentThread().isInterrupted || exception.message.orEmpty().contains("interrupted")
        is IOException -> Thread.currentThread().isInterrupted
        else -> false
    }

    private fun asInterrupt(exception: Exception): InterruptedException =
        exception as? InterruptedException ?: InterruptedException(exception.message).apply { initCause(exception) }

    public open fun reportUsage(key: String, context: Context?, defaultValue: Any? = null): Unit {
        if (!usageReportingEnabled) {
            return
        }

        // Encode on the calling thread: the caller may change the context as soon as this returns.
        val headers = LinkedHashMap(baseHeaders)

        if (context != null && shouldSendContext(context)) {
            runCatching {
                headers["X-ZEN-CONTEXT"] = toHeaderJson(context.toMap())
            }.onFailure {
                logger.safely { debug("Failed to encode usage context") }
            }
        }

        if (defaultValue != null) {
            runCatching {
                headers["X-ZEN-DEFAULT-VALUE"] = toHeaderJson(mapOf(key to defaultValue))
            }.onFailure {
                logger.safely { debug("Failed to encode usage default value") }
            }
        }

        runCatching {
            usageExecutor.execute { sendUsage("$apiEndpoint/v1/flags/$key/usage", headers) }
        }.onFailure {
            logger.safely { debug("Failed to report usage: ${it.message}") }
        }
    }

    private fun sendUsage(url: String, headers: Map<String, String>) {
        try {
            val connection = open(url, headers, USAGE_TIMEOUT_MS)
            connection.requestMethod = "POST"
            // An empty body still has to be announced with "Content-Length: 0".
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(0)
            connection.outputStream.close()

            val status = connection.responseCode
            discardBody(connection, status)
            if (status !in 200..299) {
                logger.safely { debug("Failed to report usage: status $status") }
            }
        } catch (exception: Exception) {
            logger.safely { debug("Failed to report usage: ${exception.message}") }
        }
    }

    private fun getCdnRulesUrl(): String {
        val body = get("$apiEndpoint$RULES_PATH", baseHeaders, "API metadata request")

        val payload = objectMapper.readValue(body, object : TypeReference<Map<String, Any?>>() {})
        val data = payload["data"] as? Map<*, *> ?: throw InvalidRulesException("API response missing data field")
        val cdn = data["cdn"]?.toString() ?: throw InvalidRulesException("API response missing cdn field")
        val path = data["path"]?.toString() ?: throw InvalidRulesException("API response missing path field")
        return "$cdn$path"
    }

    private fun get(url: String, headers: Map<String, String>, description: String): String {
        // A request doesn't notice an interrupt, so look before each one.
        if (Thread.interrupted()) {
            throw InterruptedException()
        }

        val connection = open(url, headers, RULES_TIMEOUT_MS)

        val status = connection.responseCode
        if (status !in 200..299) {
            discardBody(connection, status)
            throw FetchRulesException("$description failed with status $status", status)
        }

        return connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun open(url: String, headers: Map<String, String>, timeoutMillis: Int): HttpURLConnection {
        // The host comes from the app's configured endpoint, or from that API's answer for the CDN, not
        // from end-user input. The cast rejects anything that isn't HTTP or HTTPS.
        val connection = URI.create(url).toURL().openConnection() as HttpURLConnection // nosemgrep: kotlin_ssrf_rule-SSRF
        connection.connectTimeout = timeoutMillis
        connection.readTimeout = timeoutMillis
        // Redirects would carry the API key to wherever they point, and an HTTP cache installed by
        // the app could serve rules that are out of date.
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        headers.forEach { (header, value) -> connection.setRequestProperty(header, value) }
        return connection
    }

    /** Reads and closes whatever body came with the response, so the connection can be reused. */
    private fun discardBody(connection: HttpURLConnection, status: Int) {
        try {
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            stream?.use { body ->
                val buffer = ByteArray(DRAIN_BUFFER_BYTES)
                while (body.read(buffer) >= 0) {
                    // Nothing to keep.
                }
            }
        } catch (exception: IOException) {
            // The status says enough. Only an interrupt must not get lost.
            if (isInterrupt(exception)) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** Header values can only carry ASCII, so anything else is sent as a JSON escape. */
    private fun toHeaderJson(value: Any): String =
        objectMapper.writer().with(JsonWriteFeature.ESCAPE_NON_ASCII).writeValueAsString(value)

    private fun shouldSendContext(context: Context): Boolean {
        return !(context.type == "anonymous" && context.name == null && context.identifier == null && context.getAttributes().isEmpty())
    }

    private companion object {
        private const val RULES_PATH: String = "/v1/flag-json"
        private const val MAX_RETRIES: Int = 3
        private const val BASE_RETRY_DELAY_MS: Int = 100
        private const val RULES_TIMEOUT_MS: Int = 10_000
        private const val USAGE_TIMEOUT_MS: Int = 5_000
        private const val USAGE_THREADS: Int = 8
        private const val USAGE_QUEUE_LIMIT: Int = 10_000
        private const val DRAIN_BUFFER_BYTES: Int = 4096
        private val REJECTION_STATUSES: Set<Int> = setOf(401, 403, 404)

        /** Sends usage reports off the caller's thread. Shared by every client. */
        private val usageExecutor: ThreadPoolExecutor = newUsageExecutor(USAGE_THREADS, USAGE_QUEUE_LIMIT)
    }
}

/**
 * A pool that is bounded, so an unreachable API can't grow it without limit (a report that doesn't
 * fit is rejected, and so dropped), and made of daemon threads that exit when idle, so it never keeps
 * a process alive.
 */
internal fun newUsageExecutor(threads: Int, queueLimit: Int): ThreadPoolExecutor =
    ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(queueLimit)) { task ->
        Thread(task, "zenmanage-usage").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
