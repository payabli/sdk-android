package com.payabli.example.app.demo.net

/** What the token server answered to a JSON POST, or why nothing answered. */
internal sealed interface JsonPostResult {
    /**
     * The server answered, with any status, a failure included.
     *
     * @property status the HTTP status.
     * @property body the response body, empty when there was none or it was over the size limit.
     */
    data class Answered(
        val status: Int,
        val body: String,
    ) : JsonPostResult {
        /** The body's size and never the body, which can carry an activation code. */
        override fun toString(): String = "Answered(status=$status, bytes=${body.encodeToByteArray().size})"
    }

    /**
     * Nothing answered.
     *
     * @property message the transport's own words.
     */
    data class Unreachable(
        val message: String,
    ) : JsonPostResult
}
