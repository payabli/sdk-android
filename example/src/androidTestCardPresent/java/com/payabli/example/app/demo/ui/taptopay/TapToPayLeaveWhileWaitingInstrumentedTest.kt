package com.payabli.example.app.demo.ui.taptopay

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.payabli.example.app.demo.config.AutomaticActivationSetting
import com.payabli.example.app.demo.config.DemoConfiguration
import com.payabli.example.app.demo.config.TokenHostSource
import com.payabli.example.app.demo.config.TokenServerTarget
import com.payabli.example.app.demo.net.TokenServerActivation
import com.payabli.example.app.demo.net.TokenServerClient
import com.payabli.example.app.demo.net.TokenServerProbe
import com.payabli.example.app.demo.preflight.DeviceFacts
import com.payabli.example.app.demo.terminal.DemoTerminalController
import com.payabli.example.app.demo.ui.theme.PayabliDemoTheme
import com.payabli.example.app.drainHttpRequest
import com.payabli.example.app.sdk.DemoEnvironment
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A token server request left waiting when the screen goes, read from the drawn screen once it is back. The screen
 * runs over its real view model and a local token server that takes the activation ID report and holds every other
 * request, and it leaves the composition and comes back as a tab switch takes it.
 */
@RunWith(AndroidJUnit4::class)
class TapToPayLeaveWhileWaitingInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    private val server = HoldingTokenServer()
    private var onScreen by mutableStateOf(true)
    private var model: TapToPayViewModel? = null

    @After
    fun stop() {
        model?.viewModelScope?.cancel()
        server.close()
    }

    @Test
    fun getActivationCodeIsOfferedAgainOnceTheScreenIsBack() {
        render()
        compose.onNodeWithText("Set up the terminal").performScrollTo().performClick()
        compose.waitUntil(BOUND_MILLIS) { offered("Get activation code") }

        compose.onNodeWithText("Get activation code").performClick()
        assertTrue("the fetch never reached the server", server.held.await(BOUND_MILLIS, TimeUnit.MILLISECONDS))
        assertEquals("the fetch did not disable the button", 0, enabled("Get activation code"))
        leaveAndComeBack()

        compose.waitUntil(BACK_MILLIS) { offered("Get activation code") }
    }

    @Test
    fun theTokenCheckIsOfferedAgainOnceTheScreenIsBack() {
        render()
        compose.onNodeWithText("Check token endpoint").performScrollTo().performClick()
        assertTrue("the check never reached the server", server.held.await(BOUND_MILLIS, TimeUnit.MILLISECONDS))
        assertTrue("the check did not say it was running", compose.onAllNodesWithText("Checking…").count() > 0)
        leaveAndComeBack()

        compose.waitUntil(BACK_MILLIS) { offered("Check token endpoint") }
        assertEquals("the cancelled check left its line", 0, compose.onAllNodesWithText("Checking…").count())
        val outcomes = compose.onAllNodesWithText(TokenServerProbe.TOKEN_LABEL, substring = true).count()
        assertEquals("the check ended on its own rather than being cancelled", 0, outcomes)
    }

    private fun render() {
        val target = TokenServerTarget(server.baseUrl, TokenHostSource.Emulator)
        val client = TokenServerClient(target)
        compose.runOnUiThread {
            model =
                TapToPayViewModel(
                    terminal = DemoTerminalController(stepDelayMillis = 0),
                    tokenClient = client,
                    configuration =
                        DemoConfiguration(
                            entryPoint = "test6",
                            appId = PACKAGE,
                            signingCertificate = CERTIFICATE,
                            environment = DemoEnvironment.SANDBOX,
                            diagnosticsEnabled = false,
                        ),
                    readDeviceFacts = { FACTS },
                    tokenServer = target,
                    automaticActivation = AutomaticActivationSetting(initial = false),
                    activationPlan = PendingActivationPlan(),
                    tokenServerActivation = TokenServerActivation.over { client },
                )
        }
        val shownModel = checkNotNull(model)
        val actions = TapToPayActions.from(shownModel)
        compose.setContent {
            PayabliDemoTheme {
                val state by shownModel.uiState.collectAsState()
                if (onScreen) TapToPayScreen(state = state, actions = actions)
            }
        }
        compose.waitForIdle()
    }

    /** Takes the screen out of the composition and puts it back, keeping its view model, as a tab switch does. */
    private fun leaveAndComeBack() {
        onScreen = false
        compose.waitForIdle()
        onScreen = true
        compose.waitForIdle()
    }

    private fun enabled(text: String): Int = compose.onAllNodes(hasText(text) and isEnabled()).count()

    private fun offered(text: String): Boolean = enabled(text) > 0

    private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.count(): Int = fetchSemanticsNodes().size

    private companion object {
        const val BOUND_MILLIS = 5_000L

        /** Well under the token check's 5 s read timeout, so a check that ends on its own is not read as cancelled. */
        const val BACK_MILLIS = 2_000L
        const val PACKAGE = "com.payabli.example.app"
        const val CERTIFICATE = "AB:CD"

        /** A device on which the readiness checks pass, so setup is offered. */
        val FACTS =
            DeviceFacts(
                isEmulator = false,
                model = "Pixel 8",
                apiLevel = 34,
                readerSupported = true,
                hasNfcHardware = true,
                isNfcEnabled = true,
                playServicesInstalled = true,
                playStoreInstalled = true,
                packageName = PACKAGE,
                signingCertificateDigest = CERTIFICATE,
            )
    }
}

/**
 * A token server on the device's loopback that takes an activation ID report and holds every other request until it
 * is closed.
 *
 * @property held counted down once a request is being held.
 */
private class HoldingTokenServer : java.io.Closeable {
    private val listener = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
    private val release = CountDownLatch(1)
    val held = CountDownLatch(1)
    val baseUrl = "http://127.0.0.1:${listener.localPort}"

    private val accepting =
        thread(isDaemon = true) {
            runCatching {
                while (!listener.isClosed) {
                    val socket = listener.accept()
                    thread(isDaemon = true) { socket.use(::answer) }
                }
            }
        }

    private fun answer(socket: Socket) {
        runCatching {
            val input = socket.getInputStream()
            val requestLine = requestLine(input)
            drainHttpRequest(input)
            if ("/payabli/activation-id" in requestLine) {
                socket.getOutputStream().apply {
                    write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                    flush()
                }
            } else {
                held.countDown()
                release.await(HOLD_MILLIS, TimeUnit.MILLISECONDS)
            }
        }
    }

    /**
     * Reads the request line, up to and including its line break.
     *
     * @param input the request.
     * @return the request line, without its line break.
     */
    private fun requestLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0 || byte == '\n'.code) break
            line.write(byte)
        }
        return line.toString(Charsets.US_ASCII.name()).trimEnd('\r')
    }

    override fun close() {
        release.countDown()
        listener.close()
        accepting.join(HOLD_MILLIS)
    }

    private companion object {
        const val HOLD_MILLIS = 30_000L
    }
}
