package com.payabli.sdk.core.network.impl

import com.payabli.sdk.core.auth.PayabliAuth
import com.payabli.sdk.core.auth.TEST_TOKEN
import com.payabli.sdk.core.auth.mintingThen
import com.payabli.sdk.core.auth.testAuth
import com.payabli.sdk.core.config.PayabliConfig
import com.payabli.sdk.core.config.PayabliEnvironment
import com.payabli.sdk.core.config.PayabliTokenProvider
import com.payabli.sdk.core.logging.LogCategory
import com.payabli.sdk.core.logging.RecordingLogSink
import com.payabli.sdk.core.logging.impl.DefaultSdkLogger
import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.core.model.PayabliException
import com.payabli.sdk.core.network.AuthRecoveryPolicy
import com.payabli.sdk.core.network.HttpMethod
import com.payabli.sdk.core.network.PayabliRequest
import com.payabli.sdk.core.network.PayabliResponse
import com.payabli.sdk.core.network.PayabliSendMark
import com.payabli.sdk.core.network.PayabliTransport
import com.payabli.sdk.core.network.PayabliV2Envelope
import com.payabli.sdk.core.network.PaymentAnswerCode
import com.payabli.sdk.core.network.Retry
import com.payabli.sdk.core.network.RetryPolicy
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import com.payabli.sdk.testutils.network.LoopbackServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val TEST_TIMEOUT = 5.seconds
private val COMPLETION_TIMEOUT = 2.seconds

private const val REFRESHED = "refreshed-token"
private const val AUTHORIZATION = "Authorization"
private const val REFUSED_BODY = "refused"
private const val UNAUTHORIZED = 401
private const val OK = 200

/** How many calls in a row a test drives against a token that never works. */
private const val RUN = 5

/** A status the default policy ignores, so only a widened one reaches the replay decision. */
private const val WIDENED = 419

/** Distinctive so a log assertion can tell a resolved path apart from the route template. */
private const val ID_SENTINEL = "PAY-9f3c1d-SENTINEL"
private const val ROUTE = "/api/pay/{id}"
private const val DECLINED_BODY = """{"code":"D0101","reason":"Declined"}"""
private const val OPEN_BODY = """{"code":"OPEN"}"""
private const val BODY_SENTINEL = """{"amount":"1.00","pan":"SENTINEL-NEVER-LOG"}"""

/**
 * The 2.3 pair: `BearerDecoration` inside the chain, and `AuthenticatedTransport` over it for the 401 dance.
 *
 * Exercised through the real [PayabliService] and a real socket rather than a fake base, because the
 * property that matters most is not expressible against a fake: the retry carries the refreshed token only
 * because re-entering the transport re-runs the chain. A fake base has no chain to re-run.
 */
class AuthenticatedTransportTest {
    @Serializable
    private class Payload(
        val paymentTransId: String,
    )

    private val sink = RecordingLogSink()

    private fun stack(
        server: LoopbackServer,
        auth: PayabliAuth,
        callTimeout: Duration = PayabliService.DEFAULT_CALL_TIMEOUT,
        recovery: AuthRecoveryPolicy = AuthRecoveryPolicy(),
    ): AuthenticatedTransport =
        AuthenticatedTransport(
            base =
                PayabliService.create(
                    client = ClientFacts.NONE,
                    baseUrl = server.baseUrl,
                    auth = auth,
                    dispatcher = Dispatchers.IO,
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                    callTimeout = callTimeout,
                ),
            auth = auth,
            recovery = recovery,
            logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
        )

    private fun ping() = PayabliRequest(HttpMethod.GET, "/api/ping", route = "/api/ping")

    /** A capability's own rule, of the shape [TransportFactory] exists to accept. */
    private fun widenedTo419() =
        object : AuthRecoveryPolicy() {
            override fun isCredentialRejection(response: PayabliResponse): Boolean =
                super.isCredentialRejection(response) || response.statusCode == WIDENED
        }

    /**
     * Carries no body. [CountingBase] ignores its request, so a body here would be read by nothing and would
     * look like coverage that does not exist. Body preservation across a replay is covered on a real socket
     * by `the retry re-sends the body unchanged`.
     */
    private fun guardedReplayRequest(method: HttpMethod): PayabliRequest =
        PayabliRequest(
            method = method,
            path = "/api/pay/$ID_SENTINEL",
            route = ROUTE,
        )

    /** [guardedReplayRequest]'s counterpart for a route that pins the credential it was sent. */
    private fun pinnedRequest(method: HttpMethod): PayabliRequest =
        PayabliRequest(
            method = method,
            path = "/api/pay/$ID_SENTINEL",
            route = ROUTE,
            isCredentialPinned = true,
        )

    /** [guardedReplayRequest]'s counterpart for a route that says which rejections refuse its caller. */
    private fun callerRefusalRequest(
        method: HttpMethod = HttpMethod.GET,
        isCallerRefusal: (PayabliResponse) -> Boolean,
    ): PayabliRequest =
        PayabliRequest(
            method = method,
            path = "/api/pay/$ID_SENTINEL",
            route = ROUTE,
            isCallerRefusal = isCallerRefusal,
        )

    /** A payment-shaped request that reads a 401 carrying [OPEN_BODY] as an open outcome, and no other answer. */
    private fun openOutcomeRequest(): PayabliRequest =
        PayabliRequest(
            method = HttpMethod.POST,
            path = "/api/pay/$ID_SENTINEL",
            route = ROUTE,
            isOpenOutcome = { it.statusCode == UNAUTHORIZED && it.bodyAsText() == OPEN_BODY },
        )

    /**
     * 401 the first time it sees a request, 200 when the same instance comes back.
     *
     * Identity rather than a count, because a replay is the same object. That is what lets one instance answer
     * two different requests in one test without a script that encodes the order they are expected in.
     */
    private class UnauthorizedUntilReplayed : PayabliTransport {
        val sends: MutableList<PayabliRequest> = mutableListOf()

        override suspend fun execute(request: PayabliRequest): PayabliResponse {
            val replay = sends.any { it === request }
            sends += request
            return PayabliResponse(if (replay) OK else UNAUTHORIZED)
        }

        override suspend fun <T> execute(
            request: PayabliRequest,
            payloadSerializer: KSerializer<T>,
        ): PayabliV2Envelope<T> = execute(request).asV2Envelope(payloadSerializer)
    }

    /** 401 on every send: an empty body first, as an expired credential gets, then [REFUSED_BODY]. */
    private class UnauthorizedTwice : PayabliTransport {
        var sends = 0
            private set

        override suspend fun execute(request: PayabliRequest): PayabliResponse {
            sends++
            val body = if (sends == 1) ByteArray(0) else REFUSED_BODY.toByteArray(Charsets.UTF_8)
            return PayabliResponse(UNAUTHORIZED, emptyMap(), body)
        }

        override suspend fun <T> execute(
            request: PayabliRequest,
            payloadSerializer: KSerializer<T>,
        ): PayabliV2Envelope<T> = execute(request).asV2Envelope(payloadSerializer)
    }

    /** One call the way a capability makes it: through [Retry], which would repeat any code it retries. */
    private suspend fun retrying(transport: AuthenticatedTransport): PayabliResponse =
        withContext(Dispatchers.IO) {
            Retry.run(
                policy =
                    RetryPolicy(
                        maxAttempts = 3,
                        baseDelayMillis = 0,
                        maxJitterMillis = 0,
                        jitter = RetryPolicy.Jitter.None,
                    ),
                logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
            ) { transport.execute(ping()) }
        }

    /** A holder whose every token, the first included, comes from [provider]. */
    private fun authOver(provider: PayabliTokenProvider): PayabliAuth =
        PayabliAuth(
            PayabliConfig(entryPoint = "entry", environment = PayabliEnvironment.SANDBOX, tokenProvider = provider),
            RecordingSdkLogger(),
        )

    private fun authWithCountingRefresh(calls: AtomicInteger): PayabliAuth =
        PayabliAuth(
            PayabliConfig(
                entryPoint = "entry",
                environment = PayabliEnvironment.SANDBOX,
                tokenProvider = mintingThen("initial-token") { REFRESHED.also { calls.incrementAndGet() } },
            ),
        )

    /**
     * Answers [WIDENED] once, then [OK], counting sends.
     *
     * A fake base rather than the loopback server, for the one property where that is the *better* level:
     * the replay decision belongs to [AuthenticatedTransport] and never touches the HTTP client. It is also
     * the only level where `PATCH` can be observed, because the JVM's `HttpURLConnection` rejects that verb
     * in `PayabliService.openConnection` before it opens a socket. The socket-backed paths stay covered by
     * `the retry re-sends the body unchanged` and by `TransportFactoryTest`.
     */
    private class CountingBase(
        private val firstStatus: Int = WIDENED,
    ) : PayabliTransport {
        var sends = 0
            private set

        override suspend fun execute(request: PayabliRequest): PayabliResponse {
            sends++
            return PayabliResponse(if (sends == 1) firstStatus else OK)
        }

        override suspend fun <T> execute(
            request: PayabliRequest,
            payloadSerializer: KSerializer<T>,
        ): PayabliV2Envelope<T> = execute(request).asV2Envelope(payloadSerializer)
    }

    /**
     * Bounded so a wedge fails with what stalled rather than hanging.
     *
     * On a real dispatcher: `runTest`'s virtual clock expires the moment the scheduler runs dry, which is
     * while the socket call is still outstanding, so it would bound nothing.
     */
    private suspend fun <T : Any> completing(
        what: String,
        block: suspend () -> T,
    ): T =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(COMPLETION_TIMEOUT) { block() }
        } ?: throw AssertionError("$what never completed")

    private suspend fun failureFrom(block: suspend () -> Unit): PayabliException {
        val thrown = runCatching { block() }.exceptionOrNull()
        assertTrue("expected a PayabliException, got $thrown", thrown is PayabliException)
        return thrown as PayabliException
    }

    // ---- acceptance -------------------------------------------------------------------------------

    @Test
    fun `the bearer is on every request`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondWith(OK, "")
                val auth = testAuth()

                // Through the base, not the wrapper: the chain is where this happens now, so asserting it
                // through the wrapper would pass even if the wrapper were the one injecting.
                PayabliService
                    .create(
                        server.baseUrl,
                        auth,
                        Dispatchers.IO,
                        DefaultSdkLogger(LogCategory.NETWORK, sink),
                        client = ClientFacts.NONE,
                    ).execute(ping())

                assertEquals("Bearer $TEST_TOKEN", server.onlyRequest.header(AUTHORIZATION))
            }
        }

    @Test
    fun `one 401 triggers one refresh and one retry carrying the new token`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "", OK to "second")
                val calls = AtomicInteger()
                val auth = testAuth(tokenProvider = { REFRESHED.also { calls.incrementAndGet() } })

                val response = completing("the authenticated call") { stack(server, auth).execute(ping()) }

                assertEquals(OK, response.statusCode)
                assertEquals("exactly one refresh", 1, calls.get())
                assertEquals("exactly two attempts", 2, server.recorded.size)
                assertEquals("Bearer $TEST_TOKEN", server.recorded[0].header(AUTHORIZATION))
                assertEquals("Bearer $REFRESHED", server.recorded[1].header(AUTHORIZATION))
            }
        }

    @Test
    fun `a second 401 is terminal and there is no third attempt`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                // The script's last entry repeats, so a third attempt is served and counted rather than
                // hanging. The count is what fails if the retry-once bound were lost.
                server.respondInOrder(UNAUTHORIZED to "")
                val auth = testAuth(tokenProvider = { REFRESHED })

                val failure = failureFrom { stack(server, auth).execute(ping()) }

                assertEquals(PayabliErrorType.TOKEN_EXPIRED, failure.type)
                assertEquals("retry once, so two attempts and no more", 2, server.recorded.size)
            }
        }

    @Test
    fun `a second 401 reports the status and code it was answered with`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(
                    UNAUTHORIZED to """{"responseCode":9001}""",
                    UNAUTHORIZED to """{"responseCode":9002}""",
                )
                val auth = testAuth(tokenProvider = { REFRESHED })

                val failure = failureFrom { stack(server, auth).execute(ping()) }

                assertEquals(PayabliErrorType.TOKEN_EXPIRED, failure.type)
                assertEquals(401, failure.httpStatus)
                assertEquals("9002", failure.rawCode)
            }
        }

    @Test
    fun `a refresh refused by the finished session carries no other request's answer`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to """{"responseCode":9001}""")
                val auth = testAuth(tokenProvider = { REFRESHED })
                failureFrom { stack(server, auth).execute(ping()) }

                val later = runCatching { auth.invalidateAndRefresh(REFRESHED) }.exceptionOrNull() as? PayabliException

                assertEquals(PayabliErrorType.TOKEN_EXPIRED, later?.type)
                assertNull(later?.httpStatus)
                assertNull(later?.rawCode)
            }
        }

    // ---- a run of failing calls --------------------------------------------------------------------

    @Test
    fun `a provider that always fails is asked once per call, across a run of calls`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondWith(OK, "")
                val calls = AtomicInteger()
                val transport =
                    stack(
                        server,
                        authOver {
                            calls.incrementAndGet()
                            throw IOException("provider down")
                        },
                    )

                repeat(RUN) { done ->
                    val failure = failureFrom { retrying(transport) }

                    assertEquals(PayabliErrorType.TOKEN_PROVIDER_FAILED, failure.type)
                    assertEquals("one provider call per call, and none between calls", done + 1, calls.get())
                }
                assertTrue("no request goes out without a token", server.recorded.isEmpty())
            }
        }

    @Test
    fun `a provider answering the token just refused is asked twice, then once per call`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "")
                val calls = AtomicInteger()
                val transport = stack(server, authOver { TEST_TOKEN.also { calls.incrementAndGet() } })

                repeat(RUN) { done ->
                    val before = calls.get()
                    val failure = failureFrom { retrying(transport) }

                    assertEquals(PayabliErrorType.TOKEN_PROVIDER_FAILED, failure.type)
                    // The first call mints the token and asks again after the 401; later calls hold it.
                    assertEquals("provider calls on call ${done + 1}", if (done == 0) 2 else 1, calls.get() - before)
                    assertEquals("one request per call", done + 1, server.recorded.size)
                }
            }
        }

    @Test
    fun `a provider whose every new token is refused is asked twice, then the session asks no more`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "")
                val calls = AtomicInteger()
                val transport = stack(server, authOver { "token-${calls.incrementAndGet()}" })

                repeat(RUN) { done ->
                    val failure = failureFrom { retrying(transport) }

                    assertEquals(PayabliErrorType.TOKEN_EXPIRED, failure.type)
                    // A refreshed token refused in turn ends the session, so later calls reach nothing.
                    assertEquals("provider calls after call ${done + 1}", 2, calls.get())
                    assertEquals("requests after call ${done + 1}", 2, server.recorded.size)
                }
            }
        }

    // ---- adversarial ------------------------------------------------------------------------------

    /**
     * End to end: a caller supplying its own bearer does not get it honoured.
     *
     * It does **not** prove the merge removes the caller's header instead of shadowing it. Sabotaging the
     * removal leaves this green, because `setRequestProperty` replaces case-insensitively and the
     * decoration's value is merged last, so the wire looks identical either way. The removal is pinned where
     * it is observable, on the map:
     * `PayabliRequestDecorationTest.a differently-cased caller header is removed, not shadowed`.
     *
     * What this one catches is a bearer that is never applied.
     */
    @Test
    fun `a caller-supplied bearer is not what reaches the wire`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondWith(OK, "")
                val auth = testAuth()

                PayabliService
                    .create(
                        server.baseUrl,
                        auth,
                        Dispatchers.IO,
                        DefaultSdkLogger(LogCategory.NETWORK, sink),
                        client = ClientFacts.NONE,
                    ).execute(
                        PayabliRequest(
                            HttpMethod.GET,
                            "/api/ping",
                            // Lower-cased: the merge is case-insensitive, and a same-cased key would not
                            // exercise that.
                            headers = mapOf("authorization" to "Bearer attacker-supplied"),
                        ),
                    )

                assertEquals("Bearer $TEST_TOKEN", server.onlyRequest.header(AUTHORIZATION))
                assertFalse(
                    "the caller's value must not survive anywhere in the request",
                    server.onlyRequest.headers.values
                        .flatten()
                        .any { it.contains("attacker-supplied") },
                )
            }
        }

    /**
     * The subject is de-duplication, so all five callers must hold the stale token before any of them is
     * answered. A barrier after the bearer decoration forces that.
     *
     * Two ways this test has been wrong. First it inferred which requests were retries from their position,
     * which five concurrent callers do not promise, and it failed on CI while passing locally. Fixing that by
     * asserting only order-independent facts then made it pass with no concurrency at all: one caller could
     * refresh and the other four sail through on the new token, still one provider call. The count of
     * stale-token attempts is the assertion that distinguishes the two, and it was the one missing.
     */
    @Test
    fun `five callers holding the stale token share a single refresh`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                val callers = 5
                val calls = AtomicInteger()
                val auth = testAuth(tokenProvider = { REFRESHED.also { calls.incrementAndGet() } })
                server.respondPerRequest { request ->
                    if (request.header(AUTHORIZATION) == "Bearer $TEST_TOKEN") UNAUTHORIZED to "" else OK to ""
                }

                // Parks after the bearer is stamped, so every caller is holding the stale token at once.
                val arrived = AtomicInteger()
                val allStamped = CompletableDeferred<Unit>()
                val barrier =
                    PayabliRequestDecoration { request ->
                        if (arrived.incrementAndGet() >= callers) allStamped.complete(Unit)
                        if (request.headers[AUTHORIZATION] == "Bearer $TEST_TOKEN") allStamped.await()
                        request
                    }
                val transport =
                    AuthenticatedTransport(
                        base =
                            PayabliService.createWithDecorations(
                                baseUrl = server.baseUrl,
                                decorations = listOf(BearerDecoration(auth), barrier),
                                dispatcher = Dispatchers.IO,
                                logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                            ),
                        auth = auth,
                    )

                val results = List(callers) { async { transport.execute(ping()) } }
                val statuses = completing("five concurrent authenticated calls") { results.map { it.await() } }

                val stale = server.recorded.count { it.header(AUTHORIZATION) == "Bearer $TEST_TOKEN" }
                assertEquals("all five held the stale token before any refresh", callers, stale)
                assertEquals("and they shared one provider call", 1, calls.get())
                assertTrue("every caller recovered", statuses.all { it.statusCode == OK })
            }
        }

    /**
     * A rotation landing between the wrapper reading the token and the chain reading it again.
     *
     * The two reads are separate, so they can disagree. If the wrapper then reports the token it *remembers*
     * as rejected, `invalidateAndRefresh` sees it is not current, takes the already-rotated branch, and hands
     * back the token that was actually just refused, without calling the provider. The replay then repeats a
     * known-bad credential and a recoverable failure is reported terminal.
     *
     * Forced rather than raced: a gate decoration parks the request before the bearer is read, the token is
     * rotated while it is parked, and the server refuses whatever the chain finally stamps.
     */
    @Test
    fun `a rotation between the two reads still refreshes the token that was actually sent`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                val calls = AtomicInteger()
                val minted = listOf("rotated-by-other", "minted-for-us")
                val auth = testAuth(tokenProvider = { minted[calls.getAndIncrement()] })
                // Minted here rather than by the first request: what this case is about happens while that
                // request is parked before the bearer is read, so the token it rotates away from has to
                // already exist.
                auth.accessToken()
                val parked = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()

                // Only `minted-for-us` is accepted, so a replay of anything else is visible as a failure.
                server.respondPerRequest { request ->
                    if (request.header(AUTHORIZATION) == "Bearer minted-for-us") OK to "" else UNAUTHORIZED to ""
                }

                val gate =
                    PayabliRequestDecoration { request ->
                        if (parked.isCompleted) {
                            request
                        } else {
                            parked.complete(Unit)
                            release.await()
                            request
                        }
                    }
                val transport =
                    AuthenticatedTransport(
                        base =
                            PayabliService.createWithDecorations(
                                baseUrl = server.baseUrl,
                                decorations = listOf(gate, BearerDecoration(auth)),
                                dispatcher = Dispatchers.IO,
                                logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                            ),
                        auth = auth,
                    )

                val caller = async { transport.execute(ping()) }
                parked.await()
                // Another caller rotates the token while this request is parked before the bearer is read.
                auth.invalidateAndRefresh(TEST_TOKEN)
                release.complete(Unit)

                val response = completing("the call whose token rotated mid-flight") { caller.await() }

                assertEquals(OK, response.statusCode)
                assertEquals("the provider ran again for the token actually sent", 2, calls.get())
                assertEquals(
                    "the replay carried a freshly minted token, not the one just refused",
                    "Bearer minted-for-us",
                    server.recorded.last().header(AUTHORIZATION),
                )
            }
        }

    @Test
    fun `the decoding overload refreshes and retries too`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                val body = """{"code":"A01","data":{"paymentTransId":"txn-9"}}"""
                server.respondInOrder(UNAUTHORIZED to "", OK to body)
                val auth = testAuth(tokenProvider = { REFRESHED })

                val envelope =
                    completing("the decoded authenticated call") {
                        stack(server, auth).execute(ping(), Payload.serializer())
                    }

                // Would be a decode failure, or a raw 401, if the overload delegated to the base's.
                assertEquals("txn-9", envelope.payload?.paymentTransId)
                assertEquals(2, server.recorded.size)
                assertEquals("Bearer $REFRESHED", server.recorded[1].header(AUTHORIZATION))
            }
        }

    @Test
    fun `a decoded route ending in two 401s reports token expired, not a decode failure`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                // An empty body would not decode, so a mapper running after the decode would report the
                // wrong code and bury the real cause.
                server.respondInOrder(UNAUTHORIZED to "")
                val auth = testAuth(tokenProvider = { REFRESHED })

                val failure = failureFrom { stack(server, auth).execute(ping(), Payload.serializer()) }

                assertEquals(PayabliErrorType.TOKEN_EXPIRED, failure.type)
            }
        }

    /**
     * The interleaving an entry check alone cannot stop.
     *
     * A request that passes the terminal check before anything is finished keeps going. When its own
     * rejection arrives it asks for a refresh, and a refresh that could still take a claim would reach the
     * host's broker once the host is already re-initializing on a second session. `PayabliAuth` refuses the
     * claim, so the broker is never reached.
     */
    @Test
    fun `a request already under way cannot reach the broker after another finishes the auth`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                val calls = AtomicInteger()
                val auth = testAuth(tokenProvider = { "refreshed-${calls.incrementAndGet()}" })
                val subject = stack(server, auth)
                // Settling on a token needs one to be held, and the holder mints rather than being handed
                // one, so the read that a sibling request would have done happens here.
                auth.accessToken()

                // Finish first, exactly as a sibling request would have: the token is unchanged and no
                // refresh is running, so this is the settled case the choke-point acts on.
                assertTrue(
                    auth.finishIfSettledOn(TEST_TOKEN, AuthRecoveryPolicy().exhausted()),
                )
                val callsWhenFinished = calls.get()

                server.respondWith(UNAUTHORIZED, "")
                val failure =
                    runCatching {
                        completing("the request issued against a finished auth") { subject.execute(ping()) }
                    }.exceptionOrNull()

                assertEquals(PayabliErrorType.TOKEN_EXPIRED, (failure as PayabliException).type)
                assertEquals(
                    "a finished auth must not call the host's broker again",
                    callsWhenFinished,
                    calls.get(),
                )
            }
        }

    /**
     * A rejection that arrives after somebody else replaced the token.
     *
     * A second rejection normally means the credential is finished. That conclusion is only sound about the
     * token this attempt actually sent: if another caller replaced it while the reply was in flight, the
     * rejection describes a credential already gone, and acting on it would end a session whose current
     * token works. Ending it is permanent, so a wrong answer here is not recoverable.
     */
    @Test
    fun `a rejection of a token already replaced fails the caller without latching the transport`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                val minted = AtomicInteger()
                val auth = testAuth(tokenProvider = { "rotated-${minted.incrementAndGet()}" })
                val subject = stack(server, auth)

                // Counted here rather than read from the server, which indexes before appending, so the
                // first request would otherwise report zero and the branches would be off by one.
                val attempt = AtomicInteger()
                server.respondPerRequest { recorded ->
                    when (attempt.incrementAndGet()) {
                        1 -> UNAUTHORIZED to ""
                        // The replay. Rotate the holder before answering, so by the time this rejection is
                        // read the token it carried is no longer the one the holder would send.
                        2 -> {
                            val inFlight = recorded.header(AUTHORIZATION).orEmpty().removePrefix("Bearer ")
                            runBlocking { auth.invalidateAndRefresh(inFlight) }
                            UNAUTHORIZED to ""
                        }
                        else -> OK to ""
                    }
                }

                val failure =
                    runCatching {
                        completing("the request whose token was replaced under it") { subject.execute(ping()) }
                    }.exceptionOrNull()

                // The caller fails, because its own request did not succeed.
                assertEquals(PayabliErrorType.TOKEN_EXPIRED, (failure as PayabliException).type)

                // The transport does not, because the token it holds now was never refused. Without the
                // staleness check this second request throws from the latch instead of reaching the server.
                assertEquals(
                    OK,
                    completing("a later request on a transport that was not finished") {
                        subject.execute(ping())
                    }.statusCode,
                )
            }
        }

    @Test
    fun `the retry re-sends the body unchanged`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "", OK to "")
                val auth = testAuth(tokenProvider = { REFRESHED })
                val payload = """{"amount":"1.00"}"""

                completing("the authenticated POST") {
                    stack(server, auth).execute(
                        PayabliRequest(
                            HttpMethod.POST,
                            "/api/pay",
                            body = payload.toByteArray(Charsets.UTF_8),
                        ),
                    )
                }

                assertEquals(2, server.recorded.size)
                assertEquals("the first attempt sent the body", payload, server.recorded[0].body)
                assertEquals("the retry sent the same body", payload, server.recorded[1].body)
            }
        }

    /** A send answered 401 ran nothing, so a refresh that fails after it leaves the payment unsent. */
    @Test
    fun `a 401 lowers the send mark, so a failed refresh after it leaves it down`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "")
                val auth = testAuth(tokenProvider = { throw IOException("no token") })
                val mark = PayabliSendMark()

                runCatching { withContext(mark) { stack(server, auth).execute(ping()) } }

                assertEquals(1, server.recorded.size)
                assertFalse(mark.mayHaveLeft)
            }
        }

    /** The replay is a send of its own, so it raises the mark again at its hand-off. */
    @Test
    fun `a replay after a 401 raises the send mark again`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "", OK to "{}")
                val mark = PayabliSendMark()

                withContext(mark) { stack(server, testAuth(tokenProvider = { "a-fresh-token" })).execute(ping()) }

                assertEquals(2, server.recorded.size)
                assertTrue(mark.mayHaveLeft)
            }
        }

    /** A replay refused with a second 401 ran nothing either, so the mark the replay raised comes down again. */
    @Test
    fun `a replay refused with a second 401 lowers the send mark again`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "", UNAUTHORIZED to "")
                val mark = PayabliSendMark()

                runCatching {
                    withContext(mark) { stack(server, testAuth(tokenProvider = { "a-fresh-token" })).execute(ping()) }
                }

                assertEquals(2, server.recorded.size)
                assertFalse(mark.mayHaveLeft)
            }
        }

    /** A 401 on a route that pins its credential is returned unrecovered, and it ran nothing. */
    @Test
    fun `a 401 on a pinned route lowers the send mark`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "")
                val mark = PayabliSendMark()

                withContext(mark) { stack(server, testAuth()).execute(pinnedRequest(HttpMethod.POST)) }

                assertFalse(mark.mayHaveLeft)
            }
        }

    /** A 401 a route reads as refusing its caller is returned unrecovered, and it ran nothing. */
    @Test
    fun `a 401 refusing the caller lowers the send mark`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "")
                val mark = PayabliSendMark()

                withContext(mark) {
                    stack(server, testAuth()).execute(callerRefusalRequest(isCallerRefusal = { true }))
                }

                assertFalse(mark.mayHaveLeft)
            }
        }

    @Test
    fun `a 401 carrying a D code is sent once and refreshes nothing`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to DECLINED_BODY, OK to "{}")
                val refreshes = AtomicInteger()
                val auth = authWithCountingRefresh(refreshes)
                val request =
                    callerRefusalRequest(
                        HttpMethod.POST,
                        isCallerRefusal = PaymentAnswerCode.Companion::isPayerRefusalAnswered401,
                    )

                val answer = stack(server, auth).execute(request)

                assertEquals(DECLINED_BODY, answer.bodyAsText())
                assertEquals("no replay", 1, server.recorded.size)
                assertEquals("no refresh", 0, refreshes.get())
                assertNull("the session is untouched", auth.terminalFailure)
            }
        }

    /** A 401 the route reads as an open outcome was written after the service acted, so it may have taken effect. */
    @Test
    fun `a 401 the route reads as an open outcome keeps the send mark and is not recovered`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to OPEN_BODY)
                val refreshes = AtomicInteger()
                val auth = authWithCountingRefresh(refreshes)
                val mark = PayabliSendMark()

                val answer = withContext(mark) { stack(server, auth).execute(openOutcomeRequest()) }

                assertEquals(UNAUTHORIZED, answer.statusCode)
                assertEquals(OPEN_BODY, answer.bodyAsText())
                assertTrue("the send may have taken effect", mark.mayHaveLeft)
                assertEquals("no replay", 1, server.recorded.size)
                assertEquals("no refresh", 0, refreshes.get())
                assertNull("the session is untouched", auth.terminalFailure)
            }
        }

    /** The same answer on the replay keeps the mark the replay raised, and ends nothing. */
    @Test
    fun `an open outcome on the replay keeps the send mark and leaves the session running`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "", UNAUTHORIZED to OPEN_BODY)
                val refreshes = AtomicInteger()
                val auth = authWithCountingRefresh(refreshes)
                val mark = PayabliSendMark()

                val answer = withContext(mark) { stack(server, auth).execute(openOutcomeRequest()) }

                assertEquals(OPEN_BODY, answer.bodyAsText())
                assertTrue("the replay may have taken effect", mark.mayHaveLeft)
                assertEquals("one replay", 2, server.recorded.size)
                assertEquals("the first 401 alone was refreshed", 1, refreshes.get())
                assertNull("the session is untouched", auth.terminalFailure)
            }
        }

    /** The declaration reads each answer: a 401 it does not name is the credential's, and recovers. */
    @Test
    fun `a 401 the open-outcome declaration does not name still recovers`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "", OK to "{}")
                val refreshes = AtomicInteger()

                val answer = stack(server, authWithCountingRefresh(refreshes)).execute(openOutcomeRequest())

                assertEquals(OK, answer.statusCode)
                assertEquals(1, refreshes.get())
            }
        }

    /** Only a 401 is refused before the service acts; a widened rejection keeps the mark the send raised. */
    @Test
    fun `a widened rejection keeps the send mark`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(WIDENED to "")
                val auth = testAuth(tokenProvider = { throw IOException("no token") })
                val mark = PayabliSendMark()

                runCatching { withContext(mark) { stack(server, auth, recovery = widenedTo419()).execute(ping()) } }

                assertTrue(mark.mayHaveLeft)
            }
        }

    /** A request the provider makes through the SDK is not the payment's send, so it raises no mark for it. */
    @Test
    fun `a request the token provider makes leaves the payment's send mark down`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(OK to "{}")
                val other = stack(server, testAuth())
                val provider =
                    PayabliTokenProvider {
                        other.execute(ping())
                        throw IOException("no token")
                    }
                val auth =
                    PayabliAuth(
                        PayabliConfig("entry", PayabliEnvironment.SANDBOX, tokenProvider = provider),
                        RecordingSdkLogger(),
                    )
                val mark = PayabliSendMark()

                val failure = failureFrom { withContext(mark) { stack(server, auth).execute(ping()) } }

                assertEquals(PayabliErrorType.TOKEN_PROVIDER_FAILED, failure.type)
                assertEquals("only the provider's own request reached the server", 1, server.recorded.size)
                assertFalse("the provider's request raised the payment's mark", mark.mayHaveLeft)
            }
        }

    @Test
    fun `a failing provider is not retried and does not leak its own message`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "")
                val sentinel = "SENTINEL-PROVIDER-DETAIL"
                val auth = testAuth(tokenProvider = { throw IOException(sentinel) })

                val failure = failureFrom { stack(server, auth).execute(ping()) }

                assertEquals(PayabliErrorType.TOKEN_PROVIDER_FAILED, failure.type)
                assertEquals("the refresh failed, so no second attempt", 1, server.recorded.size)
                assertFalse(
                    "the provider's own message must not reach the caller",
                    (failure.message ?: "").contains(sentinel),
                )
            }
        }

    @Test
    fun `a non-401 failure is returned untouched and triggers no refresh`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                val calls = AtomicInteger()
                server.respondInOrder(500 to "boom")
                val auth = testAuth(tokenProvider = { REFRESHED.also { calls.incrementAndGet() } })

                val response = completing("the authenticated call") { stack(server, auth).execute(ping()) }

                assertEquals(500, response.statusCode)
                assertEquals("only a 401 means the credential was refused", 0, calls.get())
                assertEquals(1, server.recorded.size)
            }
        }

    @Test
    fun `a provider that issues its own request through the SDK does not deadlock`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                // The bearer decoration reads the token per request, so a provider that reaches the
                // transport re-enters the holder while its own refresh is in flight.
                server.respondInOrder(UNAUTHORIZED to "", OK to "", OK to "")
                lateinit var transport: PayabliTransport
                var nested: Int? = null
                val auth =
                    testAuth(
                        tokenProvider = {
                            nested = transport.execute(ping()).statusCode
                            REFRESHED
                        },
                    )
                transport = stack(server, auth)

                val response = completing("a refresh whose provider calls back in") { transport.execute(ping()) }

                assertEquals(OK, response.statusCode)
                assertNotNull("the nested request should have completed", nested)
            }
        }

    /**
     * The two retry layers must not compound. `RetryPolicy` excludes `TOKEN_EXPIRED` from
     * `RETRYABLE_CODES`, deferring it to "a different mechanism", so a terminal 401 escaping this class
     * stops at `Retry` instead of being replayed three more times.
     *
     * On a real dispatcher because the socket work is real: `runTest`'s virtual clock advances the moment
     * the scheduler runs dry, so a bound taken against it would elapse while the call is still outstanding.
     * Not because of any deadline inside `Retry`, which has none per attempt.
     */
    @Test
    fun `a terminal 401 stops at the retry layer instead of being replayed`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "")
                val auth = testAuth(tokenProvider = { REFRESHED })
                val transport = stack(server, auth)

                val failure =
                    failureFrom {
                        withContext(Dispatchers.IO) {
                            Retry.run(
                                policy =
                                    RetryPolicy(
                                        maxAttempts = 3,
                                        baseDelayMillis = 0,
                                        maxJitterMillis = 0,
                                        jitter = RetryPolicy.Jitter.None,
                                    ),
                                logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                            ) { transport.execute(ping()) }
                        }
                    }

                assertEquals(PayabliErrorType.TOKEN_EXPIRED, failure.type)
                // Two: the original and the one retry after refresh. Retry contributed none of its three.
                assertEquals("the retry layer must not replay a terminal 401", 2, server.recorded.size)
            }
        }

    /**
     * The policy is a seam only if the mechanism actually asks it. A policy that reports no rejection must
     * make a 401 pass straight through untouched: no refresh, no replay, no failure.
     *
     * This is the test that fails if `AuthenticatedTransport` goes back to testing `statusCode == 401`
     * itself, which is the difference between a seam and decoration that resembles one.
     */
    @Test
    fun `the mechanism obeys the policy rather than re-deriving the status`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "body")
                val calls = AtomicInteger()
                val auth = testAuth(tokenProvider = { REFRESHED.also { calls.incrementAndGet() } })
                val neverRecovers =
                    object : AuthRecoveryPolicy() {
                        override fun isCredentialRejection(response: PayabliResponse): Boolean = false
                    }
                val transport =
                    AuthenticatedTransport(
                        base =
                            PayabliService.create(
                                client = ClientFacts.NONE,
                                baseUrl = server.baseUrl,
                                auth = auth,
                                dispatcher = Dispatchers.IO,
                                logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                            ),
                        auth = auth,
                        recovery = neverRecovers,
                    )

                val response = completing("the unrecovered call") { transport.execute(ping()) }

                assertEquals("the 401 is passed through, not raised", UNAUTHORIZED, response.statusCode)
                assertEquals("no refresh, because the policy saw no rejection", 0, calls.get())
                assertEquals("no replay either", 1, server.recorded.size)
            }
        }

    @Test
    fun `no token reaches the log, before or after a refresh`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "", OK to "")
                val auth = testAuth(tokenProvider = { REFRESHED })

                completing("the authenticated call") { stack(server, auth).execute(ping()) }

                val logged = sink.records.joinToString("\n") { it.message }
                assertFalse("the initial token was logged", logged.contains(TEST_TOKEN))
                assertFalse("the refreshed token was logged", logged.contains(REFRESHED))
            }
        }

    /**
     * A refresh slower than one call's whole-call budget still runs exactly once.
     *
     * The budget belongs to the transport and bounds one exchange, so the refresh between the two calls is
     * not inside it and cannot be cut short. Were the budget instead wrapped around the whole operation, the
     * refresh would be cancelled and each further attempt would call the provider again with the token that
     * was already rejected.
     *
     * Millisecond scale on a real dispatcher: the provider blocks a thread, so nothing here runs in virtual
     * time and these numbers keep the test under a second. Only the ordering matters, the call budget below
     * the provider's own duration and the provider deadline well above it, so the shipped values do not
     * appear here.
     */
    @Test
    fun `a refresh slower than one call budget runs once and still recovers`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                val calls = AtomicInteger()
                val auth =
                    PayabliAuth(
                        PayabliConfig(
                            entryPoint = "entry",
                            environment = PayabliEnvironment.SANDBOX,
                            tokenProvider = {
                                Thread.sleep(600)
                                REFRESHED.also { calls.incrementAndGet() }
                            },
                        ),
                        DefaultSdkLogger(LogCategory.AUTH, sink),
                        providerTimeoutMillis = 5_000,
                    )
                server.respondPerRequest { request ->
                    if (request.header(AUTHORIZATION) == "Bearer $TEST_TOKEN") UNAUTHORIZED to "" else OK to ""
                }

                val outcome =
                    runCatching {
                        withContext(Dispatchers.IO) {
                            Retry.run(
                                policy = RetryPolicy(maxAttempts = 3, baseDelayMillis = 0, maxJitterMillis = 0),
                                logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                            ) { stack(server, auth, callTimeout = 300.milliseconds).execute(ping()) }
                        }
                    }

                // Asserted before the outcome so a budget that does reach the refresh is reported as the
                // repeated provider call it is, rather than as whatever the exhausted retry threw.
                assertEquals("the provider ran more than once", 1, calls.get())
                assertEquals(OK, outcome.getOrThrow().statusCode)
            }
        }

    // ---- what a widened policy may and may not replay --------------------------------------------
    //
    // The policy is `open` and the factory accepts a replacement, so widening is supported. Replaying is
    // not the policy's call: RFC 9110 Section 9.2.2 makes PUT, DELETE and the safe methods idempotent, and
    // only a 401 carries the separate argument that the request was refused before processing. A POST or
    // PATCH on any other status has neither, so replaying one could charge twice.
    //
    // A 401 on a POST still replaying is `the retry re-sends the body unchanged` above.

    /** Asserts one method's replay outcome under a policy widened to [WIDENED]. */
    @Test
    fun `a declined replay says why, without the token, the body or the resolved path`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(WIDENED to "", OK to "")
                val auth = testAuth(tokenProvider = { REFRESHED })

                completing("the declined replay") {
                    stack(server, auth, recovery = widenedTo419()).execute(
                        PayabliRequest(
                            HttpMethod.POST,
                            "/api/pay/$ID_SENTINEL",
                            route = ROUTE,
                            body = BODY_SENTINEL.toByteArray(Charsets.UTF_8),
                        ),
                    )
                }

                val logged = sink.records.joinToString("\n") { it.message }
                // Presence first: a gutted log would satisfy every absence assertion below on its own.
                assertTrue("no record explains the declined replay", logged.contains("replay declined"))
                assertTrue("the method is what makes it explicable", logged.contains("method=POST"))
                assertTrue("so is the status", logged.contains("statusCode=$WIDENED"))
                assertTrue("the route template is loggable", logged.contains("route=$ROUTE"))

                assertFalse("the resolved path was logged", logged.contains(ID_SENTINEL))
                assertFalse("the body was logged", logged.contains("SENTINEL-NEVER-LOG"))
                assertFalse("the initial token was logged", logged.contains(TEST_TOKEN))
                assertFalse("the refreshed token was logged", logged.contains(REFRESHED))
            }
        }

    @Test
    fun `a 401 on POST still refreshes and replays`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = CountingBase(firstStatus = UNAUTHORIZED)
            val calls = AtomicInteger()
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = authWithCountingRefresh(calls),
                    recovery = AuthRecoveryPolicy(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val response = subject.execute(guardedReplayRequest(HttpMethod.POST))

            assertEquals(OK, response.statusCode)
            assertEquals("one refresh", 1, calls.get())
            assertEquals("401 is replayable even for POST", 2, base.sends)
        }

    @Test
    fun `a widened rejection on GET refreshes and replays`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = CountingBase()
            val calls = AtomicInteger()
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = authWithCountingRefresh(calls),
                    recovery = widenedTo419(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val response = subject.execute(guardedReplayRequest(HttpMethod.GET))

            assertEquals(OK, response.statusCode)
            assertEquals("one refresh", 1, calls.get())
            assertEquals("GET is safe and therefore replayable", 2, base.sends)
        }

    @Test
    fun `a widened rejection on PUT refreshes and replays`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = CountingBase()
            val calls = AtomicInteger()
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = authWithCountingRefresh(calls),
                    recovery = widenedTo419(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val response = subject.execute(guardedReplayRequest(HttpMethod.PUT))

            assertEquals(OK, response.statusCode)
            assertEquals("one refresh", 1, calls.get())
            assertEquals("PUT is idempotent and therefore replayable", 2, base.sends)
        }

    @Test
    fun `a widened rejection on DELETE refreshes and replays`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = CountingBase()
            val calls = AtomicInteger()
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = authWithCountingRefresh(calls),
                    recovery = widenedTo419(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val response = subject.execute(guardedReplayRequest(HttpMethod.DELETE))

            assertEquals(OK, response.statusCode)
            assertEquals("one refresh", 1, calls.get())
            assertEquals("DELETE is idempotent and therefore replayable", 2, base.sends)
        }

    @Test
    fun `a widened rejection on POST refreshes but returns the original response without replay`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = CountingBase()
            val calls = AtomicInteger()
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = authWithCountingRefresh(calls),
                    recovery = widenedTo419(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val response = subject.execute(guardedReplayRequest(HttpMethod.POST))

            assertEquals(WIDENED, response.statusCode)
            assertEquals("the token was still refreshed for the next request", 1, calls.get())
            assertEquals("POST is not replayable for widened non-401 statuses", 1, base.sends)
        }

    @Test
    fun `a widened rejection on PATCH refreshes but returns the original response without replay`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = CountingBase()
            val calls = AtomicInteger()
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = authWithCountingRefresh(calls),
                    recovery = widenedTo419(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val response = subject.execute(guardedReplayRequest(HttpMethod.PATCH))

            assertEquals(WIDENED, response.statusCode)
            assertEquals("the token was still refreshed for the next request", 1, calls.get())
            assertEquals("PATCH is not replayable for widened non-401 statuses", 1, base.sends)
        }

    // ---- a route that pins the credential it was sent ------------------------------------------------
    //
    // The card-present device routes are the case: an attestation is valid only for the credential that
    // obtained it, so a refresh between two calls breaks the device until it re-attests. The refusal rides
    // on the request rather than on the policy, which is what makes it survive a widened policy and a
    // method that would otherwise be replayable.

    @Test
    fun `a 401 on a pinned route neither refreshes nor replays`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = CountingBase(firstStatus = UNAUTHORIZED)
            val calls = AtomicInteger()
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = authWithCountingRefresh(calls),
                    recovery = AuthRecoveryPolicy(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val response = subject.execute(pinnedRequest(HttpMethod.POST))

            assertEquals("the rejection reaches the caller as it arrived", UNAUTHORIZED, response.statusCode)
            assertEquals("the token provider was never invoked", 0, calls.get())
            assertEquals("nothing was sent twice", 1, base.sends)
        }

    @Test
    fun `a pinned route refuses recovery on a method that would otherwise be replayed`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = CountingBase()
            val calls = AtomicInteger()
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = authWithCountingRefresh(calls),
                    recovery = widenedTo419(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            // The same widened status on the same method refreshes and replays without the pin, which is
            // `a widened rejection on GET refreshes and replays` above.
            val response = subject.execute(pinnedRequest(HttpMethod.GET))

            assertEquals(WIDENED, response.statusCode)
            assertEquals("a widened policy cannot widen past the pin", 0, calls.get())
            assertEquals("nothing was sent twice", 1, base.sends)
        }

    @Test
    fun `pinning one request leaves the next one recovering normally`() =
        runTest(timeout = TEST_TIMEOUT) {
            // One transport serves every capability, so the refusal has to be the request's property and not
            // the transport's. Both requests go through this one instance.
            val base = UnauthorizedUntilReplayed()
            val calls = AtomicInteger()
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = authWithCountingRefresh(calls),
                    recovery = AuthRecoveryPolicy(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val pinned = subject.execute(pinnedRequest(HttpMethod.POST))
            val ordinary = subject.execute(guardedReplayRequest(HttpMethod.POST))

            assertEquals("the pinned route keeps its rejection", UNAUTHORIZED, pinned.statusCode)
            assertEquals("the ordinary route recovers", OK, ordinary.statusCode)
            assertEquals("only the ordinary route refreshed", 1, calls.get())
            assertEquals("the pinned send, the ordinary send, and its replay", 3, base.sends.size)
        }

    @Test
    fun `renewing a pinned refusal keeps a token another request has already rotated`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondPerRequest { recorded ->
                    if (recorded.header(AUTHORIZATION) == "Bearer $TEST_TOKEN") UNAUTHORIZED to "" else OK to ""
                }
                val calls = AtomicInteger()
                val auth = testAuth(tokenProvider = { REFRESHED.also { calls.incrementAndGet() } })
                val subject = stack(server, auth)

                completing("the pinned request") { subject.execute(pinnedRequest(HttpMethod.GET)) }
                completing("an ordinary request that refreshes") { subject.execute(ping()) }
                assertEquals("the ordinary request rotated the token", 1, calls.get())

                subject.renewRefusedToken()

                assertEquals("the rotated token is kept, not replaced again", 1, calls.get())
                assertEquals(REFRESHED, auth.accessToken())
            }
        }

    @Test
    fun `renewing on a finished auth reports the finish and asks the provider for nothing`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                val calls = AtomicInteger()
                val auth = testAuth(tokenProvider = { REFRESHED.also { calls.incrementAndGet() } })
                val subject = stack(server, auth)
                auth.accessToken()
                assertTrue(auth.finishIfSettledOn(TEST_TOKEN, AuthRecoveryPolicy().exhausted()))
                val callsWhenFinished = calls.get()

                val failure = runCatching { subject.renewRefusedToken() }.exceptionOrNull()

                assertEquals(PayabliErrorType.TOKEN_EXPIRED, (failure as? PayabliException)?.type)
                assertEquals("a finished auth must not call the provider", callsWhenFinished, calls.get())
            }
        }

    @Test
    fun `a rejection the request calls a refusal of its caller is neither refreshed nor replayed`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = UnauthorizedUntilReplayed()
            val calls = AtomicInteger()
            val auth = authWithCountingRefresh(calls)
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = auth,
                    recovery = AuthRecoveryPolicy(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val response = subject.execute(callerRefusalRequest { it.statusCode == UNAUTHORIZED })

            assertEquals("the rejection arrives as it came", UNAUTHORIZED, response.statusCode)
            assertEquals("no refresh", 0, calls.get())
            assertEquals("no replay", 1, base.sends.size)
            assertNull("the session is not finished", auth.terminalFailure)
        }

    /** An expired credential is refreshed first, and the refusal only arrives on the replay. */
    @Test
    fun `a refusal of the caller on the replay is returned without ending the session`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = UnauthorizedTwice()
            val calls = AtomicInteger()
            val auth = authWithCountingRefresh(calls)
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = auth,
                    recovery = AuthRecoveryPolicy(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val response = subject.execute(callerRefusalRequest { it.bodyAsText() == REFUSED_BODY })

            assertEquals("the replay's refusal arrives as it came", REFUSED_BODY, response.bodyAsText())
            assertEquals("the expired credential was refreshed once", 1, calls.get())
            assertEquals("the send and its replay", 2, base.sends)
            assertNull("the session was ended over one refusal", auth.terminalFailure)
        }

    @Test
    fun `a rejection the request does not call a refusal of its caller still recovers`() =
        runTest(timeout = TEST_TIMEOUT) {
            val base = UnauthorizedUntilReplayed()
            val calls = AtomicInteger()
            val subject =
                AuthenticatedTransport(
                    base = base,
                    auth = authWithCountingRefresh(calls),
                    recovery = AuthRecoveryPolicy(),
                    logger = DefaultSdkLogger(LogCategory.NETWORK, sink),
                )

            val response = subject.execute(callerRefusalRequest { false })

            assertEquals("the replay answered", OK, response.statusCode)
            assertEquals("one refresh", 1, calls.get())
            assertEquals("the send and its replay", 2, base.sends.size)
        }

    // ---- what each refusal leaves for the setup to renew -------------------------------------------
    //
    // A refusal the request calls its caller's records nothing; a pinned route's refusal is recorded
    // for the device setup to renew.

    @Test
    fun `a refusal of the caller leaves nothing for the setup to renew`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondWith(UNAUTHORIZED, "")
                val calls = AtomicInteger()
                val auth = testAuth(tokenProvider = { REFRESHED.also { calls.incrementAndGet() } })
                val subject = stack(server, auth)

                val refused =
                    completing("the refused batch") {
                        subject.execute(callerRefusalRequest(HttpMethod.POST) { it.statusCode == UNAUTHORIZED })
                    }

                assertEquals("the refusal arrives as it came", UNAUTHORIZED, refused.statusCode)
                assertEquals("no refresh inside the refusal", 0, calls.get())

                subject.renewRefusedToken()

                assertEquals("nothing was recorded for a renewal to spend", 0, calls.get())
            }
        }

    @Test
    fun `a pinned route's refusal is recorded and renewed`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondWith(UNAUTHORIZED, "")
                val calls = AtomicInteger()
                val auth = testAuth(tokenProvider = { REFRESHED.also { calls.incrementAndGet() } })
                val subject = stack(server, auth)

                val refused = completing("the pinned request") { subject.execute(pinnedRequest(HttpMethod.POST)) }

                assertEquals("the refusal arrives as it came", UNAUTHORIZED, refused.statusCode)
                assertEquals("nothing is refreshed inside the pinned request", 0, calls.get())

                subject.renewRefusedToken()

                assertEquals("the renewal spent one provider call", 1, calls.get())
                assertEquals(REFRESHED, auth.accessToken())
            }
        }

    @Test
    fun `a refused recovery says why, without the token, the body or the resolved path`() =
        runTest(timeout = TEST_TIMEOUT) {
            LoopbackServer().use { server ->
                server.respondInOrder(UNAUTHORIZED to "")
                val auth = testAuth(tokenProvider = { REFRESHED })

                completing("the refused recovery") {
                    stack(server, auth).execute(
                        PayabliRequest(
                            HttpMethod.POST,
                            "/api/pay/$ID_SENTINEL",
                            route = ROUTE,
                            body = BODY_SENTINEL.toByteArray(Charsets.UTF_8),
                            isCredentialPinned = true,
                        ),
                    )
                }

                val logged = sink.records.joinToString("\n") { it.message }
                assertTrue("no record explains the refused recovery", logged.contains("recovery declined"))
                assertTrue("the method is what makes it explicable", logged.contains("method=POST"))
                assertTrue("so is the status", logged.contains("statusCode=$UNAUTHORIZED"))
                assertTrue("the route template is loggable", logged.contains("route=$ROUTE"))

                assertFalse("the resolved path was logged", logged.contains(ID_SENTINEL))
                assertFalse("the body was logged", logged.contains("SENTINEL-NEVER-LOG"))
                assertFalse("the token was logged", logged.contains(TEST_TOKEN))
            }
        }
}
