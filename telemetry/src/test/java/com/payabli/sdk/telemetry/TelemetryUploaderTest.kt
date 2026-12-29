package com.payabli.sdk.telemetry

import com.payabli.sdk.core.PayabliSdkVersion
import com.payabli.sdk.core.config.PayabliEnvironment
import com.payabli.sdk.core.logging.LogLevel
import com.payabli.sdk.core.model.PayabliErrorType
import com.payabli.sdk.core.model.PayabliGenericException
import com.payabli.sdk.core.network.HttpMethod
import com.payabli.sdk.core.network.PayabliResponse
import com.payabli.sdk.core.telemetry.TelemetryDeviceContext
import com.payabli.sdk.core.telemetry.TelemetryEvents
import com.payabli.sdk.core.telemetry.TelemetryProperty
import com.payabli.sdk.core.telemetry.TelemetrySessionContext
import com.payabli.sdk.testutils.logging.RecordingSdkLogger
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryUploaderTest {
    private val logger = RecordingSdkLogger()

    private val context =
        TelemetrySessionContext(
            entryPoint = "an-entry-point",
            environment = PayabliEnvironment.SANDBOX,
            sessionId = "0f8d2a1c-4b6e-4a2f-9c3d-5e7f8a9b0c1d",
            device = aDevice(),
        )

    /**
     * The whole wire shape in one assertion.
     *
     * Every rule this body is held to is enforced by dropping the event in silence, so a change that broke one
     * would leave a client that reports nothing and says nothing. That makes a literal the right assertion
     * here: it fails on the character that changed rather than on the field somebody thought to check.
     */
    @Test
    fun theBatchIsTheShapeTheFarSideAccepts() =
        runTest {
            val transport = FakeTransport()
            val uploader = TelemetryUploader(transport, context, logger)

            uploader.send(
                listOf(
                    QueuedTelemetryEvent(
                        name = TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                        properties = mapOf(TelemetryProperty.OUTCOME.key to "approved"),
                        occurredAtMillis = 1_755_000_000_000,
                        session = context,
                    ),
                ),
            )

            assertEquals(
                """{"entry":"an-entry-point","events":[{"schemaVersion":"1",""" +
                    """"sdkVersion":"${PayabliSdkVersion.VALUE}",""" +
                    """"timestamp":"2025-08-12T12:00:00.000Z","sessionId":""" +
                    """"0f8d2a1c-4b6e-4a2f-9c3d-5e7f8a9b0c1d","entry":"an-entry-point",""" +
                    """"environment":"sandbox","event":"payin.capture.completed",""" +
                    """"properties":{"outcome":"approved"},""" +
                    """"deviceIdHash":"9f2c4b7e1a05d38c6e4b90f7c2a1d5e3","deviceType":"Softpos",""" +
                    """"deviceOs":"Android","osVersion":"14","modelName":"Pixel 7a"}]}""",
                transport.bodyAsText(),
            )
        }

    @Test
    fun theRequestNamesItsRouteAndDeclinesCredentialRecovery() =
        runTest {
            val transport = FakeTransport()

            TelemetryUploader(transport, context, logger).send(listOf(anEvent()))

            val request = transport.sent.single()
            assertEquals(HttpMethod.POST, request.method)
            assertEquals(TelemetryUploader.ROUTE, request.path)
            assertEquals(TelemetryUploader.ROUTE, request.route)
            // A 401 refuses this caller, not the credential it was sent with, so the refusal is not
            // recorded for a device setup to renew.
            assertFalse(request.isCredentialPinned)
            val refusal = request.isCallerRefusal
            assertTrue("a 401 refuses the caller", refusal(answered(401)))
            assertFalse("an accepted batch does not", refusal(FakeTransport.accepted()))
        }

    /**
     * The session id is on every event, not once per request.
     *
     * It is what ties a run together — one SDK lifetime, one id, across device routes, payments, the quota
     * signal and initialization alike. A batch that put it at the envelope level, or on some of its events,
     * leaves the rest unattributable to the run that produced them. The live and on-device tests assert this too and both
     * skip without a device or an endpoint, so it is pinned here where an ordinary run reaches it.
     */
    @Test
    fun everyEventInABatchCarriesTheSessionId() =
        runTest {
            val transport = FakeTransport()
            val batch =
                listOf(
                    anEvent(),
                    QueuedTelemetryEvent(
                        name = TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                        properties = mapOf(TelemetryProperty.OUTCOME.key to "approved"),
                        occurredAtMillis = 1_755_000_000_001,
                        session = context,
                    ),
                    QueuedTelemetryEvent(
                        name = TelemetryEvents.TTP_DEVICE_ATTEST_COMPLETED,
                        properties = emptyMap(),
                        occurredAtMillis = 1_755_000_000_002,
                        session = context,
                    ),
                )

            TelemetryUploader(transport, context, logger).send(batch)

            val body = transport.bodyAsText()
            assertEquals(
                "one session id per event, and no event without one",
                batch.size,
                body.split(""""sessionId":"${context.sessionId}"""").size - 1,
            )
        }

    /**
     * Which app, beside which merchant, since one entry point serves several of them.
     *
     * Both in the clear. The entry point is a public identifier, which Payabli's own embedded components put
     * in browser JavaScript, and it rides the batch envelope regardless because that is what authorizes the
     * request; a digest beside it would carry nothing the batch does not already say.
     */
    @Test
    fun theApplicationIsCarriedBesideTheEntryPoint() =
        runTest {
            val transport = FakeTransport()
            val installed =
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
                            packageName = "com.payabli.example.app",
                        ),
                )

            TelemetryUploader(transport, installed, logger).send(listOf(anEvent(installed)))

            val body = transport.bodyAsText()
            assertTrue(body, body.contains(""""entry":"an-entry-point""""))
            assertTrue(body, body.contains(""""packageName":"com.payabli.example.app""""))
        }

    /**
     * A device that gave the platform nothing is absent from the field, not blank in it.
     *
     * Absent and empty are different statements and only one of them is true: the SDK does not have an
     * identifier for this device, rather than having one that is the empty string.
     */
    @Test
    fun aBlankDeviceIdentifierIsOmittedRatherThanSentEmpty() =
        runTest {
            val transport = FakeTransport()
            val unidentified =
                TelemetrySessionContext(
                    entryPoint = "an-entry-point",
                    environment = PayabliEnvironment.SANDBOX,
                    sessionId = "0f8d2a1c-4b6e-4a2f-9c3d-5e7f8a9b0c1d",
                    device = TelemetryDeviceContext.NONE,
                )

            TelemetryUploader(transport, unidentified, logger).send(listOf(anEvent(unidentified)))

            val body = transport.bodyAsText()
            listOf("deviceIdHash", "deviceType", "deviceOs", "osVersion", "modelName", "packageName")
                .forEach { field ->
                    assertFalse("$field was sent by a run with no device: $body", body.contains(field))
                }
        }

    /**
     * An event of one payment carries its correlator as `idempotencyKeyHash`, beside the device facts and not
     * in properties, and under no other name.
     */
    @Test
    fun aPaymentsEventCarriesItsCorrelator() =
        runTest {
            val transport = FakeTransport()
            val grouped = context.forPayment(CORRELATOR)

            TelemetryUploader(transport, context, logger)
                .send(listOf(anEvent(grouped, TelemetryEvents.PAYIN_CAPTURE_COMPLETED)))

            val body = transport.bodyAsText()
            assertTrue(body, body.endsWith(""""modelName":"Pixel 7a","idempotencyKeyHash":"$CORRELATOR"}]}"""))
            assertFalse(body, body.contains("paymentCorrelator"))
        }

    /** An event of no payment has no correlator, and the field is left out rather than sent as null. */
    @Test
    fun anEventOfNoPaymentLeavesTheCorrelatorOut() =
        runTest {
            val transport = FakeTransport()

            TelemetryUploader(transport, context, logger).send(listOf(anEvent()))

            val body = transport.bodyAsText()
            assertFalse(body, body.contains("idempotencyKeyHash"))
        }

    /**
     * A queued event of no payment whose session carries a correlator still leaves it out: the body applies the
     * catalog's gate itself, whichever path built the event.
     */
    @Test
    fun aCorrelatorOnAnEventOfNoPaymentIsLeftOutOfTheBody() =
        runTest {
            val transport = FakeTransport()
            val grouped = context.forPayment(CORRELATOR)

            TelemetryUploader(transport, context, logger)
                .send(listOf(anEvent(grouped), anEvent(grouped, TelemetryEvents.TELEMETRY_OVERFLOW)))

            val body = transport.bodyAsText()
            assertFalse(body, body.contains("idempotencyKeyHash"))
            assertFalse(body, body.contains(CORRELATOR))
        }

    /**
     * The fixed fields are fixed, and a caller cannot reach them.
     *
     * Everything below the event name is added underneath the call, so an emitting site cannot omit one, and
     * a property named like one of them does not become one: properties are their own object on the wire.
     */
    @Test
    fun theDeviceFactsAreOnEveryEventAndNotReachableAsProperties() =
        runTest {
            val transport = FakeTransport()
            val event =
                QueuedTelemetryEvent(
                    name = TelemetryEvents.SDK_INITIALIZED,
                    properties = mapOf(TelemetryProperty.STATE.key to "ready"),
                    occurredAtMillis = 1_755_000_000_000,
                    session = context,
                )

            TelemetryUploader(transport, context, logger).send(listOf(event, event))

            val body = transport.bodyAsText()
            mapOf(
                "deviceType" to "Softpos",
                "deviceOs" to "Android",
                "osVersion" to "14",
                "modelName" to "Pixel 7a",
            ).forEach { (field, value) ->
                assertEquals(
                    "$field should be on both events exactly once each",
                    2,
                    body.split(""""$field":"$value""").size - 1,
                )
            }
            assertTrue(body.contains(""""properties":{"state":"ready"}"""))
        }

    @Test
    fun everyEventInABatchCarriesTheDeviceIdentifier() =
        runTest {
            val transport = FakeTransport()
            val batch = listOf(anEvent(), anEvent(), anEvent())

            TelemetryUploader(transport, context, logger).send(batch)

            assertEquals(
                "one device id per event, matching what registration sends",
                batch.size,
                transport.bodyAsText().split(""""deviceIdHash":"$DEVICE"""").size - 1,
            )
        }

    @Test
    fun anEmptyBatchIsNotSent() =
        runTest {
            val transport = FakeTransport()

            TelemetryUploader(transport, context, logger).send(emptyList())

            assertTrue(transport.sent.isEmpty())
        }

    @Test
    fun arefusedBatchAnswersKeepAndMakesOneRequest() =
        runTest {
            val transport = FakeTransport.refusing(statusCode = 401)

            val outcome = TelemetryUploader(transport, context, logger).send(listOf(anEvent()))

            assertEquals(SendOutcome.KEEP, outcome)
            assertEquals(1, transport.sent.size)
        }

    @Test
    fun aBatchSendsOnTheHeldCredentialOnly() =
        runTest {
            val transport = FakeTransport()

            TelemetryUploader(transport, context, logger).send(listOf(anEvent()))

            assertTrue(transport.sent.single().sendsOnHeldCredentialOnly)
        }

    @Test
    fun aBatchWithNoCredentialHeldAnswersKeepAndLogsBelowWarn() =
        runTest {
            val transport =
                FakeTransport { throw PayabliGenericException(PayabliErrorType.MISSING_TOKEN, "no token held") }

            val outcome = TelemetryUploader(transport, context, logger).send(listOf(anEvent()))

            assertEquals(SendOutcome.KEEP, outcome)
            val record = logger.records.single()
            assertEquals(LogLevel.DEBUG, record.level)
            assertTrue(record.message, record.message.startsWith("no token ready"))
        }

    @Test
    fun atransportFailureAnswersKeep() =
        runTest {
            assertEquals(
                SendOutcome.KEEP,
                TelemetryUploader(FakeTransport.failing(), context, logger).send(listOf(anEvent())),
            )
        }

    /**
     * The answer separates the one status that discards.
     *
     * Every other failure is about the caller or the transport, so a later flush may deliver the batch;
     * a 413 is about the body, which the same events would be refused for forever.
     */
    @Test
    fun theSendAnswerIsKeepForEveryFailureButARefusalForSize() =
        runTest {
            assertEquals(SendOutcome.SENT, TelemetryUploader(FakeTransport(), context, logger).send(listOf(anEvent())))
            for (status in listOf(401, 403, 429, 500)) {
                assertEquals(
                    "status $status was not answered keep",
                    SendOutcome.KEEP,
                    TelemetryUploader(FakeTransport.refusing(status), context, logger).send(listOf(anEvent())),
                )
            }
            assertEquals(
                SendOutcome.DISCARD,
                TelemetryUploader(FakeTransport.refusing(413), context, logger).send(listOf(anEvent())),
            )
            assertEquals(
                SendOutcome.KEEP,
                TelemetryUploader(FakeTransport.failing(), context, logger).send(listOf(anEvent())),
            )
        }

    @Test
    fun everyEnvironmentHasAReportableName() {
        // Every entry, not a fixed list of two. `entries` carries what the build added, so asserting the
        // checkout's pair would turn this suite red on any machine that set payabli.sdk.extraEnvironments,
        // which is the documented way to run against another environment.
        //
        // The pattern is the far side's rule for the reported value: lowercase, and no underscore, because an
        // event name carrying one is refused and the event dropped in silence.
        PayabliEnvironment.entries.forEach { environment ->
            assertTrue(environment.name, REPORTABLE.matches(environment.name))
        }
    }

    @Test
    fun theCommittedEnvironmentsAreAlwaysReportable() {
        // The two above are what a published build has, so they are named rather than derived: a run that
        // added an environment must not be the only run in which this is checked at all.
        assertEquals("sandbox", PayabliEnvironment.SANDBOX.name)
        assertEquals("production", PayabliEnvironment.PRODUCTION.name)
        assertTrue(
            PayabliEnvironment.entries.containsAll(listOf(PayabliEnvironment.SANDBOX, PayabliEnvironment.PRODUCTION)),
        )
    }

    private companion object {
        /** What the far side accepts as a reported environment. */
        val REPORTABLE = Regex("^[a-z][a-z0-9]*$")

        const val DEVICE = "9f2c4b7e1a05d38c6e4b90f7c2a1d5e3"

        const val CORRELATOR = "q1w2e3r4t5y6u7i8o9p0aZ"

        fun aDevice() =
            TelemetryDeviceContext(
                idHash = DEVICE,
                type = "Softpos",
                os = "Android",
                osVersion = "14",
                modelName = "Pixel 7a",
            )
    }

    private fun anEvent(
        session: TelemetrySessionContext = context,
        name: String = TelemetryEvents.SDK_INITIALIZED,
    ) = QueuedTelemetryEvent(
        name = name,
        properties = mapOf(TelemetryProperty.STATE.key to "ready"),
        occurredAtMillis = 1_755_000_000_000,
        session = session,
    )

    private fun answered(statusCode: Int): PayabliResponse =
        PayabliResponse(statusCode = statusCode, headers = emptyMap(), body = ByteArray(0))

    /**
     * A body that cannot be encoded is contained, not raised.
     *
     * `PayabliRequest.json` serializes as it builds, so assembling the request outside the guard put a
     * `RuntimeException` on the background coroutine that calls this, where it reaches the thread's default
     * handler and ends the host app. Nothing this module does may end a payment app.
     *
     * The unencodable value is reached through Java's map rather than through any input a call site can
     * produce: what is under test is the boundary, and a guard wider than the failures known today is worth
     * having only if tomorrow's does not have to be one of them.
     */
    @Test
    fun aBodyThatCannotBeEncodedDoesNotEscape() =
        runTest {
            val transport = FakeTransport()
            val uploader = TelemetryUploader(transport, context, logger)

            @Suppress("UNCHECKED_CAST")
            val unencodable =
                java.util.LinkedHashMap<String?, String>().apply { put(null, "a-value") } as Map<String, String>

            val sent =
                uploader.send(
                    listOf(
                        QueuedTelemetryEvent(
                            name = TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                            properties = unencodable,
                            occurredAtMillis = 1_755_000_000_000,
                            session = context,
                        ),
                    ),
                )

            assertEquals("an unbuildable batch went back to the queue", SendOutcome.DISCARD, sent)
            assertTrue("the request was assembled and sent anyway", transport.sent.isEmpty())
        }
}
