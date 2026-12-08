package com.payabli.example.app.sdk

import com.payabli.sdk.taptopay.session.TapToPayChargeActivity
import com.payabli.sdk.taptopay.session.TapToPaySessionState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The feed the real terminal publishes the SDK's states through, which the Log reads.
 *
 * The pure name comparison is covered beside the names themselves. What is covered here is the state the feed
 * keeps between two states and what it hands a subscriber that arrives late, which is where a charge's three
 * activities would each log `Charging` and a reopened screen would log the state it opened on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionStateNameFeedTest {
    @Test
    fun `a charge logs Charging once, and Ready after it`() =
        runTest {
            val feed = SessionStateNameFeed()
            val names = mutableListOf<String>()
            val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { feed.names.toList(names) }

            feed.publish(TapToPaySessionState.Ready)
            TapToPayChargeActivity.entries.forEach { feed.publish(TapToPaySessionState.Charging(it)) }
            feed.publish(TapToPaySessionState.Ready)
            collecting.cancel()

            assertEquals(listOf("Ready", "Charging", "Ready"), names)
        }

    @Test
    fun `the state the session starts in is not a change`() =
        runTest {
            val feed = SessionStateNameFeed()
            val names = mutableListOf<String>()
            val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { feed.names.toList(names) }

            feed.publish(TapToPaySessionState.Idle)
            feed.publish(TapToPaySessionState.AttestingDevice)
            collecting.cancel()

            assertEquals(listOf("AttestingDevice"), names)
        }

    @Test
    fun `a subscriber that arrives late is not handed the state already current`() =
        runTest {
            val feed = SessionStateNameFeed()
            feed.publish(TapToPaySessionState.AttestingDevice)
            feed.publish(TapToPaySessionState.Ready)

            val names = mutableListOf<String>()
            val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { feed.names.toList(names) }
            feed.publish(TapToPaySessionState.SessionExpired)
            collecting.cancel()

            assertEquals(listOf("SessionExpired"), names)
        }
}
