package com.payabli.example.app.demo.net

import com.payabli.example.app.demo.config.TokenHostSource
import com.payabli.example.app.demo.config.TokenServerTarget
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** The two activation routes over a real server on the loopback interface. */
class TokenServerActivationTest {
    private var server: HttpServer? = null

    /** What the server last received. */
    private data class Received(
        val method: String,
        val path: String,
        val contentType: String?,
        val body: String,
    )

    private val received = AtomicReference<Received?>(null)

    @After
    fun stopServer() {
        server?.stop(0)
        server = null
    }

    /** Pinned to the IPv4 loopback, on port 0, as the client's own transport tests are. */
    private fun serve(
        status: Int,
        body: String,
    ): TokenServerActivation {
        val started =
            HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
                createContext("/") { exchange -> exchange.record().reply(status, body) }
                start()
            }
        server = started
        return activationAt(TokenServerTarget("http://127.0.0.1:${started.address.port}", TokenHostSource.Emulator))
    }

    private fun activationAt(target: TokenServerTarget): TokenServerActivation =
        // Dispatchers.IO, because the request really blocks.
        TokenServerActivation.over { TokenServerClient(target, ioDispatcher = Dispatchers.IO) }

    private fun HttpExchange.record(): HttpExchange {
        received.set(
            Received(
                method = requestMethod,
                path = requestURI.path,
                contentType = requestHeaders.getFirst("Content-Type"),
                body = requestBody.use { String(it.readBytes()) },
            ),
        )
        return this
    }

    private fun HttpExchange.reply(
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun assertSent(
        path: String,
        entry: String,
        deviceId: String,
    ) {
        val request = received.get() ?: error("nothing reached the server")
        assertEquals("POST", request.method)
        assertEquals(path, request.path)
        assertEquals("application/json", request.contentType)
        val fields = Json.parseToJsonElement(request.body) as JsonObject
        assertEquals(JsonPrimitive(entry), fields["entry"])
        assertEquals(JsonPrimitive(deviceId), fields["deviceId"])
    }

    @Test
    fun `asking for a code sends the entry and the device as JSON, and reads the code`() =
        runTest {
            val activation = serve(200, """{"code":"012345","resolvedFrom":"request"}""")

            val answer = activation.issueCode("e1", "device-1")

            assertEquals(TokenServerCodeAnswer.Code("012345"), answer)
            assertSent("/payabli/activation-code", "e1", "device-1")
        }

    @Test
    fun `reporting the id sends the entry and the device as JSON`() =
        runTest {
            val activation = serve(204, "")

            val report = activation.reportId("e1", "device-1")

            assertEquals(ActivationIdReport.Reported, report)
            assertSent("/payabli/activation-id", "e1", "device-1")
        }

    @Test
    fun `a refusal's detail is read from the error body`() =
        runTest {
            val activation = serve(404, """{"error":"Local token server failed","detail":"No pending device."}""")

            assertEquals(TokenServerCodeAnswer.NoCode("HTTP 404: No pending device."), activation.issueCode("e1", "d"))
            assertEquals(ActivationIdReport.NotTaken("HTTP 404: No pending device."), activation.reportId("e1", "d"))
        }

    @Test
    fun `a refusal with an empty body is the status alone`() =
        runTest {
            val activation = serve(404, "")

            assertEquals(TokenServerCodeAnswer.NoCode("HTTP 404"), activation.issueCode("e1", "d"))
            assertEquals(ActivationIdReport.NotTaken("HTTP 404"), activation.reportId("e1", "d"))
        }

    @Test
    fun `a scheme that is not http answers a transport failure without throwing`() =
        runTest {
            val activation = activationAt(TokenServerTarget("file:///etc/hosts", TokenHostSource.LaunchOverride))

            val answer = activation.issueCode("e1", "d")
            val report = activation.reportId("e1", "d")

            assertTrue("$answer", answer is TokenServerCodeAnswer.NoCode && answer.line.contains("http"))
            assertTrue("$report", report is ActivationIdReport.NotTaken && report.line.contains("http"))
        }

    @Test
    fun `a port outside the range answers a transport failure without throwing`() =
        runTest {
            val activation = activationAt(TokenServerTarget("http://127.0.0.1:99999", TokenHostSource.LaunchOverride))

            val answer = activation.issueCode("e1", "d")
            val report = activation.reportId("e1", "d")

            assertTrue("$answer", answer is TokenServerCodeAnswer.NoCode && answer.line.contains("99999"))
            assertTrue("$report", report is ActivationIdReport.NotTaken && report.line.contains("99999"))
        }

    @Test
    fun `a posted answer's description carries the size and never the body`() {
        val description = JsonPostResult.Answered(200, """{"code":"012345"}""").toString()

        assertFalse(description, description.contains("012345"))
        assertEquals("Answered(status=200, bytes=17)", description)
    }

    @Test
    fun `a refused report's description never carries the server's line, which can name the device`() {
        val description = ActivationIdReport.NotTaken("HTTP 400: device-0003 was not taken").toString()

        assertFalse(description, description.contains("device-0003"))
    }

    @Test
    fun `a request cancelled while the server holds its answer ends at once, not at the read timeout`() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val started =
            HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
                createContext("/") { exchange ->
                    arrived.countDown()
                    release.await(HOLD_SECONDS, TimeUnit.SECONDS)
                    exchange.close()
                }
                start()
            }
        server = started
        val activation =
            activationAt(TokenServerTarget("http://127.0.0.1:${started.address.port}", TokenHostSource.Emulator))

        val ended =
            runBlocking {
                val call = launch(Dispatchers.IO) { activation.issueCode("entry-1", "device-1") }
                assertTrue("the request never reached the server", arrived.await(HOLD_SECONDS, TimeUnit.SECONDS))
                val joined = withTimeoutOrNull(CANCEL_BOUND_MILLIS) { call.cancelAndJoin() }
                // Answers the held request, so a failing run ends now rather than at the read timeout.
                release.countDown()
                joined
            }

        assertNotNull("the cancelled request waited in its read", ended)
    }

    @Test
    fun `headers that arrive a byte at a time end at the call's deadline, not when the server stops`() {
        val release = CountDownLatch(1)
        val listener = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val dripping =
            thread(isDaemon = true) {
                listener.accept().use { socket ->
                    socket.getInputStream().read(ByteArray(READ_REQUEST_BYTES))
                    val out = socket.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nX-Slow: ".toByteArray())
                    while (!release.await(DRIP_MILLIS, TimeUnit.MILLISECONDS)) {
                        out.write('a'.code)
                        out.flush()
                    }
                }
            }
        val client =
            TokenServerClient(
                TokenServerTarget("http://127.0.0.1:${listener.localPort}", TokenHostSource.Emulator),
                ioDispatcher = Dispatchers.IO,
            )

        val answer =
            try {
                runBlocking {
                    withTimeoutOrNull(DRIP_BOUND_MILLIS) {
                        client.postJson("/payabli/activation-code", JsonObject(emptyMap()), timeoutMillis = 1_000)
                    }
                }
            } finally {
                release.countDown()
                listener.close()
                dripping.join(DRIP_BOUND_MILLIS)
            }

        assertEquals(JsonPostResult.Unreachable("The token server sent no complete answer within 2 s."), answer)
    }

    @Test
    fun `an answer that arrives a byte at a time ends at the call's deadline, not when the server stops`() {
        val release = CountDownLatch(1)
        val started =
            HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
                createContext("/") { exchange ->
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { body ->
                        while (!release.await(DRIP_MILLIS, TimeUnit.MILLISECONDS)) {
                            body.write('{'.code)
                            body.flush()
                        }
                    }
                }
                start()
            }
        server = started
        val client =
            TokenServerClient(
                TokenServerTarget("http://127.0.0.1:${started.address.port}", TokenHostSource.Emulator),
                ioDispatcher = Dispatchers.IO,
            )

        val answer =
            try {
                runBlocking {
                    withTimeoutOrNull(DRIP_BOUND_MILLIS) {
                        client.postJson("/payabli/activation-code", JsonObject(emptyMap()), timeoutMillis = 1_000)
                    }
                }
            } finally {
                release.countDown()
            }

        assertEquals(JsonPostResult.Unreachable("The token server sent no complete answer within 2 s."), answer)
    }

    private companion object {
        /** Well under the 60 s the code request reads for, and far over what a disconnect takes. */
        const val CANCEL_BOUND_MILLIS = 5_000L
        const val HOLD_SECONDS = 90L

        /** Each byte well inside the 1 s read timeout, so only the deadline can end the call. */
        const val DRIP_MILLIS = 200L

        /** Over the 2 s deadline, and far under the time a server dripping forever would take. */
        const val DRIP_BOUND_MILLIS = 6_000L

        /** Enough for the whole request, which the dripping server reads once and ignores. */
        const val READ_REQUEST_BYTES = 8 * 1024
    }
}
