package com.payabli.sdk.payin.payment

import com.payabli.sdk.core.config.PayabliEnvironment
import com.payabli.sdk.core.logging.LogLevel
import com.payabli.sdk.core.model.PayabliAttempt
import com.payabli.sdk.core.model.PayabliCurrency
import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.core.model.PayabliException
import com.payabli.sdk.core.model.PayabliGenericException
import com.payabli.sdk.core.network.AuthRecoveryPolicy
import com.payabli.sdk.core.network.IDEMPOTENCY_KEY_MAX_AGE
import com.payabli.sdk.core.network.PayabliRequest
import com.payabli.sdk.core.network.PayabliResponse
import com.payabli.sdk.core.network.PayabliSendMark
import com.payabli.sdk.core.network.PayabliTransport
import com.payabli.sdk.core.network.PayabliV2Envelope
import com.payabli.sdk.payin.client.FakePayInTransport
import com.payabli.sdk.payin.client.MoneyInClient
import com.payabli.sdk.payin.client.TEST_ACCOUNT
import com.payabli.sdk.payin.client.TEST_EXPIRY_WIRE
import com.payabli.sdk.payin.client.TEST_PAN
import com.payabli.sdk.payin.client.TEST_SECURITY_CODE
import com.payabli.sdk.payin.client.TokenStorageClient
import com.payabli.sdk.payin.client.testDetails
import com.payabli.sdk.payin.form.PayInField
import com.payabli.sdk.payin.form.PayInFieldError
import com.payabli.sdk.payin.form.PayInFormValues
import com.payabli.sdk.payin.form.PayInMethodType
import com.payabli.sdk.payin.model.PayInAccountHolderType
import com.payabli.sdk.payin.model.PayInAuthorizedRequest
import com.payabli.sdk.payin.model.PayInException
import com.payabli.sdk.payin.model.PayInPaymentDetails
import com.payabli.sdk.payin.model.PayInPaymentMethod
import com.payabli.sdk.payin.model.PayInRequest
import com.payabli.sdk.payin.model.PayInStoreOptions
import com.payabli.sdk.payin.model.PayInStoredMethodType
import com.payabli.sdk.payin.model.PayInTransactionOptions
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

/**
 * The submission holder: what it sends, what it reports, and what it leaves behind.
 *
 * Bounded, so a wedged coroutine fails at the assertion that was waiting.
 */
class PayInSubmissionTest {
    private val timeout = 5.seconds

    @Before
    @After
    fun forgetHeld() = PayInKeyStore.forgetHeld()

    private val approved = APPROVED_TRANSACTION
    private val stored = STORED_METHOD
    private val declined = DECLINED_TRANSACTION

    /** A 400 in the shape a field refusal arrives in, as measured against the platform. */
    private val refusedCardNumber =
        """
        {"title":"Validation failed","errors":{"paymentMethod.cardnumber":["The card number is not valid."]}}
        """.trimIndent()

    // --- what reaches the wire ---

    @Test
    fun `a card capture sends the names the service reads and reports the transaction`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            assertNotNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))

            val body = transport.bodyText()
            assertTrue(body, body.contains(""""method":"card""""))
            assertTrue(body, body.contains(""""cardnumber":"$TEST_PAN""""))
            assertTrue(body, body.contains(""""cardexp":"$TEST_EXPIRY_WIRE""""))
            assertTrue(body, body.contains(""""cardcvv":"$TEST_SECURITY_CODE""""))
            assertTrue(body, body.contains(""""cardHolder":"Integration Test""""))
            assertTrue(body, body.contains(""""cardzip":"22039""""))

            val paid = succeededPayment(submission)
            assertEquals("A0000", paid.result.code)
            assertEquals("101-abc", paid.result.transaction?.paymentTransId)
        }

    @Test
    fun `a bank capture sends the ach names, and the choices the form leaves out take their defaults`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            assertNotNull(submissionOver(transport).submit(TEST_ENTRY_POINT, captureOf(), bankForm()))

            val body = transport.bodyText()
            assertTrue(body, body.contains(""""method":"ach""""))
            assertTrue(body, body.contains(""""achAccount":"$TEST_ACCOUNT""""))
            // Checking, because the service reads this field on every bank request.
            assertTrue(body, body.contains(""""achAccountType":"Checking""""))
            // WEB, which is what the service assumes, sent explicitly.
            assertTrue(body, body.contains(""""achCode":"WEB""""))
            // Absent, so the paypoint decides.
            assertFalse(body, body.contains("achHolderType"))
            assertFalse(body, body.contains(""""device""""))
        }

    @Test
    fun `the casing the form offers a choice in is not the casing the service reads`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            // The two values PayInStrings.choices puts behind those dropdowns. The SEC code is never asked, and a
            // business holder type still sends `WEB`.
            val values = bankForm(accountType = "Savings", holderType = "business")
            assertNotNull(submissionOver(transport).submit(TEST_ENTRY_POINT, captureOf(), values))

            val body = transport.bodyText()
            assertTrue(body, body.contains(""""achAccountType":"Savings""""))
            assertTrue(body, body.contains(""""achHolderType":"business""""))
            assertTrue(body, body.contains(""""achCode":"WEB""""))
        }

    @Test
    fun `the payer's holder type wins over the configured one while the field is shown`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            val values = bankForm(holderType = "personal")
            assertNotNull(
                submissionOver(
                    transport,
                ).submit(TEST_ENTRY_POINT, captureOf(), values, PayInAccountHolderType.Business),
            )

            assertTrue(transport.bodyText(), transport.bodyText().contains(""""achHolderType":"personal""""))
        }

    @Test
    fun `the configured holder type is sent when the form doesn't ask`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(stored)

            val operation = PayabliPayInOperation.StoreMethod()
            assertNotNull(
                submissionOver(
                    transport,
                ).submit(TEST_ENTRY_POINT, operation, bankFormWithoutHolderType(), PayInAccountHolderType.Business),
            )

            assertTrue(transport.bodyText(), transport.bodyText().contains(""""achHolderType":"business""""))
        }

    @Test
    fun `with neither the field nor a configured holder type, none is sent`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            assertNotNull(submissionOver(transport).submit(TEST_ENTRY_POINT, captureOf(), bankFormWithoutHolderType()))

            assertTrue(transport.bodyText(), !transport.bodyText().contains("achHolderType"))
        }

    /** The bank values as a form that doesn't show the holder type hands them over: no key for it at all. */
    private fun bankFormWithoutHolderType(): PayInFormValues =
        PayInFormValues(PayInMethodType.BankAccount, bankForm().values - PayInField.AccountHolderType)

    @Test
    fun `a bank account stored through the form is sent as WEB, whatever its holder type`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(stored)

            val values = bankForm(holderType = "business")
            assertNotNull(
                submissionOver(transport).submit(TEST_ENTRY_POINT, PayabliPayInOperation.StoreMethod(), values),
            )

            val body = transport.bodyText()
            assertTrue(body, body.contains(""""achHolderType":"business""""))
            assertTrue(body, body.contains(""""achCode":"WEB""""))
        }

    @Test
    fun `storing a method reports the identifier a later transaction charges`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.answering(stored))

            assertNotNull(submission.submit(TEST_ENTRY_POINT, PayabliPayInOperation.StoreMethod(), cardForm()))

            val state = submission.state.value
            assertTrue("$state", state is PayInSubmissionState.Succeeded.Method)
            assertEquals("tok-77", (state as PayInSubmissionState.Succeeded.Method).storedMethod.storedMethodId)
        }

    @Test
    fun `an authorization goes to the authorize route`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            assertNotNull(submissionOver(transport).submit(TEST_ENTRY_POINT, authorizeOf(), cardForm()))

            assertEquals("/api/v2/MoneyIn/authorize", transport.request?.path)
        }

    @Test
    fun `capturing an authorization reads no form and answers with the transaction`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val outcome =
                submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-abc", testDetails()))

            assertEquals("/api/v2/MoneyIn/capture/101-abc", transport.request?.path)
            // The return value, not the state: nothing draws this call, so it publishes nowhere.
            assertEquals("A0000", (outcome as PayInSubmissionState.Succeeded.Payment).result.code)
        }

    @Test
    fun `voiding reads no form and answers with the transaction`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val outcome = submission.void(TEST_ENTRY_POINT, "101-abc")

            assertEquals("/api/v2/MoneyIn/void/101-abc", transport.request?.path)
            assertEquals("A0000", (outcome as PayInSubmissionState.Succeeded.Payment).result.code)
        }

    /**
     * The form's state is the form's.
     *
     * A terminal state stands until the form consumes it, and `consume` is not a host's to call, so an
     * outcome published by a call nothing is drawing would strand the state at the first of them.
     */
    @Test
    fun `no headless call publishes anything to the state`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-abc", testDetails()))
            assertEquals(PayInSubmissionState.Idle, submission.state.value)

            submission.void(TEST_ENTRY_POINT, "101-abc")
            assertEquals(PayInSubmissionState.Idle, submission.state.value)
        }

    @Test
    fun `a headless store publishes nothing to the state`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(stored)
            val submission = submissionOver(transport)

            val outcome = submission.storeMethod(TEST_ENTRY_POINT, cardStoreRequest())

            assertEquals("tok-77", (outcome as PayInSubmissionState.Succeeded.Method).storedMethod.storedMethodId)
            assertEquals(PayInSubmissionState.Idle, submission.state.value)
        }

    /** Both go out, which is what publishing nowhere buys: neither is refused by the other's outcome. */
    @Test
    fun `a void after a capture of an authorization both reach the wire`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-abc", testDetails()))
            val second = submission.void(TEST_ENTRY_POINT, "101-abc")

            assertNotNull(second)
            assertEquals(2, transport.count)
        }

    /** Both move money, so neither can reach the service unprotected. */
    @Test
    fun `a headless call mints an idempotency key when the caller set none`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            submission.void(TEST_ENTRY_POINT, "101-abc")
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))

            submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-abc", testDetails()))
            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /**
     * The resend is the same request, so it has to be the same key.
     *
     * A fresh key here is a second capture of the same authorization, which is the defect the held key exists
     * to prevent. Only one key is minted across both calls.
     */
    @Test
    fun `capturing the same authorization again after an unknown outcome sends the same key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            val first = transport.request?.headers?.get("idempotencyKey")
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-1", first)
            assertEquals(first, transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `voiding the same transaction again after an unknown outcome sends the same key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.void(TEST_ENTRY_POINT, "101-abc")
            val first = transport.request?.headers?.get("idempotencyKey")
            submission.void(TEST_ENTRY_POINT, "101-abc")

            assertEquals("$MINTED_KEY-1", first)
            assertEquals(first, transport.request?.headers?.get("idempotencyKey"))
        }

    /** The service answered, so what goes next is a different request and carrying the key would misname it. */
    @Test
    fun `capturing again after the service answered sends a new key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(declined)
            val submission = submissionOver(transport)
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            val first = transport.request?.headers?.get("idempotencyKey")
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-1", first)
            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A held key belongs to one transaction, so it cannot reach another. */
    @Test
    fun `capturing a different authorization sends a key of its own`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-abc", testDetails()))
            val first = transport.request?.headers?.get("idempotencyKey")
            submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("202-def", testDetails()))

            assertEquals("$MINTED_KEY-1", first)
            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /**
     * The held key's age is read where it is sent, not where the call began.
     *
     * A dispatch and whatever the host does with the thread sit between the two, and this clock counts
     * device sleep, so a check taken at the start can be arbitrarily stale by the time the request leaves.
     */
    @Test
    fun `a key that ages out before the request is sent is not the one sent`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            val request = PayInAuthorizedRequest("101-abc", testDetails())
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            // Parked after the call reads the clock and before it chooses a key, which is the gap the
            // age has to be read on the far side of.
            val resending =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    submission.captureAuthorized(TEST_ENTRY_POINT, request)
                }
            clock.addAndGet(TimeUnit.MINUTES.toNanos(10))
            resending.join()

            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A key too old to be recognized is carried out as a new payment, so a resend past the window mints. */
    @Test
    fun `a held key is not sent once it is too old to be recognized`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))

            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A resend that may have reached the service starts its two minutes again, so the window runs from it. */
    @Test
    fun `a resend that ends unknown starts the window again`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            val request = PayInAuthorizedRequest("101-abc", testDetails())
            val half = IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            clock.addAndGet(half)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            clock.addAndGet(half)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))

            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A resend that failed before the hand-off wrote nothing at the service, so its key's clock stands. */
    @Test
    fun `a resend that fails before the hand-off keeps its key's earlier time`() =
        runTest(timeout = timeout) {
            val transport = HandOffTransport()
            val submission = submissionOver(transport)
            val request = PayInAuthorizedRequest("101-abc", testDetails())
            val half = IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            clock.addAndGet(half)
            transport.handsOff = false
            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            transport.handsOff = true
            clock.addAndGet(half)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** The ruled case: withdrawn after the key is reserved and before the hand-off, the key ages out as before. */
    @Test
    fun `a resend cancelled before the hand-off keeps its key's earlier time`() =
        runTest(timeout = timeout) {
            val transport = HandOffTransport()
            val submission = submissionOver(transport)
            val request = PayInAuthorizedRequest("101-abc", testDetails())
            val half = IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            clock.addAndGet(half)
            transport.handsOff = false
            transport.holdsBeforeHandOff = true
            val resend = launch { submission.captureAuthorized(TEST_ENTRY_POINT, request) }
            transport.waiting.await()
            resend.cancelAndJoin()
            transport.handsOff = true
            clock.addAndGet(half)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A form lets the instrument go only for an outcome whose request was handed to the network. */
    @Test
    fun `an outcome is marked sent only once its request was handed to the network`() =
        runTest(timeout = timeout) {
            val transport = HandOffTransport(handsOff = false)
            val submission = submissionOver(transport)

            // Each read as it is published: only the latest outcome is held.
            val beforeHandOff = requireNotNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))
            assertFalse(submission.sent(beforeHandOff))

            assertTrue(submission.reset())
            transport.handsOff = true
            val afterHandOff = requireNotNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))
            assertTrue(submission.sent(afterHandOff))
        }

    /** An amount the request cannot send is refused in the submission, before the hand-off, so nothing is marked. */
    @Test
    fun `an amount refusal is not marked sent`() =
        runTest(timeout = timeout) {
            val transport = HandOffTransport(handsOff = true)
            val submission = submissionOver(transport)
            val negativeSurcharge =
                PayabliPayInOperation.Capture(
                    PayInTransactionOptions(
                        paymentDetails = PayInPaymentDetails(BigDecimal("0.30"), surchargeFee = BigDecimal("-0.50")),
                    ),
                )

            val refused = requireNotNull(submission.submit(TEST_ENTRY_POINT, negativeSurcharge, cardForm()))

            assertTrue("${failed(refused).cause}", failed(refused).cause is PayInException.InvalidInput)
            assertFalse(submission.sent(refused))
            assertNull("a request was handed over for a refused amount", transport.request)
        }

    /**
     * A 401 on both attempts reached a service that acted on neither, so the form keeps the card. The transport
     * hands each attempt over and takes it back on its 401, as the authenticated transport does.
     */
    @Test
    fun `a payment refused with 401 on its replay too is not marked sent`() =
        runTest(timeout = timeout) {
            val transport = RefusedTwice()
            val submission = submissionOver(transport)

            val refused = requireNotNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))

            assertEquals(2, transport.attempts)
            assertEquals(PayabliErrorType.TOKEN_EXPIRED, failed(refused).cause.type)
            assertFalse(submission.sent(refused))
        }

    /** A state this submission did not publish was not sent by it. */
    @Test
    fun `a state the submission did not publish is not marked sent`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(HandOffTransport(handsOff = true))
            requireNotNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))

            assertFalse(submission.sent(PayInSubmissionState.Failed(PayInException.InvalidInput(null, "x"))))
        }

    /** A payment that never left ran nowhere: its error is reported as it is, and a retry after it is new. */
    @Test
    fun `a new payment that fails before the hand-off reports the plain error and holds no key`() =
        runTest(timeout = timeout) {
            val transport = HandOffTransport(handsOff = false)
            val submission = submissionOver(transport)
            val first = submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            transport.handsOff = true

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            val cause = failed(requireNotNull(first)).cause
            assertFalse("$cause", cause is PayInException.Unsettled)
            assertEquals(PayabliErrorType.NETWORK_ERROR, cause.type)
            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** Cancelled before its first send left, a new payment took nothing, so it is interrupted, not unknown. */
    @Test
    fun `a new payment cancelled before the hand-off is interrupted and holds no key`() =
        runTest(timeout = timeout) {
            val transport = HandOffTransport(handsOff = false)
            transport.holdsBeforeHandOff = true
            val submission = submissionOver(transport)

            val first = launch { submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm()) }
            transport.waiting.await()
            first.cancelAndJoin()
            val cause = failed(submission.state.value).cause
            submission.reset()
            transport.handsOff = true
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertTrue("$cause", cause is PayInException.Interrupted)
            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A resend's earlier send may have run, so a resend ending before the hand-off is still unknown. */
    @Test
    fun `a resend that fails before the hand-off is still unknown`() =
        runTest(timeout = timeout) {
            val transport = HandOffTransport()
            val submission = submissionOver(transport)
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            transport.handsOff = false

            val resend = submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            val cause = failed(requireNotNull(resend)).cause
            assertTrue("$cause", cause is PayInException.Unsettled)
            assertEquals(PayabliErrorType.NETWORK_ERROR, cause.type)
        }

    /** A send answered 401 ran nothing, so cancelling the refresh after it leaves a new payment unsent. */
    @Test
    fun `a new payment cancelled while its token is refreshed after a 401 is interrupted and holds no key`() =
        runTest(timeout = timeout) {
            val transport = RefusedThenRefreshing()
            val submission = submissionOver(transport)

            val first = launch { submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm()) }
            transport.refreshing.await()
            first.cancelAndJoin()
            val cause = failed(submission.state.value).cause
            submission.reset()
            transport.refuses = false
            val next = submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))

            assertTrue("$cause", cause is PayInException.Interrupted)
            assertNotEquals(PayabliErrorType.PAYMENT_REFERENCE_OPEN, failed(requireNotNull(next)).cause.type)
            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A resent key's earlier send may have run, so the same case on a retry stays unknown on its earlier time. */
    @Test
    fun `a retry cancelled while its token is refreshed after a 401 is unknown and keeps its earlier time`() =
        runTest(timeout = timeout) {
            val transport = RefusedThenRefreshing(refuses = false)
            val submission = submissionOver(transport)
            val half = IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            clock.addAndGet(half)

            transport.refuses = true
            val retry =
                launch { submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm()) }
            transport.refreshing.await()
            retry.cancelAndJoin()
            val cause = failed(submission.state.value).cause
            transport.refuses = false
            clock.addAndGet(half)
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertTrue("$cause", cause is PayInException.Unsettled)
            assertEquals(
                "the key outlived its earlier time",
                "$MINTED_KEY-2",
                transport.request?.headers?.get("idempotencyKey"),
            )
        }

    @Test
    fun `a held key is still sent while it is young enough`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds - 1)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `a cancellation before anything is reserved leaves the held key alone`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            // Nothing held, so a key taken by the canceled call is a key the next one does not get.
            // Starting with one held, the canceled call would reuse it and the assertion would hold
            // whether it reserved or not.
            //
            // Undispatched, so the cancellation lands after the guard is taken and before the block runs.
            val canceled =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    submission.captureAuthorized(TEST_ENTRY_POINT, request)
                }
            canceled.cancel()
            canceled.join()
            assertEquals("the canceled call reached the wire", 0, transport.count)
            assertEquals("the canceled call took a key", 0, minted.get())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `a repeat this SDK sent and the service refused keeps the key`() =
        runTest(timeout = timeout) {
            val (transport, submission) = unknownThenConflict()
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-1", sentKey(transport))
        }

    /** A refused repeat keeps the key inside the window only, and does not restart its clock. */
    @Test
    fun `a key the service refused as a repeat ages out on the window`() =
        runTest(timeout = timeout) {
            val (transport, submission) = unknownThenConflict()
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-2", sentKey(transport))
        }

    /** A key one holder kept is handed to the next, because every holder in the process reads the same keys. */
    @Test
    fun `a key held by one holder is resent by another for the same entry point`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val request = PayInAuthorizedRequest("101-abc", testDetails())
            submissionOver(transport).captureAuthorized(TEST_ENTRY_POINT, request)

            submissionOver(transport).captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    /** Past the cap a minted key is not kept, so reporting one would name a retry that mints instead. */
    @Test
    fun `a minted key there was no room to keep is not resent`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            repeat(PayInKeyStore.HELD_KEYS_MAX) {
                submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-$it", testDetails()))
            }
            val pastTheCap = PayInAuthorizedRequest("101-past-the-cap", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, pastTheCap)
            submission.captureAuthorized(TEST_ENTRY_POINT, pastTheCap)

            assertEquals(
                "$MINTED_KEY-${PayInKeyStore.HELD_KEYS_MAX + 2}",
                transport.request?.headers?.get("idempotencyKey"),
            )
        }

    /** The holder says it is full once, not once for every payment that finds it so. */
    @Test
    fun `the holder reports being full once, not once per payment`() =
        runTest(timeout = timeout) {
            val logger = RecordingSdkLogger()
            val submission = submissionOver(FakePayInTransport.failingWith(dropped()), logger)

            repeat(PayInKeyStore.HELD_KEYS_MAX + 3) {
                submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-$it", testDetails()))
            }

            assertEquals(
                "the holder said it was full more than once",
                1,
                logger.records.count {
                    it.level == LogLevel.WARN && it.message.contains("too many are unresolved")
                },
            )
        }

    /** Each entry point is full on its own, so each says so once. */
    @Test
    fun `each full entry point reports being full once`() =
        runTest(timeout = timeout) {
            val logger = RecordingSdkLogger()
            val submission = submissionOver(FakePayInTransport.failingWith(dropped()), logger)

            listOf(TEST_ENTRY_POINT, OTHER_ENTRY_POINT).forEach { entryPoint ->
                repeat(PayInKeyStore.HELD_KEYS_MAX + 2) {
                    submission.captureAuthorized(entryPoint, PayInAuthorizedRequest("101-$it", testDetails()))
                }
            }

            assertEquals(
                "a full entry point did not say so exactly once",
                2,
                logger.records.count {
                    it.level == LogLevel.WARN && it.message.contains("too many are unresolved")
                },
            )
        }

    /** Another entry point finding room does not make a full one say so again. */
    @Test
    fun `a key held at another entry point does not repeat a full entry point's report`() =
        runTest(timeout = timeout) {
            val logger = RecordingSdkLogger()
            val submission = submissionOver(FakePayInTransport.failingWith(dropped()), logger)
            repeat(PayInKeyStore.HELD_KEYS_MAX + 1) {
                submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-$it", testDetails()))
            }

            submission.captureAuthorized(OTHER_ENTRY_POINT, PayInAuthorizedRequest("101-other", testDetails()))
            submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-still-full", testDetails()))

            assertEquals(
                "the full entry point said so again",
                1,
                logger.records.count {
                    it.level == LogLevel.WARN && it.message.contains("too many are unresolved")
                },
            )
        }

    /** A refused repeat does not restart the key's clock, and a later resend that ends unknown does. */
    @Test
    fun `an unknown outcome after a refused repeat restarts the key's clock`() =
        runTest(timeout = timeout) {
            val transport =
                ScriptedPayInTransport(
                    listOf(
                        ScriptedPayInTransport.failingWith(dropped()),
                        ScriptedPayInTransport.answering(409, "Duplicated idempotencyKey"),
                        ScriptedPayInTransport.failingWith(dropped()),
                    ),
                )
            val submission = submissionOver(transport)
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            val half = IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2
            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            clock.addAndGet(half)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            clock.addAndGet(half)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-1", sentKey(transport))
        }

    /** A rate limit refuses the retry, so the earlier attempt is exactly as unresolved as it was. */
    @Test
    fun `a refusal to act at all keeps the key`() =
        runTest(timeout = timeout) {
            val (transport, submission) =
                scriptedFrom(
                    ScriptedPayInTransport.failingWith(dropped()),
                    ScriptedPayInTransport.answering(429),
                )
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-1", sentKey(transport))
        }

    /** A rejected credential never reached the operation, so it settles nothing about it. */
    @Test
    fun `a rejected credential keeps the key`() =
        runTest(timeout = timeout) {
            val (transport, submission) =
                scriptedFrom(
                    ScriptedPayInTransport.failingWith(dropped()),
                    ScriptedPayInTransport.answering(401),
                )
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-1", sentKey(transport))
        }

    /** A refusal the service made about the request is an answer, so what goes next is a new attempt. */
    @Test
    fun `a validation failure the service made settles the payment`() =
        runTest(timeout = timeout) {
            val (transport, submission) =
                scriptedFrom(
                    ScriptedPayInTransport.failingWith(dropped()),
                    ScriptedPayInTransport.answering(400, refusedCardNumber),
                )
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)

            assertEquals("$MINTED_KEY-2", sentKey(transport))
        }

    @Test
    fun `a refusal of the payer on the held key's repeat settles the payment, at 400 and at 401`() =
        runTest(timeout = timeout) {
            listOf("E9005", "E9051").forEach { code ->
                listOf(400, 401).forEach { status ->
                    val transport =
                        ScriptedPayInTransport(
                            listOf(
                                ScriptedPayInTransport.failingWith(dropped()),
                                ScriptedPayInTransport.answering(status, """{"code":"$code","reason":"Blocked"}"""),
                            ),
                        )
                    // The authenticated transport takes the hand-off back on every 401, the declared ones too.
                    val submission = submissionOver(LowersTheMarkOn401(transport))
                    val request = PayInAuthorizedRequest("101-abc", testDetails())

                    submission.captureAuthorized(TEST_ENTRY_POINT, request)
                    val held = sentKey(transport)
                    submission.captureAuthorized(TEST_ENTRY_POINT, request)
                    assertEquals("$code $status: the repeat carries the held key", held, sentKey(transport))
                    submission.captureAuthorized(TEST_ENTRY_POINT, request)

                    assertNotEquals("$code $status: the next capture is a new attempt", held, sentKey(transport))
                }
            }
        }

    /** The processor answered behind that 401, so the payment may have gone through and its key is kept. */
    @Test
    fun `a 401 carrying a code that leaves the outcome open keeps the held key for the repeat`() =
        runTest(timeout = timeout) {
            listOf(PROCESSOR_TIMEOUT, PROCESSOR_UNRECOGNISED).forEach { body ->
                val transport = FakePayInTransport.answering(body, statusCode = 401)
                val submission = submissionOver(LowersTheMarkOn401(transport))
                val request = PayInAuthorizedRequest("101-abc", testDetails())

                submission.captureAuthorized(TEST_ENTRY_POINT, request)
                val held = transport.request?.headers?.get("idempotencyKey")
                submission.captureAuthorized(TEST_ENTRY_POINT, request)
                assertEquals("captureAuthorized", held, transport.request?.headers?.get("idempotencyKey"))

                submission.void(TEST_ENTRY_POINT, "101-abc")
                val voidKey = transport.request?.headers?.get("idempotencyKey")
                submission.void(TEST_ENTRY_POINT, "101-abc")
                assertEquals("void", voidKey, transport.request?.headers?.get("idempotencyKey"))
            }
        }

    /** A form payment answered so is reported as one that may have gone through, so the form keeps its outcome. */
    @Test
    fun `a payment answered 401 with a code that leaves the outcome open is marked sent`() =
        runTest(timeout = timeout) {
            listOf(PROCESSOR_TIMEOUT, PROCESSOR_UNRECOGNISED).forEach { body ->
                val transport = FakePayInTransport.answering(body, statusCode = 401)
                val submission = submissionOver(LowersTheMarkOn401(transport))

                val outcome = requireNotNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))

                assertTrue(body, submission.sent(outcome))
            }
        }

    /** Two form submissions of equal value are two payments, so nothing is held across them. */
    @Test
    fun `a form submission holds no key for the next one`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))

            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())

            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    // --- a retry the host declares ---

    /** The resubmission the host knows is a retry carries the open attempt's key, so it is not a second payment. */
    @Test
    fun `a declared retry sends the key of the attempt whose outcome nobody knows`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
            assertEquals(1, minted.get())
        }

    /** Declaring a retry with nothing held is not an error: the payment goes out under a key of its own. */
    @Test
    fun `a declared retry with nothing held mints a key and goes through`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
            succeededPayment(submission)
        }

    /** A payment the service answered in between is its own, and leaves the open payment's key held. */
    @Test
    fun `an answered payment in between does not displace the held key`() =
        runTest(timeout = timeout) {
            val (transport, submission) =
                scriptedFrom(
                    ScriptedPayInTransport.failingWith(dropped()),
                    ScriptedPayInTransport.answering(200, approved),
                )

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-2"), cardForm())
            assertEquals("$MINTED_KEY-2", sentKey(transport))
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-1", sentKey(transport))
        }

    /** Each open payment keeps its own key, so retrying one never sends the other's. */
    @Test
    fun `two open payments on one route are retried each under its own key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-2"))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-2", attempt = PayabliAttempt.Retry))

            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** An answer settles only the payment it was for, whether it is a success or a conflict. */
    @Test
    fun `an answer for one payment leaves another payment's key held`() =
        runTest(timeout = timeout) {
            for ((case, answer) in listOf(
                "success" to ScriptedPayInTransport.answering(200, approved),
                "conflict" to duplicate(),
            )) {
                minted.set(0)
                PayInKeyStore.forgetHeld()
                val unknown = ScriptedPayInTransport.failingWith(dropped())
                val transport = ScriptedPayInTransport(listOf(unknown, unknown, answer, unknown))
                val submission = submissionOver(transport)

                submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
                submission.capture(TEST_ENTRY_POINT, cardRequest("order-2"))
                submission.capture(TEST_ENTRY_POINT, cardRequest("order-2", attempt = PayabliAttempt.Retry))
                submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

                assertEquals(case, "$MINTED_KEY-1", sentKey(transport))
            }
        }

    /** A first send answered with a conflict settles that payment and touches no other's key. */
    @Test
    fun `a conflict on a new payment's first send leaves another payment's key held`() =
        runTest(timeout = timeout) {
            for (authorizes in listOf(false, true)) {
                minted.set(0)
                PayInKeyStore.forgetHeld()
                val unknown = ScriptedPayInTransport.failingWith(dropped())
                val transport = ScriptedPayInTransport(listOf(unknown, duplicate(), unknown))
                val submission = submissionOver(transport)
                val send: suspend (PayInRequest) -> Unit = {
                    if (authorizes) {
                        submission.authorize(
                            TEST_ENTRY_POINT,
                            it,
                        )
                    } else {
                        submission.capture(TEST_ENTRY_POINT, it)
                    }
                }

                send(cardRequest("order-1"))
                send(cardRequest("order-2"))
                send(cardRequest("order-1", attempt = PayabliAttempt.Retry))

                assertEquals("authorizes=$authorizes", "$MINTED_KEY-1", sentKey(transport))
            }
        }

    /** A retry the service answered settles the payment, so a further retry has nothing to claim. */
    @Test
    fun `an answered retry releases the held key`() =
        runTest(timeout = timeout) {
            val (transport, submission) =
                scriptedFrom(
                    ScriptedPayInTransport.failingWith(dropped()),
                    ScriptedPayInTransport.answering(200, approved),
                )

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())
            assertEquals("$MINTED_KEY-1", sentKey(transport))
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-2", sentKey(transport))
        }

    /** Keys past the window hold no room, so a payment after a day of open outcomes is still held. */
    @Test
    fun `expired attempts do not fill the holder for the next one`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            fillTheHolder(submission)
            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds)

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals(
                "$MINTED_KEY-${PayInKeyStore.HELD_KEYS_MAX + 1}",
                transport.request?.headers?.get("idempotencyKey"),
            )
        }

    /** A capture with no room to hold its key leaves nothing for a retry to claim, so the retry mints. */
    @Test
    fun `a declared retry of an attempt there was no room to hold mints`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            fillTheHolder(submission)
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals(
                "$MINTED_KEY-${PayInKeyStore.HELD_KEYS_MAX + 2}",
                transport.request?.headers?.get("idempotencyKey"),
            )
        }

    /** A capture and an authorization are different requests, so a retry of one never sends the other's key. */
    @Test
    fun `a declared retry of a capture does not claim an authorization's key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, authorizeOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `a declared retry of an authorization sends the open authorization's key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, authorizeOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, authorizeOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    /** The direct calls hold and claim the same way the form does, and an ordinary call never takes the key. */
    @Test
    fun `a declared retry of a direct capture sends the open attempt's key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-2"))
            assertEquals(
                "an ordinary call took the held key",
                "$MINTED_KEY-2",
                transport.request?.headers?.get("idempotencyKey"),
            )
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `a declared retry of a direct authorization sends the open attempt's key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.authorize(TEST_ENTRY_POINT, cardRequest("order-1"))
            submission.authorize(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    /** The reference is compared as trimmed, so the same name written with spaces is the same payment. */
    @Test
    fun `a payment reference names its payment after trimming`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            val first = submission.capture(TEST_ENTRY_POINT, cardRequest(" order-1 "))
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))

            assertEquals("order-1", (failed(requireNotNull(first)).cause as PayInException.Unsettled).paymentReference)
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A payment the host did not name is given a name, returned with its unknown outcome, that retries it. */
    @Test
    fun `a payment with no reference is given one that retries it`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            val first = submission.capture(TEST_ENTRY_POINT, cardRequest())
            val minted = (failed(requireNotNull(first)).cause as PayInException.Unsettled).paymentReference
            submission.capture(TEST_ENTRY_POINT, cardRequest(minted, attempt = PayabliAttempt.Retry))

            assertNotNull("an unknown outcome carried no reference", minted)
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    /** Two unnamed payments are two payments, each with a name of its own. */
    @Test
    fun `two payments with no reference are given different ones`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.failingWith(dropped()))

            val first = submission.capture(TEST_ENTRY_POINT, cardRequest())
            val second = submission.capture(TEST_ENTRY_POINT, cardRequest())

            assertNotEquals(
                (failed(requireNotNull(first)).cause as PayInException.Unsettled).paymentReference,
                (failed(requireNotNull(second)).cause as PayInException.Unsettled).paymentReference,
            )
        }

    @Test
    fun `a minted reference is a lowercase random UUID`() {
        val reference = mintedPaymentReference()

        assertTrue(
            reference,
            Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}").matches(reference),
        )
    }

    /** A blank reference names no payment, so it is refused rather than read as absent. */
    @Test
    fun `a blank payment reference is refused before anything is sent`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val direct = submission.capture(TEST_ENTRY_POINT, cardRequest("  "))
            val form = submission.submit(TEST_ENTRY_POINT, authorizeOf(""), cardForm())

            for (outcome in listOf(direct, form)) {
                val cause = failed(requireNotNull(outcome)).cause
                assertTrue("$cause", cause is PayInException.InvalidInput)
                assertEquals(PayInSubmission.FIELD_PAYMENT_REFERENCE, (cause as PayInException.InvalidInput).field)
                assertEquals("The paymentReference cannot be blank.", cause.reason)
            }
            assertNull("a request was sent for a blank reference", transport.request)
        }

    /** A retry must say which payment it repeats: minting one for it would send the retry as a new payment. */
    @Test
    fun `a direct retry naming no reference is refused before anything is sent`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val capture = submission.capture(TEST_ENTRY_POINT, cardRequest(attempt = PayabliAttempt.Retry))
            val authorize = submission.authorize(TEST_ENTRY_POINT, cardRequest(attempt = PayabliAttempt.Retry))

            for (outcome in listOf(capture, authorize)) {
                val cause = failed(requireNotNull(outcome)).cause
                assertTrue("$cause", cause is PayInException.InvalidInput)
                assertEquals(PayInSubmission.FIELD_PAYMENT_REFERENCE, (cause as PayInException.InvalidInput).field)
                assertEquals("A retry must name the paymentReference of the payment it repeats.", cause.reason)
            }
            assertNull("a request was sent for a retry naming no reference", transport.request)
        }

    /** The drawn form submits the options it was configured with, so the same retry is refused there too. */
    @Test
    fun `a form retry naming no reference is refused before anything is sent`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val outcome = submission.submit(TEST_ENTRY_POINT, captureOf(attempt = PayabliAttempt.Retry), cardForm())

            val cause = failed(requireNotNull(outcome)).cause
            assertTrue("$cause", cause is PayInException.InvalidInput)
            assertEquals(PayInSubmission.FIELD_PAYMENT_REFERENCE, (cause as PayInException.InvalidInput).field)
            assertEquals("A retry must name the paymentReference of the payment it repeats.", cause.reason)
            assertNull("a request was sent for a retry naming no reference", transport.request)
        }

    /** A refused retry minted nothing, so the next payment is sent under the first key minted. */
    @Test
    fun `a retry naming no reference mints no key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            submission.capture(TEST_ENTRY_POINT, cardRequest(attempt = PayabliAttempt.Retry))
            submission.capture(TEST_ENTRY_POINT, cardRequest())

            assertEquals(1, transport.count)
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A new payment naming an open one would leave the open one unprotected, so it is refused and sends nothing. */
    @Test
    fun `a new payment naming a reference whose key is held is refused and keeps the key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            val sent = transport.request

            val refused = submission.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            val form = submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())

            for (outcome in listOf(refused, form)) {
                val cause = failed(requireNotNull(outcome)).cause
                assertEquals(PayabliErrorType.PAYMENT_REFERENCE_OPEN, cause.type)
                assertFalse("$cause", cause is PayInException.Unsettled)
            }
            assertSame("the refused payment was sent", sent, transport.request)
            submission.reset()
            submission.capture(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A reference whose payment was answered, or whose key aged out, names a new payment again. */
    @Test
    fun `a reference is free again once its payment is answered or its key ages out`() =
        runTest(timeout = timeout) {
            val (answered, afterAnswer) =
                scriptedFrom(
                    ScriptedPayInTransport.answering(200, approved),
                    ScriptedPayInTransport.answering(200, approved),
                )
            afterAnswer.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            val again = afterAnswer.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            assertTrue("answered: $again", again is PayInSubmissionState.Succeeded)
            assertEquals("$MINTED_KEY-2", sentKey(answered))

            val transport = FakePayInTransport.failingWith(dropped())
            val aged = submissionOver(transport)
            aged.capture(TEST_ENTRY_POINT, cardRequest("order-1"))
            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds)
            val late = aged.capture(TEST_ENTRY_POINT, cardRequest("order-1"))

            assertNotEquals(PayabliErrorType.PAYMENT_REFERENCE_OPEN, failed(requireNotNull(late)).cause.type)
            assertEquals("$MINTED_KEY-4", transport.request?.headers?.get("idempotencyKey"))
        }

    /** Past the window the service treats the key as new, so sending it would only look like protection. */
    @Test
    fun `a held key is not sent on a declared retry once the service would have forgotten it`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds)
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `a held key is still sent on a declared retry inside the window`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds - 1)
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A retry canceled before its key was chosen sent nothing, so the attempt it was for is still open. */
    @Test
    fun `a failure before anything is sent keeps the held key`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            var running: Job? = null
            running =
                launch {
                    submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm()) {
                        if (it) running?.cancel()
                    }
                }
            running.join()
            assertEquals("the canceled retry reached the wire", 1, transport.count)
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A refused retry proves the open attempt arrived and says nothing of how it ended. */
    @Test
    fun `a declared retry the service refuses is reported as a refused retry, the outcome still open`() =
        runTest(timeout = timeout) {
            val (_, submission) = unknownThenConflict()

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            val cause = failed(submission.state.value).cause
            assertTrue("$cause", cause is PayInException.Unsettled)
            assertEquals(PayabliErrorType.RETRY_REFUSED, cause.type)
            assertEquals("order-1", (cause as PayInException.Unsettled).paymentReference)
            assertEquals(409, cause.httpStatus)
            assertNull(cause.rawCode)
        }

    /** A refused retry does not keep the key past the window, so a later retry is a new payment. */
    @Test
    fun `a refused retry does not keep the key past the window`() =
        runTest(timeout = timeout) {
            val (transport, submission) = unknownThenConflict()

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())
            submission.reset()
            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds)
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-2", sentKey(transport))
        }

    /** A 409 naming an earlier payment answers the key, so the payment stays open and the next retry mints. */
    @Test
    fun `a declared retry answered with an enveloped conflict stays a conflict and forgets the key`() =
        runTest(timeout = timeout) {
            val (transport, submission) = scriptedFrom(ScriptedPayInTransport.failingWith(dropped()), duplicate())

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            val cause = failed(submission.state.value).cause
            assertTrue("$cause", cause is PayInException.Unsettled)
            assertEquals(PayabliErrorType.CONFLICT, cause.type)
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())
            assertEquals("$MINTED_KEY-2", sentKey(transport))
        }

    /** A held key goes out only with the payment it was sent for, so a retry of another payment is not sent. */
    @Test
    fun `a declared retry of a different payment is refused before sending and keeps the held key`() =
        runTest(timeout = timeout) {
            val cases =
                listOf(
                    Triple("amount", described(), described(total = "10.01")),
                    Triple("service fee", described(), described(fee = "0.50")),
                    Triple("surcharge", described(surcharge = "1"), described(surcharge = "2")),
                    Triple("surcharge dropped", described(surcharge = "1"), described()),
                    Triple("rail", described(), described(method = PayInPaymentMethod.Check("Ada"))),
                    Triple("order", described(orderId = "order-1"), described(orderId = "order-2")),
                )
            for ((field, first, retry) in cases) {
                minted.set(0)
                PayInKeyStore.forgetHeld()
                val transport = FakePayInTransport.failingWith(dropped())
                val submission = submissionOver(transport)
                submission.capture(TEST_ENTRY_POINT, first.asNewPayment())
                val sent = transport.request

                val refused = submission.capture(TEST_ENTRY_POINT, retry)

                assertEquals(field, PayabliErrorType.RETRY_NOT_SAME_PAYMENT, failed(requireNotNull(refused)).cause.type)
                assertSame("$field: the refused retry was sent", sent, transport.request)
                assertSentUnderTheHeldKey(field, submission, transport, first)
            }
        }

    /** The form and a direct authorization describe their payment the same way a direct capture does. */
    @Test
    fun `a form capture and a direct authorization refuse a retry of a different payment too`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            submission.submit(
                TEST_ENTRY_POINT,
                PayabliPayInOperation.Capture(described().asNewPayment().options),
                cardForm(),
            )
            submission.reset()
            submission.authorize(TEST_ENTRY_POINT, described().asNewPayment())

            val form =
                submission.submit(
                    TEST_ENTRY_POINT,
                    PayabliPayInOperation.Capture(described(total = "20").options),
                    cardForm(),
                )
            submission.reset()
            val direct = submission.authorize(TEST_ENTRY_POINT, described(total = "20"))

            assertEquals(PayabliErrorType.RETRY_NOT_SAME_PAYMENT, failed(requireNotNull(form)).cause.type)
            assertEquals(PayabliErrorType.RETRY_NOT_SAME_PAYMENT, failed(requireNotNull(direct)).cause.type)
        }

    /** Compared as the service charges it, so a retry the service would charge identically is not refused. */
    @Test
    fun `a declared retry the service would charge the same way is sent under the held key`() =
        runTest(timeout = timeout) {
            val cases =
                listOf(
                    Triple("rounding", described(), described(total = "10.001")),
                    Triple("currency omitted on the retry", described(), described(currency = null)),
                    Triple("currency set only on the retry", described(currency = null), described()),
                    Triple("absent fee as zero", described(), described(fee = "0")),
                    Triple("absent surcharge as zero", described(), described(surcharge = "0")),
                    Triple("order set only on the retry", described(), described(orderId = "order-9")),
                    Triple(
                        "stored card",
                        described(),
                        described(method = PayInPaymentMethod.Stored(PayInStoredMethodType.Card, "s-1")),
                    ),
                    Triple("cloud device", described(), described(method = PayInPaymentMethod.CloudDevice("device-1"))),
                )
            for ((field, first, retry) in cases) {
                minted.set(0)
                PayInKeyStore.forgetHeld()
                val transport = FakePayInTransport.failingWith(dropped())
                val submission = submissionOver(transport)
                submission.capture(TEST_ENTRY_POINT, first.asNewPayment())

                assertSentUnderTheHeldKey(field, submission, transport, retry)
            }
        }

    /** Only the held payment's own order ID counts, so a later attempt held again cannot change it. */
    @Test
    fun `a key held again keeps the description it was first sent with`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            submission.capture(TEST_ENTRY_POINT, described().asNewPayment())
            assertSentUnderTheHeldKey("first retry", submission, transport, described(orderId = "order-1"))

            assertSentUnderTheHeldKey("second retry", submission, transport, described(orderId = "order-2"))
        }

    /** A resend that ends after the first record expired is held again with the first payment's description. */
    @Test
    fun `a resend that crosses the window keeps the description it was first sent with`() =
        runTest(timeout = timeout) {
            val second = TimeUnit.SECONDS.toNanos(1)
            var sends = 0
            // Only the resend is slow: it starts inside the first record's window and ends past it.
            val transport = SlowDroppingTransport { if (++sends == 2) clock.addAndGet(2 * second) }
            val submission = submissionOver(transport)
            submission.capture(TEST_ENTRY_POINT, described().asNewPayment())
            clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds - second)

            submission.capture(TEST_ENTRY_POINT, described(orderId = "order-1"))
            val before = transport.request
            val outcome = submission.capture(TEST_ENTRY_POINT, described())

            assertNotEquals(PayabliErrorType.RETRY_NOT_SAME_PAYMENT, failed(requireNotNull(outcome)).cause.type)
            assertNotSame("nothing was sent", before, transport.request)
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    /** A new payment under another reference is never compared with the held one, and takes a key of its own. */
    @Test
    fun `a new payment is not compared with another payment's held description`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(dropped())
            val submission = submissionOver(transport)
            submission.capture(TEST_ENTRY_POINT, described().asNewPayment())

            val fresh =
                submission.capture(
                    TEST_ENTRY_POINT,
                    described(total = "20", reference = "order-2").asNewPayment(),
                )

            assertNotEquals(PayabliErrorType.RETRY_NOT_SAME_PAYMENT, failed(requireNotNull(fresh)).cause.type)
            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    /** Sends [retry], and asserts it went out, under the first minted key, rather than being refused. */
    private suspend fun assertSentUnderTheHeldKey(
        case: String,
        submission: PayInSubmission,
        transport: FakePayInTransport,
        retry: PayInRequest,
    ) {
        val before = transport.request
        val outcome = submission.capture(TEST_ENTRY_POINT, retry)
        assertNotEquals(case, PayabliErrorType.RETRY_NOT_SAME_PAYMENT, failed(requireNotNull(outcome)).cause.type)
        assertNotSame("$case: nothing was sent", before, transport.request)
        assertEquals(case, "$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
    }

    private fun PayInRequest.asNewPayment() =
        PayInRequest(
            paymentMethod,
            PayInTransactionOptions(
                paymentDetails = options.paymentDetails,
                orderId = options.orderId,
                paymentReference = options.paymentReference,
            ),
        )

    /** The same rule on a route that resends its own key: only the plain refusal is a refused retry. */
    @Test
    fun `a capture of an authorization answered with an enveloped conflict stays a conflict and forgets the key`() =
        runTest(timeout = timeout) {
            val (transport, submission) = scriptedFrom(ScriptedPayInTransport.failingWith(dropped()), duplicate())
            val request = PayInAuthorizedRequest("101-abc", testDetails())

            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            val second = submission.captureAuthorized(TEST_ENTRY_POINT, request)

            val cause = failed(second!!).cause
            assertEquals(PayabliErrorType.CONFLICT, cause.type)
            submission.captureAuthorized(TEST_ENTRY_POINT, request)
            assertEquals("$MINTED_KEY-2", sentKey(transport))
        }

    /** The refusals a resent key is answered with, each a status and a body naming no earlier payment. */
    private val keyRefusals =
        listOf(
            409 to """{"code":"IDEMPOTENCY_IN_PROGRESS","reason":"Still running"}""",
            422 to """{"code":"IDEMPOTENCY_KEY_REUSED","reason":"Different request"}""",
        )

    /** Each route that resends a held key, sending once and returning the state it ended in. */
    private val resendingRoutes: List<Pair<String, suspend (PayInSubmission) -> PayInSubmissionState?>> =
        listOf(
            "capture" to { submission ->
                submission.reset()
                submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())
                submission.state.value
            },
            "capture of an authorization" to { submission ->
                submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-abc", testDetails()))
            },
            "void" to { submission -> submission.void(TEST_ENTRY_POINT, "101-abc") },
        )

    @Test
    fun `a resent key refused without naming the earlier payment is a refused retry and is kept, on every route`() =
        runTest(timeout = timeout) {
            for ((status, body) in keyRefusals) {
                for ((route, send) in resendingRoutes) {
                    val transport =
                        ScriptedPayInTransport(
                            listOf(
                                ScriptedPayInTransport.failingWith(dropped()),
                                ScriptedPayInTransport.answering(status, body),
                            ),
                        )
                    val submission = submissionOver(transport)
                    val case = "$route, $status"

                    send(submission)
                    val first = sentKey(transport)
                    val cause = failed(send(submission)!!).cause
                    send(submission)

                    assertTrue("$case: $cause", cause is PayInException.Unsettled)
                    assertEquals(case, PayabliErrorType.RETRY_REFUSED, cause.type)
                    assertEquals(case, status, cause.httpStatus)
                    assertEquals(case, "Retry refused ($status)", cause.detail)
                    assertEquals(case, first, sentKey(transport))
                }
            }
        }

    /** The refusal restarts nothing, so the key still ages out on the first send's clock. */
    @Test
    fun `a resent key refused without naming the earlier payment keeps its clock, on every route`() =
        runTest(timeout = timeout) {
            for ((status, body) in keyRefusals) {
                for ((route, send) in resendingRoutes) {
                    val transport =
                        ScriptedPayInTransport(
                            listOf(
                                ScriptedPayInTransport.failingWith(dropped()),
                                ScriptedPayInTransport.answering(status, body),
                            ),
                        )
                    val submission = submissionOver(transport)

                    send(submission)
                    val first = sentKey(transport)
                    clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2)
                    send(submission)
                    assertEquals("$route, $status: the refusal was not a resend", first, sentKey(transport))
                    clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2)
                    send(submission)

                    assertNotEquals("$route, $status: the refusal restarted the clock", first, sentKey(transport))
                }
            }
        }

    /** A code that leaves the outcome open is read before the 409, so it never lands as the key's refusal. */
    @Test
    fun `a resent key answered 409 with an open-outcome code stays open and restarts its clock, on every route`() =
        runTest(timeout = timeout) {
            val openOutcomes =
                mapOf("E9060" to PayabliErrorType.UNKNOWN, "E9999" to PayabliErrorType.SERVER_ERROR)
            val authorize: suspend (PayInSubmission) -> PayInSubmissionState? = { submission ->
                submission.authorize(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))
            }
            for ((code, type) in openOutcomes) {
                for ((route, send) in resendingRoutes + ("authorize" to authorize)) {
                    PayInKeyStore.forgetHeld()
                    val body = """{"code":"$code","reason":"Processor","data":{"paymentTransId":"101-open"}}"""
                    val transport =
                        ScriptedPayInTransport(
                            listOf(
                                ScriptedPayInTransport.failingWith(dropped()),
                                ScriptedPayInTransport.answering(409, body),
                            ),
                        )
                    val submission = submissionOver(transport)
                    val case = "$route, $code"

                    send(submission)
                    val first = sentKey(transport)
                    clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2)
                    val cause = unsettled(send(submission))
                    assertEquals("$case: the answered send was not a resend", first, sentKey(transport))
                    // The first send's window closes here, so only a restarted clock still holds the key.
                    clock.addAndGet(IDEMPOTENCY_KEY_MAX_AGE.inWholeNanoseconds / 2)
                    send(submission)

                    assertEquals(case, type, cause.type)
                    assertEquals(case, 409, cause.httpStatus)
                    assertEquals(case, code, cause.rawCode)
                    assertEquals(case, "101-open", cause.paymentTransId)
                    assertEquals("$case: the key was let go", first, sentKey(transport))
                }
            }
        }

    /** A code that refuses the payer is read before the status, so it never lands as the key's refusal. */
    @Test
    fun `a resent key answered with a D code is a decline and lets the key go, on every route`() =
        runTest(timeout = timeout) {
            val authorize: suspend (PayInSubmission) -> PayInSubmissionState? = { submission ->
                submission.authorize(TEST_ENTRY_POINT, cardRequest("order-1", attempt = PayabliAttempt.Retry))
            }
            for (status in listOf(400, 401, 402, 409, 422, 500)) {
                for ((route, send) in resendingRoutes + ("authorize" to authorize)) {
                    PayInKeyStore.forgetHeld()
                    val transport =
                        ScriptedPayInTransport(
                            listOf(
                                ScriptedPayInTransport.failingWith(dropped()),
                                ScriptedPayInTransport.answering(status, """{"code":"D0001","reason":"Declined"}"""),
                            ),
                        )
                    // The authenticated transport takes the hand-off back on every 401, the declared ones too.
                    val submission = submissionOver(LowersTheMarkOn401(transport))
                    val case = "$route, $status"

                    send(submission)
                    val held = sentKey(transport)
                    val cause = failed(send(submission)!!).cause
                    assertEquals("$case: the retry carries the held key", held, sentKey(transport))
                    send(submission)

                    assertEquals(case, PayabliErrorType.PAYMENT_DECLINED, cause.type)
                    assertEquals(case, status, cause.httpStatus)
                    assertEquals(case, "D0001", cause.rawCode)
                    assertNotEquals("$case: the key was kept", held, sentKey(transport))
                }
            }
        }

    /** A key this SDK has not resent names no earlier request, so a 422 on it lands as its status. */
    @Test
    fun `a 422 on a new key lands as the status it is, not as a refused retry`() =
        runTest(timeout = timeout) {
            val submission =
                submissionOver(
                    ScriptedPayInTransport(
                        listOf(ScriptedPayInTransport.answering(422, """{"code":"IDEMPOTENCY_KEY_REUSED"}""")),
                    ),
                )

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            val cause = failed(submission.state.value).cause
            assertEquals(PayabliErrorType.UNKNOWN, cause.type)
            assertEquals(422, cause.httpStatus)
            assertEquals("IDEMPOTENCY_KEY_REUSED", cause.rawCode)
        }

    /** A refused retry is reported only for a key the SDK resent; a new key the check refuses stays a conflict. */
    @Test
    fun `the idempotency check refusing a new key stays a conflict`() =
        runTest(timeout = timeout) {
            val submission =
                submissionOver(
                    ScriptedPayInTransport(listOf(ScriptedPayInTransport.answering(409, "Duplicated idempotencyKey"))),
                )

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            val cause = failed(submission.state.value).cause
            assertEquals(PayabliErrorType.CONFLICT, cause.type)
            assertEquals(409, cause.httpStatus)
            assertNull(cause.rawCode)
        }

    /** The single flight is still shared, so a void cannot slip past a submission the form started. */
    @Test
    fun `a void while a form submission is in flight is refused and sends nothing`() =
        runTest(timeout = timeout) {
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val first = launch { submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()) }
            transport.arrived.await()

            assertNull(submission.void(TEST_ENTRY_POINT, "101-abc"))

            assertEquals("a request reached the wire twice", 1, transport.sent.size)
            transport.release()
            first.join()
        }

    /** And a form submission cannot start while a void holds the lock, which is the same guard the other way. */
    @Test
    fun `a form submission while a void is in flight is refused`() =
        runTest(timeout = timeout) {
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val voiding = launch { submission.void(TEST_ENTRY_POINT, "101-abc") }
            transport.arrived.await()

            assertNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))

            assertEquals("a request reached the wire twice", 1, transport.sent.size)
            transport.release()
            voiding.join()
        }

    /** A store takes the same single flight, so it cannot run beside a payment the form started. */
    @Test
    fun `a store while a form submission is in flight is refused and sends nothing`() =
        runTest(timeout = timeout) {
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val first = launch { submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()) }
            transport.arrived.await()

            assertNull(submission.storeMethod(TEST_ENTRY_POINT, cardStoreRequest()))

            assertEquals("a request reached the wire twice", 1, transport.sent.size)
            transport.release()
            first.join()
        }

    @Test
    fun `a form submission while a store is in flight is refused`() =
        runTest(timeout = timeout) {
            val transport = GatedPayInTransport.answering(stored)
            val submission = submissionOver(transport)

            val storing = launch { submission.storeMethod(TEST_ENTRY_POINT, cardStoreRequest()) }
            transport.arrived.await()

            assertNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))

            assertEquals("a request reached the wire twice", 1, transport.sent.size)
            transport.release()
            storing.join()
        }

    // --- one at a time ---

    @Test
    fun `a second submission while one is in flight is refused and sends nothing`() =
        runTest(timeout = timeout) {
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val first = launch { submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()) }
            transport.arrived.await()

            assertNull(
                "the second submission was accepted",
                submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()),
            )
            assertEquals("a request reached the wire twice", 1, transport.sent.size)
            assertEquals(PayInSubmissionState.Submitting, submission.state.value)

            transport.release()
            first.join()
            assertTrue("${submission.state.value}", submission.state.value is PayInSubmissionState.Succeeded)
        }

    @Test
    fun `an outcome nobody acknowledged refuses the next submission, and acknowledging clears the way`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            assertNotNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))

            // The approval is still the state. Starting again would overwrite it with `Submitting`, and a
            // payment the service took would be left with nothing recording that it happened.
            assertNull(
                "a submission started over an outcome nobody had read",
                submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()),
            )
            assertEquals("the refused submission reached the wire", 1, transport.count)

            assertTrue(submission.reset())
            assertNotNull("the guard was not released", submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))
        }

    @Test
    fun `reset returns to idle, and is refused while a submission is in flight`() =
        runTest(timeout = timeout) {
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val running = launch { submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()) }
            transport.arrived.await()
            assertFalse("idle was reported over a submission in flight", submission.reset())
            assertEquals(PayInSubmissionState.Submitting, submission.state.value)

            transport.release()
            running.join()
            assertTrue(submission.reset())
            assertEquals(PayInSubmissionState.Idle, submission.state.value)
        }

    // The buffers this layer builds are `PayInFormInstrumentTest`'s, which is the unit that owns them.

    @Test
    fun `nothing the payer typed for the instrument reaches the state or a log line`() =
        runTest(timeout = timeout) {
            val logger = RecordingSdkLogger()
            val transport = FakePayInTransport.answering(declined)
            val submission =
                PayInSubmission(
                    moneyIn = MoneyInClient(transport, logger),
                    storage = TokenStorageClient(transport, logger),
                    dispatcher = StandardTestDispatcher(testScheduler),
                    environment = PayabliEnvironment.SANDBOX,
                    newIdempotencyKey = { MINTED_KEY },
                    elapsedRealtimeNanos = clock::get,
                    logger = logger,
                )

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())
            val afterCard = submission.state.value
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, PayabliPayInOperation.StoreMethod(), bankForm())
            val afterBank = submission.state.value

            val written =
                listOf(
                    logger.everythingWritten(),
                    afterCard.toString(),
                    afterBank.toString(),
                    failed(afterCard).cause.toString(),
                    failed(afterCard).cause.reason,
                ).joinToString(" ")
            listOf(TEST_PAN, TEST_SECURITY_CODE, TEST_ACCOUNT).forEach { secret ->
                assertFalse("a value the payer typed was written: $written", written.contains(secret))
            }
        }

    // --- what a failure says, and which field it says it about ---

    @Test
    fun `a decline arrives as a refusal, naming no field`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.answering(declined))

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())

            val state = failed(submission.state.value)
            assertTrue("${state.cause}", state.cause is PayInException.Refused)
            assertEquals(PayabliErrorType.PAYMENT_DECLINED, state.cause.type)
            assertEquals(emptyMap<PayInField, PayInFieldError>(), state.fieldErrors)
        }

    @Test
    fun `a validation refusal arrives attributed to the field the service named`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.answering(refusedCardNumber, statusCode = 400))

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())

            val state = failed(submission.state.value)
            assertEquals(PayabliErrorType.VALIDATION_ERROR, state.cause.type)
            assertEquals(mapOf(PayInField.CardNumber to PayInFieldError.NotAccepted), state.fieldErrors)
        }

    @Test
    fun `a choice this SDK does not offer is refused before anything is sent, naming that field`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf(), bankForm(holderType = "trust"))

            assertNull("a request was sent for a form that was refused", transport.request)
            val state = failed(submission.state.value)
            assertTrue("${state.cause}", state.cause is PayInException.InvalidInput)
            assertEquals(mapOf(PayInField.AccountHolderType to PayInFieldError.NotAccepted), state.fieldErrors)
        }

    @Test
    fun `an expiry the form never produced is refused, naming the expiry`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.answering(approved))

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm(expiry = "not a month"))

            assertEquals(
                mapOf(PayInField.CardExpiration to PayInFieldError.NotAccepted),
                failed(submission.state.value).fieldErrors,
            )
        }

    @Test
    fun `an unexpected failure arrives classified, with its own message withheld`() =
        runTest(timeout = timeout) {
            // A message that quotes what it was given is what the redaction is for.
            val transport = FakePayInTransport.failingWith(IllegalStateException("could not parse $TEST_PAN"))
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())

            val state = failed(submission.state.value)
            assertEquals(PayabliErrorType.UNKNOWN, state.cause.type)
            // The send ended with the outcome unknown, so the converted reason travels as the Unsettled detail.
            assertEquals(PayabliErrorType.UNKNOWN.message, state.cause.detail)
            val carried =
                state.cause.cause
                    ?.message
                    .orEmpty()
            assertFalse("the cause carried its message: $carried", carried.contains(TEST_PAN))
            assertTrue("the cause lost the type that raised it: $carried", carried.contains("IllegalStateException"))
        }

    @Test
    fun `a linkage failure arrives classified, with its own message withheld`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(NoClassDefFoundError("could not load $TEST_PAN"))
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())

            val state = failed(submission.state.value)
            assertEquals(PayabliErrorType.UNKNOWN, state.cause.type)
            // The send ended with the outcome unknown, so the converted reason travels as the Unsettled detail.
            assertEquals(PayabliErrorType.UNKNOWN.message, state.cause.detail)
            val carried =
                state.cause.cause
                    ?.message
                    .orEmpty()
            assertFalse("the cause carried its message: $carried", carried.contains(TEST_PAN))
            assertTrue("the cause lost the type that raised it: $carried", carried.contains("NoClassDefFoundError"))
        }

    // --- what an unknown outcome says, on each route that can leave one ---

    @Test
    fun `a capture whose outcome is unknown names the transaction`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.failingWith(dropped()))

            val state = submission.capture(TEST_ENTRY_POINT, cardRequest())

            assertEquals(UNKNOWN_OUTCOME_REASON, unsettled(state).reason)
        }

    @Test
    fun `an authorization whose outcome is unknown names the transaction`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.failingWith(dropped()))

            val state = submission.authorize(TEST_ENTRY_POINT, cardRequest())

            assertEquals(UNKNOWN_OUTCOME_REASON, unsettled(state).reason)
        }

    @Test
    fun `a capture of an authorization whose outcome is unknown names the transaction`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.failingWith(dropped()))

            val state = submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-abc", testDetails()))

            assertEquals(UNKNOWN_OUTCOME_REASON, unsettled(state).reason)
        }

    @Test
    fun `a void whose outcome is unknown names the transaction, not a payment`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.failingWith(dropped()))

            val reason = unsettled(submission.void(TEST_ENTRY_POINT, "101-abc")).reason

            assertEquals(UNKNOWN_OUTCOME_REASON, reason)
            assertFalse(reason, reason.contains("payment", ignoreCase = true))
            assertFalse(reason, reason.contains("taken", ignoreCase = true))
        }

    // --- cancellation ---

    @Test
    fun `a canceled submission reports an open outcome`() =
        runTest(timeout = timeout) {
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val running =
                launch { submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()) }
            transport.arrived.await()
            running.cancel()
            // join, not a scheduler advance: a canceled coroutine completes when its finally has run, which is
            // where the state write and the guard release are.
            running.join()

            val state = failed(submission.state.value)
            // The request was in flight, so the payment may have been taken and the form is told so through
            // the carrier every other interrupted attempt uses.
            assertTrue("${state.cause}", state.cause is PayInException.Unsettled)
            assertEquals(PayabliErrorType.USER_CANCELLED, state.cause.type)
        }

    /**
     * An unsettled outcome is exactly when a caller reconciles, and `PayInFailure.paymentTransId` is the
     * only handle it has on the transaction to reconcile.
     */
    @Test
    fun `a service error that leaves the outcome open still names its transaction`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(SERVICE_ERROR_NAMING_TRANSACTION)
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())

            val cause = failed(submission.state.value).cause
            assertTrue("$cause", cause is PayInException.Unsettled)
            assertEquals("101-abc", (cause as PayInException.Unsettled).paymentTransId)
        }

    @Test
    fun `a 5xx that leaves the outcome open reports its status and code through the base type`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(SERVICE_ERROR_NAMING_TRANSACTION, statusCode = 503)
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())

            val cause: PayabliException = failed(submission.state.value).cause
            assertTrue("$cause", cause is PayInException.Unsettled)
            assertEquals(503, cause.httpStatus)
            assertEquals("E0001", cause.rawCode)
        }

    @Test
    fun `a money-moving cancellation before the reservation reports itself, nothing having been sent`() =
        runTest(timeout = timeout) {
            // The window the rule is actually about: a capture, so money is in play, canceled between the
            // state going Submitting and the reservation inside the instrument. Cancelling from onReserved
            // is what lands in it — that runs before the submission is dispatched, so the dispatch throws
            // and `call` never reaches `retry.reserve`.
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            var running: Job? = null
            running =
                launch {
                    submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()) { taken ->
                        if (taken) running?.cancel()
                    }
                }
            running.join()

            val state = failed(submission.state.value)
            assertEquals("the request reached the wire", 0, transport.count)
            assertTrue("${state.cause}", state.cause is PayInException.Interrupted)
        }

    @Test
    fun `a canceled store reports itself, a repeat of one not being recognizable`() =
        runTest(timeout = timeout) {
            // The request has gone out before this cancels: the gate opens on transport.arrived. That is the
            // point of pinning it here rather than beside the money-moving case above — a store reserves no
            // key, so there is nothing to say how far it got, and it is still reported as the whole of the
            // outcome because a store moves no money and three identical bodies return three identifiers.
            val transport = GatedPayInTransport.answering(stored)
            val submission = submissionOver(transport)

            val running =
                launch { submission.submit(TEST_ENTRY_POINT, PayabliPayInOperation.StoreMethod(), cardForm()) }
            transport.arrived.await()
            running.cancel()
            running.join()

            val state = failed(submission.state.value)
            assertTrue("${state.cause}", state.cause is PayInException.Interrupted)
        }

    @Test
    fun `a canceled capture is retried under the key it was sent with`() =
        runTest(timeout = timeout) {
            // Without this the attempt is unrecoverable: a canceled capture may already have moved funds, and a
            // retry under a new key can charge a second time.
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val running = launch { submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm()) }
            transport.arrived.await()
            running.cancel()
            running.join()
            submission.reset()
            transport.release()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals(
                listOf("$MINTED_KEY-1", "$MINTED_KEY-1"),
                transport.sent.map { it.headers["idempotencyKey"] },
            )
        }

    @Test
    fun `a network failure after the request was sent leaves its key for a declared retry`() =
        runTest(timeout = timeout) {
            // Cancellation is not the only outcome that cannot say whether the service acted. A read that fails
            // once the bytes are written leaves the same question, and a resubmission with a fresh key charges
            // twice.
            val transport =
                FakePayInTransport.failingWith(
                    PayabliGenericException(PayabliErrorType.NETWORK_ERROR, "the read timed out"),
                )
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("the request never reached the wire", 2, transport.count)
            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `storing a method sends no key, and holds none for a later retry`() =
        runTest(timeout = timeout) {
            // The service runs its idempotency middleware over the transaction routes only and would read no key
            // sent here, so nothing is sent and nothing is held for a later capture to claim.
            val transport =
                FakePayInTransport.failingWith(
                    PayabliGenericException(PayabliErrorType.NETWORK_ERROR, "the read timed out"),
                )
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, PayabliPayInOperation.StoreMethod(), cardForm())
            assertNull(transport.request?.headers?.get("idempotencyKey"))
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-1", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `a decline holds no key, because the service answered`() =
        runTest(timeout = timeout) {
            // A retry after a decline is a new attempt, and sending the first one's key would ask the service to
            // replay a refusal instead.
            val transport = FakePayInTransport.answering(declined)
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf("order-1"), cardForm())
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf("order-1", PayabliAttempt.Retry), cardForm())

            assertEquals("$MINTED_KEY-2", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `the minted key is sent`() =
        runTest(timeout = timeout) {
            val minting = FakePayInTransport.answering(approved)
            submissionOver(minting).submit(TEST_ENTRY_POINT, captureOf(), cardForm())

            assertEquals("$MINTED_KEY-1", minting.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `a second payment from one screen mints a second key`() =
        runTest(timeout = timeout) {
            // One key per attempt, not per holder: a resubmission the payer meant as a second payment must not
            // return the first one's result.
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())
            val first = transport.request?.headers?.get("idempotencyKey")
            submission.reset()
            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())

            assertNotEquals(first, transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `a canceled submission lets the cancellation through instead of answering its caller`() =
        runTest(timeout = timeout) {
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            // Completed only if submit returns, which is what a swallowed cancellation looks like from here.
            val answered = CompletableDeferred<PayInSubmissionState?>()
            val running = launch { answered.complete(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())) }
            transport.arrived.await()
            running.cancel()
            running.join()

            assertFalse("submit answered a caller whose scope was already gone", answered.isCompleted)
            assertTrue("the coroutine was left running", running.isCancelled)
        }

    @Test
    fun `a submission is accepted after one was canceled`() =
        runTest(timeout = timeout) {
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val running = launch { submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()) }
            transport.arrived.await()
            running.cancel()
            // join, not a scheduler advance: a canceled coroutine completes when its finally has run, which is
            // where the state write and the guard release are.
            running.join()

            transport.release()
            // The interruption is an outcome like any other, and it names the key a retry needs, so it is
            // acknowledged before the next submission the same way an approval is.
            assertTrue("the interrupted outcome could not be acknowledged", submission.reset())
            assertNotNull(
                "the guard was held by a canceled submission",
                submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()),
            )
        }

    @Test
    fun `a capture carries the customer the payer typed`() =
        runTest(timeout = timeout) {
            // The form collects these and the instrument does not hold them, so nothing else can carry them.
            // Sent with no customer, the paypoint answers 400 "Error in customer data".
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            assertNotNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm().withCustomer()))

            val body = transport.bodyText()
            assertTrue(body, body.contains(""""firstName":"Ada""""))
            assertTrue(body, body.contains(""""lastName":"Lovelace""""))
            assertTrue(body, body.contains(""""billingEmail":"ada@example.test""""))
            assertTrue(body, body.contains(""""billingZip":"90001""""))
        }

    @Test
    fun `a stored method carries the customer the payer typed and the description the host set`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(stored)
            val submission = submissionOver(transport)

            val operation = PayabliPayInOperation.StoreMethod(PayInStoreOptions(methodDescription = " card on file "))
            assertNotNull(submission.submit(TEST_ENTRY_POINT, operation, cardForm().withCustomer()))

            val body = transport.bodyText()
            assertTrue(body, body.contains(""""firstName":"Ada""""))
            assertTrue(body, body.contains(""""methodDescription":"card on file""""))
        }

    @Test
    fun `a form with no customer fields sends no customer at all`() =
        runTest(timeout = timeout) {
            // An empty customerData is a customer for the service to act on, so a form that collects none has
            // to leave the key out rather than send `{}`.
            val transport = FakePayInTransport.answering(approved)
            val submission = submissionOver(transport)

            assertNotNull(submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()))

            assertTrue(transport.bodyText(), !transport.bodyText().contains("customerData"))
        }

    /** The same card values with the customer section filled in, which is what the demo's form collects. */
    private fun PayInFormValues.withCustomer(): PayInFormValues =
        PayInFormValues(
            method,
            values +
                buildMap {
                    put(PayInField.FirstName, "Ada")
                    put(PayInField.LastName, "Lovelace")
                    put(PayInField.BillingEmail, "ada@example.test")
                    put(PayInField.BillingPostalCode, "90001")
                },
        )

    @Test
    fun `the outcome a collector sees can be acknowledged from inside the emission`() =
        runTest(timeout = timeout) {
            // A collector on `Unconfined` runs in the emitting thread's stack, so its `reset` lands while the
            // submission still holds its guard. The form consumes from exactly there.
            val submission = submissionOver(FakePayInTransport.answering(approved))
            var acknowledged: Boolean? = null

            val collector =
                launch(Dispatchers.Unconfined) {
                    submission.state.collect { state ->
                        if (state is PayInSubmissionState.Succeeded && acknowledged == null) {
                            acknowledged = submission.reset()
                        }
                    }
                }

            submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm())

            assertEquals(true, acknowledged)
            assertEquals(PayInSubmissionState.Idle, submission.state.value)
            collector.cancel()
        }

    @Test
    fun `a reset while a submission is in flight is refused, and cannot land between two of its steps`() =
        runTest(timeout = timeout) {
            // `reset` reads the guard and writes `Idle` under it, so a submit cannot take the guard between
            // the two and have its own `Submitting` overwritten.
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val submitting = launch { submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()) }
            transport.arrived.await()

            assertFalse("the state was cleared under an active payment", submission.reset())
            assertEquals(PayInSubmissionState.Submitting, submission.state.value)

            transport.release()
            submitting.join()
            assertTrue("$submission", submission.state.value is PayInSubmissionState.Succeeded)
            assertTrue("a terminal state cannot be acknowledged", submission.reset())
            assertEquals(PayInSubmissionState.Idle, submission.state.value)
        }

    @Test
    fun `a read while a form submission is in flight reaches the wire`() =
        runTest(timeout = timeout) {
            val transport = GatedPayInTransport.answering(approved)
            val submission = submissionOver(transport)

            val first = launch { submission.submit(TEST_ENTRY_POINT, captureOf(), cardForm()) }
            transport.arrived.await()
            val read = async { submission.readTransaction(TEST_ENTRY_POINT, "101-abc") }
            testScheduler.runCurrent()

            assertEquals("the read waited behind the submission", 2, transport.sent.size)
            assertEquals(PayInSubmissionState.Submitting, submission.state.value)
            transport.release()
            first.join()
            read.await()
        }

    @Test
    fun `a read that fails is never an outcome nobody knows`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.answering("", statusCode = 500))

            val failure = submission.readTransaction(TEST_ENTRY_POINT, "101-abc").exceptionOrNull()

            assertFalse("$failure", failure is PayInException.Unsettled)
            assertEquals(PayabliErrorType.SERVER_ERROR, (failure as? PayabliException)?.type)
        }

    @Test
    fun `a read that fails with a linkage error arrives classified`() =
        runTest(timeout = timeout) {
            val submission =
                submissionOver(
                    FakePayInTransport.failingWith(NoClassDefFoundError("a class the reader needs")),
                )

            val failure = submission.readTransaction(TEST_ENTRY_POINT, "101-abc").exceptionOrNull()

            assertEquals(PayabliErrorType.UNKNOWN, (failure as? PayabliException)?.type)
            assertEquals(PayabliErrorType.UNKNOWN.message, (failure as? PayabliException)?.reason)
        }

    @Test
    fun `a read leaves the form's state alone`() =
        runTest(timeout = timeout) {
            val submission = submissionOver(FakePayInTransport.answering(READ_RECORD))

            val transaction = submission.readTransaction(TEST_ENTRY_POINT, "101-abc").getOrNull()

            assertEquals("101-abc", transaction?.paymentTransId)
            assertEquals(PayInSubmissionState.Idle, submission.state.value)
        }

    private fun TestScope.submissionOver(
        transport: PayabliTransport,
        logger: RecordingSdkLogger = RecordingSdkLogger(),
    ): PayInSubmission =
        PayInSubmission(
            moneyIn = MoneyInClient(transport, logger),
            storage = TokenStorageClient(transport, logger),
            dispatcher = StandardTestDispatcher(testScheduler),
            environment = PayabliEnvironment.SANDBOX,
            // Counted, so a test can tell one minted key from the next without matching a UUID.
            newIdempotencyKey = { "$MINTED_KEY-${minted.incrementAndGet()}" },
            // Advanced by a test that needs a held key to age; still otherwise, so nothing expires by surprise.
            elapsedRealtimeNanos = clock::get,
            logger = logger,
        )

    private fun TestScope.scriptedFrom(
        first: Result<PayabliResponse>,
        rest: Result<PayabliResponse>,
    ): Pair<ScriptedPayInTransport, PayInSubmission> {
        val transport = ScriptedPayInTransport(listOf(first, rest))
        return transport to submissionOver(transport)
    }

    /** An attempt that ends unknown, then a refused repeat for every call after it. */
    private fun TestScope.unknownThenConflict(): Pair<ScriptedPayInTransport, PayInSubmission> =
        scriptedFrom(
            ScriptedPayInTransport.failingWith(dropped()),
            ScriptedPayInTransport.answering(409, "Duplicated idempotencyKey"),
        )

    /** A payment described field by field, declared a retry unless [attempt] says otherwise. */
    private fun described(
        total: String = "10",
        fee: String? = null,
        surcharge: String? = null,
        currency: PayabliCurrency? = PayabliCurrency.USD,
        orderId: String? = null,
        method: PayInPaymentMethod = PayInPaymentMethod.Card(testCardData()),
        reference: String? = "order-1",
        attempt: PayabliAttempt = PayabliAttempt.Retry,
    ) = PayInRequest(
        method,
        PayInTransactionOptions(
            paymentDetails =
                PayInPaymentDetails(
                    BigDecimal(total),
                    fee?.let(::BigDecimal),
                    surcharge?.let(::BigDecimal),
                    currency = currency,
                ),
            orderId = orderId,
            paymentReference = reference,
            attempt = attempt,
        ),
    )

    /**
     * A transport whose send either is handed over and dropped, or stops before the hand-off: failing as a token
     * fetch on the network does, or waiting to be cancelled.
     */
    private class HandOffTransport(
        var handsOff: Boolean = true,
    ) : PayabliTransport {
        var holdsBeforeHandOff = false
        val waiting = CompletableDeferred<Unit>()
        var request: PayabliRequest? = null
            private set

        override suspend fun execute(request: PayabliRequest): PayabliResponse {
            if (!handsOff) {
                if (holdsBeforeHandOff) {
                    waiting.complete(Unit)
                    awaitCancellation()
                }
                throw PayabliGenericException(PayabliErrorType.NETWORK_ERROR, "no token")
            }
            currentCoroutineContext()[PayabliSendMark]?.mark()
            this.request = request
            throw PayabliGenericException(PayabliErrorType.NETWORK_ERROR, "the link dropped")
        }

        override suspend fun <T> execute(
            request: PayabliRequest,
            payloadSerializer: KSerializer<T>,
        ): PayabliV2Envelope<T> = throw UnsupportedOperationException("the PayIn clients decode their own envelopes")
    }

    /**
     * Takes the hand-off back on a 401 the request does not read as an open outcome, as the authenticated transport
     * does, around [base].
     */
    private class LowersTheMarkOn401(
        private val base: PayabliTransport,
    ) : PayabliTransport {
        override suspend fun execute(request: PayabliRequest): PayabliResponse =
            base.execute(request).also {
                if (it.statusCode == 401 && !request.isOpenOutcome(it)) {
                    currentCoroutineContext()[PayabliSendMark]?.lower()
                }
            }

        override suspend fun <T> execute(
            request: PayabliRequest,
            payloadSerializer: KSerializer<T>,
        ): PayabliV2Envelope<T> = throw UnsupportedOperationException("the PayIn clients decode their own envelopes")
    }

    /**
     * While [refuses], hands the request over, is answered 401, takes the hand-off back as the authenticated
     * transport does, and waits in the refresh to be cancelled. Otherwise hands it over and drops the answer.
     */
    private class RefusedThenRefreshing(
        var refuses: Boolean = true,
    ) : PayabliTransport {
        val refreshing = CompletableDeferred<Unit>()
        var request: PayabliRequest? = null
            private set

        override suspend fun execute(request: PayabliRequest): PayabliResponse {
            val mark = currentCoroutineContext()[PayabliSendMark]
            mark?.mark()
            if (refuses) {
                mark?.lower()
                refreshing.complete(Unit)
                awaitCancellation()
            }
            this.request = request
            throw PayabliGenericException(PayabliErrorType.NETWORK_ERROR, "the link dropped")
        }

        override suspend fun <T> execute(
            request: PayabliRequest,
            payloadSerializer: KSerializer<T>,
        ): PayabliV2Envelope<T> = throw UnsupportedOperationException("the PayIn clients decode their own envelopes")
    }

    /** Hands the request over twice, takes each hand-off back on a 401, and ends as a refused renewal does. */
    private class RefusedTwice : PayabliTransport {
        var attempts = 0
            private set

        override suspend fun execute(request: PayabliRequest): PayabliResponse {
            val mark = currentCoroutineContext()[PayabliSendMark]
            repeat(2) {
                attempts++
                mark?.mark()
                mark?.lower()
            }
            throw AuthRecoveryPolicy().exhausted()
        }

        override suspend fun <T> execute(
            request: PayabliRequest,
            payloadSerializer: KSerializer<T>,
        ): PayabliV2Envelope<T> = throw UnsupportedOperationException("the PayIn clients decode their own envelopes")
    }

    /** Hands every request over, spends [whileSending] on it, then drops the answer. */
    private class SlowDroppingTransport(
        private val whileSending: () -> Unit,
    ) : PayabliTransport {
        var request: PayabliRequest? = null
            private set

        override suspend fun execute(request: PayabliRequest): PayabliResponse {
            currentCoroutineContext()[PayabliSendMark]?.mark()
            this.request = request
            whileSending()
            throw PayabliGenericException(PayabliErrorType.NETWORK_ERROR, "the link dropped")
        }

        override suspend fun <T> execute(
            request: PayabliRequest,
            payloadSerializer: KSerializer<T>,
        ): PayabliV2Envelope<T> = throw UnsupportedOperationException("the PayIn clients decode their own envelopes")
    }

    /** Holds as many keys as there is room for, one per authorization, each under a minted key. */
    private suspend fun fillTheHolder(submission: PayInSubmission) =
        repeat(PayInKeyStore.HELD_KEYS_MAX) {
            submission.captureAuthorized(TEST_ENTRY_POINT, PayInAuthorizedRequest("101-$it", testDetails()))
        }

    /** Duplicate-payment protection's 409, a v1 envelope naming the earlier payment. */
    private fun duplicate(): Result<PayabliResponse> =
        ScriptedPayInTransport.answering(
            409,
            """{"isSuccess":false,"responseText":"Duplicated","responseData":{"referenceId":"101-abc"}}""",
        )

    private fun sentKey(transport: ScriptedPayInTransport): String? =
        transport.request
            ?.headers
            ?.get("idempotencyKey")

    private val minted = AtomicInteger(0)

    private val clock = AtomicLong(0)

    /** A failure after the bytes were written, which is what leaves an outcome unknown. */
    private fun dropped(): PayabliGenericException =
        PayabliGenericException(PayabliErrorType.NETWORK_ERROR, "the link dropped")

    private fun failed(state: PayInSubmissionState): PayInSubmissionState.Failed {
        assertTrue("expected a failure, and the state is $state", state is PayInSubmissionState.Failed)
        return state as PayInSubmissionState.Failed
    }

    private fun unsettled(state: PayInSubmissionState?): PayInException.Unsettled {
        val cause = failed(requireNotNull(state)).cause
        assertTrue("expected an unknown outcome, and the cause is $cause", cause is PayInException.Unsettled)
        return cause as PayInException.Unsettled
    }

    private fun succeededPayment(submission: PayInSubmission): PayInSubmissionState.Succeeded.Payment {
        val state = submission.state.value
        assertTrue("expected a payment, and the state is $state", state is PayInSubmissionState.Succeeded.Payment)
        return state as PayInSubmissionState.Succeeded.Payment
    }

    private companion object {
        const val MINTED_KEY = "minted"
        const val OTHER_ENTRY_POINT = "another-merchant-entry"

        /** The sentence itself, so a change to the SDK's constant fails these tests. */
        const val UNKNOWN_OUTCOME_REASON =
            "The transaction's status is unknown. Read the transaction back to see its status."
    }
}
