package com.payabli.sdk.core.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tests that keep the catalog reportable.
 *
 * Every one of these fails at build time for a mistake that would otherwise be invisible: an event whose
 * name is a shape nothing accepts, or a key nothing records, is dropped in silence at the far end and looks
 * exactly like an event that was never emitted.
 */
class TelemetryCatalogTest {
    /** Two to four dot-separated segments, a lowercase first letter, no underscores and no hyphens. */
    private val nameShape = Regex("^[a-z][A-Za-z0-9]*(\\.[A-Za-z][A-Za-z0-9]*){1,3}$")

    private val declaredNames: List<String> = constantsOf(TelemetryEvents::class.java, TelemetryEvents)

    @Test
    fun everyDeclaredNameIsReportable() {
        assertTrue("no names were found by reflection", declaredNames.size > 20)
        declaredNames.forEach {
            assertTrue("$it does not match the accepted shape", nameShape.matches(it))
            assertTrue("$it is ${it.length} characters", it.length <= MAX_NAME_LENGTH)
        }
    }

    @Test
    fun everyDeclaredNameHasARow() {
        val missing = declaredNames.filter { it !in TelemetryCatalog.events }
        assertEquals(emptyList<String>(), missing)
    }

    /** The name is retired and not reused, so the catalog drops it. */
    @Test
    fun theRetiredDisabledEventCannotBeEmitted() {
        assertNull(TelemetryCatalog.scrub("sdk.telemetryDisabled", emptyMap()))
    }

    @Test
    fun anEventOutsideTheCatalogIsDroppedWhole() {
        assertNull(TelemetryCatalog.scrub("payin.capture.invented", mapOf("outcome" to "approved")))
    }

    @Test
    fun everyAllowedKeyIsOneOfTheDeclaredProperties() {
        val declaredKeys = TelemetryProperty.entries.map { it.key }.toSet()

        TelemetryCatalog.events.forEach { event ->
            TelemetryCatalog.allowedKeys(event).forEach { key ->
                assertTrue("$event declares $key, which is not a property key", key in declaredKeys)
                assertTrue("$key is ${key.length} characters", key.length <= TelemetryCatalog.MAX_KEY_LENGTH)
            }
        }
    }

    @Test
    fun aKeyTheEventDoesNotDeclareIsDropped() {
        val scrubbed =
            TelemetryCatalog.scrub(
                TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                mapOf(
                    TelemetryProperty.OUTCOME.key to "approved",
                    "cardNumber" to "4111111111111111",
                    "amount" to "12.34",
                ),
            )

        assertEquals(mapOf(TelemetryProperty.OUTCOME.key to "approved"), scrubbed)
    }

    @Test
    fun everyPayInCompletionCarriesItsOrigin() {
        listOf(
            TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
            TelemetryEvents.PAYIN_AUTHORIZE_COMPLETED,
            TelemetryEvents.PAYIN_STORE_METHOD_COMPLETED,
            TelemetryEvents.PAYIN_VOID_COMPLETED,
            TelemetryEvents.PAYIN_READ_COMPLETED,
        ).forEach { event ->
            val scrubbed =
                TelemetryCatalog.scrub(
                    event,
                    mapOf(TelemetryProperty.ORIGIN.key to TelemetryProperties.Origin.DIRECT),
                )

            assertEquals(event, mapOf(TelemetryProperty.ORIGIN.key to TelemetryProperties.Origin.DIRECT), scrubbed)
        }
    }

    @Test
    fun everyPayInCompletionCarriesItsFailureType() {
        listOf(
            TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
            TelemetryEvents.PAYIN_AUTHORIZE_COMPLETED,
            TelemetryEvents.PAYIN_STORE_METHOD_COMPLETED,
            TelemetryEvents.PAYIN_VOID_COMPLETED,
            TelemetryEvents.PAYIN_READ_COMPLETED,
        ).forEach { event ->
            val scrubbed =
                TelemetryCatalog.scrub(
                    event,
                    mapOf(TelemetryProperty.FAILURE_TYPE.key to "NullPointerException"),
                )

            assertEquals(event, mapOf(TelemetryProperty.FAILURE_TYPE.key to "NullPointerException"), scrubbed)
        }
    }

    /** A send under a held idempotency key counts its attempt; the store and the read hold no key. */
    @Test
    fun onlyAPayInCompletionUnderAHeldKeyCarriesItsAttempt() {
        val attempt = mapOf(TelemetryProperty.ATTEMPT.key to "2")
        listOf(
            TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
            TelemetryEvents.PAYIN_AUTHORIZE_COMPLETED,
            TelemetryEvents.PAYIN_VOID_COMPLETED,
        ).forEach { event ->
            assertEquals(event, attempt, TelemetryCatalog.scrub(event, attempt))
        }
        listOf(
            TelemetryEvents.PAYIN_STORE_METHOD_COMPLETED,
            TelemetryEvents.PAYIN_READ_COMPLETED,
        ).forEach { event ->
            assertEquals(event, emptyMap<String, String>(), TelemetryCatalog.scrub(event, attempt))
        }
    }

    /** A capture, an authorization and a void keep a correlator of the right shape; every other event drops it. */
    @Test
    fun onlyAPaymentCompletionKeepsItsCorrelator() {
        val correlator = "q1w2e3r4t5y6u7i8o9p0aZ"
        val payments =
            setOf(
                TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                TelemetryEvents.PAYIN_AUTHORIZE_COMPLETED,
                TelemetryEvents.PAYIN_VOID_COMPLETED,
            )
        payments.forEach { event ->
            assertEquals(event, correlator, TelemetryCatalog.paymentCorrelator(event, correlator))
            assertNull(event, TelemetryCatalog.paymentCorrelator(event, null))
        }
        (TelemetryCatalog.events - payments + "not.an.event").forEach { event ->
            assertNull(event, TelemetryCatalog.paymentCorrelator(event, correlator))
        }
    }

    /** Exactly 22 characters of `[A-Za-z0-9_-]`: no padding, no standard-alphabet characters, no key. */
    @Test
    fun aCorrelatorIsTwentyTwoBase64UrlCharacters() {
        listOf("q1w2e3r4t5y6u7i8o9p0aZ", "47DEQpj8HBSa-_TImW-5JA", "AAAAAAAAAAAAAAAAAAAAAA").forEach {
            assertTrue(it, TelemetryCatalog.isPaymentCorrelator(it))
        }
        listOf(
            "",
            "q1w2e3r4t5y6u7i8o9p0a",
            "q1w2e3r4t5y6u7i8o9p0aZx",
            "47DEQpj8HBSa+/TImW+5JA",
            "47DEQpj8HBSa-_TImW-5J=",
            "q1w2e3r4t5y6u7i8o9p0a ",
            "q1w2e3r4t5y6u7i8o9p0a\n",
            "q1w2e3r4t5y6u7i8o9p0a\u00e9",
            "3f2a1c4e-0b6d-4e8f-9a1b-2c3d4e5f6a7b",
        ).forEach { assertFalse(it, TelemetryCatalog.isPaymentCorrelator(it)) }
    }

    /** The failure events an entry point reports through, per the record's system and card-present rows. */
    @Test
    fun everyEntryPointFailureEventCarriesItsFailureType() {
        listOf(
            TelemetryEvents.SDK_INITIALIZE_FAILED,
            TelemetryEvents.AUTH_TOKEN_FAILED,
            TelemetryEvents.TTP_INITIALIZE_FAILED,
            TelemetryEvents.TTP_CHARGE_FAILED,
            TelemetryEvents.TTP_CLOSE_FAILED,
        ).forEach { event ->
            val scrubbed =
                TelemetryCatalog.scrub(
                    event,
                    mapOf(TelemetryProperty.FAILURE_TYPE.key to "NullPointerException"),
                )

            assertEquals(event, mapOf(TelemetryProperty.FAILURE_TYPE.key to "NullPointerException"), scrubbed)
        }
    }

    /** What the host was told about a close goes on `ttp.close.failed`, and on no other event. */
    @Test
    fun onlyAFailedCloseCarriesWhatTheHostWasToldAboutIt() {
        val told =
            mapOf(
                TelemetryProperty.CAPTURE.key to "charged",
                TelemetryProperty.HTTP_STATUS.key to "400",
            )
        assertEquals(told, TelemetryCatalog.scrub(TelemetryEvents.TTP_CLOSE_FAILED, told))
        assertEquals(
            mapOf(TelemetryProperty.REASON.key to "processor_no_record"),
            TelemetryCatalog.scrub(
                TelemetryEvents.TTP_CLOSE_FAILED,
                mapOf(TelemetryProperty.REASON.key to "processor_no_record"),
            ),
        )
        for (event in TelemetryCatalog.events - TelemetryEvents.TTP_CLOSE_FAILED) {
            assertEquals(event, emptyMap<String, String>(), TelemetryCatalog.scrub(event, told))
        }
    }

    /**
     * The record gives `ttp.attestation.failed` and `ttp.nfc.failed` no `failure_type`, so the catalog
     * drops it there, which is why the widening above is per event rather than on the `FAILED` set.
     */
    @Test
    fun theFailuresTheRecordGivesNoFailureTypeDropIt() {
        listOf(
            TelemetryEvents.TTP_ATTESTATION_FAILED,
            TelemetryEvents.TTP_NFC_FAILED,
        ).forEach { event ->
            val scrubbed =
                TelemetryCatalog.scrub(
                    event,
                    mapOf(TelemetryProperty.FAILURE_TYPE.key to "NullPointerException"),
                )

            assertEquals(event, emptyMap<String, String>(), scrubbed)
        }
    }

    @Test
    fun everyCloseEventCarriesItsOrigin() {
        listOf(
            TelemetryEvents.TTP_CLOSE_STARTED,
            TelemetryEvents.TTP_CLOSE_SUCCEEDED,
            TelemetryEvents.TTP_CLOSE_FAILED,
        ).forEach { event ->
            val scrubbed =
                TelemetryCatalog.scrub(
                    event,
                    mapOf(TelemetryProperty.ORIGIN.key to TelemetryProperties.Origin.CHARGE),
                )

            assertEquals(event, mapOf(TelemetryProperty.ORIGIN.key to TelemetryProperties.Origin.CHARGE), scrubbed)
        }
    }

    @Test
    fun aValueTooLongIsDroppedRatherThanTruncated() {
        val scrubbed =
            TelemetryCatalog.scrub(
                TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                mapOf(TelemetryProperty.OUTCOME.key to "a".repeat(TelemetryCatalog.MAX_VALUE_LENGTH + 1)),
            )

        assertEquals(emptyMap<String, String>(), scrubbed)
    }

    @Test
    fun anEmptyValueIsDropped() {
        val scrubbed =
            TelemetryCatalog.scrub(
                TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                mapOf(TelemetryProperty.OUTCOME.key to ""),
            )

        assertEquals(emptyMap<String, String>(), scrubbed)
    }

    @Test
    fun aValueOutsidePrintableAsciiIsDropped() {
        val scrubbed =
            TelemetryCatalog.scrub(
                TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                mapOf(
                    TelemetryProperty.OUTCOME.key to "approved",
                    // A non-breaking space, which reads as an ordinary one and is not ASCII.
                    TelemetryProperty.CODE.key to "declined\u00A0",
                ),
            )

        assertEquals(mapOf(TelemetryProperty.OUTCOME.key to "approved"), scrubbed)
    }

    @Test
    fun noEventDeclaresMorePropertiesThanMayBeReported() {
        TelemetryCatalog.events.forEach {
            assertTrue(
                "$it declares ${TelemetryCatalog.allowedKeys(it).size} keys",
                TelemetryCatalog.allowedKeys(it).size <= TelemetryCatalog.MAX_PROPERTIES,
            )
        }
    }

    /** Every `String` constant a vocabulary object declares, so a new one joins these checks by existing. */
    private fun constantsOf(
        type: Class<*>,
        instance: Any,
    ): List<String> =
        type.declaredFields
            .filter { it.type == String::class.java }
            .map { it.get(instance) as String }

    private companion object {
        const val MAX_NAME_LENGTH = 64
    }
    // --- what leaves at once ---

    /**
     * The rule reads the outcome, so one event name is on both sides of it.
     *
     * This is the case a set of names cannot express: `payin.capture.completed` is the same event whether the
     * payment was taken or declined, and only one of those is worth interrupting a batch for.
     */
    @Test
    fun anOutcomeCarryingEventIsJudgedByItsOutcome() {
        val waits = TelemetryProperties.Outcome.SUCCESSFUL
        val leaves =
            setOf(
                TelemetryProperties.Outcome.DECLINED,
                TelemetryProperties.Outcome.REFUSED,
                TelemetryProperties.Outcome.FAILED,
                TelemetryProperties.Outcome.REFUSED_LOCALLY,
                TelemetryProperties.Outcome.INTERRUPTED,
            )

        waits.forEach { outcome ->
            assertFalse(
                outcome,
                TelemetryCatalog.forcesSend(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to outcome),
                ),
            )
        }
        leaves.forEach { outcome ->
            assertTrue(
                outcome,
                TelemetryCatalog.forcesSend(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to outcome),
                ),
            )
        }
    }

    /** Every outcome is on one side or the other, so a new one cannot be silently unclassified. */
    @Test
    fun everyOutcomeIsAccountedFor() {
        val all =
            setOf(
                TelemetryProperties.Outcome.SUCCEEDED,
                TelemetryProperties.Outcome.APPROVED,
                TelemetryProperties.Outcome.DECLINED,
                TelemetryProperties.Outcome.REFUSED,
                TelemetryProperties.Outcome.FAILED,
                TelemetryProperties.Outcome.REFUSED_LOCALLY,
                TelemetryProperties.Outcome.INTERRUPTED,
            )

        assertTrue(
            "an outcome exists that is neither successful nor a reason to send",
            all.containsAll(TelemetryProperties.Outcome.SUCCESSFUL),
        )
        all.forEach { outcome ->
            val forced =
                TelemetryCatalog.forcesSend(
                    TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                    mapOf(TelemetryProperty.OUTCOME.key to outcome),
                )
            assertEquals(outcome, outcome !in TelemetryProperties.Outcome.SUCCESSFUL, forced)
        }
    }

    /**
     * An unrecognised outcome forces a send.
     *
     * The safe direction, and the one a mistake should fall in: an outcome added and not classified is
     * reported early rather than held for a batch that may never leave.
     */
    @Test
    fun anOutcomeNobodyClassifiedIsSentRatherThanHeld() {
        assertTrue(
            TelemetryCatalog.forcesSend(
                TelemetryEvents.PAYIN_CAPTURE_COMPLETED,
                mapOf(TelemetryProperty.OUTCOME.key to "somethingNobodyNamedYet"),
            ),
        )
    }

    /** The events whose name is the whole story. They carry no outcome to read. */
    @Test
    fun anEventWhoseNameMeansFailureAlwaysLeavesAtOnce() {
        TelemetryCatalog.immediateEvents.forEach { event ->
            assertTrue(event, TelemetryCatalog.forcesSend(event, emptyMap()))
        }
    }

    /** And every one of them is an event this catalog will actually report. */
    @Test
    fun everyImmediateEventIsInTheCatalog() {
        assertTrue(
            TelemetryCatalog.immediateEvents.minus(TelemetryCatalog.events).toString(),
            TelemetryCatalog.events.containsAll(TelemetryCatalog.immediateEvents),
        )
    }

    /** The eviction count is declared for the overflow event, and for no other. */
    @Test
    fun droppedIsCarriedByTheOverflowEventOnly() {
        assertEquals(
            mapOf(TelemetryProperty.DROPPED.key to "6"),
            TelemetryCatalog.scrub(TelemetryEvents.TELEMETRY_OVERFLOW, mapOf(TelemetryProperty.DROPPED.key to "6")),
        )
        val carriers =
            TelemetryCatalog.events.filter {
                TelemetryProperty.DROPPED.key in
                    TelemetryCatalog.allowedKeys(it)
            }
        assertEquals(listOf(TelemetryEvents.TELEMETRY_OVERFLOW), carriers)
    }

    /**
     * A token failure waits for its batch: the upload rides the session's own token, so a send forced by the
     * failure cannot deliver, and a session that never minted would ask the provider again to make it.
     */
    @Test
    fun aTokenFailureWaitsForItsBatch() {
        assertFalse(TelemetryEvents.AUTH_TOKEN_FAILED in TelemetryCatalog.immediateEvents)
        assertFalse(
            TelemetryCatalog.forcesSend(
                TelemetryEvents.AUTH_TOKEN_FAILED,
                mapOf(TelemetryProperty.OUTCOME.key to TelemetryProperties.Outcome.FAILED),
            ),
        )
    }

    /** The overflow event waits for its batch: it reports a gap, not a failure that needs sending now. */
    @Test
    fun theOverflowEventWaitsForItsBatch() {
        assertFalse(TelemetryEvents.TELEMETRY_OVERFLOW in TelemetryCatalog.immediateEvents)
        assertFalse(
            TelemetryCatalog.forcesSend(
                TelemetryEvents.TELEMETRY_OVERFLOW,
                mapOf(TelemetryProperty.DROPPED.key to "6"),
            ),
        )
    }

    /** A start, or a plain success, waits for its batch. Most of the stream is this. */
    @Test
    fun anEventThatReportsNothingWrongWaits() {
        listOf(
            TelemetryEvents.SDK_INITIALIZED to mapOf(TelemetryProperty.STATE.key to "ready"),
            TelemetryEvents.SDK_INITIALIZE_STARTED to mapOf(TelemetryProperty.STATE.key to "ready"),
            TelemetryEvents.AUTH_TOKEN_ACQUIRED to mapOf(TelemetryProperty.DURATION_MS.key to "12"),
            TelemetryEvents.AUTH_TOKEN_ACQUIRED to mapOf(TelemetryProperty.DURATION_MS.key to "8"),
        ).forEach { (event, properties) ->
            assertFalse(event, TelemetryCatalog.forcesSend(event, properties))
        }
    }
}
