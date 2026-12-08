package com.payabli.example.app.demo.flow

import com.payabli.example.app.demo.preflight.Readiness
import com.payabli.example.app.demo.terminal.TerminalAction
import com.payabli.example.app.demo.terminal.TerminalFailureReason
import com.payabli.example.app.demo.terminal.TerminalSessionState

/**
 * What taking a contactless payment asks for, in the order the SDK needs it.
 *
 * Pure, and outside `ui`, so the sequence can be checked against every state the session can be in.
 */
object TerminalSteps {
    /**
     * The session cannot say that an activation succeeded or that an action is running: it reports Ready for
     * an activated device and one that never needed it, and reaches Ready before the call that took it there.
     */
    fun forCharging(
        readiness: Readiness,
        session: TerminalSessionState,
        activationFailed: Boolean,
        chargeFailed: Boolean = false,
        working: TerminalAction? = null,
        activated: Boolean = false,
        readerDenied: Boolean = false,
        charged: Boolean = false,
        setupAskedAgain: Boolean = false,
    ): List<FlowStep> {
        val device = deviceStatus(readiness)

        val enable =
            when {
                device != StepStatus.Done -> StepStatus.Blocked
                // Before the session is read. The call that starts the terminal publishes its final
                // state and stays suspended after it, so reading the session alone marked this step
                // done and handed the sequence on while the work was still running.
                working == TerminalAction.Initialize ||
                    working == TerminalAction.Reinitialize -> StepStatus.InProgress
                session == TerminalSessionState.Ready || session.isCharging -> StepStatus.Done
                // The service said the device is not waiting for a code, so its next step is this one, not
                // activation, which the session still reports as pending.
                setupAskedAgain -> StepStatus.Failed
                // Activation is a separate step, so reaching it means this one finished.
                session == TerminalSessionState.PendingActivation -> StepStatus.Done
                // Activating chains an initialize, which walks back through this step's own states.
                // Without this the spinner jumps back here while step 3 is the one running.
                working == TerminalAction.Activate -> StepStatus.Done
                session in WORKING -> StepStatus.InProgress
                // Before BROKEN, which this session is: every call this step makes succeeded, and the
                // refusal belongs to the step that cannot happen.
                readerDenied -> StepStatus.Done
                session in BROKEN -> StepStatus.Failed
                else -> StepStatus.Current
            }

        val activation =
            when {
                // Ordered. Reading the recorded outcome first lets a stale failure report itself
                // while the sequence is still on the step before.
                enable != StepStatus.Done -> StepStatus.Blocked
                // Before the session, for the same reason step 2 is: activating publishes Ready and
                // stays suspended after it, so reading the session first finished this step and
                // handed on the one after it while the activation was still running.
                working == TerminalAction.Activate -> StepStatus.InProgress
                // Done and NotNeeded both let the next step run. They say different things to a
                // reader, and only the caller knows which happened.
                activated -> StepStatus.Done
                session == TerminalSessionState.Ready || session.isCharging -> StepStatus.NotNeeded
                // Before the recorded failure: activating chains an initialize, so a denied reader
                // surfaces as this call throwing after the code was accepted.
                readerDenied -> StepStatus.Done
                // The session cannot tell a refused activation from one that was never needed, so
                // the outcome is recorded and read here.
                activationFailed -> StepStatus.Failed
                session == TerminalSessionState.PendingActivation -> StepStatus.Current
                else -> StepStatus.NotNeeded
            }

        val charge =
            when {
                // From the step before. Checking only for a ready session let a device whose checks
                // had not passed offer a charge alongside the check it was still asking for.
                !activation.isFinished -> StepStatus.Blocked
                // The session never reached Ready, so nothing below would report this at all.
                readerDenied -> StepStatus.Failed
                session.isCharging -> StepStatus.InProgress
                working == TerminalAction.Charge && session == TerminalSessionState.Ready -> StepStatus.InProgress
                chargeFailed && session == TerminalSessionState.Ready -> StepStatus.Failed
                charged && session == TerminalSessionState.Ready -> StepStatus.Done
                session == TerminalSessionState.Ready -> StepStatus.Current
                else -> StepStatus.Blocked
            }

        return listOf(
            FlowStep(
                title = "Check the device",
                detail = "Tap to Pay needs particular hardware, an OS floor and a signed build.",
                status = device,
            ),
            FlowStep(
                title = "Set up the terminal",
                detail = "The SDK attests the device and fetches its configuration.",
                status = enable,
            ),
            FlowStep(
                title = "Activate this device",
                detail = "A device the merchant has not registered needs an activation code once.",
                status = activation,
            ),
            FlowStep(
                title = "Take a payment",
                detail = "The reader is already up, so this waits for a card and returns what it charged.",
                status = charge,
            ),
        )
    }

    /**
     * What the screen offers to recover from, or null when it offers nothing. Not a step: it shows only while
     * the session is in a state the full setup repairs.
     *
     * The device check stands in for the iOS sample's token step, the step before any setup, so nothing is
     * offered until it is done.
     *
     * @param readiness what the device check found.
     * @param session where the session has got to.
     * @param failureReason why it failed, or null when it has not or named no reason.
     * @return [TerminalRecovery.SessionExpired] for an expired session, [TerminalRecovery.SessionErrored] for one
     *   that failed for a reason a setup can repair, and null otherwise.
     */
    fun recovery(
        readiness: Readiness,
        session: TerminalSessionState,
        failureReason: TerminalFailureReason?,
    ): TerminalRecovery? =
        when {
            deviceStatus(readiness) != StepStatus.Done -> null
            session == TerminalSessionState.SessionExpired -> TerminalRecovery.SessionExpired
            session == TerminalSessionState.Error && failureReason !in REFUSED -> TerminalRecovery.SessionErrored
            else -> null
        }

    private fun deviceStatus(readiness: Readiness): StepStatus =
        when (readiness) {
            Readiness.Ready -> StepStatus.Done
            Readiness.ActionNeeded -> StepStatus.Current
            Readiness.NotAvailable -> StepStatus.Failed
        }

    /**
     * The failures no setup repairs: the phone, the configuration or the SDK has to change. The step that
     * failed shows why, and is retried from its own row once someone has changed what it names.
     */
    private val REFUSED =
        setOf(
            TerminalFailureReason.DeviceIneligible,
            TerminalFailureReason.ConfigurationRejected,
            TerminalFailureReason.SdkInternalError,
        )

    /** The session is doing something and the app is waiting on it. */
    private val WORKING =
        setOf(
            TerminalSessionState.AttestingDevice,
            TerminalSessionState.FetchingConfig,
            TerminalSessionState.InitializingReader,
            TerminalSessionState.Reinitializing,
        )

    /** The session stopped, and starting it again is the way forward. */
    private val BROKEN =
        setOf(
            TerminalSessionState.Error,
            TerminalSessionState.SessionExpired,
        )
}

/**
 * What the screen is recovering from. Both share one control, the full setup, so the line is keyed on the cause.
 *
 * @property line what the full setup does about this cause, in the iOS sample's words.
 */
enum class TerminalRecovery(
    val line: String,
) {
    /** The session expired holding its attested identity. */
    SessionExpired(
        "The session expired. This runs the full setup, attesting again only if the attested identity is gone.",
    ),

    /**
     * The session errored. Some paths clear the attested identity and some keep it, and which ran is not
     * knowable from outside, so the setup that works for both runs.
     */
    SessionErrored(
        "The session errored. This runs the full setup, re-using the attested identity when it is still held " +
            "and attesting again when it is not.",
    ),
}
