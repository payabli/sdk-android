package com.payabli.sdk.taptopay.adapters.platform

import com.fiserv.commercehub.ttp.provider.exception.FSSDKException
import com.fiserv.commercehub.ttp.provider.exception.FSSDKInternalSDKException
import com.fiserv.commercehub.ttp.provider.exception.FSSDKInternalServerException
import com.fiserv.commercehub.ttp.provider.model.VoidResponse
import com.payabli.sdk.taptopay.adapters.CardReaderFailure
import com.payabli.sdk.taptopay.adapters.ChargeRecord
import com.payabli.sdk.taptopay.adapters.ReaderCharge
import com.payabli.sdk.taptopay.adapters.ReaderFailureKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

private val TEST_TIMEOUT = 5.seconds

/** What a socket's own read timeout reports, read from the HTTP client's source rather than measured. */
private const val READ_TIMED_OUT = "Read timed out"
private const val SERVER_FAILED = "Internal Server Error"
private const val DEVICE_DENIED = "677"

/**
 * A processor request that times out is cancelled by the charge's own ids, and what the cancel ends in is
 * what the read ends in. The vendor's own texts were measured on a handset with the pinned version, and a
 * version bump re-reads them.
 */
class TimeoutReversalTest {
    private val charged = ChargeRecord(gatewayResponse = null, paymentReceipt = null, cardNetwork = "VISA")

    private val charge =
        ReaderCharge(amount = BigDecimal("1.50"), merchantTransactionId = "32-txn", merchantOrderId = "32-order")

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
    fun `a cancel that answers with nothing is not sent again and ends the read as timed out`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0

            val failure =
                failureOf {
                    reversingTimeout(charge = { timesOut() }, cancel = {
                        cancels++
                        if (cancels == 1) null else voided()
                    })
                }

            assertEquals(1, cancels)
            assertTimedOut(failure)
        }

    @Test
    fun `a cancel that does not answer in time is given up at its deadline and counts as timed out`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0

            val failure =
                failureOf {
                    reversingTimeout(charge = { timesOut() }, cancel = {
                        cancels++
                        delay(1.hours)
                        timesOut()
                    })
                }

            assertEquals(3, cancels)
            assertTimedOut(failure)
            assertEquals("the attempts outlived their deadlines", 30_000L, currentTime)
        }

    @Test
    fun `a stalled cancel is followed by another that can still reverse the sale`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0

            val record =
                reversingTimeout(charge = { timesOut() }, cancel = {
                    cancels++
                    if (cancels == 1) delay(1.hours)
                    voided()
                })

            assertEquals(2, cancels)
            assertEquals("VOIDED", record.gatewayResponse?.transactionState)
        }

    @Test
    fun `a socket's own read timeout starts a reversal and sends a cancel again`() =
        runTest(timeout = TEST_TIMEOUT) {
            // Over HTTP/1.1 the socket's timer can fire before the client's, and its text passes through.
            var cancels = 0

            val record =
                reversingTimeout(charge = { throw FSSDKInternalSDKException(READ_TIMED_OUT) }, cancel = {
                    cancels++
                    if (cancels == 1) throw FSSDKInternalSDKException(READ_TIMED_OUT)
                    voided()
                })

            assertEquals(2, cancels)
            assertEquals("VOIDED", record.gatewayResponse?.transactionState)
        }

    @Test
    fun `any stream reset starts a reversal and a text only mentioning one does not`() =
        runTest(timeout = TEST_TIMEOUT) {
            val texts =
                mapOf(
                    DROPPED to 1,
                    "stream was reset: PROTOCOL_ERROR" to 1,
                    "payment failed after the stream was reset" to 0,
                    "connection reset" to 0,
                    "stream closed" to 0,
                    null to 0,
                )
            for ((text, expected) in texts) {
                var cancels = 0
                runCatching {
                    reversingTimeout(charge = { throw FSSDKInternalSDKException(text) }, cancel = {
                        cancels++
                        voided()
                    })
                }
                assertEquals("$text", expected, cancels)
            }
        }

    @Test
    fun `the reader's own busy text is not a timeout`() =
        runTest(timeout = TEST_TIMEOUT) {
            var cancels = 0
            val busy = FSSDKInternalSDKException("System Busy or Time Out, Please Retry")

            val failure =
                failureOf { reversingTimeout(charge = { throw busy }, cancel = { cancels++.let { voided() } }) }

            assertEquals(0, cancels)
            assertSame(busy, failure)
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
            val cancelled = FSSDKInternalSDKException(PAYER_CANCELLED)

            val failure =
                failureOf { reversingTimeout(charge = { throw cancelled }, cancel = { cancels++.let { voided() } }) }

            assertEquals(0, cancels)
            assertSame(cancelled, failure)
        }

    @Test
    fun `a charge whose connection was reset is cancelled with its amount and ids`() =
        runTest(timeout = TEST_TIMEOUT) {
            val calls =
                FakeReaderCalls(
                    sales = listOf { throw FSSDKInternalSDKException(DROPPED) },
                    cancels = listOf { voided() },
                )

            val record = readingCard(charge, calls)

            assertEquals("VOIDED", record.gatewayResponse?.transactionState)
            assertEquals(listOf(SentCall(BigDecimal("1.50"), "32-txn", "32-order")), calls.cancelsSent)
        }

    @Test
    fun `a reset charge that no cancel reversed fails as the reset itself, not as a timeout`() =
        runTest(timeout = TEST_TIMEOUT) {
            val reset = FSSDKInternalSDKException(DROPPED)
            // Each cancel's ending, and how many cancels it leads to.
            val endings: List<Pair<suspend () -> VoidResponse?, Int>> =
                listOf(
                    Pair({ refused() }, 1),
                    Pair({ timesOut() }, 3),
                    Pair({ throw FSSDKInternalSDKException(PAYER_CANCELLED) }, 1),
                    Pair({ throw FSSDKInternalServerException(SERVER_FAILED) }, 1),
                    Pair({ throw FSSDKException(DEVICE_DENIED, "Device denied", null) }, 1),
                )

            for ((ending, sent) in endings) {
                val calls = FakeReaderCalls(sales = listOf { throw reset }, cancels = List(3) { ending })

                val failure = failureOf { readingCard(charge, calls) } as CardReaderFailure

                assertEquals(ReaderFailureKind.UNCLASSIFIED, failure.kind)
                assertEquals(reset.code, failure.code)
                assertEquals(sent, calls.cancelsSent.size)
            }
        }

    @Test
    fun `a timed-out charge whose cancel fails outside the reader's internals still ends as timed out`() =
        runTest(timeout = TEST_TIMEOUT) {
            val calls =
                FakeReaderCalls(
                    sales = listOf { throw FSSDKInternalSDKException(TIMED_OUT) },
                    cancels = List(3) { { throw FSSDKInternalServerException(SERVER_FAILED) } },
                )

            val failure = failureOf { readingCard(charge, calls) }

            assertEquals(1, calls.cancelsSent.size)
            assertTimedOut(failure)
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
            // A reversal under way runs to the end after its caller has gone.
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
    fun `a caller withdrawing during a cancel that times out does not stop the next cancel`() =
        runTest(timeout = TEST_TIMEOUT) {
            for (firstEnds in listOf("with the reader's timeout text", "past its deadline")) {
                val firstSent = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                var cancels = 0
                var answered = false
                val caller =
                    launch {
                        reversingTimeout(charge = { timesOut() }, cancel = {
                            cancels++
                            if (cancels == 1) {
                                firstSent.complete(Unit)
                                if (firstEnds == "past its deadline") delay(1.hours)
                                release.await()
                                timesOut()
                            }
                            answered = true
                            voided()
                        })
                    }
                firstSent.await()

                caller.cancel()
                release.complete(Unit)
                caller.join()

                assertEquals(firstEnds, 2, cancels)
                assertTrue("$firstEnds: the second cancel did not run to its answer", answered)
            }
        }

    @Test
    fun `the sale and every cancel are sent with the charge's amount and ids`() =
        runTest(timeout = TEST_TIMEOUT) {
            val calls =
                FakeReaderCalls(
                    sales = listOf { timesOut() },
                    cancels = listOf({ timesOut() }, { timesOut() }, { voided() }),
                )

            val record = readingCard(charge, calls)

            assertEquals("VOIDED", record.gatewayResponse?.transactionState)
            val sent = SentCall(BigDecimal("1.50"), "32-txn", "32-order")
            assertEquals(listOf(sent), calls.salesSent)
            assertEquals(List(3) { sent }, calls.cancelsSent)
        }

    @Test
    fun `the sale is captured as it is authorized and stores nothing`() =
        runTest(timeout = TEST_TIMEOUT) {
            val calls = FakeReaderCalls()

            readingCard(charge, calls)

            val details = calls.saleDetails.single()
            assertTrue("the sale was sent uncaptured", details.captureFlag)
            assertEquals("the sale asked for a token", false, details.createToken)
        }

    @Test
    fun `a reversal that did not land reaches the reader as timed out`() =
        runTest(timeout = TEST_TIMEOUT) {
            val calls = FakeReaderCalls(sales = listOf { timesOut() }, cancels = listOf { refused() })

            val failure = failureOf { readingCard(charge, calls) }

            assertTimedOut(failure)
        }

    @Test
    fun `the cancel names the charge by its own ids`() {
        val reference = charge.cancelReference()

        assertEquals("32-txn", reference.referenceMerchantTransactionId)
        assertEquals("32-order", reference.referenceMerchantOrderId)
        assertNull(reference.referenceTransactionId)
        assertNull(reference.referenceOrderId)
    }

    private suspend fun failureOf(block: suspend () -> Any?): Throwable? = runCatching { block() }.exceptionOrNull()

    private fun assertTimedOut(failure: Throwable?) {
        assertTrue(failure.toString(), failure is CardReaderFailure)
        failure as CardReaderFailure
        assertEquals(ReaderFailureKind.TIMED_OUT, failure.kind)
        assertNull("the vendor's failure travelled with the read's", failure.cause)
        assertNull(failure.code)
    }
}
