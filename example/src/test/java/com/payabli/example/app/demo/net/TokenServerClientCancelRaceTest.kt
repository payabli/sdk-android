package com.payabli.example.app.demo.net

import com.payabli.example.app.demo.config.TokenHostSource
import com.payabli.example.app.demo.config.TokenServerTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A cancellation that lands after the exchange's last check and before it touches the connection. Its hang-up runs
 * once, before the exchange's next call opens the connection again, so only a hang-up that lasts as long as the
 * exchange ends that second connection.
 */
class TokenServerClientCancelRaceTest {
    @Test
    fun `a connection opened again after the cancellation's hang-up is ended too, however slowly the server answers`() {
        val release = CountDownLatch(1)
        val firstClosed = CountDownLatch(1)
        val accepted = AtomicInteger()
        val listener = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val serving =
            thread(isDaemon = true) {
                runCatching {
                    while (!listener.isClosed) {
                        val socket = listener.accept()
                        val index = accepted.incrementAndGet()
                        thread(isDaemon = true) { socket.use { answer(it, index, firstClosed, release) } }
                    }
                }
            }
        val client =
            TokenServerClient(
                TokenServerTarget("http://127.0.0.1:${listener.localPort}", TokenHostSource.Emulator),
                ioDispatcher = Dispatchers.IO,
            )
        val connection = URL("http://127.0.0.1:${listener.localPort}/").openConnection() as HttpURLConnection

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
                                    // Read after the call, since the exchange keeps what it throws once cancelled.
                                    hungUpFirst = firstClosed.await(BOUND_MILLIS, TimeUnit.MILLISECONDS)
                                    it.outputStream.use { stream -> stream.write("{}".toByteArray()) }
                                    it.responseCode
                                }
                            }
                        }
                    self.complete(call)
                    withTimeoutOrNull(BOUND_MILLIS) { call.join() }
                }
            } finally {
                release.countDown()
                listener.close()
                serving.join(BOUND_MILLIS)
            }

        assertTrue("the cancellation's hang-up never closed the first connection", hungUpFirst)
        assertTrue("the exchange never opened the connection again", accepted.get() >= 2)
        assertNotNull("the connection opened again outlived the cancellation", ended)
    }

    @Test
    fun `the hang-up goes on past one budget while the exchange is still running`() {
        val started = System.nanoTime()
        val lastHangUp = AtomicLong()
        val ended = CountDownLatch(1)
        // Ends as an exchange whose reopened connects each stall for their own timeout would.
        thread(isDaemon = true) {
            Thread.sleep(SHORT_BUDGET_MILLIS * 5 / 2)
            ended.countDown()
        }

        client().hangUpUntilEnded(
            { lastHangUp.set(System.nanoTime() - started) },
            ended,
            TokenServerClient.Deadline(SHORT_BUDGET_MILLIS),
        )

        assertTrue(
            "the hang-up stopped while the exchange still ran",
            lastHangUp.get() >= TimeUnit.MILLISECONDS.toNanos(SHORT_BUDGET_MILLIS * 2),
        )
    }

    @Test
    fun `the hang-up stops at its ceiling when the exchange never ends`() {
        val started = System.nanoTime()

        client().hangUpUntilEnded({}, CountDownLatch(1), TokenServerClient.Deadline(SHORT_BUDGET_MILLIS))

        assertTrue(
            "the hang-up outlived its ceiling",
            System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(SHORT_BUDGET_MILLIS * 8),
        )
    }

    private fun client(): TokenServerClient =
        TokenServerClient(TokenServerTarget("http://127.0.0.1:1", TokenHostSource.Emulator), Dispatchers.IO)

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
        const val SHORT_BUDGET_MILLIS = 400L
        const val BOUND_MILLIS = 3_000L
        const val DRIP_MILLIS = 50L
        const val READ_REQUEST_BYTES = 4_096
    }
}
