package com.payabli.sdk.taptopay.adapters.platform

import com.fiserv.commercehub.ttp.provider.exception.FSSDKInternalSDKException
import com.fiserv.commercehub.ttp.provider.model.Error
import com.fiserv.commercehub.ttp.provider.model.GatewayResponse
import com.fiserv.commercehub.ttp.provider.model.TransactionProcessingDetails
import com.fiserv.commercehub.ttp.provider.model.VoidResponse
import com.payabli.sdk.taptopay.adapters.CardReaderFailure
import com.payabli.sdk.taptopay.adapters.ChargeRecord
import com.payabli.sdk.taptopay.adapters.ReaderCharge
import com.payabli.sdk.taptopay.adapters.ReaderFailureKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import kotlin.time.Duration.Companion.seconds

private val TEST_TIMEOUT = 5.seconds

/** The text the pinned vendor version reports for a request whose answer did not arrive in time. */
private const val TIMED_OUT = "timeout"

/** What the same version reports for a connection dropped before an answer. */
private const val DROPPED = "stream was reset: INTERNAL_ERROR"

/**
 * A processor request that times out is cancelled by the charge's own ids, and what the cancel ends in is
 * what the read ends in. The vendor texts are copied from the pinned version as measured on a handset; a
 * version bump re-reads them.
 */
class TimeoutReversalTest {
    private val charged = ChargeRecord(gatewayResponse = null, paymentReceipt = null, cardNetwork = "VISA")

    @Test
    fun `a charge that answers is returned and cancels nothing`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0

            val record = reversingTimeout(charge = { charged }, cancel = { cancels++.let { voided() } })

            assertSame(charged, record)
            assertEquals(0, cancels)
        }

    @Test
    fun `a timed-out charge is cancelled once and answers with the cancel`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0

            val record =
                reversingTimeout(charge = { throw FSSDKInternalSDKException(TIMED_OUT) }, cancel = {
                    cancels++
                    voided()
                })

            assertEquals(1, cancels)
            assertEquals("VOIDED", record.gatewayResponse?.transactionState)
            assertEquals("cancel-ref", record.gatewayResponse?.transactionProcessingDetails?.transactionId)
        }

    @Test
    fun `a cancel that times out is sent again until one answers`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0

            val record =
                reversingTimeout(charge = { throw FSSDKInternalSDKException(TIMED_OUT) }, cancel = {
                    cancels++
                    if (cancels < 3) throw FSSDKInternalSDKException(TIMED_OUT)
                    voided()
                })

            assertEquals(3, cancels)
            assertEquals("VOIDED", record.gatewayResponse?.transactionState)
        }

    @Test
    fun `three timed-out cancels end the read as timed out`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0

            val failure =
                failureOf {
                    reversingTimeout(charge = { throw FSSDKInternalSDKException(TIMED_OUT) }, cancel = {
                        cancels++
                        throw FSSDKInternalSDKException(TIMED_OUT)
                    })
                }

            assertEquals(3, cancels)
            assertTimedOut(failure)
        }

    @Test
    fun `a refused cancel is not sent again and ends the read as timed out`() =
        runTest(timeout = TEST_TIMEOUT) {
            // A refusal reaches here as a parsed answer carrying an error list and no state.
            var cancels = 0

            val failure =
                failureOf {
                    reversingTimeout(charge = { throw FSSDKInternalSDKException(TIMED_OUT) }, cancel = {
                        cancels++
                        refused()
                    })
                }

            assertEquals(1, cancels)
            assertTimedOut(failure)
        }

    @Test
    fun `a cancel answering a state other than voided is not a reversal`() =
        runTest(timeout = TEST_TIMEOUT) {
            // A cancel naming a charge the processor never received answers FAILED.
            for (answer in listOf(voidResponse("FAILED", errors = null), voidResponse(null, errors = emptyList()))) {
                val failure =
                    failureOf {
                        reversingTimeout(charge = { throw FSSDKInternalSDKException(TIMED_OUT) }, cancel = { answer })
                    }
                assertTimedOut(failure)
            }
        }

    @Test
    fun `a cancel failing for another reason is not sent again`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0

            val failure =
                failureOf {
                    reversingTimeout(charge = { throw FSSDKInternalSDKException(TIMED_OUT) }, cancel = {
                        cancels++
                        throw FSSDKInternalSDKException(DROPPED)
                    })
                }

            assertEquals(1, cancels)
            assertTimedOut(failure)
        }

    @Test
    fun `a charge failing for another reason sends no cancel and passes the failure on`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0
            val dropped = FSSDKInternalSDKException(DROPPED)

            val failure =
                failureOf { reversingTimeout(charge = { throw dropped }, cancel = { cancels++.let { voided() } }) }

            assertEquals(0, cancels)
            assertSame(dropped, failure)
        }

    @Test
    fun `the session-ended texts still land as an unusable session`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0
            val ended =
                FSSDKInternalSDKException("Session expired. Please activate the session using initializeSession")

            val failure =
                failureOf {
                    mappingFailures {
                        reversingTimeout(
                            charge = { throw ended },
                            cancel = { cancels++.let { voided() } },
                        )
                    }
                }

            assertEquals(0, cancels)
            assertEquals(ReaderFailureKind.SESSION_UNUSABLE, (failure as CardReaderFailure).kind)
        }

    @Test
    fun `a caller withdrawing during the cancel does not stop it`() =
        runTest(timeout = TEST_TIMEOUT) {
            // Once the card is read, the processor request and the reversal it starts run to the end.
            val answer = CompletableDeferred<Unit>()
            var finished = false
            val caller =
                launch {
                    reversingTimeout(charge = { throw FSSDKInternalSDKException(TIMED_OUT) }, cancel = {
                        answer.await()
                        finished = true
                        voided()
                    })
                }
            runCurrent()

            caller.cancel()
            answer.complete(Unit)
            caller.join()

            assertTrue("the cancel was abandoned with its caller", finished)
        }

    @Test
    fun `the cancel names the charge by its own ids`() {
        val charge =
            ReaderCharge(amount = BigDecimal("1.50"), merchantTransactionId = "32-txn", merchantOrderId = "32-order")

        val reference = charge.cancelReference()

        assertEquals("32-txn", reference.referenceMerchantTransactionId)
        assertEquals("32-order", reference.referenceMerchantOrderId)
        assertNull(reference.referenceTransactionId)
        assertNull(reference.referenceOrderId)
    }

    private fun voided(): VoidResponse = voidResponse("VOIDED", errors = null)

    private fun refused(): VoidResponse =
        voidResponse(
            null,
            errors = listOf(Error("APIM", null, null, "ApiKey and/or Authentication supplied are invalid.", null)),
        )

    private fun voidResponse(
        state: String?,
        errors: List<Error>?,
    ): VoidResponse =
        VoidResponse(
            gatewayResponse =
                GatewayResponse(
                    transactionType = "CANCEL",
                    transactionState = state,
                    transactionProcessingDetails =
                        TransactionProcessingDetails(
                            clientRequestId = "cancel-request",
                            transactionId = "cancel-ref",
                        ),
                ),
            transactionDetails = null,
            source = null,
            merchantDetails = null,
            paymentReceipt = null,
            transactionBatch = null,
            networkDetails = null,
            storedCredentials = null,
            additionalDataCommon = null,
            error = errors,
        )

    private suspend fun failureOf(block: suspend () -> Any?): Throwable? = runCatching { block() }.exceptionOrNull()

    private fun assertTimedOut(failure: Throwable?) {
        assertTrue(failure.toString(), failure is CardReaderFailure)
        failure as CardReaderFailure
        assertEquals(ReaderFailureKind.TIMED_OUT, failure.kind)
        assertNull("the vendor's failure travelled with the read's", failure.cause)
        assertNull(failure.code)
    }
}
