@file:OptIn(ExperimentalCoroutinesApi::class)

package com.payabli.sdk.telemetry

import com.payabli.sdk.core.config.PayabliEnvironment
import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.core.model.PayabliGenericException
import com.payabli.sdk.core.network.PayabliResponse
import com.payabli.sdk.core.telemetry.TelemetryDeviceContext
import com.payabli.sdk.core.telemetry.TelemetryEvents
import com.payabli.sdk.core.telemetry.TelemetryProperties
import com.payabli.sdk.core.telemetry.TelemetryProperty
import com.payabli.sdk.core.telemetry.TelemetrySessionContext
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Two things about the harness, both measured rather than preferred, and both easy to get wrong again.
 *
 * The client's scope is built on `UnconfinedTestDispatcher` and not on `runTest`'s `backgroundScope`. With the
 * background scope, a coroutine launched by `record` stayed `Active` and never ran, through `advanceUntilIdle`
 * and through `testScheduler.advanceUntilIdle` both, so a flush that works in production read as a flush that
 * never happens. Unconfined runs the launch eagerly, and `delay` still goes through the scheduler, so virtual
 * time drives the timer exactly as before.
 *
 * Every client is stopped, which is what [withClient] is for. The timer is a `while (isActive)` loop around a
 * `delay`, so a scope left running keeps the scheduler busy forever and the whole suite hangs at teardown
 * rather than failing.
 */
class TelemetryClientTest {
    private val logger = RecordingSdkLogger()

    private val context =
        TelemetrySessionContext(
            entryPoint = "an-entry-point",
            environment = PayabliEnvironment.SANDBOX,
            sessionId = "0f8d2a1c-4b6e-4a2f-9c3d-5e7f8a9b0c1d",
            device =
                TelemetryDeviceContext(
                    idHash = DEVICE,
                    type = "Softpos",
                    os = "Android",
                    osVersion = "14",
                    modelName = "Pixel 7a",
                ),
        )

    @Test
    fun afullBatchIsSentWithoutWaitingForTheTimer() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 3) { client ->
                repeat(3) { record(client) }

                assertEquals(1, transport.sent.size)
            }
        }

    @Test
    fun ashortOfAFullBatchNothingIsSentUntilTheTimerFires() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 3) { client ->
                client.start()
                repeat(2) { record(client) }

                advanceTimeBy(FLUSH_INTERVAL - 1.seconds)
                assertTrue(transport.sent.isEmpty())

                advanceTimeBy(2.seconds)
                assertEquals(1, transport.sent.size)
            }
        }

    /**
     * Stopping sends everything, not one request's worth.
     *
     * A queue holds far more than one request carries, so a final flush that ran once left the rest to die
     * with the scope it was about to cancel. Nothing reported it: the events were accepted by `record`, and
     * the contract says queued events leave.
     */
    @Test
    fun stoppingSendsEverythingQueuedAndNotJustOneRequest() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 10) { client ->
                client.start()
                repeat(45) { record(client) }

                client.stop()

                assertEquals("every queued event should have left", 45, transport.eventsSent())
                assertEquals("in five requests of at most ten each", 5, transport.sent.size)
            }
        }

    /**
     * A stalled upload must not grow the process by event volume.
     *
     * The queue is bounded; the coroutines draining it were not. Every event past the batch size launched
     * its own, and against a request that is not returning each one parks on the same lock, so a busy app
     * holds a job per event while the queue it is bounded by never moves.
     *
     * Counted on the scope rather than on the transport, because the transport cannot tell the two apart:
     * one call is in flight either way and the rest are parked behind it.
     */
    @Test
    fun aStalledUploadDoesNotAccumulateAJobPerEvent() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()
            transport.stall()
            val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
            val client = clientOn(scope, transport, batchSize = 1)

            try {
                repeat(200) { record(client) }

                assertEquals(
                    "one flush should be in flight whatever the event count",
                    1,
                    scope.coroutineContext.job.children
                        .count(),
                )
            } finally {
                transport.release()
                scope.cancel()
            }
        }

    /**
     * A failure does not wait for nineteen more events.
     *
     * The whole point of the tier: a process that dies takes the queue, and it usually dies just after
     * something went wrong, so a batch that would have carried the failure is the batch least likely to leave.
     */
    @Test
    fun anEventReportingAFailureShipsWithoutFillingABatch() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 20) { client ->
                client.record(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.DECLINED),
                )

                assertEquals("a declined payment should not have waited", 1, transport.sent.size)
            }
        }

    /** And a success does wait, or the tier would be a batch size of one. */
    @Test
    fun anEventReportingSuccessWaitsForItsBatch() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 20) { client ->
                repeat(19) { record(client) }

                assertTrue("a batch left before it was full", transport.sent.isEmpty())
            }
        }

    /**
     * The forced flush carries what was already queued, which is the reason it substitutes for storage.
     *
     * Sending the failure alone would leave the run-up to it in the queue for the crash that follows.
     */
    @Test
    fun aForcedFlushTakesTheQueuedContextWithIt() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 100) { client ->
                repeat(5) { record(client) }
                client.record(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.FAILED),
                )

                assertEquals("one request, not one per event", 1, transport.sent.size)
                assertEquals("the context should have left with the failure", 6, transport.eventsSent())
            }
        }

    /**
     * A flush asked for while one is running is taken, not dropped.
     *
     * Coalescing alone would discard it, and for a full batch that costs nothing because the running flush
     * drains the same queue. For a failure it costs everything: the drain may already have happened, and the
     * event would then wait out the timer it was trying to skip.
     */
    @Test
    fun aFailureArrivingDuringAFlushIsNotLeftBehind() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()
            transport.stall()

            withClient(transport, batchSize = 100) { client ->
                // One event, and a flush that reaches the transport and parks there holding it.
                record(client)
                client.flushAsync()

                // Queued behind a drain that has already happened. Nothing else will send this: the batch is
                // nowhere near full and the timer is 30 seconds away.
                client.record(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.FAILED),
                )

                transport.release()

                // Nothing flushes here. A rescue flush would satisfy the assertion whether or not the
                // re-arm exists, which makes it a test of nothing.
                assertEquals("the re-armed flush never ran", 2, transport.sent.size)
                assertTrue(
                    "the failure never reached the wire",
                    transport.bodiesAsText().any { it.contains(TelemetryProperties.Outcome.FAILED) },
                )
            }
        }

    /**
     * What the queue evicted arrives as one event in the next batch.
     *
     * A log line reaches the device and nothing else, so a stream that went quiet and a stream that
     * overflowed read the same at the far end, which is the one question this count exists to answer.
     */
    @Test
    fun evictionsSinceTheLastBatchArriveAsOneOverflowEvent() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 1_000, capacity = 4) { client ->
                repeat(10) { record(client) }

                client.flush()

                val body = transport.bodyAsText()
                assertEquals("the count did not arrive as one event: $body", listOf("6"), overflowCounts(body))
                assertFalse("the batch still carries a count of its own: $body", body.contains("droppedSinceLastSend"))
            }
        }

    /** The overflow event is built from the client's own context, and a correlator on it never reaches the wire. */
    @Test
    fun theOverflowEventCarriesNoCorrelatorFromTheClientsContext() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()
            val grouped = context.forPayment(CORRELATOR)
            val client =
                TelemetryClient(
                    context = grouped,
                    queue = TelemetryQueue(capacity = 2),
                    uploader = TelemetryUploader(transport, grouped, logger),
                    scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
                    flushInterval = FLUSH_INTERVAL,
                    batchSize = 1_000,
                    maxEventsPerRequest = 1_000,
                    logger = logger,
                    now = { FIXED_NOW },
                )
            try {
                repeat(5) { record(client) }

                client.flush()

                val body = transport.bodyAsText()
                assertEquals("the count did not arrive: $body", listOf("3"), overflowCounts(body))
                assertFalse(body, body.contains("idempotencyKeyHash"))
            } finally {
                client.stop()
            }
        }

    /** And a batch that lost nothing says nothing, rather than sending a zero on every request. */
    @Test
    fun noEvictionsSendNoOverflowEvent() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 2) { client ->
                repeat(2) { record(client) }

                assertTrue(transport.bodyAsText(), !transport.bodyAsText().contains("dropped"))
            }
        }

    /**
     * The event takes one of the request's places rather than a place past them, and is the batch's last.
     */
    @Test
    fun theOverflowEventTakesOneOfTheRequestsPlaces() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 4, capacity = 6) { client ->
                repeat(9) { record(client) }

                client.flush()

                val body = transport.bodyAsText()
                assertEquals("the request carried more than one request may: $body", 4, eventsIn(body))
                assertEquals("the count did not arrive: $body", listOf("3"), overflowCounts(body))
                assertEquals(
                    "the overflow event is not the batch's last: $body",
                    body.lastIndexOf("\"event\":"),
                    body.indexOf("\"event\":\"${TelemetryEvents.TELEMETRY_OVERFLOW}\""),
                )
            }
        }

    /**
     * Shutting down while the timer's upload is in flight does not lose that batch.
     *
     * A timer that uploads on its own coroutine is cancelled by [TelemetryClient.stop] mid-send, and by then
     * the events are drained and the drop count taken: neither is anywhere the shutdown drain can find, since
     * the queue is empty and the counter reads zero.
     */
    @Test
    fun stoppingDuringTheTimersUploadKeepsTheBatch() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()
            val client =
                clientOn(
                    scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
                    transport = transport,
                    batchSize = 1_000,
                )
            client.start()
            record(client)
            transport.stall()

            // The timer fires and the upload parks inside the transport.
            advanceTimeBy(FLUSH_INTERVAL + 1.seconds)
            assertEquals("the timer never reached the transport", 1, transport.sent.size)

            client.stop()
            transport.release()

            // `sent` alone cannot answer this: the fake records a request before it parks, so a cancelled
            // send counts there either way. What separates them is whether it got past the gate.
            assertEquals("the batch the timer was sending was lost", 1, transport.completed.size)
        }

    /**
     * A record keeps the session it was made under, whichever channel ends up sending it.
     *
     * An operation that starts under one session and answers after a re-initialize is recorded on the
     * successor's channel, since that is what is installed by then.
     */
    @Test
    fun aRecordCarriesTheSessionItWasMadeUnder() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()
            val earlier = aSession(sessionId = "the-retired-session")

            withClient(transport, batchSize = 1) { client ->
                client.record(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.APPROVED),
                    earlier,
                )

                assertTrue(
                    "the sending channel stamped its own session: ${transport.bodyAsText()}",
                    transport.bodyAsText().contains(""""sessionId":"the-retired-session""""),
                )
            }
        }

    /** A capture's correlator in the shape of one reaches the wire. */
    @Test
    fun aCapturesCorrelatorIsSent() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 1) { client ->
                recordCapture(client, context.forPayment(CORRELATOR))

                val body = transport.bodyAsText()
                assertTrue(body, body.contains(""""idempotencyKeyHash":"$CORRELATOR""""))
            }
        }

    /** With no session named, the correlator is sent under this client's own, and gated the same way. */
    @Test
    fun aCorrelatorRecordedUnderTheOwnSessionIsGated() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 1) { client ->
                client.recordForPayment(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.APPROVED),
                    CORRELATOR,
                )
                client.recordForPayment(
                    TelemetryEvents.AUTH_TOKEN_ACQUIRED,
                    mapOf(TelemetryProperty.DURATION_MS.key to "12"),
                    CORRELATOR,
                )

                val bodies = transport.bodiesAsText()
                assertEquals(2, bodies.size)
                assertTrue(bodies[0], bodies[0].contains(""""idempotencyKeyHash":"$CORRELATOR""""))
                assertTrue(bodies[0], bodies[0].contains(""""sessionId":"${context.sessionId}""""))
                assertFalse(bodies[1], bodies[1].contains(CORRELATOR))
            }
        }

    /** A value of any other shape, such as a raw key, is dropped before the event is queued. */
    @Test
    fun aCorrelatorNotInTheShapeOfOneIsNotSent() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()
            val rawKey = "3f2a1c4e-0b6d-4e8f-9a1b-2c3d4e5f6a7b"

            withClient(transport, batchSize = 1) { client ->
                listOf(rawKey, "${CORRELATOR}A", CORRELATOR.dropLast(1), CORRELATOR.dropLast(1) + "=")
                    .forEach { recordCapture(client, context.forPayment(it)) }

                val bodies = transport.bodiesAsText()
                assertEquals(4, bodies.size)
                bodies.forEach { body ->
                    assertFalse(body, body.contains("idempotencyKeyHash"))
                    assertFalse(body, body.contains(rawKey))
                }
            }
        }

    /** A valid correlator on an event that may not carry one is dropped, whichever route recorded it. */
    @Test
    fun aCorrelatorOnAnEventOfNoPaymentIsNotSent() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 1) { client ->
                client.record(
                    TelemetryEvents.AUTH_TOKEN_ACQUIRED,
                    mapOf(TelemetryProperty.DURATION_MS.key to "12"),
                    context.forPayment(CORRELATOR),
                )
                client.record(
                    TelemetryEvents.PAYIN_STORE_METHOD_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.APPROVED),
                    context.forPayment(CORRELATOR),
                )

                val bodies = transport.bodiesAsText()
                assertEquals(2, bodies.size)
                bodies.forEach { assertFalse(it, it.contains(CORRELATOR)) }
            }
        }

    /** A correlator an event may not carry is dropped before the event is queued, not only on the wire. */
    @Test
    fun aCorrelatorAnEventMayNotCarryIsNeverQueued() =
        runTest(timeout = TEST_TIMEOUT) {
            val queue = TelemetryQueue(capacity = 100)
            val client =
                TelemetryClient(
                    context = context,
                    queue = queue,
                    uploader = TelemetryUploader(FakeTransport(), context, logger),
                    scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
                    flushInterval = FLUSH_INTERVAL,
                    batchSize = 1_000,
                    maxEventsPerRequest = 1_000,
                    logger = logger,
                    now = { FIXED_NOW },
                )
            try {
                val rawKey = "3f2a1c4e-0b6d-4e8f-9a1b-2c3d4e5f6a7b"
                recordCapture(client, context.forPayment(CORRELATOR))
                recordCapture(client, context.forPayment(rawKey))
                client.record(
                    TelemetryEvents.AUTH_TOKEN_ACQUIRED,
                    mapOf(TelemetryProperty.DURATION_MS.key to "12"),
                    context.forPayment(CORRELATOR),
                )
                client.recordForPayment(
                    TelemetryEvents.PAYIN_STORE_METHOD_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.APPROVED),
                    CORRELATOR,
                )

                val queued = queue.drain(100).map { it.name to it.session.paymentCorrelator }
                assertEquals(
                    listOf(
                        TelemetryEvents.PAYIN_CAPTURE_COMPLETED to CORRELATOR,
                        TelemetryEvents.PAYIN_CAPTURE_COMPLETED to null,
                        TelemetryEvents.AUTH_TOKEN_ACQUIRED to null,
                        TelemetryEvents.PAYIN_STORE_METHOD_COMPLETED to null,
                    ),
                    queued,
                )
            } finally {
                client.stop()
            }
        }

    /**
     * A record reaching a stopped client is dropped out loud.
     *
     * A reporting thread reads the installed client and can be descheduled before it records; a replacement
     * in that window stops this one first. The queue would still take the event and nothing would ever send
     * it, which is the one drop here that had no line anywhere.
     */
    @Test
    fun aRecordReachingAStoppedClientIsReported() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 1) { client ->
                client.stop()
                transport.sent.clear()

                record(client)

                assertEquals("a stopped client accepted and lost it", 0, transport.eventsSent())
                assertTrue(
                    "the drop was silent: ${logger.records}",
                    logger.records.any { "this channel was replaced" in it.message },
                )
            }
        }

    /**
     * A padded entry point is the same entry point.
     *
     * `PayabliConfig` accepts anything non-blank, and every request writer trims before sending, so a
     * configuration of `" an-entry-point "` reaches the service as `an-entry-point`. Compared untrimmed, the
     * check below reads a flow using the trimmed form as a foreign entry point and drops all of its events,
     * and what does reach the wire is attributed under a spelling the service never recorded.
     */
    @Test
    fun aPaddedEntryPointIsNotAForeignOne() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()
            val padded = aSession(entryPoint = "  an-entry-point  ", sessionId = "the-padded-session")

            withClient(transport, batchSize = 1) { client ->
                client.record(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.APPROVED),
                    padded,
                )

                assertEquals("the padded session read as another entry point", 1, transport.eventsSent())
                assertTrue(
                    "the padding reached the wire: ${transport.bodyAsText()}",
                    transport.bodyAsText().contains(""""entry":"an-entry-point""""),
                )
            }
        }

    /**
     * A record from another entry point is dropped rather than rewritten.
     *
     * The batch's entry is what the request is authorized against and the service drops an event whose own
     * entry differs, so this record cannot be delivered truthfully on this channel at any price. Rewriting it
     * to the sending session's entry is what filed one merchant's work under another.
     */
    @Test
    fun aRecordFromAnotherEntryPointIsNotSentUnderThisOne() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()
            val elsewhere = aSession(entryPoint = "another-entry-point", sessionId = "a-session-elsewhere")

            withClient(transport, batchSize = 1) { client ->
                client.record(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.APPROVED),
                    elsewhere,
                )

                assertEquals("a foreign record was sent: ${transport.bodiesAsText()}", 0, transport.eventsSent())
            }
        }

    /**
     * One signal sends what was waiting when it was taken, not one request's worth of it.
     *
     * The channel conflates, so every request made while an upload is parked collapses into one. Answering it
     * with a single batch left the rest of a burst waiting for the timer, including anything that had asked
     * to leave at once, which is the whole of what the force-send tier promises.
     */
    @Test
    fun oneSignalDrainsWhatTheStallHadQueued() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()
            transport.stall()

            withClient(transport, batchSize = 100, maxEventsPerRequest = 100, capacity = 500) { client ->
                // One event, and a flush that reaches the transport and parks there holding it.
                record(client)
                client.flushAsync()

                // Two and a half requests' worth arrive behind it, and every request they ask for is one
                // pending signal by the time anything reads it.
                repeat(250) { record(client) }

                transport.release()

                // Nothing flushes here. A rescue would pass whether or not the signal covers more than a
                // single batch, which is the thing under test.
                assertEquals("the burst was left for the timer", 251, transport.eventsSent())
            }
        }

    /**
     * A signal sends everything that was waiting when the queue holds an exact number of requests' worth and
     * a count is waiting, because the overflow event takes one of the first request's places.
     */
    @Test
    fun oneSignalDrainsAFullQueueAndItsOverflowEvent() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 2, capacity = 4) { client ->
                repeat(6) { record(client) }

                client.flushAsync()

                assertEquals("an event was left for the timer", 5, transport.eventsSent())
            }
        }

    /**
     * A discarded batch gives its count back, so every request of the drain carries an overflow event and
     * the signal still reaches everything that was waiting.
     */
    @Test
    fun oneSignalDrainsEverythingWhenEachRequestIsDiscarded() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.refusing(413)

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 4, capacity = 7) { client ->
                repeat(9) { record(client) }

                client.flushAsync()

                val queuedEventsSent = transport.bodiesAsText().sumOf { eventsIn(it) - overflowCounts(it).size }
                assertEquals("an event was left for the timer", 7, queuedEventsSent)
            }
        }

    /**
     * The count is restored beside a refused batch's events, so evictions after the refusal add to it
     * rather than becoming an event of their own.
     */
    @Test
    fun aRefusedBatchGoesBackWithoutTheOverflowEventAndTheNextCarriesTheRunningTotal() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.refusingOnce(500)

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 1_000, capacity = 4) { client ->
                repeat(10) { record(client) }
                client.flush()
                repeat(2) { record(client) }

                client.flush()

                val body = transport.bodyAsText(1)
                assertEquals("the count was lost, doubled or not totalled: $body", listOf("8"), overflowCounts(body))
                assertEquals("the queue's events and one overflow event: $body", 5, eventsIn(body))
            }
        }

    /**
     * A refused batch that goes back into a queue refilled during its send still reports every eviction.
     *
     * Events offered while the request is in flight fill the queue, so putting the batch back evicts all of
     * it. The count it carried survives that, so every event lost is reported.
     */
    @Test
    fun aRefusedBatchEvictedOnItsWayBackKeepsItsCount() =
        runTest(timeout = TEST_TIMEOUT) {
            lateinit var client: TelemetryClient
            var refused = false
            val transport =
                FakeTransport {
                    if (refused) {
                        FakeTransport.accepted()
                    } else {
                        refused = true
                        repeat(4) { record(client) }
                        PayabliResponse(statusCode = 500, headers = emptyMap(), body = ByteArray(0))
                    }
                }

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 1_000, capacity = 4) {
                client = it
                repeat(10) { record(client) }
                client.flush()

                client.flush()

                val body = transport.bodyAsText(1)
                assertEquals("evictions went unreported: $body", listOf("10"), overflowCounts(body))
            }
        }

    /**
     * A request that holds one event has no place for the overflow event beside anything else, so it is
     * refused at construction rather than sending nothing once a count is waiting.
     */
    @Test(expected = IllegalArgumentException::class)
    fun aRequestTooSmallForTheOverflowEventIsRefused() =
        runTest(timeout = TEST_TIMEOUT) {
            withClient(FakeTransport(), batchSize = 1, maxEventsPerRequest = 1) { }
        }

    // ---- a batch that was not accepted goes back to the front of the queue ------------------------
    //
    // One test per refusal kind: the kinds arrive by different arms, and the events' fate is the same.

    @Test
    fun aBatchRefusedWithA401IsQueuedAgainInOrder() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.refusingOnce(401)

            withClient(transport, batchSize = 100) { client ->
                record(client, "one")
                record(client, "two")
                record(client, "three")
                client.flush()

                assertEquals("the refused batch was sent more than once", 1, transport.sent.size)

                client.flush()
                assertCarriedInOrder(transport.bodyAsText(1))
            }
        }

    @Test
    fun aBatchRefusedWithA429IsQueuedAgainInOrder() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.refusingOnce(429)

            withClient(transport, batchSize = 100) { client ->
                record(client, "one")
                record(client, "two")
                record(client, "three")
                client.flush()

                assertEquals("the refused batch was sent more than once", 1, transport.sent.size)

                client.flush()
                assertCarriedInOrder(transport.bodyAsText(1))
            }
        }

    @Test
    fun aBatchRefusedWithA500IsQueuedAgainInOrder() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.refusingOnce(500)

            withClient(transport, batchSize = 100) { client ->
                record(client, "one")
                record(client, "two")
                record(client, "three")
                client.flush()

                assertEquals("the refused batch was sent more than once", 1, transport.sent.size)

                client.flush()
                assertCarriedInOrder(transport.bodyAsText(1))
            }
        }

    @Test
    fun aBatchThatCouldNotBeSentIsQueuedAgainInOrder() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.failingOnce()

            withClient(transport, batchSize = 100) { client ->
                record(client, "one")
                record(client, "two")
                record(client, "three")
                client.flush()

                assertEquals("the failed batch was sent more than once", 1, transport.sent.size)

                client.flush()
                assertCarriedInOrder(transport.bodyAsText(1))
            }
        }

    /**
     * One answer discards the batch: 413, a body the route refuses the same way forever.
     *
     * The events do not go back, so a flush with nothing queued makes no request and consumes no count,
     * and the eviction count the batch carried rides the next batch that is accepted.
     */
    @Test
    fun aBatchRefusedWithA413DiscardsRatherThanGoingBack() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.refusingOnce(413)

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 1_000, capacity = 4) { client ->
                repeat(10) { record(client) }
                client.flush()

                client.flush()
                assertEquals("the discarded batch went back to the queue", 1, transport.sent.size)

                record(client)
                client.flush()
                assertEquals(
                    "the count the discarded batch carried was lost: ${transport.bodyAsText(1)}",
                    listOf("6"),
                    overflowCounts(transport.bodyAsText(1)),
                )
            }
        }

    /**
     * A discarded batch ends nothing: the batches behind it still leave.
     *
     * The discarded one has nothing left to resend, so the drain carries on through it, where a batch
     * that went back would be sent again at once.
     */
    @Test
    fun stoppingSendsTheBatchesBehindADiscardedOne() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.refusingOnce(413)

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 10) { client ->
                client.start()
                repeat(45) { record(client) }

                client.stop()

                assertEquals("in five requests of at most ten each", 5, transport.sent.size)
                assertEquals("every event left once, the discarded ten included", 45, transport.eventsSent())
            }
        }

    /**
     * A refused batch at shutdown drops with the channel, and the batches behind it still leave.
     *
     * The queue is closed before the drain runs, so the refused batch cannot go back: nothing of it
     * remains to resend, and the drain carries on rather than abandoning what never failed.
     */
    @Test
    fun stoppingSendsTheBatchesBehindARefusedOne() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.refusingOnce(500)

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 10) { client ->
                client.start()
                repeat(45) { record(client) }

                client.stop()

                assertEquals("in five requests of at most ten each", 5, transport.sent.size)
                assertEquals("every event left once, the refused ten included", 45, transport.eventsSent())
            }
        }

    /**
     * A failed send starts nothing itself.
     *
     * The queue holds two requests' worth when the first is refused, and the drain answers one request:
     * until the timer fires, nothing sends the returned batch again.
     */
    @Test
    fun aFailedSendMakesNoRequestUntilTheNextFlush() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.refusingOnce(500)

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 100) { client ->
                client.start()
                repeat(150) { record(client) }
                client.flushAsync()

                assertEquals("the refused batch was sent again at once", 1, transport.sent.size)

                advanceTimeBy(FLUSH_INTERVAL - 1.seconds)
                assertEquals("a request was made before the next flush", 1, transport.sent.size)

                advanceTimeBy(2.seconds)
                assertEquals("the next flush did not send the returned batch", 3, transport.sent.size)
            }
        }

    @Test
    fun aFlushWithNoCredentialHeldKeepsTheBatchForTheNextFlush() =
        runTest(timeout = TEST_TIMEOUT) {
            var held = false
            val transport =
                FakeTransport {
                    if (!held) throw PayabliGenericException(PayabliErrorType.MISSING_TOKEN, "no token held")
                    FakeTransport.accepted()
                }

            withClient(transport, batchSize = 1_000, maxEventsPerRequest = 100) { client ->
                client.start()
                repeat(3) { record(client) }
                client.flushAsync()
                assertEquals("the first flush did not try", 1, transport.sent.size)

                held = true
                advanceTimeBy(FLUSH_INTERVAL + 1.seconds)

                assertEquals("the next flush did not send the kept batch", 2, transport.sent.size)
                assertEquals("the kept batch lost events", 3, eventsIn(transport.bodyAsText(1)))
            }
        }

    /**
     * With sends refused, only twenty new events send again, not every event on a full queue.
     *
     * A refused batch fills the queue it goes back to, so a trigger read off the queue's size fires on every
     * event after it and resends the whole backlog each time.
     */
    @Test
    fun refusedSendsRetryOnlyOnTwentyNewEvents() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport.refusing(500)

            withClient(transport, batchSize = 20) { client ->
                repeat(40) { record(client) }

                assertEquals("a refused batch was resent on every new event", 2, transport.sent.size)
                assertEquals("the returned batch did not go with the next one", 40, eventsIn(transport.bodyAsText(1)))
            }
        }

    @Test
    fun stoppingSendsWhatIsStillQueued() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 10) { client ->
                client.start()
                record(client)

                client.stop()

                assertEquals(1, transport.sent.size)
            }
        }

    /**
     * The gate, at the moment it has to happen.
     *
     * Scrubbing on the way out would leave the value in memory for as long as the batch waited, so what is
     * asserted is that the body never carries it, from a queue that never held it.
     */
    @Test
    fun akeyTheEventDoesNotDeclareNeverReachesTheWire() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 1) { client ->
                client.record(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(
                        TelemetryProperty.OUTCOME.key to "approved",
                        "cardNumber" to "4111111111111111",
                    ),
                )

                val body = transport.bodyAsText()
                assertFalse(body.contains("4111111111111111"))
                assertFalse(body.contains("cardNumber"))
                assertTrue(body.contains(""""properties":{"outcome":"approved"}"""))
            }
        }

    @Test
    fun aneventOutsideTheCatalogIsNotQueuedAtAll() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 1) { client ->
                client.record("payin.capture.invented", emptyMap())

                assertTrue(transport.sent.isEmpty())
            }
        }

    @Test
    fun oneRequestCarriesNoMoreThanOneRequestMay() =
        runTest(timeout = TEST_TIMEOUT) {
            val transport = FakeTransport()

            withClient(transport, batchSize = 100, maxEventsPerRequest = 2) { client ->
                repeat(5) { record(client) }

                client.flush()

                assertEquals(1, transport.sent.size)
                assertEquals(2, transport.bodyAsText().split("\"schemaVersion\"").size - 1)
            }
        }

    private suspend fun TestScope.withClient(
        transport: FakeTransport,
        batchSize: Int,
        maxEventsPerRequest: Int = 100,
        capacity: Int = 500,
        body: suspend (TelemetryClient) -> Unit,
    ) {
        val client =
            clientOn(
                scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
                transport = transport,
                batchSize = batchSize,
                maxEventsPerRequest = maxEventsPerRequest,
                capacity = capacity,
            )
        try {
            body(client)
        } finally {
            client.stop()
        }
    }

    private fun clientOn(
        scope: CoroutineScope,
        transport: FakeTransport,
        batchSize: Int,
        maxEventsPerRequest: Int = 100,
        capacity: Int = 500,
    ) = TelemetryClient(
        context = context,
        queue = TelemetryQueue(capacity = capacity),
        uploader = TelemetryUploader(transport, context, logger),
        scope = scope,
        flushInterval = FLUSH_INTERVAL,
        batchSize = batchSize,
        maxEventsPerRequest = maxEventsPerRequest,
        logger = logger,
        now = { FIXED_NOW },
    )

    private fun recordCapture(
        client: TelemetryClient,
        session: TelemetrySessionContext,
    ) {
        client.record(
            TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
            mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.APPROVED),
            session,
        )
    }

    private fun record(client: TelemetryClient) {
        client.record(TelemetryEvents.SDK_INITIALIZED, mapOf(TelemetryProperty.STATE.key to "ready"))
    }

    private fun record(
        client: TelemetryClient,
        state: String,
    ) {
        client.record(TelemetryEvents.SDK_INITIALIZED, mapOf(TelemetryProperty.STATE.key to state))
    }

    private fun eventsIn(body: String): Int = body.split("\"schemaVersion\"").size - 1

    /** The `dropped` value of every overflow event on the body, in the order they were carried. */
    private fun overflowCounts(body: String): List<String> =
        Regex(""""event":"${TelemetryEvents.TELEMETRY_OVERFLOW}","properties":\{"dropped":"(\d+)"\}""")
            .findAll(body)
            .map { it.groupValues[1] }
            .toList()

    /** The three recorded states, on the body, in the order they were recorded. */
    private fun assertCarriedInOrder(body: String) {
        val one = body.indexOf("\"one\"")
        val two = body.indexOf("\"two\"")
        val three = body.indexOf("\"three\"")
        assertTrue("the first event was not carried: $body", one >= 0)
        assertTrue("the second was not carried after the first: $body", two > one)
        assertTrue("the third was not carried after the second: $body", three > two)
    }

    private companion object {
        val TEST_TIMEOUT = 10.seconds
        val FLUSH_INTERVAL = 30.seconds
        const val DEVICE = "9f2c4b7e1a05d38c6e4b90f7c2a1d5e3"
        const val FIXED_NOW = 1_755_000_000_000
        const val CORRELATOR = "q1w2e3r4t5y6u7i8o9p0aZ"
    }
}
