package com.payabli.sdk.payin.client

import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.core.model.PayabliException
import com.payabli.sdk.core.model.PayabliValidationException
import com.payabli.sdk.payin.model.PayInCustomerData
import com.payabli.sdk.payin.model.PayInException
import com.payabli.sdk.payin.model.PayInInstrument
import com.payabli.sdk.payin.model.PayInStoreOptions
import com.payabli.sdk.payin.model.PayInStoredMethodType
import com.payabli.sdk.payin.model.PayInVendorData
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Storing a method, on the older envelope.
 */
class TokenStorageClientTest {
    private val timeout = 5.seconds

    private val stored =
        """
        {"isSuccess":true,"responseText":"Success",
         "responseData":{"referenceId":"tok-77","methodReferenceId":"65960bf4-46ea-42dd-ac89-250b181b3584-225810","customerId":88,
                         "resultCode":1,"resultText":"Approved"}}
        """.trimIndent()

    @Test
    fun `storing a card round-trips`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(stored)

            val result =
                TokenStorageClient(transport, RecordingSdkLogger())
                    .storeMethod("merchant-entry", PayInInstrument.Card(testCard()))

            assertEquals("/api/TokenStorage/add", transport.request?.path)
            // No header of its own: this call contributes none, and the chain adds the rest.
            assertTrue(
                transport.request
                    ?.headers
                    .orEmpty()
                    .isEmpty(),
            )
            val body = transport.bodyText()
            assertTrue(body, body.contains(""""cardnumber":"$TEST_PAN""""))
            assertTrue(body, body.contains(""""cardHolder":"Integration Test""""))
            assertTrue(body, body.contains(""""entryPoint":"merchant-entry""""))

            assertEquals("tok-77", result.storedMethodId)
            assertEquals("65960bf4-46ea-42dd-ac89-250b181b3584-225810", result.methodReferenceId)
            assertEquals(88L, result.customerId)
            assertEquals(PayInStoredMethodType.Card, result.method)
        }

    @Test
    fun `storing a bank account round-trips`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(stored)

            val result =
                TokenStorageClient(transport, RecordingSdkLogger())
                    .storeMethod("e", PayInInstrument.BankAccount(testAccount()))

            assertTrue(transport.bodyText().contains(""""achAccount":"$TEST_ACCOUNT""""))
            assertEquals("tok-77", result.storedMethodId)
            assertEquals(PayInStoredMethodType.BankAccount, result.method)
        }

    @Test
    fun `the four store flags are sent only when set`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(stored)

            TokenStorageClient(transport, RecordingSdkLogger()).storeMethod(
                "e",
                PayInInstrument.Card(testCard()),
                PayInStoreOptions(
                    achValidation = true,
                    createAnonymous = false,
                    forceCustomerCreation = true,
                    temporary = true,
                ),
            )

            // All four, since the name says four and an unset one is a spelling nothing checks.
            assertEquals(
                listOf(
                    "achValidation" to "true",
                    "createAnonymous" to "false",
                    "forceCustomerCreation" to "true",
                    "temporary" to "true",
                ),
                transport.request?.query,
            )
        }

    @Test
    fun `no idempotency key is sent, because nothing reads one here`() =
        runTest(timeout = timeout) {
            // The service's idempotency middleware covers the MoneyIn paths only, so a key on this route is
            // read by nobody and the option does not exist.
            val transport = FakePayInTransport.answering(stored)

            TokenStorageClient(transport, RecordingSdkLogger()).storeMethod("e", PayInInstrument.Card(testCard()))

            assertFalse(
                transport.request
                    ?.headers
                    .orEmpty()
                    .containsKey("idempotencyKey"),
            )
        }

    @Test
    fun `a refusal behind a 200 is a refusal`() =
        runTest(timeout = timeout) {
            // This route reports failure as isSuccess false with the status still 200. A client that read only
            // the status would report a stored method that was never stored.
            val refused =
                """
                {"isSuccess":false,"responseText":"Declined",
                 "responseData":{"resultCode":2,"resultText":"Card not supported"}}
                """.trimIndent()
            val transport = FakePayInTransport.answering(refused)

            val failure =
                runCatching {
                    TokenStorageClient(transport, RecordingSdkLogger())
                        .storeMethod("e", PayInInstrument.Card(testCard()))
                }.exceptionOrNull()

            assertTrue(failure is PayInException.Refused)
            assertEquals("Card not supported", (failure as PayInException.Refused).failure.reason)
            // The route answers one result code for every refusal, which names no condition.
            assertNull(failure.failure.code)
            val root: PayabliException = failure
            assertNull(root.rawCode)
            assertEquals(200, root.httpStatus)
        }

    @Test
    fun `an explicit refusal wins over a contradictory result code`() =
        runTest(timeout = timeout) {
            // The service saying no and its own payload saying approved is a contradiction, and the refusal is
            // the half that must not be overridden.
            val body =
                """{"isSuccess":false,"responseData":{"referenceId":"tok-1","resultCode":1,"resultText":"Approved"}}"""
            val transport = FakePayInTransport.answering(body)

            val failure =
                runCatching {
                    TokenStorageClient(transport, RecordingSdkLogger())
                        .storeMethod("e", PayInInstrument.Card(testCard()))
                }.exceptionOrNull()

            assertTrue(failure is PayInException.Refused)
        }

    @Test
    fun `a result code of one approves even when isSuccess is absent`() =
        runTest(timeout = timeout) {
            val body = """{"responseData":{"referenceId":"tok-9","resultCode":1}}"""
            val transport = FakePayInTransport.answering(body)

            val result =
                TokenStorageClient(transport, RecordingSdkLogger()).storeMethod("e", PayInInstrument.Card(testCard()))

            assertEquals("tok-9", result.storedMethodId)
        }

    @Test
    fun `a 200 that claims nothing is a refusal rather than a stored method`() =
        runTest(timeout = timeout) {
            // `{}` leaves isSuccess null and carries no result code. Reading that as success would report an
            // identifier-less stored method as a success the service never sent.
            val transport = FakePayInTransport.answering("{}")

            val failure =
                runCatching {
                    TokenStorageClient(transport, RecordingSdkLogger())
                        .storeMethod("e", PayInInstrument.Card(testCard()))
                }.exceptionOrNull()

            assertTrue(failure is PayInException.Refused)
        }

    @Test
    fun `a success carrying no identifier is undecodable, not a stored method`() =
        runTest(timeout = timeout) {
            // A stored method exists to be charged later. Reporting one with no identifier hands a caller a
            // token it does not have, which fails at the next transaction rather than here.
            listOf(
                """{"isSuccess":true,"responseText":"Success"}""",
                """{"isSuccess":true,"responseData":{"resultCode":1}}""",
                """{"isSuccess":true,"responseData":{"referenceId":"  ","resultCode":1}}""",
            ).forEach { body ->
                val transport = FakePayInTransport.answering(body)

                val failure =
                    runCatching {
                        TokenStorageClient(transport, RecordingSdkLogger())
                            .storeMethod("e", PayInInstrument.Card(testCard()))
                    }.exceptionOrNull()

                assertTrue(body, failure is PayInException.Undecodable)
            }
        }

    @Test
    fun `a body that will not decode is undecodable`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering("<html>bad gateway</html>")

            val failure =
                runCatching {
                    TokenStorageClient(transport, RecordingSdkLogger())
                        .storeMethod("e", PayInInstrument.Card(testCard()))
                }.exceptionOrNull()

            assertTrue(failure is PayInException.Undecodable)
            assertEquals(PayabliErrorType.DECODING_ERROR, (failure as PayInException).type)
        }

    @Test
    fun `an answer that will not decode reports its status and no code`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering("<html>bad gateway</html>", statusCode = 202)

            val failure =
                runCatching {
                    TokenStorageClient(transport, RecordingSdkLogger())
                        .storeMethod("e", PayInInstrument.Card(testCard()))
                }.exceptionOrNull() as? PayabliException

            assertTrue("$failure", failure is PayInException.Undecodable)
            assertEquals(202, failure?.httpStatus)
            assertNull(failure?.rawCode)
        }

    @Test
    fun `a payer the store refuses is a decline carrying the 400 and its code`() =
        runTest(timeout = timeout) {
            val transport =
                FakePayInTransport.answering(
                    """{"isSuccess":false,"responseText":"Blocked","responseCode":9005}""",
                    statusCode = 400,
                )

            val failure =
                runCatching {
                    TokenStorageClient(transport, RecordingSdkLogger())
                        .storeMethod("e", PayInInstrument.Card(testCard()))
                }.exceptionOrNull()

            assertTrue(failure.toString(), failure is PayInException.Refused)
            failure as PayabliException
            assertEquals(PayabliErrorType.PAYMENT_DECLINED, failure.type)
            assertEquals(400, failure.httpStatus)
            assertEquals("9005", failure.rawCode)
        }

    @Test
    fun `any other refusal in the older envelope stays a validation error carrying its responseCode`() =
        runTest(timeout = timeout) {
            val transport =
                FakePayInTransport.answering(
                    """{"isSuccess":false,"responseText":"Invalid","responseCode":1002}""",
                    statusCode = 400,
                )

            val failure =
                runCatching {
                    TokenStorageClient(transport, RecordingSdkLogger())
                        .storeMethod("e", PayInInstrument.Card(testCard()))
                }.exceptionOrNull() as? PayabliException

            assertEquals(PayabliErrorType.VALIDATION_ERROR, failure?.type)
            assertEquals(400, failure?.httpStatus)
            assertEquals("1002", failure?.rawCode)
        }

    @Test
    fun `a transport failure keeps its own classification`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering("""{"title":"Server error"}""", statusCode = 500)

            val failure =
                runCatching {
                    TokenStorageClient(transport, RecordingSdkLogger())
                        .storeMethod("e", PayInInstrument.Card(testCard()))
                }.exceptionOrNull()

            assertEquals(PayabliErrorType.SERVER_ERROR, (failure as? com.payabli.sdk.core.model.PayabliException)?.type)
        }

    @Test
    fun `the body bytes are overwritten once the call returns`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(stored)

            TokenStorageClient(transport, RecordingSdkLogger()).storeMethod("e", PayInInstrument.Card(testCard()))

            assertTrue(transport.bodyReference!!.all { it == 0.toByte() })
        }

    @Test
    fun `the body bytes are overwritten when the transport throws`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.failingWith(java.io.IOException("connection reset"))

            runCatching {
                TokenStorageClient(transport, RecordingSdkLogger())
                    .storeMethod("e", PayInInstrument.Card(testCard()))
            }

            assertTrue(transport.bodyReference!!.all { it == 0.toByte() })
        }

    @Test
    fun `storing sends the customer and vendor blocks`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(stored)
            val options =
                PayInStoreOptions(
                    customerData = PayInCustomerData(firstName = "Test", lastName = "User", customerNumber = "C-1"),
                    vendorData = PayInVendorData(vendorNumber = "V-1", name = "A Vendor", email = "v@example.com"),
                    methodDescription = "Main card",
                    fallbackAuth = true,
                    fallbackAuthAmount = 100,
                    source = "mobile",
                )

            TokenStorageClient(transport, RecordingSdkLogger())
                .storeMethod("merchant-entry", PayInInstrument.Card(testCard()), options)

            val body = transport.bodyText()
            assertTrue(body, body.contains(""""firstName":"Test""""))
            assertTrue(body, body.contains(""""customerNumber":"C-1""""))
            assertTrue(body, body.contains(""""vendorNumber":"V-1""""))
            assertTrue(body, body.contains(""""name":"A Vendor""""))
            assertTrue(body, body.contains(""""methodDescription":"Main card""""))
            assertTrue(body, body.contains(""""fallbackAuth":true"""))
            assertTrue(body, body.contains(""""fallbackAuthAmount":100"""))
        }

    @Test
    fun `a host's own billing ZIP is stored trimmed, and not held to five digits`() =
        runTest(timeout = timeout) {
            val transport = FakePayInTransport.answering(stored)

            TokenStorageClient(transport, RecordingSdkLogger())
                .storeMethod(
                    "merchant-entry",
                    PayInInstrument.Card(testCard()),
                    PayInStoreOptions(customerData = PayInCustomerData(billingZip = " 90001-1234 ")),
                )

            assertEquals(1, transport.count)
            assertTrue(transport.bodyText().contains(""""billingZip":"90001-1234""""))
        }

    @Test
    fun `a stored method's description is sent trimmed, and a blank one not at all`() =
        runTest(timeout = timeout) {
            val trimmed = FakePayInTransport.answering(stored)
            TokenStorageClient(trimmed, RecordingSdkLogger())
                .storeMethod(
                    "merchant-entry",
                    PayInInstrument.Card(testCard()),
                    PayInStoreOptions(methodDescription = " Main card "),
                )
            assertTrue(trimmed.bodyText(), trimmed.bodyText().contains(""""methodDescription":"Main card""""))

            val blank = FakePayInTransport.answering(stored)
            TokenStorageClient(blank, RecordingSdkLogger())
                .storeMethod(
                    "merchant-entry",
                    PayInInstrument.Card(testCard()),
                    PayInStoreOptions(methodDescription = "   "),
                )
            assertTrue(blank.bodyText(), !blank.bodyText().contains("methodDescription"))
        }

    @Test
    fun `nothing sensitive reaches a log record`() =
        runTest(timeout = timeout) {
            val logger = RecordingSdkLogger()

            TokenStorageClient(FakePayInTransport.answering(stored), logger)
                .storeMethod("e", PayInInstrument.Card(testCard()))

            val written = logger.everythingWritten()
            listOf(TEST_PAN, TEST_SECURITY_CODE, "Integration Test").forEach { value ->
                assertFalse(value, written.contains(value))
            }
        }

    @Test
    fun `a 400 from the store keeps the route's text in the validation error's detail`() =
        runTest(timeout = timeout) {
            // The store route refuses a request with no field map, so its text is the only explanation a
            // developer gets.
            val transport =
                FakePayInTransport.answering(
                    """{"isSuccess":false,"responseText":"Customer and vendor can't both be sent"}""",
                    statusCode = 400,
                )

            val failure =
                runCatching {
                    TokenStorageClient(transport, RecordingSdkLogger())
                        .storeMethod("e", PayInInstrument.Card(testCard()))
                }.exceptionOrNull()

            val validation = failure as PayabliValidationException
            assertEquals(400, validation.httpStatus)
            assertEquals("Customer and vendor can't both be sent", validation.detail)
            assertEquals(PayabliValidationException.DEFAULT_REASON, validation.reason)
        }

    @Test
    fun `a 400 that already carries a detail keeps it`() =
        runTest(timeout = timeout) {
            val transport =
                FakePayInTransport.answering(
                    """{"title":"Bad request","detail":"the problem's own detail","responseText":"other"}""",
                    statusCode = 400,
                )

            val failure =
                runCatching {
                    TokenStorageClient(transport, RecordingSdkLogger())
                        .storeMethod("e", PayInInstrument.Card(testCard()))
                }.exceptionOrNull()

            assertEquals("the problem's own detail", (failure as PayabliValidationException).detail)
        }
}
