package com.payabli.sdk.payin.payment

import com.payabli.sdk.core.config.PayabliEnvironment
import com.payabli.sdk.core.model.PayabliAttempt
import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.core.model.PayabliGenericException
import com.payabli.sdk.core.network.IDEMPOTENCY_KEY_MAX_AGE
import com.payabli.sdk.core.network.PayabliRequest
import com.payabli.sdk.core.network.PayabliResponse
import com.payabli.sdk.core.network.PayabliTransport
import com.payabli.sdk.core.network.PayabliV2Envelope
import com.payabli.sdk.core.telemetry.SessionScopedRecorder
import com.payabli.sdk.core.telemetry.TelemetryDeviceContext
import com.payabli.sdk.core.telemetry.TelemetryEvents
import com.payabli.sdk.core.telemetry.TelemetryProperties
import com.payabli.sdk.core.telemetry.TelemetryProperty
import com.payabli.sdk.core.telemetry.TelemetryRecorder
import com.payabli.sdk.core.telemetry.TelemetryRecorders
import com.payabli.sdk.core.telemetry.TelemetrySessionContext
import com.payabli.sdk.payin.client.FakePayInTransport
import com.payabli.sdk.payin.client.MoneyInClient
import com.payabli.sdk.payin.client.TokenStorageClient
import com.payabli.sdk.payin.client.testDetails
import com.payabli.sdk.payin.model.PayInAuthorizedRequest
import com.payabli.sdk.payin.model.PayInPaymentDetails
import com.payabli.sdk.payin.model.PayInPaymentMethod
import com.payabli.sdk.payin.model.PayInRequest
import com.payabli.sdk.payin.model.PayInTransactionOptions
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/**
 * Which send of a payment a completion event reports, and the value that groups every send of that payment.
 *
 * Both are read off the held idempotency key, which lives in process state shared by every submission, so
 * several of these tests run the sends of one payment through different submissions.
 */
class PayInSubmissionRetryTelemetryTest {
    private val ticks = AtomicLong(0)

    /** Numbers every key minted in a test, across submissions, so two payments never share one. */
    private val mintedCount = AtomicInteger(0)

    private val minted = mutableListOf<String>()

    private val recorded = mutableListOf<Recorded>()

    @Before
    fun install() {
        PayInKeyStore.forgetHeld()
        TelemetryRecorders.install(
            object : TelemetryRecorder, SessionScopedRecorder {
                override fun record(
                    event: String,
                    properties: Map<String, String>,
                ) {
                    recorded += Recorded(event, properties, null)
                }

                override fun record(
                    event: String,
                    properties: Map<String, String>,
                    session: TelemetrySessionContext,
                ) {
                    recorded += Recorded(event, properties, session)
                }

                override fun recordForPayment(
                    event: String,
                    properties: Map<String, String>,
                    paymentCorrelator: String?,
                ) {
                    recorded += Recorded(event, properties, null, paymentCorrelator)
                }
            },
        )
    }

    @After
    fun clear() {
        TelemetryRecorders.clear()
        PayInKeyStore.forgetHeld()
    }

    @Test
    fun `each resend of a held key counts one more attempt under one correlator`() =
        runTest(timeout = TEST_TIMEOUT) {
            val submission = submissionOver(dropped())

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals(listOf("1", "2", "3"), recorded.map { it.attempt })
            assertEquals(1, minted.size)
            recorded.forEach { assertEquals(paymentCorrelatorOf(minted.single()), it.paymentCorrelator) }
        }

    @Test
    fun `two payments are grouped apart`() =
        runTest(timeout = TEST_TIMEOUT) {
            val submission = submissionOver(dropped())

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-2"))

            assertEquals(listOf("1", "1"), recorded.map { it.attempt })
            assertNotEquals(recorded[0].paymentCorrelator, recorded[1].paymentCorrelator)
            assertEquals(minted.map(::paymentCorrelatorOf), recorded.map { it.paymentCorrelator })
        }

    @Test
    fun `past the held-key capacity every send is a first attempt with its own correlator`() =
        runTest(timeout = TEST_TIMEOUT) {
            val submission = submissionOver(dropped())
            repeat(PayInKeyStore.HELD_KEYS_MAX) { submission.capture(TEST_ENTRY_POINT, cardRequest("held-$it")) }
            recorded.clear()

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-x"))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-x", attempt = PayabliAttempt.Retry))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-x", attempt = PayabliAttempt.Retry))

            assertEquals(listOf("1", "1", "1"), recorded.map { it.attempt })
            assertEquals(3, recorded.mapNotNull { it.paymentCorrelator }.toSet().size)
            assertEquals(minted.takeLast(3).map(::paymentCorrelatorOf), recorded.map { it.paymentCorrelator })
        }

    /** A resend that fails before it leaves the device still took the key, so it counts, as the next one does. */
    @Test
    fun `a resend that never left the device is counted and the next resend follows it`() =
        runTest(timeout = TEST_TIMEOUT) {
            submissionOver(dropped()).capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            submissionOver(neverLeaves())
                .capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))
            submissionOver(dropped()).capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals(listOf("1", "2", "3"), recorded.map { it.attempt })
            assertEquals(1, minted.size)
            recorded.forEach { assertEquals(paymentCorrelatorOf(minted.single()), it.paymentCorrelator) }
        }

    /** A first send that never left is not held, so a retry of it starts again at 1 under a new key. */
    @Test
    fun `a key forgotten after a send that never left starts again at one with a new correlator`() =
        runTest(timeout = TEST_TIMEOUT) {
            submissionOver(neverLeaves()).capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            submissionOver(dropped()).capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals(listOf("1", "1"), recorded.map { it.attempt })
            assertEquals(2, minted.size)
            assertEquals(minted.map(::paymentCorrelatorOf), recorded.map { it.paymentCorrelator })
            assertNotEquals(recorded[0].paymentCorrelator, recorded[1].paymentCorrelator)
        }

    /** A held key that aged out is swept, so a retry after it starts again at 1 under a new key. */
    @Test
    fun `a swept key starts again at one with a new correlator`() =
        runTest(timeout = TEST_TIMEOUT) {
            val submission = submissionOver(dropped())
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            ticks.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds)
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals(listOf("1", "2", "1"), recorded.map { it.attempt })
            assertEquals(2, minted.size)
            assertEquals(
                listOf(minted[0], minted[0], minted[1]).map(::paymentCorrelatorOf),
                recorded.map { it.paymentCorrelator },
            )
        }

    @Test
    fun `an authorization counts its attempts as a capture does`() =
        runTest(timeout = TEST_TIMEOUT) {
            val submission = submissionOver(dropped())

            submission.authorize(TEST_ENTRY_POINT, cardRequest("order-1"))
            submission.authorize(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals(List(2) { TelemetryEvents.PAYIN_AUTHORIZE_COMPLETED }, recorded.map { it.event })
            assertEquals(listOf("1", "2"), recorded.map { it.attempt })
            recorded.forEach { assertEquals(paymentCorrelatorOf(minted.single()), it.paymentCorrelator) }
        }

    @Test
    fun `a form capture counts its attempts as a direct one does`() =
        runTest(timeout = TEST_TIMEOUT) {
            val submission = submissionOver(dropped())

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals(listOf("1", "2"), recorded.map { it.attempt })
            recorded.forEach { assertEquals(paymentCorrelatorOf(minted.single()), it.paymentCorrelator) }
        }

    @Test
    fun `a capture of an authorization and a void each count their attempts`() =
        runTest(timeout = TEST_TIMEOUT) {
            val submission = submissionOver(dropped())

            submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-abc", testDetails()))
            submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-abc", testDetails()))
            submission.void(TEST_ENTRY_POINT, "101-def")
            submission.void(TEST_ENTRY_POINT, "101-def")

            assertEquals(
                listOf(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    TelemetryEvents.PAYIN_VOID_COMPLETED,
                    TelemetryEvents.PAYIN_VOID_COMPLETED,
                ),
                recorded.map { it.event },
            )
            assertEquals(listOf("1", "2", "1", "2"), recorded.map { it.attempt })
            assertEquals(
                listOf(minted[0], minted[0], minted[1], minted[1]).map(::paymentCorrelatorOf),
                recorded.map { it.paymentCorrelator },
            )
        }

    @Test
    fun `a store and a read carry no attempt and no correlator`() =
        runTest(timeout = TEST_TIMEOUT) {
            submissionOver(
                FakePayInTransport.answering(STORED_METHOD),
            ).storeMethod(TEST_ENTRY_POINT, cardStoreRequest())
            submissionOver(FakePayInTransport.answering(STORED_METHOD))
                .submit(TEST_ENTRY_POINT, PayabliPayInOperation.StoreMethod(), cardForm())
            submissionOver(FakePayInTransport.answering(READ_RECORD)).readTransaction(TEST_ENTRY_POINT, "101-abc")
            submissionOver(dropped()).readTransaction(TEST_ENTRY_POINT, "101-abc")

            assertEquals(
                listOf(
                    TelemetryEvents.PAYIN_STORE_METHOD_COMPLETED,
                    TelemetryEvents.PAYIN_STORE_METHOD_COMPLETED,
                    TelemetryEvents.PAYIN_READ_COMPLETED,
                    TelemetryEvents.PAYIN_READ_COMPLETED,
                ),
                recorded.map { it.event },
            )
            assertCarriesNeither(recorded)
        }

    @Test
    fun `a payment refused before a key is reserved carries no attempt and no correlator`() =
        runTest(timeout = TEST_TIMEOUT) {
            val submission = submissionOver(dropped())
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            recorded.clear()

            // A new payment naming a reference whose key is held.
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            // A declared retry describing another payment.
            val otherPayment =
                PayInTransactionOptions(
                    PayInPaymentDetails(BigDecimal("99")),
                    paymentReference = "order-1",
                    attempt = PayabliAttempt.Retry,
                )
            submission.capture(TEST_ENTRY_POINT, PayInRequest(PayInPaymentMethod.Card(testCardData()), otherPayment))
            // A blank reference, and a retry naming none.
            submission.capture(TEST_ENTRY_POINT, cardRequest("   "))
            submission.capture(TEST_ENTRY_POINT, cardRequest(attempt = PayabliAttempt.Retry))

            assertEquals(
                List(4) { TelemetryProperties.Outcome.REFUSED_LOCALLY },
                recorded.map { it.properties[TelemetryProperty.OUTCOME.key] },
            )
            assertEquals(
                listOf(
                    PayabliErrorType.PAYMENT_REFERENCE_OPEN.wireName,
                    PayabliErrorType.RETRY_NOT_SAME_PAYMENT.wireName,
                    PayabliErrorType.VALIDATION_ERROR.wireName,
                    PayabliErrorType.VALIDATION_ERROR.wireName,
                ),
                recorded.map { it.properties[TelemetryProperty.CODE.key] },
            )
            assertCarriesNeither(recorded)
        }

    @Test
    fun `a payment refused while another is in flight carries no attempt and no correlator`() =
        runTest(timeout = TEST_TIMEOUT) {
            val gated = GatedPayInTransport.answering(APPROVED_TRANSACTION)
            val submission = submissionOver(gated)
            val first = launch { submission.capture(TEST_ENTRY_POINT, cardRequest("order-1")) }
            gated.arrived.await()

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-2"))
            val refused = recorded.single()
            gated.release()
            first.join()

            assertEquals(TelemetryProperties.Outcome.REFUSED_LOCALLY, refused.properties[TelemetryProperty.OUTCOME.key])
            assertCarriesNeither(listOf(refused))
            assertEquals("1", recorded.last().attempt)
        }

    @Test
    fun `a form refused with its outcome unacknowledged carries no attempt and no correlator`() =
        runTest(timeout = TEST_TIMEOUT) {
            val submission = submissionOver(FakePayInTransport.answering(APPROVED_TRANSACTION))
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            recorded.clear()

            submission.submit(TEST_ENTRY_POINT, captureOf("order-2"), cardForm())

            assertEquals(
                TelemetryProperties.Outcome.REFUSED_LOCALLY,
                recorded.single().properties[TelemetryProperty.OUTCOME.key],
            )
            assertCarriesNeither(recorded)
        }

    /**
     * The count lives with the held key, not with the submission: a send cancelled mid-flight keeps its key,
     * and a submission built afterwards, as a recreated screen builds one, carries on from it.
     */
    @Test
    fun `a send cancelled mid-flight is counted, and a later submission carries on from it`() =
        runTest(timeout = TEST_TIMEOUT) {
            submissionOver(dropped()).capture(TEST_ENTRY_POINT, cardRequest("order-1"))

            val gated = GatedPayInTransport.answering(APPROVED_TRANSACTION)
            val second = submissionOver(gated)
            val running =
                launch {
                    second.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))
                }
            gated.arrived.await()
            running.cancel()
            running.join()
            assertTrue("the send was not cancelled", running.isCancelled)

            submissionOver(dropped())
                .capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals(listOf("1", "2", "3"), recorded.map { it.attempt })
            assertEquals(
                TelemetryProperties.Outcome.INTERRUPTED,
                recorded[1].properties[TelemetryProperty.OUTCOME.key],
            )
            assertEquals(1, minted.size)
            recorded.forEach { assertEquals(paymentCorrelatorOf(minted.single()), it.paymentCorrelator) }
        }

    /** Two submissions alive at once share one count, and one cannot resend while the other's send is open. */
    @Test
    fun `two submissions alive at once share one count for one payment`() =
        runTest(timeout = TEST_TIMEOUT) {
            val first = submissionOver(dropped())
            val gated = GatedPayInTransport.failingWith(networkDrop())
            val second = submissionOver(gated)

            first.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            val held =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    second.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))
                }
            gated.arrived.await()
            first.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))
            gated.release()
            held.join()
            first.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            // The resend refused while the other was open reserved nothing, so it carries nothing and counts nothing.
            val refused = recorded[1]
            assertEquals(
                PayabliErrorType.PAYMENT_REFERENCE_OPEN.wireName,
                refused.properties[TelemetryProperty.CODE.key],
            )
            assertCarriesNeither(listOf(refused))
            val sent = recorded - refused
            assertEquals(listOf("1", "2", "3"), sent.map { it.attempt })
            sent.forEach { assertEquals(paymentCorrelatorOf(minted.single()), it.paymentCorrelator) }
        }

    /** A submission built with no session reports both, under whichever session the recorder serves. */
    @Test
    fun `a submission with no session still reports the attempt and the correlator`() =
        runTest(timeout = TEST_TIMEOUT) {
            val submission = submissionOver(dropped(), session = null)

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals(listOf("1", "2"), recorded.map { it.attempt })
            recorded.forEach {
                assertNull(it.session)
                assertEquals(paymentCorrelatorOf(minted.single()), it.paymentCorrelator)
            }
        }

    /** A correlator that cannot be computed costs the event its correlator, never the payment its outcome. */
    @Test
    fun `a correlator that fails to compute leaves the outcome published and the flight released`() =
        runTest(timeout = TEST_TIMEOUT) {
            listOf<Throwable>(IllegalStateException("no digest"), NoClassDefFoundError("no digest")).forEach { thrown ->
                recorded.clear()
                val submission =
                    submissionOver(
                        FakePayInTransport.answering(APPROVED_TRANSACTION),
                        correlatorOf = { throw thrown },
                    )

                val outcome = submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())
                val published = submission.state.value
                submission.reset()
                val next = submission.capture(TEST_ENTRY_POINT, cardRequest())

                assertTrue("$thrown", outcome is PayInSubmissionState.Succeeded.Payment)
                assertEquals("$thrown", outcome, published)
                assertTrue("$thrown: the flight was not released", next is PayInSubmissionState.Succeeded.Payment)
                assertFalse("$thrown", submission.isSubmitting.value)
                assertEquals("$thrown", listOf("1", "1"), recorded.map { it.attempt })
                recorded.forEach { assertNull("$thrown", it.paymentCorrelator) }
            }
        }

    /** A recorder that throws on a capture's completion costs the event, never the payment its outcome. */
    @Test
    fun `a recorder that throws on completion leaves the outcome published and the flight released`() =
        runTest(timeout = TEST_TIMEOUT) {
            listOf<Throwable>(IllegalStateException("queue closed"), NoClassDefFoundError("a recorder class"))
                .forEach { thrown ->
                    listOf(SESSION, null).forEach { session ->
                        TelemetryRecorders.install(throwingOnEveryRoute(thrown))
                        val submission =
                            submissionOver(FakePayInTransport.answering(APPROVED_TRANSACTION), session = session)

                        val outcome = submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())
                        val published = submission.state.value
                        submission.reset()
                        val next = submission.capture(TEST_ENTRY_POINT, cardRequest())

                        val case = "$thrown, session=${session != null}"
                        assertTrue(case, outcome is PayInSubmissionState.Succeeded.Payment)
                        assertEquals(case, outcome, published)
                        assertTrue("$case: the flight was not released", next is PayInSubmissionState.Succeeded.Payment)
                        assertFalse(case, submission.isSubmitting.value)
                    }
                }
        }

    private fun throwingOnEveryRoute(thrown: Throwable): TelemetryRecorder =
        object : TelemetryRecorder, SessionScopedRecorder {
            override fun record(
                event: String,
                properties: Map<String, String>,
            ): Unit = throw thrown

            override fun record(
                event: String,
                properties: Map<String, String>,
                session: TelemetrySessionContext,
            ): Unit = throw thrown

            override fun recordForPayment(
                event: String,
                properties: Map<String, String>,
                paymentCorrelator: String?,
            ): Unit = throw thrown
        }

    /** With nothing to record the event, the correlator is never computed. */
    @Test
    fun `with no recorder installed the correlator is never computed`() =
        runTest(timeout = TEST_TIMEOUT) {
            TelemetryRecorders.clear()
            var computed = 0
            val submission = submissionOver(dropped(), correlatorOf = { computed++.toString() })

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            submissionOver(dropped(), session = null, correlatorOf = { computed++.toString() })
                .capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals(1, minted.size)
            assertEquals(0, computed)
        }

    /** 22 base64url characters, never the key, and no run of 13 digits even with separators between them. */
    @Test
    fun `the correlator is 22 base64url characters and never the key`() {
        listOf("a-minted-key", "0123456789012345678901234567890123456789", "ключ", "").forEach { key ->
            val hash = paymentCorrelatorOf(key)

            assertTrue(hash, Regex("^[A-Za-z0-9_-]{22}$").matches(hash))
            assertFalse(hash, hasThirteenDigitRun(hash))
            assertNotEquals(key, hash)
            assertFalse(hash, key.isNotEmpty() && hash.contains(key))
        }
        assertEquals(paymentCorrelatorOf("a-minted-key"), paymentCorrelatorOf("a-minted-key"))
        assertNotEquals(paymentCorrelatorOf("a-minted-key"), paymentCorrelatorOf("a-minted-kez"))
    }

    /** A known vector, so the digest, the bytes kept and the alphabet are each pinned. */
    @Test
    fun `the correlator is the first sixteen bytes of the key's SHA-256`() {
        // SHA-256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
        assertEquals("ungWv48Bz-pBQUDeXa4iIw", paymentCorrelatorOf("abc"))
        assertEquals("sD9wxoBu3KEEGFZArKUC6Q", paymentCorrelatorOf("3f2a1c4e-0b6d-4e8f-9a1b-2c3d4e5f6a7b"))
        // Standard base64 writes this digest `47DEQpj8HBSa+/TImW+5JA==`.
        assertEquals("47DEQpj8HBSa-_TImW-5JA", paymentCorrelatorOf(""))
        // Hashed exactly as sent: an upper-case key gives a different value from its lower-case form.
        assertEquals("EeWU9IGVjBDjAV0L8ER6Ig", paymentCorrelatorOf("00000000-0000-4000-8000-000000000001"))
        assertEquals("vX_skCADic-QnADpau-7VQ", paymentCorrelatorOf("ABCDEFAB-0000-4000-8000-000000000001"))
        assertEquals("JOIrWuJZ5V3sbIoy8lYCQA", paymentCorrelatorOf("abcdefab-0000-4000-8000-000000000001"))
    }

    @Test
    fun `a digit run is found across the separators that join digit groups`() {
        listOf(
            "4111111111111",
            "4111-1111-1111-1",
            "4111 1111 1111 1",
            "4111.1111.1111.1",
            "+4111+1111+11111",
            "ab41111-11111.111cd",
        ).forEach { assertTrue(it, hasThirteenDigitRun(it)) }
        listOf("411111111111", "4111-1111-111_1", "4111a1111b11111", "41111111111_11").forEach {
            assertFalse(it, hasThirteenDigitRun(it))
        }
    }

    /** Whether [value] holds 13 digits in a row once `-`, space, `.` and `+` between digits are removed. */
    private fun hasThirteenDigitRun(value: String): Boolean =
        Regex("[0-9]{13}").containsMatchIn(value.replace(Regex("(?<=[0-9])[-. +]+(?=[0-9])"), ""))

    private fun assertCarriesNeither(events: List<Recorded>) {
        events.forEach {
            assertNull(it.event, it.attempt)
            assertNull(it.event, it.paymentCorrelator)
        }
    }

    /** Fails before the request is handed over, so the send is known not to have left. */
    private fun neverLeaves(): PayabliTransport =
        object : PayabliTransport {
            override suspend fun execute(request: PayabliRequest): PayabliResponse = throw networkDrop()

            override suspend fun <T> execute(
                request: PayabliRequest,
                payloadSerializer: KSerializer<T>,
            ): PayabliV2Envelope<T> = throw networkDrop()
        }

    private fun dropped(): FakePayInTransport = FakePayInTransport.failingWith(networkDrop())

    private fun networkDrop() = PayabliGenericException(PayabliErrorType.NETWORK_ERROR, "dropped")

    private fun TestScope.submissionOver(
        transport: PayabliTransport,
        session: TelemetrySessionContext? = SESSION,
        correlatorOf: (String) -> String = ::paymentCorrelatorOf,
    ): PayInSubmission {
        val logger = RecordingSdkLogger()
        return PayInSubmission(
            moneyIn = MoneyInClient(transport, logger),
            storage = TokenStorageClient(transport, logger),
            dispatcher = StandardTestDispatcher(testScheduler),
            environment = PayabliEnvironment.SANDBOX,
            newIdempotencyKey = { "key-${mintedCount.incrementAndGet()}".also { minted += it } },
            elapsedRealtimeNanos = { ticks.addAndGet(1_000_000) },
            logger = logger,
            session = session,
            correlatorOf = correlatorOf,
        )
    }

    private class Recorded(
        val event: String,
        val properties: Map<String, String>,
        val session: TelemetrySessionContext?,
        private val ownSessionCorrelator: String? = null,
    ) {
        val attempt: String? get() = properties[TelemetryProperty.ATTEMPT.key]
        val paymentCorrelator: String? get() = session?.paymentCorrelator ?: ownSessionCorrelator
    }

    private companion object {
        val TEST_TIMEOUT = 5.seconds

        val SESSION =
            TelemetrySessionContext(
                entryPoint = TEST_ENTRY_POINT,
                environment = PayabliEnvironment.SANDBOX,
                sessionId = "a-session",
                device = TelemetryDeviceContext.NONE,
            )
    }
}
