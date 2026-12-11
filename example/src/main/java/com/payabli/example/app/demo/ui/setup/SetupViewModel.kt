package com.payabli.example.app.demo.ui.setup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.payabli.example.app.AppContainer
import com.payabli.example.app.demo.config.AutomaticActivationSetting
import com.payabli.example.app.demo.config.DemoConfiguration
import com.payabli.example.app.demo.config.SimpleCaptureSetting
import com.payabli.example.app.demo.config.TokenServerTarget
import com.payabli.example.app.demo.net.TokenServerClient
import com.payabli.example.app.demo.net.TokenServerProbe
import com.payabli.example.app.demo.net.displayText
import com.payabli.example.app.demo.preflight.DeviceFacts
import com.payabli.example.app.demo.preflight.PreflightCheck
import com.payabli.example.app.demo.preflight.Readiness
import com.payabli.example.app.demo.preflight.TapToPayPreflight
import com.payabli.example.app.demo.preflight.problemsIn
import com.payabli.example.app.demo.preflight.readinessFrom
import com.payabli.example.app.demo.sample.DemoCustomerSetting
import com.payabli.example.app.sdk.PayInFormSetup
import com.payabli.example.app.sdk.PayInForms
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SetupUiState(
    val configuration: DemoConfiguration,
    val tokenServer: TokenServerTarget,
    val deviceFacts: DeviceFacts,
    /** The device ID support asks for, or null when there is none to show. */
    val deviceId: String? = null,
    /** Why there is no session to read [deviceId] from. Null when the session answered, even with null. */
    val deviceIdProblem: String? = null,
    /** Whether the session has answered at least once, so [deviceId] means something. */
    val deviceIdAnswered: Boolean = false,
    /** The very object the payment screen hands its form, so this screen cannot describe another one. */
    val formSetup: PayInFormSetup,
    val readiness: Readiness = Readiness.Ready,
    val problems: List<PreflightCheck> = emptyList(),
    val tokenProbeText: String = "",
    val healthProbeText: String = "",
    val isProbing: Boolean = false,
    /** Whether a capture names its customer. Read per request, which is why this screen may change it. */
    val suppliesDemoCustomer: Boolean = true,
    /** What it would send, for the note under the switch. */
    val demoCustomerSummary: String = "",
    /** Whether the fifth tab is in the bar. */
    val showSimpleCapture: Boolean = false,
    /** Whether the Tap to Pay screen activates a waiting device by itself. */
    val activatesAutomatically: Boolean = true,
) {
    /** Says whether a device ID is held, never the ID: a synthesized `toString` would print it. */
    override fun toString(): String =
        "SetupUiState(readiness=$readiness, hasDeviceId=${deviceId != null}, deviceIdAnswered=$deviceIdAnswered)"
}

class SetupViewModel(
    private val configuration: DemoConfiguration,
    private val tokenServer: TokenServerTarget,
    private val tokenClient: TokenServerClient,
    private val readDeviceFacts: () -> DeviceFacts,
    private val readDeviceId: suspend () -> Result<String?>,
    private val demoCustomer: DemoCustomerSetting,
    private val simpleCapture: SimpleCaptureSetting,
    private val automaticActivation: AutomaticActivationSetting,
    formSetup: PayInFormSetup,
) : ViewModel() {
    private val _uiState =
        MutableStateFlow(
            SetupUiState(
                configuration = configuration,
                tokenServer = tokenServer,
                deviceFacts = readDeviceFacts(),
                formSetup = formSetup,
                suppliesDemoCustomer = demoCustomer.suppliesDemoCustomer.value,
                demoCustomerSummary = demoCustomer.summary,
                showSimpleCapture = simpleCapture.shown.value,
                activatesAutomatically = automaticActivation.enabled.value,
            ),
        )
    val uiState: StateFlow<SetupUiState> = _uiState.asStateFlow()

    init {
        recheck()
        viewModelScope.launch {
            demoCustomer.suppliesDemoCustomer.collect { supplies ->
                _uiState.update { it.copy(suppliesDemoCustomer = supplies) }
            }
        }
        viewModelScope.launch {
            simpleCapture.shown.collect { shown ->
                _uiState.update { it.copy(showSimpleCapture = shown) }
            }
        }
        viewModelScope.launch {
            automaticActivation.enabled.collect { enabled ->
                _uiState.update { it.copy(activatesAutomatically = enabled) }
            }
        }
    }

    fun setSuppliesDemoCustomer(supplies: Boolean) = demoCustomer.setSuppliesDemoCustomer(supplies)

    fun setShowSimpleCapture(shown: Boolean) = simpleCapture.setShown(shown)

    fun setActivatesAutomatically(enabled: Boolean) = automaticActivation.setEnabled(enabled)

    fun recheck() {
        val facts = readDeviceFacts()
        val checks = TapToPayPreflight.checks(facts, configuration.appId, configuration.signingCertificate)
        _uiState.update {
            it.copy(deviceFacts = facts, readiness = readinessFrom(checks), problems = problemsIn(checks))
        }
        viewModelScope.launch {
            val answer = readDeviceId()
            _uiState.update {
                it.copy(
                    deviceId = answer.getOrNull(),
                    deviceIdProblem = answer.exceptionOrNull()?.let { failure -> failure.message ?: "No session." },
                    deviceIdAnswered = true,
                )
            }
        }
    }

    fun probeToken() {
        probe(TokenServerProbe.TOKEN_LABEL) { text ->
            _uiState.update { it.copy(tokenProbeText = text) }
        }
    }

    fun probeHealth() {
        probe(TokenServerProbe.HEALTH_LABEL) { text ->
            _uiState.update { it.copy(healthProbeText = text) }
        }
    }

    private fun probe(
        label: String,
        publish: (String) -> Unit,
    ) {
        // Single flight, as on the other screens. `isProbing` disables both buttons, but only once
        // the state has recomposed, and this screen has two callers into it.
        if (_uiState.value.isProbing) return
        publish("Checking…")
        _uiState.update { it.copy(isProbing = true) }
        viewModelScope.launch {
            val outcome =
                if (label == TokenServerProbe.TOKEN_LABEL) {
                    tokenClient.probeAccessToken()
                } else {
                    tokenClient.probeHealth()
                }
            publish(outcome.displayText(label))
            _uiState.update { it.copy(isProbing = false) }
        }
    }

    companion object {
        fun from(container: AppContainer): SetupViewModel =
            SetupViewModel(
                configuration = container.configuration,
                tokenServer = container.tokenServer,
                tokenClient = container.tokenClient,
                readDeviceFacts = container.readDeviceFacts,
                readDeviceId = container.sessionSource::deviceId,
                demoCustomer = container.demoCustomer,
                simpleCapture = container.simpleCapture,
                automaticActivation = container.automaticActivation,
                // The stored-method form. The capture form differs in more than its summary section: the
                // stored-method route needs a customer number and collects one, and capture does not.
                formSetup = PayInForms.storePaymentMethod(),
            )
    }
}
