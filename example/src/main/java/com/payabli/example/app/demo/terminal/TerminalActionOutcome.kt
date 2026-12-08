package com.payabli.example.app.demo.terminal

import com.payabli.example.app.demo.flow.StepStatus

/**
 * The things the Tap to pay screen can ask the terminal to do.
 *
 * @property step the step a failure names in the log, in this app's words.
 */
enum class TerminalAction(
    val step: String,
) {
    Initialize("setup"),
    Reinitialize("setup"),
    Charge("charge"),
    Activate("activation"),
    Close("close"),
    ;

    /** Whether this action sets the terminal up. */
    val setsUp: Boolean get() = this == Initialize || this == Reinitialize
}

/**
 * The line a step shows after its action.
 *
 * A function over a [Result], so the actions cannot drift into different ways of reporting the same thing,
 * and so the wording is testable without a screen. The line sits under its own step, so it names none.
 */
object TerminalActionOutcome {
    /**
     * @param action the action that succeeded.
     * @param detail the payment's transaction ID for a charge or a close, and unused otherwise.
     * @return the step's success line.
     */
    fun success(
        action: TerminalAction,
        detail: String = "",
    ): String =
        when (action) {
            TerminalAction.Initialize, TerminalAction.Reinitialize -> "✓ Reader ready"
            TerminalAction.Activate -> "✓ Device activated"
            TerminalAction.Charge -> "✓ Charged · txn $detail"
            TerminalAction.Close -> "✓ Closed · txn $detail"
        }

    /**
     * The line this app shows for the error, with no step name: the step it sits under shows which step
     * failed.
     *
     * @param error the failure the action met.
     * @return the line the screen shows for the action's outcome.
     */
    fun failure(error: Throwable): String = "$FAILED ${describe(error)}"

    private fun describe(error: Throwable): String =
        (error as? TerminalFailure)?.shown ?: error.message ?: error.javaClass.simpleName

    /** The whole mapping in one place, so a caller never has to remember which half to call. */
    fun from(
        action: TerminalAction,
        result: Result<String>,
    ): String =
        result.fold(
            onSuccess = { success(action, it) },
            onFailure = { failure(it) },
        )

    /**
     * The line under a step: its own action's last line, unless the step failed and that line does not say
     * why, as when a session state change failed it.
     *
     * @param status the step's status.
     * @param own the line the step's own action last left, or empty.
     * @param stateLine the session's reason for the failure.
     * @return the line the step shows, or empty for none.
     */
    fun stepLine(
        status: StepStatus,
        own: String,
        stateLine: () -> String,
    ): String = if (status == StepStatus.Failed && !own.startsWith(FAILED)) stateLine() else own

    private const val FAILED = "✗"
}
