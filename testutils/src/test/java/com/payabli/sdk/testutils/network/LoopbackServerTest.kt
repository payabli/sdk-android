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
        val stopsAt = System.nanoTime() + 10_000_000_000L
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

    /** Sends a whole GET and returns how long the response's status line took to arrive. */
    private fun LoopbackServer.millisToStatusLine(): Long =
        Socket(InetAddress.getByName("127.0.0.1"), baseUrl.substringAfterLast(':').toInt()).use { socket ->
            val startedAt = System.nanoTime()
            socket.getOutputStream().apply {
                write("GET /api/ping HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val input = socket.getInputStream()
            while (true) {
                val byte = input.read()
                if (byte < 0 || byte == '\n'.code) break
            }
            (System.nanoTime() - startedAt) / 1_000_000
        }

    @Test
    fun `a later pacing call replaces an earlier one rather than mixing with it`() {
        LoopbackServer().use { server ->
            server.respondWith(200, "ok").dribbleBodyAfterHead(30).dribbleBody(30)

            val took = server.millisToStatusLine()

            // "HTTP/1.1 200 Status" and its line break are 21 bytes, so a status line dribbled at 30 ms takes over 600.
            assertTrue("the status line arrived in $took ms, so it was sent at once", took >= 400)
        }
    }

    @Test
    fun `closing ends a response stalled part way, rather than leaving it to write later`() {
        val server = LoopbackServer().respondWith(200, "0123456789").stallMidBody(2, 10_000)
        server.millisToStatusLine()

        val startedAt = System.nanoTime()
        server.close()
        val took = (System.nanoTime() - startedAt) / 1_000_000

        assertTrue("close() took $took ms behind a stalled response", took < 1_000)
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
