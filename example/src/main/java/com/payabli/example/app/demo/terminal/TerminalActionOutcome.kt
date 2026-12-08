package com.payabli.example.app.demo.terminal

/**
 * The four things the Tap to pay screen can ask the terminal to do.
 *
 * @property step the step a failure names in the log, in this app's words.
 */
enum class TerminalAction(
    val label: String,
    val step: String,
) {
    Initialize("Set up the terminal", "setup"),
    Reinitialize("Re-initialize", "setup"),
    Charge("Charge", "charge"),
    Activate("Activate device", "activation"),
    ;

    /** Whether this action sets the terminal up. */
    val setsUp: Boolean get() = this == Initialize || this == Reinitialize
}

/**
 * The single line the screen shows after an action.
 *
 * A function over a [Result], so the four actions cannot drift into four different ways of reporting
 * the same thing, and so the wording is testable without a screen.
 */
object TerminalActionOutcome {
    fun success(
        action: TerminalAction,
        detail: String = "",
    ): String = if (detail.isEmpty()) "✓ ${action.label} succeeded" else "✓ ${action.label}: $detail"

    /**
     * The line this app shows for the error, with no step name: the step list beside the line shows which step
     * failed.
     *
     * @param error the failure the action met.
     * @return the line the screen shows for the action's outcome.
     */
    fun failure(error: Throwable): String = "✗ ${describe(error)}"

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
}
