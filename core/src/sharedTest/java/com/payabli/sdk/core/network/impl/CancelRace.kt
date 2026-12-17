package com.payabli.sdk.core.network.impl

import com.payabli.sdk.core.logging.LogCategory
import com.payabli.sdk.core.logging.RecordingLogSink
import com.payabli.sdk.core.logging.impl.DefaultSdkLogger
import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.core.model.PayabliException
import com.payabli.sdk.core.network.HttpMethod
import com.payabli.sdk.core.network.PayabliRequest
import com.payabli.sdk.core.network.PayabliResponse
import com.payabli.sdk.core.network.PayabliTransport
import com.payabli.sdk.core.network.impl.OrderedConnection.Step
import com.payabli.sdk.testutils.network.LoopbackServer
import com.payabli.sdk.testutils.network.elapsedMillisSince
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** A head sent a byte at a time: about 13s in all, and every byte resets the read timeout. */
private const val SLOW_HEADER_CHARS = 200
private const val DRIBBLE_GAP_MILLIS = 50L

/** Far below the slow head and far above a teardown, so only a call nothing tore down misses it. */
private const val ENDS_WITHIN_MILLIS = 5_000L

/** Below the 5s the loopback server waits for a request on a connection that sends none. */
private const val REOPENED_ENDS_WITHIN_MILLIS = 2_000L

/** A deadline that expires while the hook holds the exchange in front of the open. */
private const val DEADLINE_MILLIS = 300L

/** How long a hook holds the exchange in a step no disconnect can end, and how soon `cancel()` must return. */
private const val HELD_MILLIS = 3_000L
private const val CANCEL_RETURNS_WITHIN_MILLIS = 1_000L

/** The body-phase budget and its bound, as in the header-phase claim this sits beside. */
private const val BODY_BUDGET_MILLIS = 250L
private const val BODY_ENDS_WITHIN_MILLIS = 1_500L
private const val SLOW_BODY = "0123456789012345678901234567890123456789"
private const val BODY_DRIBBLE_GAP_MILLIS = 60L
private const val MID_BODY_STALL_MILLIS = 4_000L
private const val MID_BODY_ENDS_WITHIN_MILLIS = 2_000L

/** Long enough that the second call is still in flight while the first call's hang-ups go on. */
private const val SECOND_CALL_STALL_MILLIS = 300L

private const val RACE_ATTEMPTS = 3

private const val HANG_UP_THREAD = "payabli-hang-up"
private const val HANG_UP_TIMER_THREAD = "payabli-hang-up-timer"

/** The longest wait for an event a claim needs, such as a request arriving: a ceiling, never a bound a claim makes. */
private const val WAIT_MILLIS = 10_000L
private const val SETTLE_MILLIS = 500L
private const val POLL_MILLIS = 5L
private const val DISCONNECT_EVERY_MILLIS = 20L
private const val AFTER_END_DISCONNECTS = 3
private const val LOOPBACK = "127.0.0.1"
private const val QUEUE_FILLERS = 4
private const val FILL_MILLIS = 300

/** How one attempt at a wall-clock claim came out. */
internal sealed interface Attempt {
    /** The claim held on this attempt. */
    data object Landed : Attempt

    /**
     * The call ended, but later than the bound.
     *
     * @property millis how long it took.
     */
    class Late(
        val millis: Long,
    ) : Attempt

    /**
     * The attempt never set up the case it measures, so it says nothing either way.
     *
     * @property why what was missing.
     */
    class Discarded(
        val why: String,
    ) : Attempt
}

/**
 * Passes as soon as one attempt lands, and fails with every number when none does.
 *
 * Every other assertion inside an attempt fails at once: only the elapsed time is offered a second try.
 *
 * @param claim what landing shows, for the failure message.
 * @param attempt runs one attempt.
 */
internal suspend fun assertOverAttempts(
    claim: String,
    attempt: suspend () -> Attempt,
) {
    val misses = mutableListOf<String>()
    repeat(RACE_ATTEMPTS) {
        when (val result = attempt()) {
            Attempt.Landed -> return
            is Attempt.Late -> misses += "late at ${result.millis}ms"
            is Attempt.Discarded -> misses += "discarded: ${result.why}"
        }
    }
    fail("$claim on none of $RACE_ATTEMPTS attempts: ${misses.joinToString("; ")}")
}

/**
 * Polls [condition] until it holds or [timeoutMillis] passes.
 *
 * @param timeoutMillis how long to wait.
 * @param condition what to wait for.
 * @return whether it held in time.
 */
internal fun awaitUntil(
    timeoutMillis: Long = WAIT_MILLIS,
    condition: () -> Boolean,
): Boolean {
    val startedAt = System.nanoTime()
    while (!condition()) {
        if (elapsedMillisSince(startedAt) >= timeoutMillis) return false
        Thread.sleep(POLL_MILLIS)
    }
    return true
}

private fun millisBetween(
    fromNanos: Long,
    toNanos: Long,
): Long = (toNanos - fromNanos) / 1_000_000

/**
 * One call's result as its caller saw it.
 *
 * @property response the response, when the call returned one.
 * @property thrown what the call threw, when it threw.
 * @property endedAt when, by `System.nanoTime`, the caller saw the call end.
 */
internal class Outcome(
    val response: PayabliResponse?,
    val thrown: Throwable?,
    val endedAt: Long,
)

/**
 * A transport whose first connection runs [hook] in front of [at], with each call run on a job of its own so the hook
 * can cancel it from inside the exchange.
 *
 * @param server where every call goes.
 * @property at the call the hook runs in front of.
 * @param callTimeout the budget each call through [transport] gets.
 * @property hook runs on the exchange's thread; it reports what it could not do through [problems], never by throwing.
 */
internal class Race(
    server: LoopbackServer,
    private val at: Step,
    callTimeout: Duration = PayabliService.DEFAULT_CALL_TIMEOUT,
    private val hook: Race.(OrderedConnection) -> Unit = {},
) {
    val sink = RecordingLogSink()
    val connections: MutableList<OrderedConnection> = CopyOnWriteArrayList()
    val problems: MutableList<String> = CopyOnWriteArrayList()

    /** What reached the coroutine exception handler of a call, which a cancel handler's throw would. */
    val uncaught: MutableList<Throwable> = CopyOnWriteArrayList()
    private val armed = AtomicBoolean(true)
    private val job = AtomicReference<Job>()

    /** When `cancel()` returned on the cancelling thread, by `System.nanoTime`. */
    @Volatile
    var cancelledAt: Long = 0
        private set

    /** How long `cancel()` took on the cancelling thread, or -1 until it returns. */
    @Volatile
    var cancelTookMillis: Long = -1
        private set

    val transport: PayabliTransport =
        PayabliService.createWithConnections(
            server.baseUrl,
            connections = { url -> wrap(url) },
            dispatcher = Dispatchers.IO,
            callTimeout = callTimeout,
            logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
        )

    /** The first connection, the one the hook ran on. */
    val connection: OrderedConnection get() = connections.first()

    private fun wrap(url: URL): OrderedConnection {
        val real = url.openConnection() as HttpURLConnection
        val first = armed.compareAndSet(true, false)
        return OrderedConnection(real, at) { if (first) hook(it) }.also { connections += it }
    }

    /**
     * Runs one call to its end on a job of its own.
     *
     * @param request what to send.
     * @return what the caller saw.
     */
    suspend fun run(request: PayabliRequest): Outcome =
        coroutineScope {
            var outcome: Outcome? = null
            val handler = CoroutineExceptionHandler { _, e -> uncaught += e }
            val call =
                launch(Dispatchers.IO + handler, start = CoroutineStart.LAZY) {
                    val result = runCatching { transport.execute(request) }
                    outcome = Outcome(result.getOrNull(), result.exceptionOrNull(), System.nanoTime())
                }
            job.set(call)
            call.start()
            call.join()
            checkNotNull(outcome)
        }

    /** How long a `cancel()` that had not returned was waited for, until [takeLateCancel] reads it. */
    @Volatile private var cancelLateMillis: Long? = null

    /** Cancels the call from a plain thread and waits for `cancel()` to return, so its inline teardown has run. */
    fun cancelFromAnotherThread() {
        val canceller = startCancel()
        canceller.join(WAIT_MILLIS)
        if (canceller.isAlive) cancelLateMillis = WAIT_MILLIS
    }

    /**
     * Starts a cancel on a plain thread and returns at once.
     *
     * @return the cancelling thread.
     */
    fun startCancel(): Thread =
        thread(name = "race-canceller") {
            val startedAt = System.nanoTime()
            job.get().cancel()
            cancelledAt = System.nanoTime()
            cancelTookMillis = elapsedMillisSince(startedAt)
        }

    /** A cancel that had not returned in time, as a late attempt a claim retries; cleared once taken. */
    fun takeLateCancel(): Attempt.Late? = cancelLateMillis?.let { Attempt.Late(it).also { cancelLateMillis = null } }

    fun assertNoProblems() {
        val late = listOfNotNull(cancelLateMillis?.let { "cancel() had not returned after ${it}ms" })
        assertTrue("the hook could not do its part: ${problems + late}", problems.isEmpty() && late.isEmpty())
    }
}

private fun get(): PayabliRequest = PayabliRequest(HttpMethod.GET, "/api/ping", headers = mapOf("X-Caller" to "race"))

private fun post(): PayabliRequest =
    PayabliRequest(
        HttpMethod.POST,
        "/api/charge",
        headers = mapOf("X-Caller" to "race"),
        body = """{"amount":1}""".toByteArray(Charsets.UTF_8),
    )

private fun LoopbackServer.slowHead() {
    respondWith(200, "", mapOf("X-Slow" to "x".repeat(SLOW_HEADER_CHARS))).dribbleBody(DRIBBLE_GAP_MILLIS)
}

/**
 * Waits for a request that should not come, then checks that not one byte of one reached [server]: a request whose
 * head left and whose body did not counts too.
 *
 * @param server the server the call was pointed at.
 * @param after what the exchange had seen before it would have written: a cancel or a deadline.
 */
private fun assertNoRequestBytes(
    server: LoopbackServer,
    after: String,
) {
    server.awaitOnlyRequestOrNull(SETTLE_MILLIS)
    assertEquals(
        "request bytes that reached the server after a $after the exchange had seen " +
            "(whole requests: ${server.recorded.size})",
        0L,
        server.bytesReceived,
    )
}

private fun assertCancelled(outcome: Outcome) {
    assertTrue("expected a cancellation, got ${outcome.thrown}", outcome.thrown is CancellationException)
}

/**
 * A GET cancelled before its connection opens sends nothing, ends, closes the socket it opened, and is not disconnected
 * again once it has ended.
 */
internal suspend fun assertAGetCancelledBeforeTheOpenSendsNothing() =
    assertOverAttempts("a GET cancelled before its connection opened ended within ${ENDS_WITHIN_MILLIS}ms") {
        LoopbackServer().use { server ->
            server.slowHead()
            val race = Race(server, Step.OPENING) { cancelFromAnotherThread() }
            val outcome = race.run(get())

            race.takeLateCancel()?.let { return@use it }
            race.assertNoProblems()
            assertCancelled(outcome)
            val proceededAt = checkNotNull(race.connection.proceededAt) { "the opening call never went on" }
            assertTrue("no disconnect came before the open", race.connection.disconnects.first() < proceededAt)
            assertTrue("the connection never reached the server", awaitUntil { server.accepted >= 1 })
            assertNoRequestBytes(server, after = "cancel")
            val elapsed = millisBetween(race.cancelledAt, outcome.endedAt)
            if (elapsed >= ENDS_WITHIN_MILLIS) return@use Attempt.Late(elapsed)

            assertTrue("the opened connection was never closed", awaitUntil { server.closedBeforeRequest.isNotEmpty() })
            val closedAfterEnd = millisBetween(outcome.endedAt, server.closedBeforeRequest.first())
            if (closedAfterEnd >= SETTLE_MILLIS) return@use Attempt.Late(closedAfterEnd)
            Thread.sleep(SETTLE_MILLIS)
            val late = race.connection.disconnects.count { it > outcome.endedAt }
            assertEquals("disconnects after the call ended", 0, late)
            Attempt.Landed
        }
    }

/** A POST cancelled before its connection opens sends no request and ends. */
internal suspend fun assertAPostCancelledBeforeTheOpenSendsNothing() =
    assertOverAttempts("a POST cancelled before its connection opened ended within ${ENDS_WITHIN_MILLIS}ms") {
        LoopbackServer().use { server ->
            server.slowHead()
            val race = Race(server, Step.OPENING) { cancelFromAnotherThread() }
            val outcome = race.run(post())

            race.takeLateCancel()?.let { return@use it }
            race.assertNoProblems()
            assertCancelled(outcome)
            assertTrue("the connection never reached the server", awaitUntil { server.accepted >= 1 })
            assertNoRequestBytes(server, after = "cancel")
            val elapsed = millisBetween(race.cancelledAt, outcome.endedAt)
            if (elapsed >= ENDS_WITHIN_MILLIS) Attempt.Late(elapsed) else Attempt.Landed
        }
    }

/**
 * A GET cancelled after its connection opened, just before the response is asked for, ends. Where the platform opens
 * the connection again and sends the request, a second disconnect is what ended it.
 *
 * @param reopens whether this platform's next stream call opens a disconnected connection again, or null where unknown.
 */
internal suspend fun assertAGetCancelledBeforeTheResponseEnds(reopens: Boolean?) =
    assertOverAttempts("a GET cancelled before its response was asked for ended within ${ENDS_WITHIN_MILLIS}ms") {
        LoopbackServer().use { server ->
            server.slowHead()
            val race = Race(server, Step.RESPONSE_CODE) { cancelFromAnotherThread() }
            val outcome = race.run(get())

            race.takeLateCancel()?.let { return@use it }
            race.assertNoProblems()
            assertCancelled(outcome)
            val elapsed = millisBetween(race.cancelledAt, outcome.endedAt)
            if (elapsed >= ENDS_WITHIN_MILLIS) return@use Attempt.Late(elapsed)
            val watchMillis = if (reopens == true) WAIT_MILLIS else SETTLE_MILLIS
            val resent = awaitUntil(watchMillis) { server.bytesReceived > 0 }
            if (reopens != null) assertEquals("whether the request went out again", reopens, resent)
            if (resent) {
                // The inline hang-up, at least one repeat, and the failed exchange's own disconnect.
                assertTrue(
                    "the request went out again, yet no repeat ended it: ${race.connection.disconnects.size} disconnects",
                    race.connection.disconnects.size >= 3,
                )
                // The service's own hang-up threads made the repeats, and the timer that times them made none.
                val threads = race.connection.disconnectThreads
                assertTrue("no repeat ran on a hang-up thread: $threads", threads.any { it == HANG_UP_THREAD })
                assertFalse("a repeat ran on the timer: $threads", threads.any { it == HANG_UP_TIMER_THREAD })
            }
            Attempt.Landed
        }
    }

/**
 * A POST cancelled after its body was written, just before the response is asked for, ends well before the server
 * gives up on a connection the platform opened again and sent nothing on.
 */
internal suspend fun assertAPostCancelledBeforeTheResponseEnds() =
    assertOverAttempts(
        "a POST cancelled before its response was asked for ended within ${REOPENED_ENDS_WITHIN_MILLIS}ms",
    ) {
        LoopbackServer().use { server ->
            server.slowHead()
            val race = Race(server, Step.RESPONSE_CODE) { cancelFromAnotherThread() }
            val outcome = race.run(post())

            race.takeLateCancel()?.let { return@use it }
            race.assertNoProblems()
            assertCancelled(outcome)
            val elapsed = millisBetween(race.cancelledAt, outcome.endedAt)
            if (elapsed >= REOPENED_ENDS_WITHIN_MILLIS) Attempt.Late(elapsed) else Attempt.Landed
        }
    }

/** The call deadline, expiring before the connection opens, ends the call as a timeout and sends nothing. */
internal suspend fun assertADeadlineBeforeTheOpenEndsTheCall() =
    assertOverAttempts("a call whose deadline expired before the open ended within ${ENDS_WITHIN_MILLIS}ms") {
        LoopbackServer().use { server ->
            server.slowHead()
            val race =
                Race(server, Step.OPENING, callTimeout = DEADLINE_MILLIS.milliseconds) { connection ->
                    if (!awaitUntil { connection.disconnects.isNotEmpty() }) problems += "the deadline never fired"
                }
            val outcome = race.run(get())

            race.assertNoProblems()
            val thrown = outcome.thrown
            assertTrue("expected a PayabliException, got $thrown", thrown is PayabliException)
            assertEquals(PayabliErrorType.NETWORK_ERROR, (thrown as PayabliException).type)
            assertEquals(PayabliService.REASON_CALL_TIMED_OUT, thrown.reason)
            assertNoRequestBytes(server, after = "deadline")
            val elapsed = millisBetween(race.connection.disconnects.first(), outcome.endedAt)
            if (elapsed >= ENDS_WITHIN_MILLIS) Attempt.Late(elapsed) else Attempt.Landed
        }
    }

/**
 * `cancel()` returns at once while the exchange sits in a step no disconnect can end, standing in for a name lookup:
 * the repeated hang-ups must not hold the cancelling thread.
 */
internal suspend fun assertCancelReturnsWhileTheExchangeIsHeld() =
    assertOverAttempts("cancel() returned within ${CANCEL_RETURNS_WITHIN_MILLIS}ms") {
        LoopbackServer().use { server ->
            server.slowHead()
            var canceller: Thread? = null
            val race =
                Race(server, Step.OPENING) { connection ->
                    canceller = startCancel()
                    if (!awaitUntil { connection.disconnects.isNotEmpty() }) problems += "the cancel never disconnected"
                    Thread.sleep(HELD_MILLIS)
                }
            val outcome = race.run(get())
            checkNotNull(canceller).join(WAIT_MILLIS)

            race.assertNoProblems()
            assertCancelled(outcome)
            val took = race.cancelTookMillis
            assertTrue("cancel() never returned", took >= 0)
            if (took >= CANCEL_RETURNS_WITHIN_MILLIS) Attempt.Late(took) else Attempt.Landed
        }
    }

/**
 * A `disconnect()` that throws on every call is contained: the call still ends as a cancellation, the failure is
 * logged once, and nothing reaches an uncaught-exception handler.
 */
internal suspend fun assertAThrowingDisconnectIsContained() {
    val uncaught = CopyOnWriteArrayList<Throwable>()
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
    try {
        LoopbackServer().use { server ->
            server.slowHead()
            val race =
                Race(server, Step.OPENING) { connection ->
                    connection.disconnectThrows = true
                    cancelFromAnotherThread()
                }
            val outcome = race.run(get())
            Thread.sleep(SETTLE_MILLIS)

            race.assertNoProblems()
            assertCancelled(outcome)
            assertTrue("a disconnect was never tried", race.connection.disconnects.isNotEmpty())
            assertEquals("uncaught: $uncaught", 0, uncaught.size)
            assertEquals("reached the call's handler: ${race.uncaught}", 0, race.uncaught.size)
            val reported = race.sink.records.count { it.message.contains("disconnect failed") }
            assertEquals("disconnect failures logged", 1, reported)
        }
    } finally {
        Thread.setDefaultUncaughtExceptionHandler(previous)
    }
}

/**
 * A cancelled call's repeated hang-ups reach only its own connection: a second call on the same transport, made while
 * they go on, completes and is never disconnected.
 */
internal suspend fun assertACancelledCallLeavesAConcurrentCallAlone() {
    LoopbackServer().use { server ->
        server.respondWith(200, """{"ok":true}""").stallBeforeResponding(SECOND_CALL_STALL_MILLIS)
        val cancelled = CountDownLatch(1)
        val race =
            Race(server, Step.OPENING) {
                cancelFromAnotherThread()
                cancelled.countDown()
                Thread.sleep(HELD_MILLIS)
            }
        coroutineScope {
            val first = async(Dispatchers.IO) { race.run(get()) }
            assertTrue("the first call was never cancelled", cancelled.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
            val second = race.run(get())

            assertNull("the second call failed: ${second.thrown}", second.thrown)
            assertEquals(200, checkNotNull(second.response).statusCode)
            assertCancelled(first.await())
        }
        race.assertNoProblems()
        assertEquals("disconnects on the second call's connection", 0, race.connections[1].disconnects.size)
    }
}

/**
 * A cancel at the end of a body, before its stream closes, hangs up a connection the pool is about to keep. The next
 * call still succeeds, on that socket or a new one. The first two calls share one socket, so the pool is in play.
 */
internal suspend fun assertAHangUpAtTheEndOfTheBodyLeavesTheNextCallWorking() {
    LoopbackServer().keepAlive(responses = 3).use { server ->
        server.respondWith(200, """{"ok":true}""")
        val opened = CopyOnWriteArrayList<OrderedConnection>()
        val call = AtomicReference<Job>()
        val hangUpsBeforeClose = AtomicInteger(-1)
        val transport =
            PayabliService.createWithConnections(
                server.baseUrl,
                connections = { url -> endOfBodyCancel(url, opened, call, hangUpsBeforeClose) },
                dispatcher = Dispatchers.IO,
                callTimeout = 5_000.milliseconds,
                logger = DefaultSdkLogger(LogCategory.NETWORK, RecordingLogSink()),
            )

        transport.execute(get())
        val secondResult = AtomicReference<Result<PayabliResponse>>()
        coroutineScope {
            val second =
                launch(
                    Dispatchers.IO,
                    start = CoroutineStart.LAZY,
                ) { secondResult.set(runCatching { transport.execute(get()) }) }
            call.set(second)
            second.start()
        }
        val acceptedForTwo = server.accepted
        val third = transport.execute(get())

        assertEquals("sockets accepted for the first two calls", 1, acceptedForTwo)
        val hangUps = hangUpsBeforeClose.get()
        assertTrue("expected a hang-up before the body's stream closed, saw $hangUps", hangUps >= 1)
        val second: Result<PayabliResponse>? = secondResult.get()
        assertTrue(
            "expected the cancelled call to throw a CancellationException, saw ${second?.exceptionOrNull() ?: second}",
            second?.exceptionOrNull() is CancellationException,
        )
        assertEquals(200, third.statusCode)
        assertEquals("""{"ok":true}""", third.bodyAsText())
        assertEquals("requests the server answered", 3, server.recorded.size)
    }
}

private fun endOfBodyCancel(
    url: URL,
    opened: MutableList<OrderedConnection>,
    call: AtomicReference<Job>,
    hangUps: AtomicInteger,
): OrderedConnection =
    OrderedConnection(url.openConnection() as HttpURLConnection, Step.CONNECT) {}.also { connection ->
        if (opened.size == 1) {
            connection.onEndOfBody = {
                thread(name = "race-canceller") { call.get().cancel() }.join(WAIT_MILLIS)
                hangUps.set(connection.disconnects.size)
            }
        }
        opened += connection
    }

/** A cancelled call leaves the transport working: the next call on it completes. */
internal suspend fun assertTheNextCallSucceedsAfterACancelledOne() {
    LoopbackServer().use { server ->
        server.respondWith(200, """{"ok":true}""")
        val race = Race(server, Step.OPENING) { cancelFromAnotherThread() }

        assertCancelled(race.run(get()))
        assertNoRequestBytes(server, after = "cancel")
        val next = race.run(get())

        race.assertNoProblems()
        assertNull("the next call failed: ${next.thrown}", next.thrown)
        assertEquals(200, checkNotNull(next.response).statusCode)
        assertEquals("""{"ok":true}""", next.response.bodyAsText())
        assertEquals("requests the server received", 1, server.recorded.size)
    }
}

/**
 * The wrapper the race tests use changes nothing about a call: each round trip matches the same one without it, and
 * every setting the transport makes lands on the real connection rather than on the wrapper.
 */
internal suspend fun assertTheWrapperForwardsWhatTheServiceSets() {
    val cases =
        listOf(
            Triple(get(), 200, """{"ok":true}"""),
            Triple(post(), 201, """{"id":"abc"}"""),
            Triple(post(), 404, """{"error":"missing"}"""),
            Triple(get(), 302, ""),
        )
    for ((request, status, body) in cases) {
        val plain =
            LoopbackServer().use { server ->
                server.respondWith(status, body, echoHeaders(server))
                runCatching { plainTransport(server).execute(request) }.getOrThrow() to server.onlyRequest
            }
        LoopbackServer().use { server ->
            server.respondWith(status, body, echoHeaders(server))
            val race = Race(server, Step.OPENING)
            val wrapped = race.run(request)
            val response = checkNotNull(wrapped.response) { "the wrapped call failed: ${wrapped.thrown}" }

            assertEquals(plain.first.statusCode, response.statusCode)
            assertArrayEquals(plain.first.body, response.body)
            assertEquals(plain.first.header("X-Echo"), response.header("X-Echo"))
            val sent = server.onlyRequest
            assertEquals(plain.second.method, sent.method)
            assertEquals(plain.second.body, sent.body)
            assertEquals(plain.second.header("X-Caller"), sent.header("X-Caller"))
            assertEquals(plain.second.header("Content-Length"), sent.header("Content-Length"))

            val real = race.connection.delegate
            assertEquals(request.method.wireName, real.requestMethod)
            assertEquals(PayabliService.DEFAULT_CONNECT_TIMEOUT_MILLIS, real.connectTimeout)
            assertEquals(PayabliService.DEFAULT_READ_TIMEOUT_MILLIS, real.readTimeout)
            assertFalse(real.useCaches)
            assertEquals(request.body != null, real.doOutput)
        }
    }
}

/** A header to echo, and a redirect the transport must hand back rather than follow, which is one request either way. */
private fun echoHeaders(server: LoopbackServer): Map<String, String> =
    mapOf("X-Echo" to "echo", "Location" to "${server.baseUrl}/api/elsewhere")

/**
 * A POST's body reaches the server before the response is asked for, which only fixed-length streaming does on the
 * JVM: a buffered body waits for the response call. So the wrapper passed the streaming mode on.
 */
internal suspend fun assertAPostThroughTheWrapperStreamsItsBody() {
    LoopbackServer().use { server ->
        server.respondWith(201, "")
        val race =
            Race(server, Step.RESPONSE_CODE) {
                if (!awaitUntil { server.recorded.isNotEmpty() }) problems += "the body had not arrived"
            }
        val outcome = race.run(post())

        race.assertNoProblems()
        assertEquals(201, checkNotNull(outcome.response).statusCode)
    }
}

private fun plainTransport(
    server: LoopbackServer,
    callTimeout: Duration = PayabliService.DEFAULT_CALL_TIMEOUT,
): PayabliTransport =
    PayabliService.createWithConnections(
        server.baseUrl,
        connections = { url -> url.openConnection() },
        dispatcher = Dispatchers.IO,
        callTimeout = callTimeout,
        logger = DefaultSdkLogger(LogCategory.NETWORK, RecordingLogSink()),
    )

/**
 * A head sent a byte at a time, which the read timeout never catches, is cut off by the call budget.
 *
 * @param transportFor builds the transport for one server and one budget.
 */
internal suspend fun assertADribbledHeadIsCutOffByTheCallBudget(
    transportFor: (LoopbackServer, Duration) -> PayabliTransport = { server, budget -> plainTransport(server, budget) },
) = assertCutOff("a dribbled head was cut off within ${BODY_ENDS_WITHIN_MILLIS}ms", BODY_ENDS_WITHIN_MILLIS) {
    respondWith(200, "0123456789").dribbleBody(BODY_DRIBBLE_GAP_MILLIS)
    transportFor(this, BODY_BUDGET_MILLIS.milliseconds)
}

/** A body sent a byte at a time after a prompt head is cut off by the call budget. */
internal suspend fun assertADribbledBodyIsCutOffByTheCallBudget() =
    assertCutOff("a dribbled body was cut off within ${BODY_ENDS_WITHIN_MILLIS}ms", BODY_ENDS_WITHIN_MILLIS) {
        respondWith(200, SLOW_BODY).dribbleBodyAfterHead(BODY_DRIBBLE_GAP_MILLIS)
        plainTransport(this, BODY_BUDGET_MILLIS.milliseconds)
    }

/**
 * A body sent a byte at a time is cut off by the call budget even when every disconnect fails, because the exchange
 * checks for the cancel between reads.
 */
internal suspend fun assertADribbledBodyEndsAtTheCheckBetweenReads() =
    assertCutOff(
        "a dribbled body no disconnect reached was cut off within ${BODY_ENDS_WITHIN_MILLIS}ms",
        BODY_ENDS_WITHIN_MILLIS,
    ) {
        respondWith(200, SLOW_BODY).dribbleBodyAfterHead(BODY_DRIBBLE_GAP_MILLIS)
        PayabliService.createWithConnections(
            baseUrl,
            connections = { url ->
                OrderedConnection(url.openConnection() as HttpURLConnection, Step.CONNECT) {}
                    .apply { disconnectThrows = true }
            },
            dispatcher = Dispatchers.IO,
            callTimeout = BODY_BUDGET_MILLIS.milliseconds,
            logger = DefaultSdkLogger(LogCategory.NETWORK, RecordingLogSink()),
        )
    }

/**
 * A body that stops part way, for less than the read timeout, is cut off by the call budget. Only a disconnect can end
 * that wait, because no byte arrives for a check between reads to act on.
 */
internal suspend fun assertABodyStalledPartWayIsCutOffByTheCallBudget() =
    assertCutOff("a stalled body was cut off within ${MID_BODY_ENDS_WITHIN_MILLIS}ms", MID_BODY_ENDS_WITHIN_MILLIS) {
        respondWith(200, SLOW_BODY).stallMidBody(2, MID_BODY_STALL_MILLIS)
        plainTransport(this, BODY_BUDGET_MILLIS.milliseconds)
    }

private suspend fun assertCutOff(
    claim: String,
    boundMillis: Long,
    setUp: LoopbackServer.() -> PayabliTransport,
) = assertOverAttempts(claim) {
    LoopbackServer().use { server ->
        val transport = server.setUp()
        val startedAt = System.nanoTime()
        val thrown = runCatching { transport.execute(get()) }.exceptionOrNull()
        val elapsed = elapsedMillisSince(startedAt)

        assertTrue("expected a PayabliException, got $thrown", thrown is PayabliException)
        assertEquals(PayabliErrorType.NETWORK_ERROR, (thrown as PayabliException).type)
        when {
            server.awaitOnlyRequestOrNull() == null -> Attempt.Discarded("the request never reached the server")
            elapsed >= boundMillis -> Attempt.Late(elapsed)
            else -> Attempt.Landed
        }
    }
}

/**
 * Platform fact: `disconnect()` from another thread, repeated, ends a read of a head sent a byte at a time, and
 * nothing but a `RuntimeException` escapes it.
 */
internal suspend fun assertRepeatedDisconnectsEndAHeadRead() =
    assertOverAttempts("repeated disconnects ended a head read within ${ENDS_WITHIN_MILLIS}ms") {
        LoopbackServer().use { server ->
            server.slowHead()
            val connection = URL("${server.baseUrl}/api/ping").openConnection() as HttpURLConnection
            val escaped = CopyOnWriteArrayList<Throwable>()
            val stop = AtomicBoolean(false)
            val disconnector =
                thread(name = "race-disconnector") {
                    awaitUntil { server.recorded.isNotEmpty() }
                    while (!stop.get()) {
                        disconnectCatching(connection)?.let { escaped += it }
                        Thread.sleep(DISCONNECT_EVERY_MILLIS)
                    }
                }
            val startedAt = System.nanoTime()
            val failure = runCatching { connection.responseCode }.exceptionOrNull()
            val elapsed = elapsedMillisSince(startedAt)
            stop.set(true)
            disconnector.join(WAIT_MILLIS)
            repeat(AFTER_END_DISCONNECTS) { disconnectCatching(connection)?.let { escaped += it } }

            assertTrue("the read was not ended by a disconnect: $failure", failure is IOException)
            assertTrue("a disconnect threw: $escaped", escaped.isEmpty())
            if (elapsed >= ENDS_WITHIN_MILLIS) Attempt.Late(elapsed) else Attempt.Landed
        }
    }

private fun disconnectCatching(connection: HttpURLConnection): Throwable? =
    runCatching { connection.disconnect() }.exceptionOrNull()

/**
 * Platform fact: `disconnect()` before the connection opens, after the exchange ends, and from two threads at once
 * lets nothing but a `RuntimeException` escape.
 */
internal fun assertADisconnectIsSafeAtEveryPoint() {
    LoopbackServer().use { server ->
        server.respondWith(200, "ok")
        val escaped = mutableListOf<Throwable>()
        val url = URL("${server.baseUrl}/api/ping")

        val unopened = url.openConnection() as HttpURLConnection
        disconnectCatching(unopened)?.let { escaped += it }

        val finished = url.openConnection() as HttpURLConnection
        assertEquals(200, finished.responseCode)
        finished.inputStream.use { it.readBytes() }
        repeat(2) { disconnectCatching(finished)?.let { escaped += it } }

        val shared = url.openConnection() as HttpURLConnection
        assertEquals(200, shared.responseCode)
        val together = CopyOnWriteArrayList<Throwable>()
        val threads = List(2) { thread { disconnectCatching(shared)?.let { together += it } } }
        threads.forEach { it.join(WAIT_MILLIS) }
        escaped += together

        assertTrue("a disconnect threw: $escaped", escaped.isEmpty())
        val after = url.openConnection() as HttpURLConnection
        assertEquals("a call after the disconnects", 200, after.responseCode)
        after.inputStream.use { it.readBytes() }
    }
}

/**
 * A deadline that passes while `connect()` waits on a listener whose accept queue is full ends the call as a timeout.
 * Device tier only: the JVM's disconnect cannot reach a connect in progress, so there the connect timeout ends it.
 */
internal suspend fun assertADeadlineDuringAStalledConnectEndsTheCall() =
    assertOverAttempts("a deadline during a stalled connect ended the call within ${ENDS_WITHIN_MILLIS}ms") {
        ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { listener ->
            val address = InetSocketAddress(LOOPBACK, listener.localPort)
            val fillers = List(QUEUE_FILLERS) { Socket().also { runCatching { it.connect(address, FILL_MILLIS) } } }
            try {
                val stalls = runCatching { Socket().use { it.connect(address, FILL_MILLIS) } }.exceptionOrNull()
                assertTrue("a connect to the full queue did not stall: $stalls", stalls is SocketTimeoutException)
                val transport =
                    PayabliService.createWithConnections(
                        "http://$LOOPBACK:${listener.localPort}",
                        connections = { url -> url.openConnection() },
                        dispatcher = Dispatchers.IO,
                        callTimeout = DEADLINE_MILLIS.milliseconds,
                    )
                val startedAt = System.nanoTime()
                val thrown = runCatching { transport.execute(get()) }.exceptionOrNull()
                val elapsed = elapsedMillisSince(startedAt)

                assertTrue("expected a PayabliException, got $thrown", thrown is PayabliException)
                assertEquals(PayabliService.REASON_CALL_TIMED_OUT, (thrown as PayabliException).reason)
                if (elapsed >= ENDS_WITHIN_MILLIS) Attempt.Late(elapsed) else Attempt.Landed
            } finally {
                fillers.forEach { it.close() }
            }
        }
    }
