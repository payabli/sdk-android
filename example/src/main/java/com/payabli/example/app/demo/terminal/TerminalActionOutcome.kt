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
            TerminalAction.Initialize, TerminalAction.Reinitialize -> "$SUCCEEDED Reader ready"
            TerminalAction.Activate -> "$SUCCEEDED Device activated"
            TerminalAction.Charge -> "$SUCCEEDED Charged · txn $detail"
            TerminalAction.Close -> "$SUCCEEDED Closed · txn $detail"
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
     * The line under a step: its own action's last line, or the session's reason when the step failed and that
     * line does not say why. A finished step drops a failure, which belongs to a later step, as a refused reader
     * does; a success shows only while [holds]; a blocked or skipped step shows none.
     *
     * @param status the step's status.
     * @param own the line the step's own action last left, or empty.
     * @param holds whether what a success line claims is still true of the session.
     * @param stateLine the session's reason for the failure.
     * @return the line the step shows, or empty for none.
     */
    fun stepLine(
        status: StepStatus,
        own: String,
        holds: Boolean = true,
        stateLine: () -> String,
    ): String {
        val line =
            when (status) {
                StepStatus.Failed -> if (isFailure(own)) own else stateLine()
                StepStatus.Done -> if (own.startsWith(SUCCEEDED)) own else ""
                StepStatus.Blocked, StepStatus.NotNeeded -> ""
                StepStatus.Current, StepStatus.InProgress -> own
            }
        return if (line.startsWith(SUCCEEDED) && !holds) "" else line
    }

    /** Whether [line] reports a failure, which the screen draws in the error colour. */
    fun isFailure(line: String): Boolean = line.startsWith(FAILED)

    private const val SUCCEEDED = "✓"
    private const val FAILED = "✗"
}
