package com.payabli.sdk.payin.client

import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.payin.model.PayInCardData
import com.payabli.sdk.payin.model.PayInException
import com.payabli.sdk.payin.model.PayInInstrument
import com.payabli.sdk.payin.model.PayInPaymentDetails
import com.payabli.sdk.payin.model.PayInPaymentMethod
import com.payabli.sdk.payin.model.PayInRequest
import com.payabli.sdk.payin.model.PayInTransactionOptions
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.math.BigDecimal
import kotlin.time.Duration.Companion.seconds

/**
 * Every call that sends a card refuses a postal code that is not five digits, before the transport sees a
 * request, and sends an accepted one as the five digits it checked.
 */
class PayInPostalCodeRefusalTest {
    private val timeout = 10.seconds

    private fun card(postalCode: String) =
        PayInCardData(
            cardNumber = TEST_PAN,
            expiryMonth = TEST_EXPIRY.month,
            expiryYear = TEST_EXPIRY.year,
            securityCode = TEST_SECURITY_CODE,
            holderName = "Integration Test",
            postalCode = postalCode,
        )

    private fun request(card: PayInCardData) =
        PayInRequest(
            paymentMethod = PayInPaymentMethod.Card(card),
            options = PayInTransactionOptions(PayInPaymentDetails(totalAmount = BigDecimal("10.00"))),
        )

    /** Each call that sends a card, against [transport]. */
    private fun calls(transport: FakePayInTransport): Map<String, suspend (PayInCardData) -> Unit> =
        mapOf(
            "capture" to { card -> MoneyInClient(transport, RecordingSdkLogger()).capture("e", request(card)) },
            "authorize" to { card -> MoneyInClient(transport, RecordingSdkLogger()).authorize("e", request(card)) },
            "storeMethod" to { card ->
                TokenStorageClient(transport, RecordingSdkLogger()).storeMethod("e", PayInInstrument.Card(card))
            },
        )

    @Test
    fun `a postal code that is not five digits is refused at the postal code field, before anything is sent`() =
        runTest(timeout = timeout) {
            val refused =
                listOf(
                    "2203",
                    "220391",
                    "220391234",
                    "2203a",
                    "22039-1234",
                    "220 39",
                    "２２０３９",
                    "+2203",
                    "22039\",\"cardnumber\":\"4111",
                    "22039\u0085",
                    "1".repeat(10_000),
                )

            refused.forEach { postalCode ->
                val label = postalCode.take(24)
                val transport = FakePayInTransport.failingWith(IOException("not expected to be reached"))
                calls(transport).forEach { (call, send) ->
                    val failure = runCatching { send(card(postalCode)) }.exceptionOrNull()

                    assertTrue("$call, $label: $failure", failure is PayInException.InvalidInput)
                    val invalid = failure as PayInException.InvalidInput
                    assertEquals("$call, $label", "paymentMethod.cardzip", invalid.field)
                    assertEquals("$call, $label", PayabliErrorType.VALIDATION_ERROR, invalid.type)
                    assertEquals("$call, $label", 1016, invalid.type.code)
                    assertEquals("$call, $label", "The postal code is not five digits", invalid.reason)
                    assertFalse(
                        "$call, $label: the reason quotes the value",
                        invalid.reason.contains(postalCode.trim()),
                    )
                    assertEquals("$call, $label reached the transport", 0, transport.count)
                }
            }
        }

    @Test
    fun `an accepted postal code is sent as the five digits that were checked`() =
        runTest(timeout = timeout) {
            val accepted =
                mapOf(
                    "22039" to "22039",
                    "00501" to "00501",
                    " 22039 " to "22039",
                    "\t22039\r\n" to "22039",
                    // Kotlin's trim removes U+001F, which is not a digit, so it is checked and sent as trimmed.
                    "\u001F22039" to "22039",
                )

            accepted.forEach { (postalCode, sent) ->
                listOf("capture", "authorize", "storeMethod").forEach { call ->
                    val transport = FakePayInTransport.failingWith(IOException("sent"))
                    val failure = runCatching { calls(transport).getValue(call)(card(postalCode)) }.exceptionOrNull()

                    assertFalse("$call, ${postalCode.trim()}: $failure", failure is PayInException.InvalidInput)
                    assertEquals("$call, ${postalCode.trim()} did not send", 1, transport.count)
                    assertTrue(
                        "$call, ${postalCode.trim()}: ${transport.bodyText().substringAfter("cardzip").take(12)}",
                        transport.bodyText().contains("\"cardzip\":\"$sent\""),
                    )
                }
            }
        }
}
