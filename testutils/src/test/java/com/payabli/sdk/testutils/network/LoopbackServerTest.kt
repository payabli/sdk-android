package com.payabli.sdk.testutils.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Socket

class LoopbackServerTest {
    private fun LoopbackServer.sendAndClose(raw: String) {
        Socket(InetAddress.getByName("127.0.0.1"), baseUrl.substringAfterLast(':').toInt()).use { socket ->
            socket.getOutputStream().apply {
                write(raw.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
        }
    }

    private fun LoopbackServer.awaitClosedBeforeRequest(): Boolean {
        val stopsAt = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() - stopsAt < 0) {
            if (closedBeforeRequest.isNotEmpty()) return true
            Thread.sleep(5)
        }
        return false
    }

    private fun assertCutOffIsNotARequest(raw: String) {
        LoopbackServer().use { server ->
            server.sendAndClose(raw)

            assertTrue("the cut-off request was never seen closed", server.awaitClosedBeforeRequest())
            assertEquals("requests recorded", 0, server.recorded.size)
            assertEquals("bytes received", raw.length.toLong(), server.bytesReceived)
        }
    }

    @Test
    fun `a request line cut off part way is not a request`() = assertCutOffIsNotARequest("GET")

    @Test
    fun `a head cut off before its blank line is not a request`() =
        assertCutOffIsNotARequest("GET /api/ping HTTP/1.1\r\nHost: 127.0.0.1\r\n")

    @Test
    fun `a body cut off part way is not a request`() =
        assertCutOffIsNotARequest("POST /api/ping HTTP/1.1\r\nContent-Length: 10\r\n\r\n12345")
}
