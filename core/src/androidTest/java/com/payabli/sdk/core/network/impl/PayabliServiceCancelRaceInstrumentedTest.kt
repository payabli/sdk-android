package com.payabli.sdk.core.network.impl

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.minutes

/**
 * The cancel races against Android's `HttpURLConnection`, whose `disconnect()` differs from the JVM's in what it does
 * before the connection opens and whether a later call opens it again.
 */
@RunWith(AndroidJUnit4::class)
class PayabliServiceCancelRaceInstrumentedTest {
    @Test
    fun aGetCancelledBeforeItsConnectionOpensSendsNothingAndEnds() =
        runTest(timeout = RACE_TIMEOUT) { assertAGetCancelledBeforeTheOpenSendsNothing() }

    @Test
    fun aPostCancelledBeforeItsConnectionOpensSendsNothingAndEnds() =
        runTest(timeout = RACE_TIMEOUT) { assertAPostCancelledBeforeTheOpenSendsNothing() }

    @Test
    fun aGetCancelledBeforeItsResponseIsAskedForEnds() =
        runTest(timeout = RACE_TIMEOUT) { assertAGetCancelledBeforeTheResponseEnds() }

    @Test
    fun aPostCancelledBeforeItsResponseIsAskedForEnds() =
        runTest(timeout = RACE_TIMEOUT) { assertAPostCancelledBeforeTheResponseEnds() }

    @Test
    fun aDeadlineThatExpiresBeforeTheOpenEndsTheCallAsATimeout() =
        runTest(timeout = RACE_TIMEOUT) { assertADeadlineBeforeTheOpenEndsTheCall() }

    @Test
    fun cancelReturnsWhileTheExchangeIsHeldWhereNoDisconnectReaches() =
        runTest(timeout = RACE_TIMEOUT) { assertCancelReturnsWhileTheExchangeIsHeld() }

    @Test
    fun aDisconnectThatThrowsIsContained() = runTest(timeout = RACE_TIMEOUT) { assertAThrowingDisconnectIsContained() }

    @Test
    fun theNextCallSucceedsAfterACancelledOne() =
        runTest(timeout = RACE_TIMEOUT) { assertTheNextCallSucceedsAfterACancelledOne() }

    @Test
    fun theRaceWrapperForwardsWhatTheServiceSets() =
        runTest(timeout = RACE_TIMEOUT) { assertTheWrapperForwardsWhatTheServiceSets() }

    @Test
    fun aDribbledHeadIsCutOffByTheCallBudget() =
        runTest(timeout = RACE_TIMEOUT) { assertADribbledHeadIsCutOffByTheCallBudget() }

    @Test
    fun aDribbledBodyIsCutOffByTheCallBudget() =
        runTest(timeout = RACE_TIMEOUT) { assertADribbledBodyIsCutOffByTheCallBudget() }

    @Test
    fun aBodyStalledPartWayIsCutOffByTheCallBudget() =
        runTest(timeout = RACE_TIMEOUT) { assertABodyStalledPartWayIsCutOffByTheCallBudget() }

    @Test
    fun repeatedDisconnectsEndAHeadRead() = runTest(timeout = RACE_TIMEOUT) { assertRepeatedDisconnectsEndAHeadRead() }

    @Test
    fun aDisconnectIsSafeAtEveryPoint() {
        assertADisconnectIsSafeAtEveryPoint()
    }

    private companion object {
        val RACE_TIMEOUT = 3.minutes
    }
}
