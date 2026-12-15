package com.payabli.sdk.core.network.impl

import android.os.Build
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
    fun aHangUpAtTheEndOfTheBodyLeavesTheNextCallWorking() =
        runTest(timeout = RACE_TIMEOUT) { assertAHangUpAtTheEndOfTheBodyLeavesTheNextCallWorking() }

    @Test
    fun aGetCancelledBeforeItsConnectionOpensSendsNothingAndEnds() =
        runTest(timeout = RACE_TIMEOUT) { assertAGetCancelledBeforeTheOpenSendsNothing() }

    @Test
    fun aPostCancelledBeforeItsConnectionOpensSendsNothingAndEnds() =
        runTest(timeout = RACE_TIMEOUT) { assertAPostCancelledBeforeTheOpenSendsNothing() }

    @Test
    fun aGetCancelledBeforeItsResponseIsAskedForEnds() =
        runTest(timeout = RACE_TIMEOUT) { assertAGetCancelledBeforeTheResponseEnds(reopens = REOPENS) }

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
    fun aDribbledBodyNoDisconnectReachesEndsAtTheCheckBetweenReads() =
        runTest(timeout = RACE_TIMEOUT) { assertADribbledBodyEndsAtTheCheckBetweenReads() }

    @Test
    fun aDeadlineDuringAStalledConnectEndsTheCall() =
        runTest(timeout = RACE_TIMEOUT) { assertADeadlineDuringAStalledConnectEndsTheCall() }

    @Test
    fun aBodyStalledPartWayIsCutOffByTheCallBudget() =
        runTest(timeout = RACE_TIMEOUT) { assertABodyStalledPartWayIsCutOffByTheCallBudget() }

    @Test
    fun repeatedDisconnectsEndAHeadRead() = runTest(timeout = RACE_TIMEOUT) { assertRepeatedDisconnectsEndAHeadRead() }

    @Test
    fun aDisconnectIsSafeAtEveryPoint() {
        assertADisconnectIsSafeAtEveryPoint()
    }

    @Test
    fun aCancelledCallLeavesAConcurrentCallAlone() =
        runTest(timeout = RACE_TIMEOUT) { assertACancelledCallLeavesAConcurrentCallAlone() }

    private companion object {
        /** From API 24, measured on API 37, a disconnect once the connection exists fails every later call on it. */
        val REOPENS: Boolean? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) false else null

        val RACE_TIMEOUT = 3.minutes
    }
}
