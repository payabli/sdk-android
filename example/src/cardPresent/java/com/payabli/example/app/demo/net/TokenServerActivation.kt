package com.payabli.example.app.demo.net

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The local token server's two activation routes, a testing shortcut.
 *
 * Not a pattern for a production app, which never fetches its own activation code: the merchant's backend decides
 * who may request one and how it reaches the merchant, who types it in.
 */
interface TokenServerActivation {
    /**
     * Asks the token server for a pending device's activation code.
     *
     * @param entry the entry point the device belongs to.
     * @param deviceId the device's activation ID.
     * @return the code the token server issued, or the line that says why it issued none.
     */
    suspend fun issueCode(
        entry: String,
        deviceId: String,
    ): TokenServerCodeAnswer

    /**
     * Tells the token server this device's activation ID, so a code requested without one is issued for this device.
     *
     * @param entry the entry point the device belongs to.
     * @param deviceId the device's activation ID.
     * @return whether the token server took it, and the line that says why not when it did not.
     */
    suspend fun reportId(
        entry: String,
        deviceId: String,
    ): ActivationIdReport

    companion object {
        /**
         * The routes on the token server [client] reaches.
         *
         * @param client read on every call, so a launch override of the token server's address applies.
         * @return the routes over that client's JSON POST.
         */
        fun over(client: () -> TokenServerClient): TokenServerActivation = ClientTokenServerActivation(client)
    }
}

/** What the token server did with a reported activation ID. */
sealed interface ActivationIdReport {
    /** The token server took it. */
    data object Reported : ActivationIdReport

    /**
     * The token server did not take it.
     *
     * @property line why: `HTTP <status>`, then the server's detail when it gave one, or the transport's words.
     */
    data class NotTaken(
        val line: String,
    ) : ActivationIdReport {
        /** The line's length and never the line, whose detail can name the device. */
        override fun toString(): String = "NotTaken(line of ${line.length} characters)"
    }
}

private class ClientTokenServerActivation(
    private val client: () -> TokenServerClient,
) : TokenServerActivation {
    override suspend fun issueCode(
        entry: String,
        deviceId: String,
    ): TokenServerCodeAnswer {
        val result = client().postJson(ACTIVATION_CODE_PATH, bodyFor(entry, deviceId), ISSUE_TIMEOUT_MILLIS)
        return TokenServerCodeAnswer.from(result)
    }

    override suspend fun reportId(
        entry: String,
        deviceId: String,
    ): ActivationIdReport =
        when (val result = client().postJson(ACTIVATION_ID_PATH, bodyFor(entry, deviceId), REPORT_TIMEOUT_MILLIS)) {
            is JsonPostResult.Answered ->
                if (result.status in SUCCESS_RANGE) {
                    ActivationIdReport.Reported
                } else {
                    ActivationIdReport.NotTaken(TokenServerCodeAnswer.statusLine(result.status, result.body))
                }
            is JsonPostResult.Unreachable -> ActivationIdReport.NotTaken(result.message)
        }

    /**
     * The JSON both routes take.
     *
     * @param entry the entry point the device belongs to.
     * @param deviceId the device's activation ID.
     * @return `{entry, deviceId}`.
     */
    private fun bodyFor(
        entry: String,
        deviceId: String,
    ) = buildJsonObject {
        put("entry", JsonPrimitive(entry))
        put("deviceId", JsonPrimitive(deviceId))
    }

    private companion object {
        const val ACTIVATION_CODE_PATH = "/payabli/activation-code"
        const val ACTIVATION_ID_PATH = "/payabli/activation-id"
        const val ISSUE_TIMEOUT_MILLIS = 60_000
        const val REPORT_TIMEOUT_MILLIS = 15_000
        val SUCCESS_RANGE = 200..299
    }
}
