package com.payabli.sdk.core.network

import com.payabli.sdk.core.model.PayabliErrorType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PayabliAnswerCodesTest {
    private fun answer(
        statusCode: Int,
        body: String,
    ) = PayabliResponse(statusCode, emptyMap(), body.toByteArray(Charsets.UTF_8))

    @Test
    fun `E9060 and E9999 leave the outcome open, as UNKNOWN and SERVER_ERROR, and no other code does`() {
        assertEquals(PayabliErrorType.UNKNOWN, PayabliAnswerCodes.openOutcomeType(answer(400, """{"code":"E9060"}""")))
        assertEquals(
            PayabliErrorType.SERVER_ERROR,
            PayabliAnswerCodes.openOutcomeType(answer(400, """{"code":"E9999"}""")),
        )
        listOf("", "E9005", "E9051", "E9001", "e9060", "9060").forEach { code ->
            assertNull(code, PayabliAnswerCodes.openOutcomeType(answer(400, """{"code":"$code"}""")))
        }
    }

    @Test
    fun `an open-outcome code is read from the body at any status, and declared only at 401`() {
        listOf("E9060" to PayabliErrorType.UNKNOWN, "E9999" to PayabliErrorType.SERVER_ERROR).forEach { (code, type) ->
            listOf(400, 401, 402, 409, 500).forEach { status ->
                assertEquals(
                    "$code at $status",
                    type,
                    PayabliAnswerCodes.openOutcomeType(answer(status, """{"code":"$code"}""")),
                )
            }
            assertTrue("$code at 401", PayabliAnswerCodes.isOpenOutcome(answer(401, """{"code":"$code"}""")))
            assertFalse("$code at 400", PayabliAnswerCodes.isOpenOutcome(answer(400, """{"code":"$code"}""")))
        }
    }

    @Test
    fun `a D code, E9005 and E9051 refuse the payer at any status, and are declared only at 401`() {
        listOf("D0101", "D1004", "E9005", "E9051").forEach { code ->
            listOf(200, 400, 401, 402, 409, 422, 500).forEach { status ->
                assertEquals(
                    "$code at $status",
                    code,
                    PayabliAnswerCodes.payerRefusalCode(answer(status, """{"code":"$code"}""")),
                )
            }
            assertTrue("$code at 401", PayabliAnswerCodes.isPayerRefusal(answer(401, """{"code":"$code"}""")))
            assertFalse("$code at 400", PayabliAnswerCodes.isPayerRefusal(answer(400, """{"code":"$code"}""")))
        }
    }

    @Test
    fun `a 401 with no code, another code, a non-string code or no JSON is neither a refusal nor an open outcome`() {
        listOf(
            "",
            "{}",
            "not json",
            "[]",
            """{"code":"E9001"}""",
            """{"code":"d0329"}""",
            """{"code":"A0000"}""",
            """{"code":9005}""",
            """{"responseCode":9005}""",
            """{"code":null}""",
        ).forEach { body ->
            val response = answer(401, body)
            assertNull(body, PayabliAnswerCodes.payerRefusalCode(response))
            assertFalse(body, PayabliAnswerCodes.isPayerRefusal(response))
            assertNull(body, PayabliAnswerCodes.openOutcomeType(response))
            assertFalse(body, PayabliAnswerCodes.isOpenOutcome(response))
        }
    }
}
