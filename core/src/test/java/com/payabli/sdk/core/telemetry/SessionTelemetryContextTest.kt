package com.payabli.sdk.core.telemetry

import com.payabli.sdk.core.PayabliSession
import com.payabli.sdk.core.SdkState
import com.payabli.sdk.core.config.PayabliConfig
import com.payabli.sdk.core.config.PayabliEnvironment
import com.payabli.sdk.core.config.PayabliTokenProvider
import com.payabli.sdk.core.initializeWith
import com.payabli.sdk.core.network.PayabliRequest
import com.payabli.sdk.core.network.PayabliResponse
import com.payabli.sdk.core.network.PayabliTransport
import com.payabli.sdk.core.network.PayabliV2Envelope
import com.payabli.sdk.core.reset
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a reporting channel is allowed to learn about a session.
 *
 * The session holds the configuration and publishes none of it, so without this a sibling artifact has no way
 * to know which entry point and environment it is reporting for, and no identifier for the run.
 */
class SessionTelemetryContextTest {
    @After
    fun restoreProcessWideState() {
        runBlocking { PayabliSession.reset() }
        assertEquals(SdkState.Uninitialized, PayabliSession.state.value)
    }

    @Test
    fun theContextCarriesWhatEveryEventHasToReport() =
        runTest {
            val session = install(entryPoint = "an-entry-point")

            assertEquals("an-entry-point", session.telemetry.entryPoint)
            assertEquals(PayabliEnvironment.SANDBOX, session.telemetry.environment)
        }

    /** The environment and the device, and nothing else. */
    @Test
    fun theContextDescribesItsEnvironmentAndDevice() =
        runTest {
            val rendered = install().telemetry.toString()

            assertTrue(
                rendered,
                rendered.startsWith("TelemetrySessionContext(environment=${PayabliEnvironment.SANDBOX}, device="),
            )
        }

    /** It identifies one SDK lifetime, so it has to be fresh per install rather than per device or install. */
    @Test
    fun eachSessionGetsItsOwnIdentifier() =
        runTest {
            val first = install().telemetry.sessionId
            PayabliSession.reset()
            val second = install().telemetry.sessionId

            assertNotEquals(first, second)
        }

    @Test
    fun theIdentifierIsAShapeThatCanBeReported() =
        runTest {
            val sessionId = install().telemetry.sessionId

            assertTrue(sessionId, Regex("^[A-Za-z0-9_-]{8,64}$").matches(sessionId))
        }

    /** The entry point names a specific merchant, and this string reaches exception messages and reports. */
    @Test
    fun theContextWithholdsTheEntryPointFromItsOwnDescription() =
        runTest {
            val context = install(entryPoint = "a-named-merchant").telemetry

            assertFalse(context.toString().contains("a-named-merchant"))
        }

    /** A correlator is a value per payment, which a crash report has no use for. */
    @Test
    fun theContextWithholdsThePaymentCorrelatorFromItsOwnDescription() =
        runTest {
            val context = install().telemetry.forPayment(A_CORRELATOR)

            assertFalse(context.toString(), context.toString().contains(A_CORRELATOR))
        }

    @Test
    fun aPaymentAndAnEntryPointAreEachKeptWhenTheOtherIsSet() =
        runTest {
            val session = install(entryPoint = "an-entry-point").telemetry

            val paymentFirst = session.forPayment(A_CORRELATOR).forEntryPoint("another-entry-point")
            val entryFirst = session.forEntryPoint("another-entry-point").forPayment(A_CORRELATOR)

            listOf(paymentFirst, entryFirst).forEach { context ->
                assertEquals(A_CORRELATOR, context.paymentCorrelator)
                assertEquals("another-entry-point", context.entryPoint)
                assertEquals(session.sessionId, context.sessionId)
                assertEquals(session.environment, context.environment)
                assertSame(session.device, context.device)
            }
            assertNull(session.paymentCorrelator)
        }

    @Test
    fun aContextAlreadyCarryingTheCorrelatorIsReturnedAsItIs() =
        runTest {
            val session = install().telemetry

            assertSame(session, session.forPayment(null))
            val grouped = session.forPayment(A_CORRELATOR)
            assertSame(grouped, grouped.forPayment(A_CORRELATOR))
            assertNull(grouped.forPayment(null).paymentCorrelator)
        }

    private suspend fun install(entryPoint: String = "an-entry-point"): PayabliSession =
        PayabliSession
            .initializeWith(
                PayabliConfig(
                    entryPoint = entryPoint,
                    environment = PayabliEnvironment.SANDBOX,
                    tokenProvider = PayabliTokenProvider { "a-minted-token" },
                ),
            ) { UnusedTransport }

    /** No request is made by any of these; the session only has to be installed. */
    private object UnusedTransport : PayabliTransport {
        override suspend fun execute(request: PayabliRequest): PayabliResponse =
            throw UnsupportedOperationException("no request is made")

        override suspend fun <T> execute(
            request: PayabliRequest,
            payloadSerializer: KSerializer<T>,
        ): PayabliV2Envelope<T> = throw UnsupportedOperationException("no request is made")
    }

    private companion object {
        const val A_CORRELATOR = "q1w2e3r4t5y6u7i8o9p0aZ"
    }
}
