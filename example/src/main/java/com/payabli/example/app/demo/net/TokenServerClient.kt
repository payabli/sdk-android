package com.payabli.example.app.demo.net

import com.payabli.example.app.demo.config.TokenServerTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Talks to the local token server in `example-server/`.
 *
 * `HttpURLConnection` and `kotlinx.serialization`, matching the SDK, which admits no third-party
 * HTTP client and no reflection-based JSON mapper.
 *
 * This is the app fetching its own token, not an SDK call, and it is what sits behind the SDK's token
 * provider. The provider mints on every call, which is why the route here is `exchange-token`.
 */
class TokenServerClient(
    private val target: TokenServerTarget,
    /** The socket work moves off the caller's thread. A test substitutes its own. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Asks for a token and reports whether one came back. The token itself is never returned. */
    suspend fun probeAccessToken(): TokenServerProbe =
        request(target.accessTokenUrl, method = "POST") { body ->
            when {
                tokenIn(body).isNullOrBlank() -> TokenServerProbe.Malformed("the body carried no token")
                // That a token arrived is the whole result. The token, a prefix of it and its
                // length are all secret, and a sample app is the last place to teach otherwise.
                else -> TokenServerProbe.Ok("returned a token")
            }
        }

    /**
     * The token itself, for the SDK's token provider and for nothing else.
     *
     * The only path in this app that returns one. It is returned to the provider the SDK calls, is never held
     * in a screen's state, never rendered and never recorded in diagnostics, which is what keeps the rule
     * [probeAccessToken] states: a token, its length and a prefix of it are all secret.
     *
     * Null when the route was unreachable or answered without one. The caller reports that as the SDK not
     * being initialized rather than as a payment failure.
     */
    suspend fun mintAccessToken(): String? {
        // The probe API answers with a verdict by design, so the token leaves through this local rather than
        // through a return value that would then exist on the shared path.
        var minted: String? = null
        request(target.accessTokenUrl, method = "POST") { body ->
            minted = tokenIn(body)
            TokenServerProbe.Ok("returned a token")
        }
        return minted?.takeIf { it.isNotBlank() }
    }

    /**
     * The token in a response body, or null when there is none.
     *
     * `content` renders a number or a boolean as text, so `{"accessToken":true}` would read back as the token
     * "true" and the probe would report healthy.
     */
    private fun tokenIn(body: String): String? =
        runCatching {
            json
                .parseToJsonElement(body)
                .jsonObject["accessToken"]
                ?.jsonPrimitive
                ?.takeIf { it.isString }
                ?.content
        }.getOrNull()

    suspend fun probeHealth(): TokenServerProbe =
        request(target.healthUrl, method = "GET") { TokenServerProbe.Ok("healthy") }

    /**
     * Posts [body] as JSON to [path] on the token server and returns what it answered, parsing nothing.
     *
     * Never throws: an address that is not http, a port out of range and a refused connection are each
     * [JsonPostResult.Unreachable].
     *
     * @param path the route from the server's root, such as `/payabli/activation-code`.
     * @param body the request body.
     * @param timeoutMillis the connect timeout and the read timeout, each.
     * @return the status and body the server answered with, or why nothing answered.
     */
    internal suspend fun postJson(
        path: String,
        body: JsonObject,
        timeoutMillis: Int,
    ): JsonPostResult =
        withContext(ioDispatcher) {
            val url = target.baseUrl + path
            try {
                val opened = URL(url).openConnection()
                if (opened !is HttpURLConnection) {
                    return@withContext JsonPostResult.Unreachable("$url is not an http or https address.")
                }
                opened.exchangeCancellably { it.postedJson(body, timeoutMillis) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: IOException) {
                JsonPostResult.Unreachable(e.message ?: e.javaClass.simpleName)
            } catch (e: RuntimeException) {
                // A port out of range arrives as a RuntimeException wrapping the cause that names the port.
                JsonPostResult.Unreachable(e.cause?.message ?: e.message ?: e.javaClass.simpleName)
            }
        }

    /**
     * Sends [body] as JSON and reads the answer, blocking.
     *
     * @param body the request body.
     * @param timeoutMillis the connect timeout and the read timeout, each.
     * @return the status and the body, empty when there is none or it is over the limit.
     */
    private fun HttpURLConnection.postedJson(
        body: JsonObject,
        timeoutMillis: Int,
    ): JsonPostResult {
        requestMethod = "POST"
        connectTimeout = timeoutMillis
        readTimeout = timeoutMillis
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
        outputStream.use { it.write(json.encodeToString(JsonObject.serializer(), body).toByteArray()) }
        val status = responseCode
        // `errorStream` is null when a failing status carries no body.
        val stream = if (status in SUCCESS_RANGE) inputStream else errorStream
        return JsonPostResult.Answered(status, stream?.use { readBounded(it) }.orEmpty())
    }

    /**
     * Runs [exchange] on this connection and disconnects it once, when [exchange] ends or as soon as the caller is
     * cancelled. Cancelling alone leaves a blocked read waiting for its timeout, and disconnecting makes it throw.
     *
     * @param exchange the blocking write and read.
     * @return what [exchange] returned. It throws what [exchange] threw, or a cancellation once the caller is gone.
     */
    private suspend fun <T> HttpURLConnection.exchangeCancellably(exchange: (HttpURLConnection) -> T): T {
        val disconnected = AtomicBoolean(false)
        val disconnectOnce = { if (disconnected.compareAndSet(false, true)) disconnect() }
        val outcome =
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { disconnectOnce() }
                val result = runCatching { exchange(this) }
                disconnectOnce()
                // A value, so a failure reaches the caller as thrown. After a cancellation the resume is dropped.
                continuation.resume(result)
            }
        return outcome.getOrThrow()
    }

    private suspend fun request(
        url: String,
        method: String,
        onSuccess: (String) -> TokenServerProbe,
    ): TokenServerProbe =
        withContext(ioDispatcher) {
            try {
                // The launch override takes any value carrying a scheme, so `file://` or `ftp://`
                // opens a connection that is not an `HttpURLConnection`. A cast throws
                // `ClassCastException`, which is not an `IOException` and so passes the handler
                // below and takes the probe down. This puts a line on the screen instead.
                val opened = URL(url).openConnection()
                if (opened !is HttpURLConnection) {
                    return@withContext TokenServerProbe.Unreachable(
                        "$url is not an http or https address.",
                    )
                }
                opened.exchangeCancellably { outcomeOf(it.prepared(method), onSuccess) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: IOException) {
                // The message alone: on a demo screen "Connection refused" is the actionable half,
                // and a stack trace is not.
                TokenServerProbe.Unreachable(e.message ?: e.javaClass.simpleName)
            } catch (e: RuntimeException) {
                // A port out of range reaches here. `toIntOrNull` accepts 99999, so a typed override
                // survives the resolver and the connection rejects it, and not as an IOException:
                // measured on this JVM the throwable is a RuntimeException wrapping
                // `IllegalArgumentException: port out of range:99999`, so catching the cause's type
                // does not catch it. Escaping this block would fail the coroutine with the screen's
                // busy flag still set, and that flag is what makes the operation single flight, so
                // the button would stay disabled until the app was killed.
                //
                // Broad, because this function's contract is that it returns an outcome. A demo
                // screen showing what went wrong beats a control that never works again.
                TokenServerProbe.Unreachable(e.cause?.message ?: e.message ?: e.javaClass.simpleName)
            }
        }

    /** Configured and, for a POST, sent: the flag is what makes `HttpURLConnection` send at all. */
    private fun HttpURLConnection.prepared(method: String): HttpURLConnection =
        apply {
            requestMethod = method
            connectTimeout = TIMEOUT_MILLIS
            readTimeout = TIMEOUT_MILLIS
            if (method == "POST") {
                // The server accepts an empty body on this route.
                doOutput = true
                outputStream.use { it.write(ByteArray(0)) }
            }
        }

    private fun outcomeOf(
        connection: HttpURLConnection,
        onSuccess: (String) -> TokenServerProbe,
    ): TokenServerProbe {
        val code = connection.responseCode
        if (code !in SUCCESS_RANGE) return TokenServerProbe.HttpStatus(code)
        val body =
            connection.inputStream.use { readBounded(it) }
                ?: return TokenServerProbe.Malformed("the body was over $MAX_BODY_BYTES bytes")
        return onSuccess(body)
    }

    /**
     * Reads at most [MAX_BODY_BYTES], so a host that is not the token server cannot exhaust the heap.
     * Hand-rolled because `InputStream.readNBytes` is API 33, above this module's floor.
     *
     * @param stream the response body.
     * @return the body as UTF-8 text, or null when it is over the limit.
     */
    private fun readBounded(stream: InputStream): String? {
        val sink = ByteArrayOutputStream()
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_BODY_BYTES) return null
            sink.write(buffer, 0, read)
        }
        return sink.toString(Charsets.UTF_8.name())
    }

    private companion object {
        const val TIMEOUT_MILLIS = 5_000
        const val MAX_BODY_BYTES = 64 * 1024
        const val READ_CHUNK_BYTES = 8 * 1024
        val SUCCESS_RANGE = 200..299
    }
}
