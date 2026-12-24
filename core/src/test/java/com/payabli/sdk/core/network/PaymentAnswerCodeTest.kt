package com.payabli.sdk.core.network

import com.payabli.sdk.core.model.PayabliErrorType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PaymentAnswerCodeTest {
    private data class Row(
        val code: String,
        val refusesPayer: Boolean = false,
        val openAs: PayabliErrorType? = null,
    )

    private val rows =
        listOf(
            Row("D0200", refusesPayer = true),
            Row("D1004", refusesPayer = true),
            Row("E9005", refusesPayer = true),
            Row("E9051", refusesPayer = true),
            Row("E9060", openAs = PayabliErrorType.UNKNOWN),
            Row("E9999", openAs = PayabliErrorType.SERVER_ERROR),
            Row("A0001"),
            Row("E9001"),
            Row("e9060"),
            Row(" E9060"),
            Row("9060"),
            Row("d0329"),
            Row(""),
        )

    private val statuses = listOf(200, 400, 401, 402, 409, 422, 500)

    private fun answer(
        statusCode: Int,
        body: String,
    ) = PayabliResponse(statusCode, emptyMap(), body.toByteArray(Charsets.UTF_8))

    private fun forEachRowAndStatus(check: (row: Row, response: PayabliResponse, label: String) -> Unit) =
        rows.forEach { row ->
            statuses.forEach { status ->
                check(row, answer(status, """{"code":"${row.code}"}"""), "'${row.code}' at $status")
            }
        }

    @Test
    fun `a code reads the same at every status`() =
        forEachRowAndStatus { row, response, label ->
            when (val read = PaymentAnswerCode.of(response)) {
                is PaymentAnswerCode.PayerRefused -> {
                    assertEquals(label, row, Row(read.code, refusesPayer = true))
                }

                is PaymentAnswerCode.OutcomeOpen -> {
                    assertEquals(label, row, Row(read.code, openAs = read.type))
                }

                null -> {
                    assertEquals(label, row, Row(row.code))
                }
            }
        }

    @Test
    fun `only an A code is an approval and only a D code is a decline`() =
        listOf("A0000", "D0101", "E9005", "E9051", "E9060", "a0001", "d0329", " A0000", "").forEach { code ->
            assertEquals("'$code'", code == "A0000", PaymentAnswerCode.isApproval(code))
            assertEquals("'$code'", code == "D0101", PaymentAnswerCode.isDecline(code))
        }

    @Test
    fun `each transport check answers only for a 401 carrying its own kind of code`() =
        forEachRowAndStatus { row, response, label ->
            val unauthorized = response.statusCode == 401
            assertEquals(
                label,
                unauthorized && row.refusesPayer,
                PaymentAnswerCode.isPayerRefusalAnswered401(response),
            )
            assertEquals(
                label,
                unauthorized && row.openAs != null,
                PaymentAnswerCode.isOpenOutcomeAnswered401(response),
            )
        }

    @Test
    fun `a body that names no code as text decides nothing`() =
        listOf(
            "",
            "{}",
            "not json",
            "[]",
            """{"code":9005}""",
            """{"responseCode":9005}""",
            """{"code":null}""",
        ).forEach { body ->
            val response = answer(401, body)
            assertNull(body, PaymentAnswerCode.of(response))
            assertFalse(body, PaymentAnswerCode.isPayerRefusalAnswered401(response))
            assertFalse(body, PaymentAnswerCode.isOpenOutcomeAnswered401(response))
        }
}
