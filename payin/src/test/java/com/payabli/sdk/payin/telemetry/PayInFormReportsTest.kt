package com.payabli.sdk.payin.telemetry

import com.payabli.sdk.core.telemetry.TelemetryEvents
import com.payabli.sdk.core.telemetry.TelemetryProperty
import com.payabli.sdk.core.telemetry.TelemetryRecorders
import com.payabli.sdk.payin.form.PayInField
import com.payabli.sdk.payin.form.PayInFieldError
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * What a refusal reports about the form: only the boxes a payer types into.
 *
 * The amount and the fees are set by the host app, so their refusal is an integration error and is reported on
 * the operation's own event, never as a payer's validation error.
 */
class PayInFormReportsTest {
    private val recorded = mutableListOf<Pair<String, Map<String, String>>>()

    @Before
    fun install() {
        TelemetryRecorders.install { event, properties -> recorded += event to properties }
    }

    @After
    fun clear() {
        TelemetryRecorders.clear()
    }

    @Test
    fun aRefusedAmountOrFeeIsNotReported() {
        PayInFormReports.None.refusedFields(
            listOf(PayInField.Amount, PayInField.ServiceFee, PayInField.SurchargeFee)
                .associateWith { PayInFieldError.NotAccepted },
        )

        assertEquals(emptyList<Pair<String, Map<String, String>>>(), validationErrors())
    }

    @Test
    fun aRefusedFieldThePayerTypesIsStillReported() {
        PayInFormReports.None.refusedFields(
            mapOf(
                PayInField.CardNumber to PayInFieldError.NotAccepted,
                PayInField.Amount to PayInFieldError.NotAccepted,
            ),
        )

        assertEquals(
            listOf(
                mapOf(
                    TelemetryProperty.FIELD.key to "card_number",
                    TelemetryProperty.REASON.key to "notAccepted",
                ),
            ),
            validationErrors().map { it.second },
        )
    }

    private fun validationErrors() = recorded.filter { it.first == TelemetryEvents.FORM_VALIDATION_ERROR }
}
