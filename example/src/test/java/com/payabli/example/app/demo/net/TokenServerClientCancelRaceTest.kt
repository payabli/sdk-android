package com.payabli.example.app.demo.net

import com.payabli.example.app.demo.config.TokenHostSource
import com.payabli.example.app.demo.config.TokenServerTarget
import com.payabli.example.app.drainHttpRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Cancelled exchanges against a local server: one cancelled after its last check reopens its connection, one holds the
 * only IO thread, and one ends while its hang-ups are still scheduled. Only hang-ups that last as long as the exchange,
 * and run off the IO pool, end each of them.
 */
class TokenServerClientCancelRaceTest {
    @Test
    fun `an exchange cancelled before it writes ends, however slowly the server answers a connection it opens again`() {
        val release = CountDownLatch(1)
        val firstClosed = CountDownLatch(1)
        val hangUpReturned = CountDownLatch(1)
        val secondAccepted = CountDownLatch(1)
        val accepted = AtomicInteger()
        val listener = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val serving =
            thread(isDaemon = true) {
                runCatching {
                    while (!listener.isClosed) {
                        val socket = listener.accept()
                        val index = accepted.incrementAndGet()
                        if (index == 2) secondAccepted.countDown()
                        thread(isDaemon = true) { socket.use { answer(it, index, firstClosed, release) } }
                    }
                }
            }
        val client =
            client(listener) { task ->
                ExchangeHangUp.RUNNER.execute {
                    task.run()
                    hangUpReturned.countDown()
                }
            }
        val connection = URL("http://127.0.0.1:${listener.localPort}/").openConnection() as HttpURLConnection

        var closedFirst = false
        var reopened = false
        var hungUpFirst = false
        val ended =
            try {
                runBlocking {
                    val self = CompletableDeferred<Job>()
                    // Outside this scope, so a call that never ends fails the test instead of holding it open.
                    val call =
                        CoroutineScope(Dispatchers.IO).launch {
                            with(client) {
                                connection.exchangeCancellably(
                                    TokenServerClient.Deadline(LONG_DEADLINE_MILLIS),
                                    {
                                        requestMethod = "POST"
                                        doOutput = true
                                        readTimeout = DRIP_MILLIS.toInt() * 10
                                    },
                                ) {
                                    // The caller goes away here, after the exchange's own check.
                                    runBlocking { self.await() }.cancel()
                                    // Read after the call, since the exchange keeps what it throws once cancelled. The
                                    // socket closes before disconnect() returns, and a write in between is not a reopen.
                                    closedFirst = firstClosed.await(BOUND_MILLIS, TimeUnit.MILLISECONDS)
                                    hungUpFirst = hangUpReturned.await(BOUND_MILLIS, TimeUnit.MILLISECONDS)
                                    it.outputStream.use { stream -> stream.write("{}".toByteArray()) }
                                    it.responseCode
                                }
                            }
                        }
                    self.complete(call)
                    withTimeoutOrNull(BOUND_MILLIS) { call.join() }
                }
            } finally {
                // A connection the exchange opened again may still wait to be accepted, and closing drops it.
                reopened = secondAccepted.await(BOUND_MILLIS, TimeUnit.MILLISECONDS)
                release.countDown()
                listener.close()
                serving.join(BOUND_MILLIS)
            }

        assertTrue("the cancellation's hang-up never closed the first connection", closedFirst)
        assertTrue("the cancellation's hang-up never returned", hungUpFirst)
        assertTrue("the exchange never opened the connection again", reopened)
        assertNotNull("the cancelled exchange outlived the cancellation", ended)
    }

    @Test
    fun `a cancelled call ends while its blocked exchange holds the only IO thread`() {
        val accepted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val listener = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val serving =
            thread(isDaemon = true) {
                runCatching {
                    listener.accept().use { socket ->
                        socket.getInputStream().read(ByteArray(READ_REQUEST_BYTES))
                        accepted.countDown()
                        release.await(BOUND_MILLIS * 2, TimeUnit.MILLISECONDS)
                    }
                }
            }
        val io = Executors.newSingleThreadExecutor()
        val client =
            TokenServerClient(
                TokenServerTarget("http://127.0.0.1:${listener.localPort}", TokenHostSource.Emulator),
                ioDispatcher = io.asCoroutineDispatcher(),
            )

        val ended =
            try {
                runBlocking {
                    val call =
                        CoroutineScope(Dispatchers.Default).launch {
                            client.postJson("/held", JsonObject(emptyMap()), LONG_DEADLINE_MILLIS.toInt())
                        }
                    assertTrue(
                        "the request never reached the server",
                        accepted.await(BOUND_MILLIS, TimeUnit.MILLISECONDS),
                    )
                    call.cancel()
                    withTimeoutOrNull(BOUND_MILLIS) { call.join() }
                }
            } finally {
                release.countDown()
                listener.close()
                serving.join(BOUND_MILLIS)
                io.shutdownNow()
            }

        assertNotNull("the hang-up waited behind the exchange it ends", ended)
    }

    @Test
    fun `the hang-ups stop once a cancelled exchange has ended`() {
        val accepted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val listener = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val serving =
            thread(isDaemon = true) {
                runCatching {
                    listener.accept().use { socket ->
                        drainHttpRequest(socket.getInputStream())
                        accepted.countDown()
                        release.await(BOUND_MILLIS * 2, TimeUnit.MILLISECONDS)
                    }
                }
            }
        val handedOut = AtomicInteger()
        val runner = Executor { task -> handedOut.incrementAndGet().also { ExchangeHangUp.RUNNER.execute(task) } }

        try {
            val ended =
                runBlocking {
                    val call =
                        CoroutineScope(Dispatchers.IO).launch {
                            client(listener, runner).postJson("/held", JsonObject(emptyMap()), 30_000)
                        }
                    assertTrue("the request never arrived", accepted.await(BOUND_MILLIS, TimeUnit.MILLISECONDS))
                    call.cancel()
                    withTimeoutOrNull(BOUND_MILLIS) { call.join() }
                }
            assertNotNull("the cancelled exchange outlived the cancellation", ended)
            // One hang-up scheduled before the end may still be handed out, at most one longest gap later.
            Thread.sleep(ExchangeHangUp.MAX_GAP_MILLIS + ExchangeHangUp.FIRST_GAP_MILLIS * 4)
            val settled = handedOut.get()
            Thread.sleep(ExchangeHangUp.FIRST_GAP_MILLIS * 12)

            assertEquals("the hang-ups went on after the exchange ended", settled, handedOut.get())
        } finally {
            release.countDown()
            listener.close()
            serving.join(BOUND_MILLIS)
        }
    }

    private fun client(
        listener: ServerSocket,
        runner: Executor = ExchangeHangUp.RUNNER,
    ): TokenServerClient =
        TokenServerClient(
            TokenServerTarget("http://127.0.0.1:${listener.localPort}", TokenHostSource.Emulator),
            hangUpRunner = runner,
        )

    private fun answer(
        socket: java.net.Socket,
        index: Int,
        firstClosed: CountDownLatch,
        release: CountDownLatch,
    ) {
        val input = socket.getInputStream()
        if (index == 1) {
            // The first connection carries no request: its end is the hang-up.
            if (input.read() == -1) firstClosed.countDown()
            return
        }
        input.read(ByteArray(READ_REQUEST_BYTES))
        val out = socket.getOutputStream()
        out.write("HTTP/1.1 200 OK\r\nX-Slow: ".toByteArray())
        while (!release.await(DRIP_MILLIS, TimeUnit.MILLISECONDS)) {
            out.write('a'.code)
            out.flush()
        }
    }

    private companion object {
        const val LONG_DEADLINE_MILLIS = 30_000L
        const val BOUND_MILLIS = 3_000L
        const val DRIP_MILLIS = 50L
        const val READ_REQUEST_BYTES = 4_096
    }
}
