package com.payabli.sdk.payin.ui

import android.content.pm.ApplicationInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext

/** Whether a second form over a drawn flow throws; null reads it from whether the host app is debuggable. */
internal val LocalPayInFormStopsOnASecondForm = staticCompositionLocalOf<Boolean?> { null }

/** Which form may submit a flow, and which forms draw it. Read and written on the main thread only. */
internal class PayInFormLease {
    /** The one form that may submit. Null after a success, while the form that made it may still draw the flow. */
    internal var holder: Any? by mutableStateOf(null)

    /** The holder, and any form whose success gave the flow back and that still draws it. */
    internal val drawers = mutableStateSetOf<Any>()

    /** Whether any form draws the flow. */
    internal val drawn: Boolean get() = drawers.isNotEmpty()
}

/** One form's place at the lease of the flow it is handed. */
internal interface PayInFormSeat {
    /** Whether the form draws the flow: it took it, and has not been skipped since. */
    val draws: Boolean

    /** Whether the form may drop what its method has no box for: it holds the flow, or no other form draws it. */
    val drops: Boolean

    /** The form's submission succeeded: it gives the flow back and stays drawn. */
    fun complete()

    /**
     * Takes the flow back for a submission when the form gave it up on a success and it is free, and skips the form
     * for good when another form has taken it.
     *
     * @return whether the form may send.
     */
    fun takeToSubmit(): Boolean
}

/**
 * Holds [lease] for one form from the composition that takes it until the form completes, leaves or is abandoned. A
 * form that replaces another over the flow in one composition takes it when that composition is applied, after the
 * other has given it back, so only a form still facing a holder then is a second form.
 */
internal class LeaseHold(
    private val lease: PayInFormLease,
    private val stops: Boolean,
) : PayInFormSeat,
    RememberObserver {
    private var held by mutableStateOf(false)
    private var skipped by mutableStateOf(false)

    override val draws: Boolean
        get() = held && !skipped

    override val drops: Boolean
        get() = lease.holder === this || (lease.holder == null && lease.drawers.singleOrNull() === this)

    init {
        takeIfFree()
    }

    private fun takeIfFree(): Boolean {
        if (lease.holder == null) lease.holder = this
        val holds = lease.holder === this
        if (holds) {
            held = true
            lease.drawers += this
        }
        return holds
    }

    override fun onRemembered() {
        if (takeIfFree()) return
        skipped = true
        check(!stops) {
            "One PayabliPayIn is drawn by two PayabliPayInForms. A flow is drawn by one form at a time; give each form its own."
        }
    }

    override fun complete() = giveBack()

    override fun takeToSubmit(): Boolean {
        if (skipped) return false
        if (takeIfFree()) return true
        skipped = true
        lease.drawers -= this
        return false
    }

    override fun onForgotten() = leave()

    override fun onAbandoned() = leave()

    private fun giveBack() {
        if (lease.holder === this) lease.holder = null
    }

    private fun leave() {
        giveBack()
        lease.drawers -= this
    }
}

/**
 * This form's place at the flow [lease] belongs to. A second form over a drawn flow is a host's mistake: a debuggable
 * app stops on it, and otherwise the form is skipped for good, drawing nothing.
 *
 * @param lease the lease of the flow the form is handed.
 * @return the form's seat, which says whether it draws the flow.
 * @throws IllegalStateException when another form draws the flow as this one appears, in a debuggable app.
 */
@Composable
internal fun rememberPayInFormSeat(lease: PayInFormLease): PayInFormSeat {
    val stops =
        LocalPayInFormStopsOnASecondForm.current
            ?: (LocalContext.current.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    return remember(lease) { LeaseHold(lease, stops) }
}
