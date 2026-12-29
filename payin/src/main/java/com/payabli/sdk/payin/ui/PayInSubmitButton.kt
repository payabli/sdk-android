package com.payabli.sdk.payin.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import com.payabli.sdk.payin.R
import com.payabli.sdk.payin.form.PayInFormStyle
import com.payabli.sdk.payin.payment.PayabliPayInOperation

/**
 * Submits the form. Material's own button, so it carries the host's color and shape.
 * `heightIn` sets a minimum, so the label keeps its room at a large font scale.
 *
 * @param text what the button reads.
 * @param busyText what it reads while a submission runs.
 * @param enabled whether the payer may tap it.
 * @param isSubmitting whether a submission is running.
 * @param isHeld whether the host holds the button, which then keeps [text], shows the spinner and says it is in progress. A running submission shows instead.
 * @param style the form's style.
 * @param onClick what a tap does.
 */
@Composable
internal fun PayInSubmitButton(
    text: String,
    busyText: String,
    enabled: Boolean,
    isSubmitting: Boolean,
    isHeld: Boolean,
    style: PayInFormStyle,
    onClick: () -> Unit,
) {
    val heldState = stringResource(R.string.payabli_payin_submit_held).takeIf { isHeld && !isSubmitting }
    // No shape here. Material gives a Button the host's button shape, and passing the field shape
    // made this one unlike every other button in the app, and made fieldShape move two things.
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = MINIMUM_TOUCH_TARGET)
                .semantics { heldState?.let { stateDescription = it } },
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(style.spacing.header),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isSubmitting || isHeld) {
                // Sized from the type beside it, so it grows with the host's typography and with the
                // font scale. A fixed size here is one an integrator cannot reach.
                //
                // A TextStyle may carry no size, and toDp throws on that rather than returning a
                // default, so a host whose typography leaves one unset would crash the button.
                val fontSize = LocalTextStyle.current.fontSize
                val diameter =
                    if (fontSize.isSpecified) {
                        with(LocalDensity.current) { fontSize.toDp() }
                    } else {
                        MINIMUM_TOUCH_TARGET / 3
                    }
                // The spinner is a stop of its own for a screen reader, and a held button already says it is in progress.
                val spoken = if (heldState == null) Modifier else Modifier.clearAndSetSemantics { }
                CircularProgressIndicator(
                    modifier = spoken.size(diameter),
                    strokeWidth = diameter * SPINNER_STROKE_FRACTION,
                    color = LocalContentColor.current,
                )
            }
            Text(text = if (isSubmitting) busyText else text)
        }
    }
}

/** What the button reads for one operation, and what it reads while that operation runs. */
internal enum class PayInSubmitText(
    @StringRes val idle: Int,
    @StringRes val busy: Int,
) {
    Capture(R.string.payabli_payin_submit_capture, R.string.payabli_payin_busy_capture),
    Authorize(R.string.payabli_payin_submit_authorize, R.string.payabli_payin_busy_authorize),
    StoreMethod(R.string.payabli_payin_submit_store_method, R.string.payabli_payin_busy_store_method),
    ;

    companion object {
        fun of(operation: PayabliPayInOperation): PayInSubmitText =
            when (operation) {
                is PayabliPayInOperation.Capture -> Capture
                is PayabliPayInOperation.Authorize -> Authorize
                is PayabliPayInOperation.StoreMethod -> StoreMethod
            }
    }
}

/** Android's accessibility guideline for anything tappable. */
private val MINIMUM_TOUCH_TARGET = 48.dp

/** A share of the spinner's own diameter, so the stroke stays in proportion at any type size. */
private const val SPINNER_STROKE_FRACTION = 0.12f
