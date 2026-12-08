package com.payabli.example.app.demo.net

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The token server's answer to a request for an activation code. */
sealed interface TokenServerCodeAnswer {
    /**
     * A non-empty code from a success status, not yet checked for six digits.
     *
     * @property code the code as text, so a leading zero survives.
     */
    data class Code(
        val code: String,
    ) : TokenServerCodeAnswer {
        override fun toString(): String = "Code(redacted)"
    }

    /**
     * Anything else: a failure status, a success without a code, or no answer at all.
     *
     * @property line why: `HTTP <status>`, then the server's detail when it gave one, or the transport's words.
     */
    data class NoCode(
        val line: String,
    ) : TokenServerCodeAnswer {
        /** The line's length and never the line, whose detail can name the device. */
        override fun toString(): String = "NoCode(line of ${line.length} characters)"
    }

    companion object {
        /**
         * Reads what the token server answered: a code only from a success status with a non-empty `code` string.
         *
         * @param result the server's status and body, or why nothing answered.
         * @return the code, or the line that says why there is none.
         */
        internal fun from(result: JsonPostResult): TokenServerCodeAnswer =
            when (result) {
                is JsonPostResult.Answered -> {
                    val fields = fieldsOf(result.body)
                    val code = fields?.string("code")
                    if (result.status in SUCCESS_RANGE && !code.isNullOrEmpty()) {
                        Code(code)
                    } else {
                        NoCode(statusLine(result.status, fields))
                    }
                }
                is JsonPostResult.Unreachable -> NoCode(result.message)
            }

        /**
         * The line a refusal from the token server is shown as.
         *
         * @param status the HTTP status.
         * @param body the response body.
         * @return `HTTP <status>`, then the server's `detail`, or its `error` when it gave no detail.
         */
        fun statusLine(
            status: Int,
            body: String,
        ): String = statusLine(status, fieldsOf(body))

        private fun statusLine(
            status: Int,
            fields: JsonObject?,
        ): String {
            val detail = fields?.string("detail") ?: fields?.string("error")
            return "HTTP $status" + (detail?.let { ": $it" } ?: "")
        }

        /** The body's top-level fields, or null when it is not a JSON object. Keeps no part of a parse failure. */
        private fun fieldsOf(body: String): JsonObject? =
            try {
                Json.parseToJsonElement(body) as? JsonObject
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }

        /** A field's value when it is a JSON string; a number or a boolean is not one. */
        private fun JsonObject.string(name: String): String? =
            (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private val SUCCESS_RANGE = 200..299
    }
}
