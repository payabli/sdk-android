package com.payabli.example.app.demo.terminal

import com.payabli.example.app.demo.diagnostics.DiagnosticsStore

/**
 * The Tap to Pay screen's log: each session state name the SDK reported, and the line each failed step left.
 *
 * Newest first: the interesting line during a payment is the one that just happened, and a reader
 * should not have to scroll to reach it. At most [LIMIT] lines, for the same reason [DiagnosticsStore]
 * is bounded: this is on screen, and a long session would otherwise grow without limit.
 *
 * A value type, so it can live inside an immutable UI state.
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
