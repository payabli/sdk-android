package com.payabli.example.app.demo.net

import com.payabli.example.app.demo.config.TokenServerTarget
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
     * Throws only the caller's cancellation: an address that is not http, a port out of range, a refused connection
     * and an answer not complete by the deadline are each [JsonPostResult.Unreachable].
     *
     * @param path the route from the server's root, such as `/payabli/activation-code`.
     * @param body the request body.
     * @param timeoutMillis the read timeout. The connect timeout is at most 5 s, and the call ends after both.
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
                val connectMillis = minOf(TIMEOUT_MILLIS, timeoutMillis)
                val deadline = Deadline(connectMillis.toLong() + timeoutMillis)
                opened.exchangeCancellably(deadline, { forJson(connectMillis, timeoutMillis) }) {
                    it.postedJson(body, deadline)
                }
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
     * Sets this connection up to post JSON.
     *
     * @param connectMillis the connect timeout.
     * @param readMillis the read timeout.
     */
    private fun HttpURLConnection.forJson(
        connectMillis: Int,
        readMillis: Int,
    ) {
        requestMethod = "POST"
        connectTimeout = connectMillis
        readTimeout = readMillis
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
    }

    /**
     * Sends [body] as JSON on this connection, set up by [forJson], and reads the answer, blocking.
     *
     * @param body the request body.
     * @param deadline when the whole exchange must have ended.
     * @return the status and the body, empty when there is none or it is over the limit.
     */
    private fun HttpURLConnection.postedJson(
        body: JsonObject,
        deadline: Deadline,
    ): JsonPostResult {
        outputStream.use { it.write(json.encodeToString(JsonObject.serializer(), body).toByteArray()) }
        val status = responseCode
        // `errorStream` is null when a failing status carries no body.
        val stream = if (status in SUCCESS_RANGE) inputStream else errorStream
        return JsonPostResult.Answered(status, stream?.use { readBounded(it, deadline) }.orEmpty())
    }

    /**
     * Runs [exchange] and disconnects when it ends, when the caller is cancelled, or at [deadline]. A blocked read
     * outlives a cancellation, and disconnecting makes it throw.
     *
     * @param deadline when the whole exchange must have ended, headers included.
     * @param configure sets the connection up before it connects.
     * @param exchange the blocking write and read.
     * @return what [exchange] returned. Throws what it threw, a [SocketTimeoutException] at the deadline, or a
     *   cancellation once the caller is gone.
     */
    internal suspend fun <T> HttpURLConnection.exchangeCancellably(
        deadline: Deadline,
        configure: HttpURLConnection.() -> Unit,
        exchange: (HttpURLConnection) -> T,
    ): T {
        val hangUpLock = Any()
        val hangUp = { synchronized(hangUpLock) { disconnect() } }
        val ended = CountDownLatch(1)
        val outcome =
            withTimeoutOrNull(deadline.budgetMillis) {
                suspendCancellableCoroutine { continuation ->
                    // Armed before connecting, so a platform whose disconnect stops a connect in progress does not
                    // wait for it. Run off the cancelling thread, which is the main thread when a screen goes away.
                    continuation.invokeOnCancellation {
                        ioDispatcher.asExecutor().execute { hangUpUntilEnded(hangUp, ended, deadline) }
                    }
                    val result =
                        runCatching {
                            continuation.throwIfGone()
                            configure()
                            connect()
                            // A disconnect during the connect may have done nothing, so nothing is sent after it.
                            continuation.throwIfGone()
                            exchange(this@exchangeCancellably)
                        }
                    ended.countDown()
                    hangUp()
                    // A value, so a failure reaches the caller as thrown. After a cancellation the resume is dropped.
                    continuation.resume(result)
                }
            }
        if (outcome == null) {
            // The caller's own cancellation wins over reporting the deadline.
            currentCoroutineContext().ensureActive()
            throw deadline.expired()
        }
        return outcome.getOrThrow()
    }

    /**
     * Disconnects until the exchange ends. A write after a disconnect opens the connection again, so one disconnect
     * can miss a read that a slow server keeps alive.
     *
     * @param hangUp disconnects the exchange's connection.
     * @param ended counted down once the exchange has returned.
     * @param deadline bounds how long this keeps trying, and so how long it holds a thread: [HANG_UP_BUDGETS] times the
     *   budget, from the cancellation, by the clock rather than by tries, since each reopened connect can stall for its
     *   own timeout before the next disconnect ends it.
     */
    internal fun hangUpUntilEnded(
        hangUp: () -> Unit,
        ended: CountDownLatch,
        deadline: Deadline,
    ) {
        val stopsAt = System.nanoTime() + deadline.budgetMillis * HANG_UP_BUDGETS * NANOS_PER_MILLI
        do {
            hangUp()
            if (ended.await(HANG_UP_RETRY_MILLIS, TimeUnit.MILLISECONDS)) return
        } while (System.nanoTime() - stopsAt < 0)
    }

    /** Throws a cancellation once the caller has gone, so nothing more is sent for it. */
    private fun CancellableContinuation<*>.throwIfGone() {
        if (!isActive) throw CancellationException("The caller went away.")
    }

    /**
     * When an exchange must have ended. A read timeout restarts with every byte, so a server sending one now and then
     * never reaches it. The exchange disconnects at this deadline, and the body's read loop checks it too, since a
     * disconnect can wait for a read in progress to return.
     *
     * @param budgetMillis how long the exchange may take, from now.
     */
    internal class Deadline(
        val budgetMillis: Long,
    ) {
        private val endsAt = System.nanoTime() + budgetMillis * NANOS_PER_MILLI

        /** Throws once the budget is spent, as a timeout, which the callers report as unreachable. */
        fun check() {
            if (System.nanoTime() - endsAt > 0) throw expired()
        }

        /** The timeout the callers report as unreachable. */
        fun expired(): SocketTimeoutException =
            SocketTimeoutException(
                "The token server sent no complete answer within ${budgetMillis / MILLIS_PER_SECOND} s.",
            )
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
                val deadline = Deadline(REQUEST_DEADLINE_MILLIS)
                opened.exchangeCancellably(
                    deadline,
                    { prepare(method) },
                ) { outcomeOf(it.sent(method), onSuccess, deadline) }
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
    private fun HttpURLConnection.prepare(method: String) {
        requestMethod = method
        connectTimeout = TIMEOUT_MILLIS
        readTimeout = TIMEOUT_MILLIS
        doOutput = method == "POST"
    }

    private fun HttpURLConnection.sent(method: String): HttpURLConnection =
        apply {
            // The server accepts an empty body on this route.
            if (method == "POST") outputStream.use { it.write(ByteArray(0)) }
        }

    private fun outcomeOf(
        connection: HttpURLConnection,
        onSuccess: (String) -> TokenServerProbe,
        deadline: Deadline,
    ): TokenServerProbe {
        val code = connection.responseCode
        if (code !in SUCCESS_RANGE) return TokenServerProbe.HttpStatus(code)
        val body =
            connection.inputStream.use { readBounded(it, deadline) }
                ?: return TokenServerProbe.Malformed("the body was over $MAX_BODY_BYTES bytes")
        return onSuccess(body)
    }

    /**
     * Reads at most [MAX_BODY_BYTES], so a host that is not the token server cannot exhaust the heap.
     * Hand-rolled because `InputStream.readNBytes` is API 33, above this module's floor.
     *
     * @param stream the response body.
     * @param deadline when the exchange must have ended, checked after each read.
     * @return the body as UTF-8 text, or null when it is over the limit.
     */
    private fun readBounded(
        stream: InputStream,
        deadline: Deadline,
    ): String? {
        val sink = ByteArrayOutputStream()
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            deadline.check()
            total += read
            if (total > MAX_BODY_BYTES) return null
            sink.write(buffer, 0, read)
        }
        return sink.toString(Charsets.UTF_8.name())
    }

    private companion object {
        const val TIMEOUT_MILLIS = 5_000

        /** How often a hang-up is repeated while the exchange it ends is still running. */
        const val HANG_UP_RETRY_MILLIS = 50L

        /** How many budgets a cancelled exchange gets to end, each reopened connect costing at most its timeout. */
        const val HANG_UP_BUDGETS = 4L
        const val REQUEST_DEADLINE_MILLIS = 2L * TIMEOUT_MILLIS
        const val MILLIS_PER_SECOND = 1_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val MAX_BODY_BYTES = 64 * 1024
        const val READ_CHUNK_BYTES = 8 * 1024
        val SUCCESS_RANGE = 200..299
    }
}
