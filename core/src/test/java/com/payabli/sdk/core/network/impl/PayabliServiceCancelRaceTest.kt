package com.payabli.sdk.core.network.impl

import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.time.Duration.Companion.minutes

/**
 * Cancels and call deadlines at exact points of the exchange, against the JVM's `HttpURLConnection`. The claims are
 * the device copy's, less a body stalled part way and a stalled connect: here a disconnect waits for a body read and
 * cannot reach a connect in progress. `PayabliServiceTest` runs the dribbled-head claim.
 */
class PayabliServiceCancelRaceTest {
    @Test
    fun `a hang-up at the end of the body leaves the next call working`() =
        runTest(timeout = RACE_TIMEOUT) { assertAHangUpAtTheEndOfTheBodyLeavesTheNextCallWorking() }

    @Test
    fun `a GET cancelled before its connection opens sends nothing and ends`() =
        runTest(timeout = RACE_TIMEOUT) { assertAGetCancelledBeforeTheOpenSendsNothing() }

    @Test
    fun `a POST cancelled before its connection opens sends nothing and ends`() =
        runTest(timeout = RACE_TIMEOUT) { assertAPostCancelledBeforeTheOpenSendsNothing() }

    @Test
    fun `a GET cancelled before its response is asked for ends`() =
        runTest(timeout = RACE_TIMEOUT) { assertAGetCancelledBeforeTheResponseEnds(reopens = true) }

    @Test
    fun `a POST cancelled before its response is asked for ends`() =
        runTest(timeout = RACE_TIMEOUT) { assertAPostCancelledBeforeTheResponseEnds() }

    @Test
    fun `a deadline that expires before the open ends the call as a timeout`() =
        runTest(timeout = RACE_TIMEOUT) { assertADeadlineBeforeTheOpenEndsTheCall() }

    @Test
    fun `cancel returns while the exchange is held where no disconnect reaches`() =
        runTest(timeout = RACE_TIMEOUT) { assertCancelReturnsWhileTheExchangeIsHeld() }

    @Test
    fun `a disconnect that throws is contained`() =
        runTest(timeout = RACE_TIMEOUT) {
            assertAThrowingDisconnectIsContained()
        }

    @Test
    fun `the next call succeeds after a cancelled one`() =
        runTest(timeout = RACE_TIMEOUT) { assertTheNextCallSucceedsAfterACancelledOne() }

    @Test
    fun `the race wrapper forwards what the service sets`() =
        runTest(timeout = RACE_TIMEOUT) { assertTheWrapperForwardsWhatTheServiceSets() }

    @Test
    fun `a POST through the race wrapper streams its body`() =
        runTest(timeout = RACE_TIMEOUT) { assertAPostThroughTheWrapperStreamsItsBody() }

    @Test
    fun `a dribbled body is cut off by the call budget`() =
        runTest(timeout = RACE_TIMEOUT) { assertADribbledBodyIsCutOffByTheCallBudget() }

    @Test
    fun `a dribbled body no disconnect reaches ends at the check between reads`() =
        runTest(timeout = RACE_TIMEOUT) { assertADribbledBodyEndsAtTheCheckBetweenReads() }

    @Test
    fun `repeated disconnects end a head read`() =
        runTest(timeout = RACE_TIMEOUT) {
            assertRepeatedDisconnectsEndAHeadRead()
        }

    @Test
    fun `a disconnect is safe at every point`() {
        assertADisconnectIsSafeAtEveryPoint()
    }

    @Test
    fun `a cancelled call leaves a concurrent call alone`() =
        runTest(timeout = RACE_TIMEOUT) { assertACancelledCallLeavesAConcurrentCallAlone() }

    private companion object {
        val RACE_TIMEOUT = 3.minutes
    }
}
