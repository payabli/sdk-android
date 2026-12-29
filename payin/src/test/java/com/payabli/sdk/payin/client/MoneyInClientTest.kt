package com.payabli.sdk.payin.client

import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.core.model.PayabliException
import com.payabli.sdk.core.model.PayabliValidationException
import com.payabli.sdk.core.network.PayabliResponse
import com.payabli.sdk.payin.model.ExpiryValue
import com.payabli.sdk.payin.model.PayInAuthorizedRequest
import com.payabli.sdk.payin.model.PayInCustomerData
import com.payabli.sdk.payin.model.PayInException
import com.payabli.sdk.payin.model.PayInPaymentMethod
import com.payabli.sdk.payin.model.PayInRequest
import com.payabli.sdk.payin.model.PayInStoredMethodType
import com.payabli.sdk.payin.model.PayInTransactionOptions
import com.payabli.sdk.payin.payment.DUPLICATE_PAYMENT
import com.payabli.sdk.payin.payment.PROCESSOR_TIMEOUT
import com.payabli.sdk.payin.payment.PROCESSOR_UNRECOGNISED
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import kotlin.time.Duration.Companion.seconds

/**
 * The transaction routes: what goes out, what comes back, and what a refusal is told apart from.
 *
 * Bounded, so a wedged coroutine fails at the assertion that was waiting.
 */
class MoneyInClientTest {
    private val timeout = 5.seconds

    private val approved =
        """
        {"code":"A0000","reason":"Approved","explanation":"Transaction approved","action":"none",
         "data":{"paymentTransId":"101-abc","gatewayTransId":"gtw-9","orderId":"order-1","method":"card",
                 "transStatus":1,"paypointId":42,"totalAmount":10.00,"netAmount":9.71,
                 "feeAmount":0.29,"surchargeFee":0.31,"connectorName":"fiserv","payorId":7}}
        """.trimIndent()

    private fun cardRequest(
        method: PayInPaymentMethod = PayInPaymentMethod.Card(testCard()),
        achValidation: Boolean? = null,
        forceCustomerCreation: Boolean? = null,
    ) = PayInRequest(
        paymentMethod = method,
        options =
            PayInTransactionOptions(
                paymentDetails = testDetails(),
                achValidation = achValidation,
                forceCustomerCreation = forceCustomerCreation,
            ),
    )

    @Test
    fun `a capture round-trips, sending every field the service reads`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            val result = MoneyInClient(transport, RecordingSdkLogger()).capture("merchant-entry", cardRequest())

            assertEquals("/api/v2/MoneyIn/getpaid", transport.request?.path)
            val body = transport.bodyText()
            // The casing is the service's own.
            assertTrue(body, body.contains(""""method":"card""""))
            assertTrue(body, body.contains(""""cardnumber":"$TEST_PAN""""))
            assertTrue(body, body.contains(""""cardexp":"$TEST_EXPIRY_WIRE""""))
            assertTrue(body, body.contains(""""cardcvv":"$TEST_SECURITY_CODE""""))
            assertTrue(body, body.contains(""""cardHolder":"Integration Test""""))
            assertTrue(body, body.contains(""""cardzip":"22039""""))
            assertTrue(body, body.contains(""""entryPoint":"merchant-entry""""))
            // Unquoted, two decimal places, as the service's own payloads write it.
            assertTrue(body, body.contains(""""totalAmount":10.00"""))

            assertEquals("A0000", result.code)
            // The three words beside the code, which the envelope carries on every approval and this client
            // decoded and discarded until they were published.
            assertEquals("Approved", result.reason)
            assertEquals("Transaction approved", result.explanation)
            assertEquals("none", result.action)
            assertEquals("101-abc", result.transaction?.paymentTransId)
            assertEquals(BigDecimal("10.00"), result.transaction?.totalAmount)
            assertEquals(BigDecimal("0.29"), result.transaction?.feeAmount)
            assertEquals(BigDecimal("0.31"), result.transaction?.surchargeFee)
            assertEquals(42L, result.transaction?.paypointId)
            assertEquals(7L, result.transaction?.customerId)
        }

    /**
     * The capture route compares the method against the stored record, as the authorize route does
     * separately, so each route is asserted on its own.
     */
    @Test
    fun `a stored card is captured as a card, with its identifier`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val stored = PayInPaymentMethod.Stored(PayInStoredMethodType.Card, "stored-1")

            val result = MoneyInClient(transport, RecordingSdkLogger()).capture("merchant-entry", cardRequest(stored))

            assertEquals("/api/v2/MoneyIn/getpaid", transport.request?.path)
            val body = transport.bodyText()
            assertTrue(body, body.contains(""""method":"card""""))
            assertTrue(body, body.contains(""""storedMethodId":"stored-1""""))
            assertTrue(body, body.contains(""""initiator":"payor""""))
            assertFalse(body, body.contains("storedMethodUsageType"))
            assertEquals("A0000", result.code)
        }

    @Test
    fun `a bank account sends the ach field names and defaults the authorization`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger())
                .capture("merchant-entry", cardRequest(PayInPaymentMethod.BankAccount(testAccount())))

            val body = transport.bodyText()
            assertTrue(body, body.contains(""""method":"ach""""))
            assertTrue(body, body.contains(""""achAccount":"$TEST_ACCOUNT""""))
            assertTrue(body, body.contains(""""achRouting":"$TEST_ROUTING""""))
            // Capitalised, unlike achHolderType. The service's own payloads confirm it.
            assertTrue(body, body.contains(""""achAccountType":"Checking""""))
            assertTrue(body, body.contains(""""achHolder":"Integration Test""""))
            // The default is sent, so the request states which authorization applies.
            assertTrue(body, body.contains(""""achCode":"WEB""""))
        }

    @Test
    fun `a fee and a surcharge that reach the total are sent, for the service to decide`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val request =
                PayInRequest(
                    paymentMethod = PayInPaymentMethod.Card(testCard()),
                    options =
                        PayInTransactionOptions(
                            paymentDetails = testDetails("1.00", fee = "0.50", surcharge = "0.50"),
                        ),
                )

            val refused = refusal { MoneyInClient(transport, RecordingSdkLogger()).capture("merchant-entry", request) }

            assertNull("refused on the device: ${refused?.message}", refused)
            val body = transport.bodyText()
            assertTrue(body, body.contains(""""totalAmount":1.00"""))
            assertTrue(body, body.contains(""""serviceFee":0.50"""))
            assertTrue(body, body.contains(""""surchargeFee":0.50"""))
        }

    private suspend fun refusal(block: suspend () -> Unit): PayInException.InvalidInput? =
        runCatching { block() }.exceptionOrNull() as? PayInException.InvalidInput

    @Test
    fun `the idempotency key is a header, spelled as the service reads it`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger())
                .capture("e", cardRequest(), idempotencyKey = "key-1")

            assertEquals("key-1", transport.request?.headers?.get("idempotencyKey"))
            // Only the caller's own headers are here. `Authorization` and the JSON content type are chain
            // steps applied inside the transport, so an undecorated request carries neither.
            assertEquals(setOf("idempotencyKey"), transport.request?.headers?.keys)
        }

    @Test
    fun `a header value carrying a line break is refused, naming the header`() =
        runTest(timeout = timeout) {
            // `setRequestProperty` throws `IllegalArgumentException` on a line break, which reaches a caller
            // as an unchecked exception out of the transport. This is the refusal it can handle instead.
            val transport = FakePayInTransport.answering(approved)

            val failure =
                refusal {
                    MoneyInClient(transport, RecordingSdkLogger())
                        .capture("e", cardRequest(), idempotencyKey = "key-1\r\nX-Injected: v")
                }

            assertEquals("idempotencyKey", failure?.field)
            // Refused before anything was sent, which is what the assertion below reads.
            assertNull(transport.request)
        }

    @Test
    fun `a header value carrying a control character is refused the same way`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            val failure =
                refusal {
                    MoneyInClient(transport, RecordingSdkLogger())
                        .capture("e", cardRequest(), idempotencyKey = "key\u0000one")
                }

            assertEquals("idempotencyKey", failure?.field)
        }

    @Test
    fun `surrounding whitespace is still trimmed rather than refused`() =
        runTest(timeout = timeout) {
            // The check looks at what trimming leaves, so an ordinary padded value keeps working.
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest(), idempotencyKey = "  key-1  ")

            assertEquals("key-1", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `a blank idempotency key is refused rather than quietly dropped`() =
        runTest(timeout = timeout) {
            // Setting a key is what makes a caller's retry safe, so dropping " " would send an unprotected
            // capture to a caller who believes it is protected and can be charged twice after a lost response.
            val transport = FakePayInTransport.answering(approved)

            val failure =
                refusal {
                    MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest(), idempotencyKey = " ")
                }

            assertEquals("idempotencyKey", failure?.field)
            assertNull(transport.request)
        }

    @Test
    fun `no idempotency key at all is still allowed`() =
        runTest(timeout = timeout) {
            // null is how a caller says it did not set one, and stays the only way to say it.
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest(), idempotencyKey = null)

            assertNull(transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `the shared card fixture cannot expire with the calendar`() {
        // The clients validate against ExpiryValue.today() with no clock to inject, so a fixture written as a
        // fixed year is a date on which this whole package turns red without a change having been made.
        val today = ExpiryValue.today()

        assertFalse(TEST_EXPIRY.isExpired(today.year, today.month))
        assertTrue("$TEST_EXPIRY is not far enough ahead", TEST_EXPIRY.year > today.year + 1)
    }

    @Test
    fun `an authorization carries the key too`() =
        runTest(timeout = timeout) {
            // The same request type serves both calls, and an authorization repeated without a key places a
            // second hold on the payer's funds.
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger()).authorize("e", cardRequest(), idempotencyKey = "key-1")

            assertEquals("key-1", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `only the flags that were set are sent`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger())
                .capture("e", cardRequest(achValidation = false))

            // An absent flag is not a false one: the paypoint's own default decides.
            assertEquals(listOf("achValidation" to "false"), transport.request?.query.orEmpty())
        }

    @Test
    fun `authorize omits achValidation, which that route does not take`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger()).authorize("e", cardRequest(achValidation = true))

            assertEquals("/api/v2/MoneyIn/authorize", transport.request?.path)
            assertFalse(
                transport.request
                    ?.query
                    .orEmpty()
                    .any { it.first == "achValidation" },
            )
        }

    @Test
    fun `authorize refuses a method the route does not take, before transport`() =
        runTest(timeout = timeout) {
            val methods =
                listOf(
                    PayInPaymentMethod.BankAccount(testAccount()),
                    PayInPaymentMethod.Stored(PayInStoredMethodType.BankAccount, "stored-1"),
                    PayInPaymentMethod.Check("A Payer"),
                    PayInPaymentMethod.Cash,
                )

            methods.forEach { method ->
                val transport = FakePayInTransport.answering(approved)
                val failure =
                    runCatching { MoneyInClient(transport, RecordingSdkLogger()).authorize("e", cardRequest(method)) }
                        .exceptionOrNull()

                assertTrue(method.toString(), failure is PayInException.InvalidInput)
                // Refused before anything was sent, so nothing reached the transport.
                assertNull(method.toString(), transport.request)
            }
        }

    /**
     * The other half of the refusal above, and the reason the guard is a list rather than a card check.
     *
     * Asserts the send rather than the absence of a throw, which is what separates a guard that admits a
     * cloud device from one that stopped running.
     */
    @Test
    fun `authorize sends a cloud device, which the route takes`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            val result =
                MoneyInClient(transport, RecordingSdkLogger())
                    .authorize("e", cardRequest(PayInPaymentMethod.CloudDevice("device-1")))

            assertEquals("A0000", result.code)
            assertEquals("/api/v2/MoneyIn/authorize", transport.request?.path)
        }

    /** A stored card is the one stored method the route is given. */
    @Test
    fun `authorize sends a stored card`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val stored = PayInPaymentMethod.Stored(PayInStoredMethodType.Card, "stored-1")

            val result = MoneyInClient(transport, RecordingSdkLogger()).authorize("e", cardRequest(stored))

            assertEquals("A0000", result.code)
            assertEquals("/api/v2/MoneyIn/authorize", transport.request?.path)
        }

    @Test
    fun `capturing an authorization resolves the path and logs the template`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger())
                .captureAuthorized(PayInAuthorizedRequest("101-abc", testDetails("4.50")))

            assertEquals("/api/v2/MoneyIn/capture/101-abc", transport.request?.path)
            // The template, because a resolved path embeds an identifier and is never loggable.
            assertEquals("/api/v2/MoneyIn/capture/{transId}", transport.request?.route)
            assertTrue(transport.bodyText().contains(""""totalAmount":4.50"""))
        }

    @Test
    fun `capturing an authorization carries an idempotency key when one is given`() =
        runTest(timeout = timeout) {
            // Under the same middleware as a capture, and it moves money: without a key a lost response
            // cannot be retried without risking a second partial capture.
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger())
                .captureAuthorized(PayInAuthorizedRequest("101-abc", testDetails("4.50")), "key-2")

            assertEquals("key-2", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `capturing an authorization sends no key when none is given`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger())
                .captureAuthorized(PayInAuthorizedRequest("101-abc", testDetails("4.50")))

            assertFalse(
                transport.request
                    ?.headers
                    .orEmpty()
                    .containsKey("idempotencyKey"),
            )
        }

    @Test
    fun `voiding resolves the path, logs the template and sends no body`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger()).void("101-abc")

            assertEquals("/api/v2/MoneyIn/void/101-abc", transport.request?.path)
            // The template, because a resolved path embeds an identifier and is never loggable.
            assertEquals("/api/v2/MoneyIn/void/{transId}", transport.request?.route)
            // The route takes nothing but the identifier, so a body would be a field the service never reads.
            assertNull(transport.request?.body)
        }

    @Test
    fun `voiding carries an idempotency key when one is given`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger()).void("101-abc", idempotencyKey = "key-3")

            assertEquals("key-3", transport.request?.headers?.get("idempotencyKey"))
        }

    @Test
    fun `voiding sends no key when none is given`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger()).void("101-abc")

            assertFalse(
                transport.request
                    ?.headers
                    .orEmpty()
                    .containsKey("idempotencyKey"),
            )
        }

    @Test
    fun `voiding refuses a blank transaction id before anything is sent`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).void("  ") }
                    .exceptionOrNull() as? PayInException.InvalidInput

            assertEquals("transId", failure?.field)
            assertNull(transport.request)
        }

    /**
     * The state the service will not reverse, which is the answer this SDK passes through rather than
     * predicting. A 400 is a validation refusal whatever the route, so the caller reads the service's own
     * words off the typed failure.
     */
    @Test
    fun `a refused void arrives as a typed failure carrying what the service said`() =
        runTest(timeout = timeout) {
            val transport =
                FakePayInTransport.answering(
                    """{"title":"Invalid transaction status","detail":"The status of the transaction """ +
                        """does not allow the action requested.","code":"E7002",""" +
                        """"errors":{"transId":["Invalid transaction status"]}}""",
                    statusCode = 400,
                )

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).void("101-abc") }
                    .exceptionOrNull() as? PayabliValidationException

            assertEquals("Invalid transaction status", failure?.reason)
            assertEquals("E7002", failure?.rawCode)
            assertEquals(400, failure?.httpStatus)
        }

    @Test
    fun `a declined code behind a 200 is a refusal, not a result`() =
        runTest(timeout = timeout) {
            val declined =
                """{"code":"D0329","reason":"Insufficient funds","explanation":"Card has no funds","action":"r"}"""
            val transport = FakePayInTransport.answering(declined)

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                    .exceptionOrNull()

            assertTrue(failure is PayInException.Refused)
            val refused = failure as PayInException.Refused
            assertEquals("D0329", refused.failure.code)
            assertEquals("Insufficient funds", refused.failure.reason)
            assertEquals(PayabliErrorType.PAYMENT_DECLINED, refused.type)
        }

    @Test
    fun `an error code is not a decline`() =
        runTest(timeout = timeout) {
            // A `D` is the payer's card; an `E` is the service. Reporting the second as the first puts decline
            // wording in front of a payer whose card was never asked.
            val body = """{"code":"E4001","reason":"Processor unavailable","explanation":"Try later","action":"r"}"""
            val transport = FakePayInTransport.answering(body)

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                    .exceptionOrNull()

            assertTrue(failure is PayInException.ServiceError)
            val error = failure as PayInException.ServiceError
            assertEquals("E4001", error.failure.code)
            assertEquals(PayabliErrorType.SERVER_ERROR, error.type)
        }

    @Test
    fun `a decline names the transaction the service made`() =
        runTest(timeout = timeout) {
            // A refused transaction still exists at the paypoint, and this is the only handle a caller has
            // for reconciling, voiding or logging it.
            val declined =
                """{"code":"D0329","reason":"Insufficient funds","data":{"paymentTransId":"101-abc"}}"""
            val transport = FakePayInTransport.answering(declined)

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                    .exceptionOrNull()

            assertEquals("101-abc", (failure as PayInException.Refused).failure.paymentTransId)
        }

    @Test
    fun `a service error names it too`() =
        runTest(timeout = timeout) {
            val body = """{"code":"E4001","reason":"Processor unavailable","data":{"paymentTransId":"101-def"}}"""
            val transport = FakePayInTransport.answering(body)

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                    .exceptionOrNull()

            assertEquals("101-def", (failure as PayInException.ServiceError).failure.paymentTransId)
        }

    @Test
    fun `a refusal that named no transaction invents none`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering("""{"code":"D0329","reason":"Insufficient funds"}""")

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                    .exceptionOrNull()

            assertNull((failure as PayInException.Refused).failure.paymentTransId)
        }

    /** Each money route, so a code that leaves the outcome open is asserted on all four. */
    private val routes: List<Pair<String, suspend MoneyInClient.() -> Unit>> =
        listOf(
            "capture" to { capture("e", cardRequest()) },
            "authorize" to { authorize("e", cardRequest()) },
            "captureAuthorized" to { captureAuthorized(PayInAuthorizedRequest("101-abc", testDetails("4.50"))) },
            "void" to { void("101-abc") },
        )

    private suspend fun failureOf(
        body: String,
        statusCode: Int,
        call: suspend MoneyInClient.() -> Unit = { capture("e", cardRequest()) },
    ): Throwable? =
        runCatching { MoneyInClient(FakePayInTransport.answering(body, statusCode), RecordingSdkLogger()).call() }
            .exceptionOrNull()

    @Test
    fun `a processor timeout on a 400 leaves the outcome open on every route, naming the transaction`() =
        runTest(timeout = timeout) {
            // A 400 is a field refusal by status, and this one may have taken the payment.
            routes.forEach { (name, call) ->
                val failure = failureOf(PROCESSOR_TIMEOUT, 400, call) as? PayInException.ServiceError

                assertEquals(name, PayabliErrorType.UNKNOWN, failure?.type)
                assertEquals(name, "101-tmo", failure?.failure?.paymentTransId)
                assertEquals(name, 400, failure?.failure?.httpStatus)
            }
        }

    @Test
    fun `an unrecognised processor answer is a server error on every route, whatever the status`() =
        runTest(timeout = timeout) {
            listOf(500, 400, 200).forEach { status ->
                routes.forEach { (name, call) ->
                    val failure = failureOf(PROCESSOR_UNRECOGNISED, status, call) as? PayInException.ServiceError

                    assertEquals("$name $status", PayabliErrorType.SERVER_ERROR, failure?.type)
                    assertEquals("$name $status", "101-unk", failure?.failure?.paymentTransId)
                }
            }
        }

    @Test
    fun `a processor timeout behind a 2xx is open too, not a service error`() =
        runTest(timeout = timeout) {
            val failure = failureOf(PROCESSOR_TIMEOUT, 200) as? PayInException.ServiceError

            assertEquals(PayabliErrorType.UNKNOWN, failure?.type)
        }

    @Test
    fun `a refusal of the payer is a decline on every route, carrying the status and code it was answered with`() =
        runTest(timeout = timeout) {
            listOf("E9005", "E9051").forEach { code ->
                listOf(400, 401, 403).forEach { status ->
                    routes.forEach { (name, call) ->
                        val body = """{"code":"$code","reason":"Blocked","data":{"paymentTransId":null}}"""
                        val failure = failureOf(body, status, call) as? PayInException.Refused

                        assertEquals("$name $code $status", PayabliErrorType.PAYMENT_DECLINED, failure?.type)
                        assertEquals("$name $code $status", status, failure?.httpStatus)
                        assertEquals("$name $code $status", code, failure?.rawCode)
                        assertEquals("$name $code $status", "Blocked", failure?.failure?.reason)
                    }
                }
            }
        }

    @Test
    fun `a 402 is a decline on every route, a D code or not, naming the transaction`() =
        runTest(timeout = timeout) {
            val answers =
                mapOf(
                    "D0101" to """{"code":"D0101","reason":"Declined","data":{"paymentTransId":"101-dcl"}}""",
                    "E1001" to """{"code":"E1001","reason":"Declined","data":{"paymentTransId":"101-dcl"}}""",
                    "5017" to """{"responseCode":5017,"data":{"paymentTransId":"101-dcl"}}""",
                    null to "",
                )
            answers.forEach { (code, body) ->
                routes.forEach { (name, call) ->
                    val failure = failureOf(body, 402, call) as? PayInException.Refused

                    assertEquals("$name $code", PayabliErrorType.PAYMENT_DECLINED, failure?.type)
                    assertEquals("$name $code", 402, failure?.httpStatus)
                    assertEquals("$name $code", code, failure?.rawCode)
                    assertEquals("$name $code", code?.let { "101-dcl" }, failure?.failure?.paymentTransId)
                }
            }
        }

    @Test
    fun `a 402 carrying a code that leaves the outcome open stays open on every route`() =
        runTest(timeout = timeout) {
            mapOf(
                PROCESSOR_TIMEOUT to PayabliErrorType.UNKNOWN,
                PROCESSOR_UNRECOGNISED to PayabliErrorType.SERVER_ERROR,
            ).forEach { (body, type) ->
                routes.forEach { (name, call) ->
                    val failure = failureOf(body, 402, call) as? PayInException.ServiceError

                    assertEquals("$name $type", type, failure?.type)
                }
            }
        }

    @Test
    fun `a payment and an authorization declare a 401 payer refusal as their caller's refusal, and no other 401`() =
        runTest(timeout = timeout) {
            listOf<Pair<String, suspend MoneyInClient.() -> Unit>>(
                "capture" to { capture("e", cardRequest()) },
                "authorize" to { authorize("e", cardRequest()) },
            ).forEach { (name, call) ->
                val transport = FakePayInTransport.answering(approved)
                MoneyInClient(transport, RecordingSdkLogger()).call()
                val isCallerRefusal = transport.request!!.isCallerRefusal

                listOf("E9005", "E9051").forEach { code ->
                    assertTrue("$name $code", isCallerRefusal(response(401, """{"code":"$code"}""")))
                    assertFalse("$name $code on 400", isCallerRefusal(response(400, """{"code":"$code"}""")))
                }
                assertFalse("$name: a 401 with no body is the credential's", isCallerRefusal(response(401, "")))
                assertFalse("$name: another code", isCallerRefusal(response(401, """{"code":"E9001"}""")))
            }
        }

    @Test
    fun `every money route declares a 401 open-outcome code as an open outcome, and no other 401`() =
        runTest(timeout = timeout) {
            routes.forEach { (name, call) ->
                val transport = FakePayInTransport.answering(approved)
                MoneyInClient(transport, RecordingSdkLogger()).call()
                val isOpenOutcome = transport.request!!.isOpenOutcome

                listOf("E9060", "E9999").forEach { code ->
                    assertTrue("$name $code", isOpenOutcome(response(401, """{"code":"$code"}""")))
                    assertFalse("$name $code on 400", isOpenOutcome(response(400, """{"code":"$code"}""")))
                }
                assertFalse("$name: a 401 with no body is the credential's", isOpenOutcome(response(401, "")))
                assertFalse(
                    "$name: a refusal of the payer is not an open outcome",
                    isOpenOutcome(response(401, """{"code":"E9005"}""")),
                )
                assertFalse("$name: another code", isOpenOutcome(response(401, """{"code":"E9001"}""")))
            }
        }

    @Test
    fun `a 401 carrying a code that leaves the outcome open lands open on every route, naming the transaction`() =
        runTest(timeout = timeout) {
            mapOf(
                PROCESSOR_TIMEOUT to (PayabliErrorType.UNKNOWN to "101-tmo"),
                PROCESSOR_UNRECOGNISED to (PayabliErrorType.SERVER_ERROR to "101-unk"),
            ).forEach { (body, expected) ->
                val (type, transId) = expected
                routes.forEach { (name, call) ->
                    val failure = failureOf(body, 401, call) as? PayInException.ServiceError

                    assertEquals("$name $type", type, failure?.type)
                    assertEquals("$name $type", 401, failure?.failure?.httpStatus)
                    assertEquals("$name $type", transId, failure?.failure?.paymentTransId)
                }
            }
        }

    private fun response(
        status: Int,
        body: String,
    ) = PayabliResponse(status, emptyMap(), body.toByteArray(Charsets.UTF_8))

    @Test
    fun `any other code on a 400 is still the field refusal the status says`() =
        runTest(timeout = timeout) {
            val body = """{"code":"E9001","reason":"Bad entry","data":{"paymentTransId":"101-abc"}}"""

            assertTrue(failureOf(body, 400) is PayabliValidationException)
        }

    @Test
    fun `a 5xx that names a transaction keeps it, whatever else the body says`() =
        runTest(timeout = timeout) {
            listOf(
                """{"code":"E4001","data":{"paymentTransId":"101-abc"}}""",
                // No code, which the envelope requires, so only the identifier is read.
                """{"data":{"paymentTransId":"101-abc"}}""",
            ).forEach { body ->
                val failure = failureOf(body, 503) as? PayInException.ServiceError

                assertEquals(body, PayabliErrorType.SERVER_ERROR, failure?.type)
                assertEquals(body, "101-abc", failure?.failure?.paymentTransId)
            }
        }

    @Test
    fun `a 5xx that names no transaction is the server failure the status says`() =
        runTest(timeout = timeout) {
            val failure = failureOf("""{"title":"Internal error"}""", 500)

            assertTrue("$failure", failure is com.payabli.sdk.core.model.PayabliServerException)
        }

    @Test
    fun `the transaction an open outcome names is trimmed, and a blank one is none`() =
        runTest(timeout = timeout) {
            val padded = PROCESSOR_TIMEOUT.replace("\"101-tmo\"", "\"  101-tmo \"")
            val blank = PROCESSOR_TIMEOUT.replace("\"101-tmo\"", "\"   \"")

            assertEquals("101-tmo", (failureOf(padded, 400) as PayInException.ServiceError).failure.paymentTransId)
            assertNull((failureOf(blank, 400) as PayInException.ServiceError).failure.paymentTransId)
        }

    @Test
    fun `a failure names its transaction under the money routes' spelling only`() =
        runTest(timeout = timeout) {
            val declined = """{"code":"D0329","data":{"PaymentTransId":"101-abc"}}"""
            val timedOut = PROCESSOR_TIMEOUT.replace("\"paymentTransId\"", "\"paymenttransid\"")

            assertNull((failureOf(declined, 200) as PayInException.Refused).failure.paymentTransId)
            assertNull((failureOf(timedOut, 400) as PayInException.ServiceError).failure.paymentTransId)
        }

    @Test
    fun `a duplicate payment names the earlier one, and stays a conflict`() =
        runTest(timeout = timeout) {
            val failure = failureOf(DUPLICATE_PAYMENT, 409) as? PayInException.ServiceError

            assertEquals(PayabliErrorType.CONFLICT, failure?.type)
            assertEquals("101-first", failure?.failure?.paymentTransId)
        }

    @Test
    fun `a repeated key's conflict names nothing, and keeps the conflict it was`() =
        runTest(timeout = timeout) {
            val failure = failureOf("Duplicated idempotencyKey", 409)

            // The idempotency check's plain-text refusal, which the flow tells apart from a payment's conflict.
            assertTrue("$failure", failure is PayInKeyRefusal)
            assertEquals(PayabliErrorType.CONFLICT, (failure as com.payabli.sdk.core.model.PayabliException).type)
        }

    @Test
    fun `a repeated key reports the 409 it was answered with and no code`() =
        runTest(timeout = timeout) {
            val failure = failureOf("Duplicated idempotencyKey", 409) as? PayabliException

            assertTrue("$failure", failure is PayInKeyRefusal)
            assertEquals(409, failure?.httpStatus)
            assertNull(failure?.rawCode)
        }

    @Test
    fun `an answer that cannot be read still names its transaction`() =
        runTest(timeout = timeout) {
            // A malformed sibling field fails the envelope, and must not take the identifier with it.
            val body = """{"code":"A0000","data":{"paymentTransId":"101-abc","transStatus":"settled"}}"""

            val failure = failureOf(body, 200) as? PayInException.Undecodable

            assertEquals("101-abc", failure?.paymentTransId)
        }

    @Test
    fun `a code family this SDK does not know is not a decline either`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering("""{"code":"X9999","reason":"Something else"}""")

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                    .exceptionOrNull()

            assertTrue(failure is PayInException.ServiceError)
        }

    @Test
    fun `an approval on a 201 is still an approval`() =
        runTest(timeout = timeout) {
            // The service returns Created for a v2 success unless its own table says otherwise, so a client
            // asserting 200 would refuse the ordinary case.
            val transport = FakePayInTransport.answering(approved, statusCode = 201)

            val result = MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest())

            assertEquals("A0000", result.code)
        }

    @Test
    fun `a 2xx that will not decode is undecodable, not a refusal`() =
        runTest(timeout = timeout) {
            // "The service said no" and "this SDK cannot read what the service said" call for different
            // actions, and collapsing them reports an integration fault to a payer as a decline.
            listOf("{}", "<html>502</html>", """{"reason":"no code here"}""").forEach { body ->
                val transport = FakePayInTransport.answering(body)
                val failure =
                    runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                        .exceptionOrNull()

                assertTrue(body, failure is PayInException.Undecodable)
                assertEquals(body, PayabliErrorType.DECODING_ERROR, (failure as PayInException).type)
            }
        }

    @Test
    fun `an answer that will not decode reports its status and no code`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering("<html>502</html>", statusCode = 202)

            val failure: PayabliException? =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                    .exceptionOrNull() as? PayabliException

            assertTrue("$failure", failure is PayInException.Undecodable)
            assertEquals(202, failure?.httpStatus)
            assertNull(failure?.rawCode)
        }

    @Test
    fun `a 401 reaches the caller as an expired token, whatever the body says`() =
        runTest(timeout = timeout) {
            // Behind a session this never runs: the authenticated transport consumes a 401, refreshes, replays,
            // and throws on the second one rather than returning it. What a bare transport does with a 401 is
            // asserted here so the mapping is not mistaken for something this client decides.
            val transport = FakePayInTransport.answering("", statusCode = 401)

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                    .exceptionOrNull()

            assertEquals(
                PayabliErrorType.TOKEN_EXPIRED,
                (failure as? com.payabli.sdk.core.model.PayabliException)?.type,
            )
        }

    /** Plain text, an empty body and JSON that is not an object are the idempotency check refusing the key. */
    @Test
    fun `a 409 whose body is not a JSON object is the key refused`() =
        runTest(timeout = timeout) {
            for (body in listOf("Duplicated idempotencyKey: key-1", "", "[]", "\"Duplicated\"")) {
                val transport = FakePayInTransport.answering(body, statusCode = 409)

                val failure =
                    runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                        .exceptionOrNull()

                assertTrue("$failure", failure is PayInKeyRefusal)
            }
        }

    /**
     * A JSON 409 that names no earlier payment is the key refused too, and so is a 422, which answers a key resent
     * under a different request.
     */
    @Test
    fun `a 409 naming no earlier payment, and any 422, is the key refused`() =
        runTest(timeout = timeout) {
            val bodies =
                listOf(
                    409 to """{"code":"IDEMPOTENCY_IN_PROGRESS","reason":"Still running"}""",
                    409 to "{}",
                    409 to """{"isSuccess":false,"responseData":{"referenceId":"   "}}""",
                    409 to """{"isSuccess":false,"responseData":{"referenceId":101}}""",
                    409 to """{"isSuccess":false,"responseData":"101-first"}""",
                    // The earlier payment is named under `responseData.referenceId` and nowhere else.
                    409 to """{"code":"E0409","data":{"paymentTransId":"101-first"}}""",
                    422 to """{"code":"IDEMPOTENCY_KEY_REUSED","reason":"Different request"}""",
                    422 to "",
                )
            for ((status, body) in bodies) {
                val transport = FakePayInTransport.answering(body, statusCode = status)

                val failure =
                    runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                        .exceptionOrNull()

                assertTrue("$status $body: $failure", failure is PayInKeyRefusal)
                assertEquals("$status $body", status, (failure as PayabliException).httpStatus)
            }
        }

    @Test
    fun `a refused key carries the answer a new key would have been given`() =
        runTest(timeout = timeout) {
            val inProgress = failureOf("""{"code":"IDEMPOTENCY_IN_PROGRESS"}""", 409) as PayInKeyRefusal
            val reused = failureOf("""{"code":"IDEMPOTENCY_KEY_REUSED"}""", 422) as PayInKeyRefusal
            val named = failureOf("""{"code":"E0409","data":{"paymentTransId":"101-first"}}""", 409) as PayInKeyRefusal

            assertEquals(PayabliErrorType.CONFLICT, inProgress.answer.type)
            assertEquals("IDEMPOTENCY_IN_PROGRESS", inProgress.answer.rawCode)
            assertEquals(PayabliErrorType.UNKNOWN, reused.answer.type)
            assertEquals(422, reused.answer.httpStatus)
            assertEquals("101-first", (named.answer as? PayInException.ServiceError)?.failure?.paymentTransId)
        }

    /** A body naming the earlier payment is the duplicate-payment refusal, whatever its other fields are called. */
    @Test
    fun `a 409 naming the earlier payment stays a conflict`() =
        runTest(timeout = timeout) {
            for (field in listOf("isSuccess", "IsSuccess", "issuccess", "message")) {
                val duplicate =
                    """{"$field":false,"responseText":"Duplicated","responseData":{"referenceId":"101-abc"}}"""
                val transport = FakePayInTransport.answering(duplicate, statusCode = 409)

                val failure =
                    runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                        .exceptionOrNull()

                assertFalse("$field: $failure", failure is PayInKeyRefusal)
                assertEquals(PayabliErrorType.CONFLICT, (failure as com.payabli.sdk.core.model.PayabliException).type)
            }
        }

    @Test
    fun `a 409 naming a transaction keeps the older body's code beside it`() =
        runTest(timeout = timeout) {
            val duplicate = """{"isSuccess":false,"responseCode":9005,"responseData":{"referenceId":"101-first"}}"""
            val transport = FakePayInTransport.answering(duplicate, statusCode = 409)

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                    .exceptionOrNull() as? com.payabli.sdk.core.model.PayabliException

            assertTrue("$failure", failure is PayInException.ServiceError)
            assertEquals("101-first", (failure as PayInException.ServiceError).failure.paymentTransId)
            assertEquals(409, failure.httpStatus)
            assertEquals("9005", failure.rawCode)
        }

    @Test
    fun `a 5xx naming a transaction keeps its code when another field will not decode`() =
        runTest(timeout = timeout) {
            val body = """{"code":"E0001","title":{},"data":{"paymentTransId":"101-abc"}}"""

            val failure = failureOf(body, 503) as? PayInException.ServiceError

            assertEquals("101-abc", failure?.failure?.paymentTransId)
            assertEquals("E0001", failure?.rawCode)
        }

    @Test
    fun `the body bytes are overwritten once the call returns`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)

            MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest())

            // The same array the client handed the transport, which it wipes afterwards rather than before:
            // credential recovery may replay the request inside the transport and needs the bytes intact.
            assertTrue(transport.bodyReference!!.all { it == 0.toByte() })
        }

    @Test
    fun `the body bytes are overwritten when the transport throws`() =
        runTest(timeout = timeout) {
            // The wipe lives in a finally, and a test that only ever sees a successful response would pass
            // just as well if it did not.
            val transport = FakePayInTransport.failingWith(java.io.IOException("connection reset"))

            val failure =
                runCatching { MoneyInClient(transport, RecordingSdkLogger()).capture("e", cardRequest()) }
                    .exceptionOrNull()

            assertTrue(failure is java.io.IOException)
            assertTrue(transport.bodyReference!!.all { it == 0.toByte() })
        }

    @Test
    fun `a host's own billing ZIP is sent trimmed, and not held to five digits`() =
        runTest(timeout = timeout) {
            val request =
                PayInRequest(
                    paymentMethod = PayInPaymentMethod.Card(testCard()),
                    options =
                        PayInTransactionOptions(
                            paymentDetails = testDetails(),
                            customerData = PayInCustomerData(billingZip = " 90001-1234 "),
                        ),
                )
            val calls: Map<String, suspend (MoneyInClient) -> Unit> =
                mapOf(
                    "capture" to { it.capture("merchant-entry", request) },
                    "authorize" to { it.authorize("merchant-entry", request) },
                )

            calls.forEach { (call, send) ->
                val transport = FakePayInTransport.answering(approved)
                send(MoneyInClient(transport, RecordingSdkLogger()))

                assertEquals(call, 1, transport.count)
                assertTrue(call, transport.bodyText().contains(""""billingZip":"90001-1234""""))
            }
        }

    @Test
    fun `a capture sends the customer block under the names the service reads`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(approved)
            val request =
                PayInRequest(
                    paymentMethod = PayInPaymentMethod.Card(testCard()),
                    options =
                        PayInTransactionOptions(
                            paymentDetails = testDetails(fee = "1.50", surcharge = "0.3"),
                            customerData =
                                PayInCustomerData(
                                    firstName = "Test",
                                    lastName = "User",
                                    billingEmail = "test@example.com",
                                    billingAddress1 = "123 Test St",
                                    billingCity = "Test City",
                                    billingState = "CA",
                                    billingZip = "90001",
                                    billingCountry = "US",
                                    // Blank is the same statement as absent, and the service defaults some.
                                    company = "  ",
                                    additionalData = mapOf("invoice" to "INV-1"),
                                ),
                            orderId = "order-1",
                            orderDescription = "Two things",
                            ipAddress = "203.0.113.4",
                            subscriptionId = 9L,
                        ),
                )

            MoneyInClient(transport, RecordingSdkLogger()).capture("merchant-entry", request)

            val body = transport.bodyText()
            assertTrue(body, body.contains(""""firstName":"Test""""))
            assertTrue(body, body.contains(""""billingEmail":"test@example.com""""))
            assertTrue(body, body.contains(""""billingZip":"90001""""))
            assertTrue(body, body.contains(""""additionalData":{"invoice":"INV-1"}"""))
            // Lower case, which is the service's spelling for this one.
            assertTrue(body, body.contains(""""ipaddress":"203.0.113.4""""))
            assertTrue(body, body.contains(""""orderDescription":"Two things""""))
            assertTrue(body, body.contains(""""subscriptionId":9"""))
            assertTrue(body, body.contains(""""serviceFee":1.50"""))
            assertTrue(body, body.contains(""""surchargeFee":0.30"""))
            assertFalse(body, body.contains("company"))
        }

    @Test
    fun `nothing sensitive reaches a log record`() =
        runTest(timeout = timeout) {
            val logger = RecordingSdkLogger()

            MoneyInClient(FakePayInTransport.answering(approved), logger).capture("e", cardRequest())

            val written = logger.everythingWritten()
            listOf(TEST_PAN, TEST_SECURITY_CODE, TEST_EXPIRY_WIRE, "Integration Test").forEach { value ->
                assertFalse(value, written.contains(value))
            }
        }

    @Test
    fun `a refusal's reason is not logged either`() =
        runTest(timeout = timeout) {
            // A refusal message can quote what was submitted, so the reason is neither shown nor
            // logged.
            val echoing = "Card 4111111111111111 was refused"
            val declined = """{"code":"D0001","reason":"$echoing"}"""
            val logger = RecordingSdkLogger()

            runCatching { MoneyInClient(FakePayInTransport.answering(declined), logger).capture("e", cardRequest()) }

            assertFalse(logger.everythingWritten().contains("4111111111111111"))
        }
}
