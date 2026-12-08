package com.payabli.example.app.demo.terminal

/**
 * The Tap to Pay screen's log: each session state name the SDK reported and each failed step's line, newest first.
 * At most [LIMIT] lines, since it is on screen and a long session would otherwise grow it without bound.
 */
data class TerminalLog(
    val entries: List<String> = emptyList(),
) {
    /** Puts [line] first and drops the oldest line past [LIMIT]. */
    fun add(line: String): TerminalLog = copy(entries = (listOf(line) + entries).take(LIMIT))

    fun cleared(): TerminalLog = copy(entries = emptyList())

    val isEmpty: Boolean get() = entries.isEmpty()

    companion object {
        const val LIMIT: Int = 100
    }
}
