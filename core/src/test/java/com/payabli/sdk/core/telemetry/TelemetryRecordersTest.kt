package com.payabli.sdk.core.telemetry

import com.payabli.sdk.core.config.PayabliEnvironment
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryRecordersTest {
    @After
    fun clear() {
        TelemetryRecorders.clear()
    }

    @Test
    fun recordingWithNothingInstalledDoesNothing() {
        TelemetryRecorders.record(TelemetryEvents.SDK_INITIALIZED) { mapOf("state" to "ready") }
    }

    @Test
    fun anInstalledRecorderReceivesWhatWasRecorded() {
        val seen = mutableListOf<Pair<String, Map<String, String>>>()
        TelemetryRecorders.install { event, properties -> seen += event to properties }

        TelemetryRecorders.record(TelemetryEvents.SDK_INITIALIZED) { mapOf("state" to "ready") }

        assertEquals(listOf(TelemetryEvents.SDK_INITIALIZED to mapOf("state" to "ready")), seen)
    }

    /**
     * With nothing installed, a record for a session costs nothing and reaches nobody.
     *
     * This is how a test silences telemetry while the module is linked.
     */
    @Test
    fun aRecordForASessionWithNothingInstalledBuildsNothing() {
        var built = 0

        TelemetryRecorders.recordFor(aSession(), TelemetryEvents.PAYIN_CAPTURE_COMPLETED) {
            built++
            emptyMap()
        }

        assertEquals("the properties were built for an event nobody receives", 0, built)
    }

    /** And the same call with a recorder installed is delivered. */
    @Test
    fun aRecordForASessionIsDelivered() {
        val seen = mutableListOf<String>()
        TelemetryRecorders.install { event, _ -> seen += event }

        TelemetryRecorders.recordFor(aSession(), TelemetryEvents.PAYIN_CAPTURE_COMPLETED)

        assertEquals(listOf(TelemetryEvents.PAYIN_CAPTURE_COMPLETED), seen)
    }

    /** With nothing installed, neither the correlator nor the properties of a payment's event are built. */
    @Test
    fun aPaymentRecordWithNothingInstalledBuildsNothing() {
        var built = 0

        listOf(aSession(), null).forEach { session ->
            TelemetryRecorders.recordForPayment(
                session,
                TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                { CORRELATOR.also { built++ } },
            ) {
                built++
                emptyMap()
            }
        }

        assertEquals("a value was built for an event nobody receives", 0, built)
    }

    /** Under a session, the correlator travels with the session the event belongs to. */
    @Test
    fun aPaymentRecordForASessionCarriesItsCorrelator() {
        val seen = mutableListOf<TelemetrySessionContext>()
        TelemetryRecorders.install(
            object : TelemetryRecorder, SessionScopedRecorder {
                override fun record(
                    event: String,
                    properties: Map<String, String>,
                ) = Unit

                override fun record(
                    event: String,
                    properties: Map<String, String>,
                    session: TelemetrySessionContext,
                ) {
                    seen += session
                }
            },
        )
        val session = aSession()

        TelemetryRecorders.recordForPayment(session, TelemetryEvents.PAYIN_CAPTURE_COMPLETED, { CORRELATOR })

        assertEquals(CORRELATOR, seen.single().paymentCorrelator)
        assertEquals(session.sessionId, seen.single().sessionId)
    }

    /** With no session, the correlator reaches the recorder, which files the event under its own session. */
    @Test
    fun aPaymentRecordWithNoSessionCarriesItsCorrelator() {
        val seen = mutableListOf<String?>()
        TelemetryRecorders.install(
            object : TelemetryRecorder {
                override fun record(
                    event: String,
                    properties: Map<String, String>,
                ) = throw AssertionError("the correlator was dropped")

                override fun recordForPayment(
                    event: String,
                    properties: Map<String, String>,
                    paymentCorrelator: String?,
                ) {
                    seen += paymentCorrelator
                }
            },
        )

        TelemetryRecorders.recordForPayment(null, TelemetryEvents.PAYIN_CAPTURE_COMPLETED, { CORRELATOR })

        assertEquals(listOf<String?>(CORRELATOR), seen)
    }

    /** A recorder that keeps no correlator still receives the event and its properties, by either route. */
    @Test
    fun aRecorderKeepingNoCorrelatorStillReceivesThePaymentsEvent() {
        val seen = mutableListOf<Pair<String, Map<String, String>>>()
        TelemetryRecorders.install { event, properties -> seen += event to properties }

        listOf(aSession(), null).forEach { session ->
            TelemetryRecorders.recordForPayment(session, TelemetryEvents.PAYIN_CAPTURE_COMPLETED, { CORRELATOR }) {
                mapOf("outcome" to "approved")
            }
        }

        assertEquals(List(2) { TelemetryEvents.PAYIN_CAPTURE_COMPLETED to mapOf("outcome" to "approved") }, seen)
    }

    private fun aSession() =
        TelemetrySessionContext(
            entryPoint = "an-entry-point",
            environment = PayabliEnvironment.SANDBOX,
            sessionId = "a-session",
            device = TelemetryDeviceContext.NONE,
        )

    @Test
    fun clearingStopsDelivery() {
        val seen = mutableListOf<String>()
        TelemetryRecorders.install { event, _ -> seen += event }
        TelemetryRecorders.clear()

        TelemetryRecorders.record(TelemetryEvents.SDK_INITIALIZED)

        assertTrue(seen.isEmpty())
    }

    /**
     * Four types sharing no supertype below `RuntimeException`, because a single `IllegalStateException` kept a
     * catch narrowed to exactly that type green.
     */
    @Test
    fun aRecorderThatThrowsDoesNotReachTheCaller() {
        val failures =
            listOf(
                IllegalStateException("the client is stopped"),
                IllegalArgumentException("the event is not serializable"),
                ConcurrentModificationException("the queue changed under the flush"),
                java.util.NoSuchElementException("the batch was drained"),
            )

        failures.forEach { failure ->
            TelemetryRecorders.install { _, _ -> throw failure }

            TelemetryRecorders.record(TelemetryEvents.SDK_INITIALIZED) { mapOf("state" to "ready") }
        }
    }

    /** A checked failure and a recorder class that failed to load are reporting failures too. */
    @Test
    fun aCheckedOrLinkageFailureFromTheRecorderDoesNotReachTheCaller() {
        listOf(java.io.IOException("the queue file is gone"), NoClassDefFoundError("a recorder class"))
            .forEach { failure ->
                TelemetryRecorders.install { _, _ -> throw failure }

                TelemetryRecorders.record(TelemetryEvents.SDK_INITIALIZED)
                TelemetryRecorders.recordFor(aSession(), TelemetryEvents.SDK_INITIALIZED)
            }
    }

    /**
     * A payment's event reaches the recorder by one of three routes, and a failure thrown on any of them, by the
     * recorder or by the lambdas that build the correlator and the properties, stays out of the payment.
     */
    @Test
    fun aFailureRecordingAPaymentsEventDoesNotReachTheCaller() {
        listOf(java.io.IOException("the queue file is gone"), NoClassDefFoundError("a recorder class"))
            .forEach { failure ->
                val throwing = throwingRecorders(failure)
                listOf(
                    "no session" to null,
                    "a session" to aSession(),
                ).forEach { (route, session) ->
                    throwing.forEach { (kind, recorder) ->
                        TelemetryRecorders.install(recorder)
                        assertNothingEscapes("$kind, $route, ${failure.javaClass.simpleName}") {
                            TelemetryRecorders.recordForPayment(session, TelemetryEvents.PAYIN_CAPTURE_COMPLETED, {
                                CORRELATOR
                            })
                        }
                    }

                    TelemetryRecorders.install(sessionScopedRecorder { _, _ -> })
                    assertNothingEscapes("correlator, $route, ${failure.javaClass.simpleName}") {
                        TelemetryRecorders.recordForPayment(
                            session,
                            TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                            { throw failure },
                        )
                    }
                    assertNothingEscapes("properties, $route, ${failure.javaClass.simpleName}") {
                        TelemetryRecorders.recordForPayment(
                            session,
                            TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                            { CORRELATOR },
                        ) { throw failure }
                    }
                }
            }
    }

    /** The plain lambda route, which a session-scoped recorder never takes, with the lambdas throwing. */
    @Test
    fun aFailureBuildingAPaymentsValuesForAPlainRecorderDoesNotReachTheCaller() {
        listOf(java.io.IOException("the queue file is gone"), NoClassDefFoundError("a recorder class"))
            .forEach { failure ->
                TelemetryRecorders.install { _, _ -> }
                listOf(aSession(), null).forEach { session ->
                    assertNothingEscapes("correlator, ${failure.javaClass.simpleName}") {
                        TelemetryRecorders.recordForPayment(
                            session,
                            TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                            { throw failure },
                        )
                    }
                    assertNothingEscapes("properties, ${failure.javaClass.simpleName}") {
                        TelemetryRecorders.recordForPayment(
                            session,
                            TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                            { CORRELATOR },
                        ) { throw failure }
                    }
                }
            }
    }

    private fun throwingRecorders(failure: Throwable): List<Pair<String, TelemetryRecorder>> =
        listOf(
            "plain recorder" to TelemetryRecorder { _, _ -> throw failure },
            "session-scoped recorder" to sessionScopedRecorder { _, _ -> throw failure },
            "correlating recorder" to
                object : TelemetryRecorder {
                    override fun record(
                        event: String,
                        properties: Map<String, String>,
                    ): Unit = throw failure

                    override fun recordForPayment(
                        event: String,
                        properties: Map<String, String>,
                        paymentCorrelator: String?,
                    ): Unit = throw failure
                },
        )

    private fun sessionScopedRecorder(onSession: (String, TelemetrySessionContext) -> Unit): TelemetryRecorder =
        object : TelemetryRecorder, SessionScopedRecorder {
            override fun record(
                event: String,
                properties: Map<String, String>,
            ) = onSession(event, aSession())

            override fun recordForPayment(
                event: String,
                properties: Map<String, String>,
                paymentCorrelator: String?,
            ) = onSession(event, aSession().forPayment(paymentCorrelator))

            override fun record(
                event: String,
                properties: Map<String, String>,
                session: TelemetrySessionContext,
            ) = onSession(event, session)
        }

    private fun assertNothingEscapes(
        case: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (escaped: Throwable) {
            throw AssertionError("a failure reached the caller: $case", escaped)
        }
    }

    /** A capability built against an earlier core calls this signature from the `record` it inlined. */
    @Test
    fun theRuntimeFailureSignatureEarlierCapabilitiesInlinedStillResolves() {
        TelemetryRecorders::class.java
            .getMethod("refused", RuntimeException::class.java)
            .invoke(TelemetryRecorders, IllegalStateException("the client is stopped"))
    }

    /** An exhausted heap is not a reporting failure, and hiding it behind a telemetry warning hides it. */
    @Test(expected = OutOfMemoryError::class)
    fun anErrorIsNotAbsorbed() {
        TelemetryRecorders.install { _, _ -> throw OutOfMemoryError("the heap is gone") }

        TelemetryRecorders.record(TelemetryEvents.SDK_INITIALIZED)
    }

    /**
     * The assertion that keeps the laziness from being simplified away.
     *
     * An eager parameter would build the map on every instrumented operation in every app that never linked
     * the module, and nothing about that shows up as a failure: the events are identical either way.
     */
    @Test
    fun withNothingInstalledThePropertiesAreNeverBuilt() {
        var built = 0

        TelemetryRecorders.record(TelemetryEvents.SDK_INITIALIZED) {
            built++
            mapOf("state" to "ready")
        }

        assertEquals(0, built)
    }

    @Test
    fun theyAreBuiltOnceWhenSomethingIsListening() {
        var built = 0
        TelemetryRecorders.install { _, _ -> }

        TelemetryRecorders.record(TelemetryEvents.SDK_INITIALIZED) {
            built++
            mapOf("state" to "ready")
        }

        assertEquals(1, built)
    }

    @Test
    fun installingAgainReplacesTheOneBefore() {
        val first = mutableListOf<String>()
        val second = mutableListOf<String>()
        TelemetryRecorders.install { event, _ -> first += event }
        TelemetryRecorders.install { event, _ -> second += event }

        TelemetryRecorders.record(TelemetryEvents.SDK_INITIALIZED)

        assertTrue(first.isEmpty())
        assertEquals(listOf(TelemetryEvents.SDK_INITIALIZED), second)
    }

    private companion object {
        const val CORRELATOR = "q1w2e3r4t5y6u7i8o9p0aZ"
    }
}
