package com.payabli.example.app.demo.ui.setup

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.tooling.preview.PreviewLightDark
import com.payabli.example.app.BuildConfig
import com.payabli.example.app.demo.config.DemoConfiguration
import com.payabli.example.app.demo.config.TokenHostDefaults
import com.payabli.example.app.demo.config.TokenHostResolver
import com.payabli.example.app.demo.preflight.CheckStatus
import com.payabli.example.app.demo.preflight.DeviceFacts
import com.payabli.example.app.demo.preflight.PreflightCheck
import com.payabli.example.app.demo.preflight.Readiness
import com.payabli.example.app.demo.ui.components.BorderedButton
import com.payabli.example.app.demo.ui.components.DemoIcons
import com.payabli.example.app.demo.ui.components.DemoScreen
import com.payabli.example.app.demo.ui.components.DetailRow
import com.payabli.example.app.demo.ui.components.PreviewSurface
import com.payabli.example.app.demo.ui.components.ReadinessCard
import com.payabli.example.app.demo.ui.components.RecheckWhenFocused
import com.payabli.example.app.demo.ui.components.SectionHeader
import com.payabli.example.app.demo.ui.components.SwitchRow
import com.payabli.example.app.demo.ui.nav.CARD_PRESENT_IN_BUILD
import com.payabli.example.app.demo.ui.theme.Dimens
import com.payabli.example.app.sdk.DemoEnvironment
import com.payabli.example.app.sdk.PayInForms
import kotlinx.coroutines.launch

/**
 * Everything the SDK was configured with, read back, and the sample's own switches.
 *
 * A value a session captured when it was created is shown as text; only a value read later gets a switch.
 *
 * @param state what the screen shows.
 * @param onProbeToken asks the token route for a token.
 * @param onProbeHealth asks the token server whether it is up.
 * @param onRecheck reads the device again.
 * @param onSuppliesDemoCustomerChange turns the customer number a capture sends on or off.
 * @param onShowSimpleCaptureChange shows or hides the Simple Capture tab.
 * @param onActivatesAutomaticallyChange turns the Tap to Pay screen's automatic activation on or off.
 * @param modifier applied to the screen.
 */
@Composable
fun SetupScreen(
    state: SetupUiState,
    onProbeToken: () -> Unit,
    onProbeHealth: () -> Unit,
    onRecheck: () -> Unit,
    onSuppliesDemoCustomerChange: (Boolean) -> Unit,
    onShowSimpleCaptureChange: (Boolean) -> Unit,
    onActivatesAutomaticallyChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    DemoScreen(title = "Configuration", modifier = modifier) {
        Section(
            title = "Integration",
            note = "Set in example/secrets.properties and captured when the app started.",
        ) {
            DetailRow(
                label = "Entry point",
                value = state.configuration.entryPoint,
                problem = state.configuration.entryPointProblem,
            )
            DetailRow(label = "App ID", value = state.configuration.appId)
            DetailRow(
                label = "Environment",
                value = "${state.configuration.environment.label} · ${state.configuration.environment.host}",
                problem = state.configuration.environmentProblem,
            )
            SwitchRow(
                label = "Show Simple Capture",
                checked = state.showSimpleCapture,
                note = "Adds a fifth tab: one screen, the fewest calls a card capture takes.",
                onCheckedChange = onShowSimpleCaptureChange,
            )
        }

        SupportSection(state)

        Section(
            title = "Token endpoint",
            note = "Resolved for this run. The app fetches its own token here; the SDK is not involved.",
        ) {
            DetailRow(label = "Server", value = state.tokenServer.baseUrl)
            // The routes, not just the host. "Check token" calls exchange-token: the access-token
            // route serves a cached value, and a token provider has to mint on every call.
            DetailRow(label = "Token route", value = state.tokenServer.accessTokenUrl)
            DetailRow(label = "Health route", value = state.tokenServer.healthUrl)
            DetailRow(label = "Chosen because", value = state.tokenServer.explanation)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing),
            ) {
                BorderedButton(
                    text = "Check token",
                    icon = DemoIcons.CheckToken,
                    onClick = onProbeToken,
                    enabled = !state.isProbing,
                    modifier = Modifier.weight(1f),
                )
                BorderedButton(
                    text = "Health",
                    icon = DemoIcons.CheckHealth,
                    onClick = onProbeHealth,
                    enabled = !state.isProbing,
                    modifier = Modifier.weight(1f),
                )
            }
            listOf(state.tokenProbeText, state.healthProbeText)
                .filter { it.isNotEmpty() }
                .forEach { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
        }

        Section(title = "Card present", note = "Whether this device can take a contactless payment.") {
            RecheckWhenFocused(onRecheck)

            ReadinessCard(
                readiness = state.readiness,
                problems = state.problems,
                onRecheck = onRecheck,
            )

            if (CARD_PRESENT_IN_BUILD) {
                SwitchRow(
                    label = "Activate automatically",
                    checked = state.activatesAutomatically,
                    note =
                        if (state.activatesAutomatically) {
                            "A device waiting for activation gets its code from the local token server and " +
                                "activates with it, once per activation ID and with no retry. A QA shortcut: a " +
                                "production app never fetches its own code."
                        } else {
                            "A device waiting for activation reports its activation ID to the local token server " +
                                "and opens a sheet for the code, as a merchant would type it."
                        },
                    onCheckedChange = onActivatesAutomaticallyChange,
                )
            }
        }

        Section(
            title = "Card not present",
            note =
                "What the form on the Save screen was configured with. Capture collects the same, without the " +
                    "customer number and with the amount read back.",
        ) {
            // Read from the configuration and the rules, never written out here. A transcribed list
            // would agree with the form today and stop agreeing the first time a field moved.
            state.formSetup.summaryRows.forEach { row ->
                DetailRow(label = row.label, value = row.value)
            }
        }

        CustomerSection(state, onSuppliesDemoCustomerChange)

        DiagnosticsSection(state)

        PrefillSection(state)

        BuildSection(state)
    }
}

@Composable
private fun SupportSection(state: SetupUiState) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val deviceId = state.deviceId
    Section(
        title = "Support",
        note = "The value Payabli support asks for. Not the activation ID.",
    ) {
        DetailRow(
            label = "Device ID",
            value =
                when {
                    !state.deviceIdAnswered -> "Reading…"
                    deviceId == null -> "Unavailable"
                    else -> deviceId
                },
            problem = state.deviceIdProblem,
            onCopy =
                deviceId?.let { id ->
                    {
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Device ID", id)))
                        }
                    }
                },
        )
    }
}

@Composable
private fun CustomerSection(
    state: SetupUiState,
    onSuppliesDemoCustomerChange: (Boolean) -> Unit,
) {
    Section(
        title = "Customer",
        note = "The number a capture is filed under. The capture form collects none, so this decides it.",
    ) {
        SwitchRow(
            label = "Send a customer number",
            checked = state.suppliesDemoCustomer,
            note =
                if (state.suppliesDemoCustomer) {
                    "Charging sends ${state.demoCustomerSummary}, so every payment from this device lands on " +
                        "one customer."
                } else {
                    "Charging sends the name and email typed into the form and no customer number, so the " +
                        "paypoint has nothing to match on and files a new customer for every payment."
                },
            onCheckedChange = onSuppliesDemoCustomerChange,
        )
    }
}

@Composable
private fun DiagnosticsSection(state: SetupUiState) {
    Section(
        title = "Diagnostics",
        note = "Redacted request and response logging on the payment screens. Never a card number or a token.",
    ) {
        val value = if (state.configuration.diagnosticsEnabled) "On" else "Off"
        // Two rows for two logs, both driven by one build setting. Listing them separately says
        // which screens are affected; collapsing them to one row would not.
        DetailRow(label = "Save", value = value)
        DetailRow(label = "Capture", value = value)
        DetailRow(label = "Set by", value = "payabli.demo.diagnostics")
    }
}

@Composable
private fun PrefillSection(state: SetupUiState) {
    Section(
        title = "Prefill",
        note = "Offers a button on the payment screens that fills the form with test values.",
    ) {
        // Both halves, because either one off means no button: a release build ignores the setting.
        DetailRow(label = "Setting", value = if (state.configuration.prefillEnabled) "On" else "Off")
        DetailRow(label = "Build", value = if (BuildConfig.DEBUG) "Debug" else "Release, so no button")
        DetailRow(label = "Set by", value = "payabli.demo.prefill")
    }
}

@Composable
private fun BuildSection(state: SetupUiState) {
    Section(title = "This build") {
        DetailRow(label = "Model", value = state.deviceFacts.model)
        DetailRow(label = "Android", value = "API ${state.deviceFacts.apiLevel}")
        // Stated either way. It is otherwise only visible as a readiness failure, so on a real
        // phone a reader is never told which kind of host they are on.
        DetailRow(
            label = "Host",
            value = if (state.deviceFacts.isEmulator) "Emulator" else "Physical device",
        )
        DetailRow(label = "Package", value = state.deviceFacts.packageName)
        // The value that says which build is installed, and what attestation binds a verdict to.
        // It is read for the readiness check already; showing it costs nothing and is what a
        // reader compares against the Play Console.
        DetailRow(
            label = "Signing certificate",
            value = state.deviceFacts.signingCertificateDigest ?: "",
            problem = "Reading it needs API 28 or newer.".takeIf { state.deviceFacts.signingCertificateDigest == null },
        )
    }
}

@Composable
private fun Section(
    title: String,
    note: String? = null,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.ItemSpacing)) {
        SectionHeader(title = title, note = note)
        content()
    }
}

@PreviewLightDark
@Composable
private fun SetupScreenPreview() {
    PreviewSurface {
        SetupScreen(
            state =
                SetupUiState(
                    configuration =
                        DemoConfiguration(
                            entryPoint = "",
                            appId = "com.payabli.example.app",
                            signingCertificate = "",
                            environment = DemoEnvironment.SANDBOX,
                            diagnosticsEnabled = true,
                        ),
                    // Resolved, not typed out. A preview showing an address the resolver does not
                    // choose is a preview of a screen that cannot happen.
                    tokenServer =
                        TokenHostResolver.resolve(
                            launchOverride = null,
                            buildSettingHost = "",
                            isEmulator = true,
                            defaults = TokenHostDefaults.fromBuildConfig(),
                        ),
                    formSetup = PayInForms.storePaymentMethod(),
                    deviceFacts =
                        DeviceFacts(
                            isEmulator = true,
                            model = "Google sdk_gphone64_arm64",
                            apiLevel = 36,
                            readerSupported = false,
                            hasNfcHardware = false,
                            isNfcEnabled = false,
                            playServicesInstalled = true,
                            playStoreInstalled = true,
                            packageName = "com.payabli.example.app",
                            signingCertificateDigest = "AB:CD",
                        ),
                    deviceId = "a1b2c3d4e5f60718293a4b5c6d7e8f90",
                    deviceIdAnswered = true,
                    readiness = Readiness.NotAvailable,
                    problems =
                        listOf(
                            PreflightCheck(
                                "Emulator",
                                "Google sdk_gphone64_arm64. A contactless payment needs real hardware.",
                                CheckStatus.Fail,
                            ),
                        ),
                    tokenProbeText = "✓ Token endpoint returned a token",
                    healthProbeText = "✗ Local token server unreachable: Connection refused",
                ),
            onProbeToken = {},
            onProbeHealth = {},
            onRecheck = {},
            onSuppliesDemoCustomerChange = {},
            onShowSimpleCaptureChange = {},
            onActivatesAutomaticallyChange = {},
        )
    }
}
