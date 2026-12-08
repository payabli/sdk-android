package com.payabli.example.app.demo.net

import com.payabli.example.app.demo.ui.taptopay.ActivationCodeEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** What the activation sheet does with the token server's answer: a code fills the boxes, anything else is a line. */
class TokenServerCodeAnswerTest {
    private fun answer(
        status: Int,
        json: String,
    ): TokenServerCodeAnswer = TokenServerCodeAnswer.from(JsonPostResult.Answered(status, json))

    @Test
    fun `an answer with a code fills the boxes with its leading zero kept`() {
        val answer = answer(200, """{"code":"012345","expiresAt":"later","resolvedFrom":"request"}""")

        assertEquals(TokenServerCodeAnswer.Code("012345"), answer)
        assertEquals("012345", ActivationCodeEntry.of((answer as TokenServerCodeAnswer.Code).code).digits)
    }

    @Test
    fun `a refusal is the status and the server's detail, and fills nothing`() {
        val answer =
            answer(404, """{"error":"Local token server failed","detail":"No pending Tap to Pay devices on e1."}""")

        assertEquals(TokenServerCodeAnswer.NoCode("HTTP 404: No pending Tap to Pay devices on e1."), answer)
    }

    @Test
    fun `a success with an empty code is no code`() {
        assertEquals(TokenServerCodeAnswer.NoCode("HTTP 200"), answer(200, """{"code":""}"""))
    }

    @Test
    fun `a success with a numeric code is no code`() {
        assertEquals(TokenServerCodeAnswer.NoCode("HTTP 200"), answer(200, """{"code":12345}"""))
    }

    @Test
    fun `another success status with a code is the code`() {
        assertEquals(TokenServerCodeAnswer.Code("654321"), answer(201, """{"code":"654321"}"""))
    }

    @Test
    fun `no status is no code even with a code in the body`() {
        assertEquals(TokenServerCodeAnswer.NoCode("HTTP 0"), answer(0, """{"code":"654321"}"""))
    }

    @Test
    fun `a refusal with no detail names the error`() {
        assertEquals(
            TokenServerCodeAnswer.NoCode("HTTP 403: Origin not allowed"),
            answer(403, """{"error":"Origin not allowed"}"""),
        )
    }

    @Test
    fun `a body that is not JSON is the status alone`() {
        assertEquals(TokenServerCodeAnswer.NoCode("HTTP 502"), answer(502, "Bad Gateway"))
    }

    @Test
    fun `the description never carries the code`() {
        assertFalse(answer(200, """{"code":"012345"}""").toString().contains("012345"))
    }

    @Test
    fun `the description of no code never carries the server's line, which can name the device`() {
        val answer = answer(400, """{"detail":"Activation challenge for device-0002 declined"}""")

        assertEquals(TokenServerCodeAnswer.NoCode("HTTP 400: Activation challenge for device-0002 declined"), answer)
        assertFalse(answer.toString(), answer.toString().contains("device-0002"))
    }
}
