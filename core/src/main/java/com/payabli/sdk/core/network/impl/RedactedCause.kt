package com.payabli.sdk.core.network.impl

import com.payabli.sdk.core.logging.impl.ThrowableRenderer
import com.payabli.sdk.core.model.RedactedFailure

/**
 * Stands in for a failure whose message can quote its input, such as a response body or a request path,
 * keeping the type and the stack trace and dropping the text. Crash reporters render a whole cause chain,
 * so a redacted cause built here ends the chain unless it is given a redacted [cause].
 *
 * @param original the failure whose type and frames are kept.
 * @param cause the next redacted link, or `null` to end the chain here.
 */
internal class RedactedCause(
    original: Throwable,
    cause: RedactedCause? = null,
) : Exception(original.javaClass.name, cause),
    RedactedFailure {
    init {
        stackTrace = original.stackTrace
    }

    internal companion object {
        /**
         * Redacts [original] and each of its causes, up to the depth [ThrowableRenderer] renders, and stops at a
         * cause already in the chain.
         *
         * @param original the outermost failure.
         * @return the redacted outermost failure, carrying each redacted cause in order.
         */
        fun chainOf(original: Throwable): RedactedCause {
            val links = mutableListOf(original)
            var next = original.cause
            while (next != null && links.size <= ThrowableRenderer.MAX_CAUSE_DEPTH && links.none { it === next }) {
                links += next
                next = next.cause
            }
            var redacted = RedactedCause(links.last())
            for (index in links.lastIndex - 1 downTo 0) {
                redacted = RedactedCause(links[index], redacted)
            }
            return redacted
        }
    }
}
