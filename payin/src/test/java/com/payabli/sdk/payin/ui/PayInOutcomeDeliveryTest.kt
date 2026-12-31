package com.payabli.sdk.payin.ui

import com.payabli.sdk.payin.model.PayInException
import com.payabli.sdk.payin.model.PayInResult
import com.payabli.sdk.payin.payment.PayInSubmissionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException

/** An outcome reaches the host whatever a host's callback throws on the way to it. */
class PayInOutcomeDeliveryTest {
    private val heard = mutableListOf<String>()

    private val first = IllegalStateException("the postal code callback's")

    private val second = IllegalArgumentException("the outcome callback's")

    private val outcomes =
        mapOf(
            "completed" to PayInSubmissionState.Succeeded.Payment(PayInResult("A0000", null, null, null, null)),
            "failed" to PayInSubmissionState.Failed(PayInException.AlreadySubmitting(), emptyMap()),
        )

    @Test
    fun anOutcomeReachesTheHostAfterTheFormIsEmptied() {
        outcomes.forEach { (name, outcome) ->
            heard.clear()

            val pending = outcome.deliver({ heard += "emptied" }, { heard += "completed" }, { heard += "failed" })

            assertEquals(name, false, pending)

            assertEquals(listOf("emptied", name), heard)
        }
    }

    @Test
    fun anOutcomeStillReachesTheHostWhenEmptyingThrowsAndTheFailureGoesOn() {
        outcomes.forEach { (name, outcome) ->
            heard.clear()

            val thrown =
                assertThrows(name, IllegalStateException::class.java) {
                    outcome.deliver({ throw first }, { heard += "completed" }, { heard += "failed" })
                }

            assertSame(first, thrown)
            assertEquals(listOf(name), heard)
        }
    }

    @Test
    fun whenBothThrowTheFirstGoesOnCarryingTheSecond() {
        outcomes.forEach { (name, outcome) ->
            val emptying = IllegalStateException(name)

            val thrown =
                assertThrows(name, IllegalStateException::class.java) {
                    outcome.deliver({ throw emptying }, { throw second }, { throw second })
                }

            assertSame(emptying, thrown)
            assertEquals(listOf(second), thrown.suppressed.toList())
        }
    }

    @Test
    fun aCancellationDoesNotHideTheOutcomeCallbacksFailure() {
        outcomes.values.forEach { outcome ->
            val cancelled = CancellationException("the postal code callback's")

            val thrown =
                assertThrows(IllegalStateException::class.java) {
                    outcome.deliver({ throw cancelled }, { throw first }, { throw first })
                }

            assertSame(first, thrown)
            assertTrue(cancelled in thrown.suppressed)
        }
    }

    @Test
    fun aCancellationAloneGoesOnAfterTheOutcomeIsDelivered() {
        outcomes.forEach { (name, outcome) ->
            heard.clear()
            val cancelled = CancellationException("the postal code callback's")

            val thrown =
                assertThrows(name, CancellationException::class.java) {
                    outcome.deliver({ throw cancelled }, { heard += "completed" }, { heard += "failed" })
                }

            assertSame(cancelled, thrown)
            assertEquals(listOf(name), heard)
        }
    }

    @Test
    fun oneFailureThrownTwiceGoesOnAsItIs() {
        outcomes.values.forEach { outcome ->
            val thrown =
                assertThrows(IllegalStateException::class.java) {
                    outcome.deliver({ throw first }, { throw first }, { throw first })
                }

            assertSame(first, thrown)
        }
    }

    @Test
    fun aFailureOfTheOutcomeCallbackAloneGoesOn() {
        outcomes.values.forEach { outcome ->
            val thrown =
                assertThrows(IllegalArgumentException::class.java) {
                    outcome.deliver({}, { throw second }, { throw second })
                }

            assertSame(second, thrown)
        }
    }
}
