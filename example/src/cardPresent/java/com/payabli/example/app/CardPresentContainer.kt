package com.payabli.example.app

import com.payabli.example.app.demo.net.TokenServerActivation
import com.payabli.example.app.demo.terminal.TerminalController
import com.payabli.example.app.demo.ui.taptopay.PendingActivationPlan
import com.payabli.example.app.sdk.TapToPayTerminal
import kotlinx.coroutines.MainScope

/**
 * The card-present SDK for one [AppContainer].
 *
 * @param container The container whose session and configuration the terminal uses.
 */
class CardPresentContainer(
    private val container: AppContainer,
) {
    /**
     * Built on first use for the reason [AppContainer.sessionSource] is: it captures
     * [AppContainer.configuration], and both writes that can change it land before any screen asks for a
     * terminal.
     */
    val terminal: TerminalController by lazy {
        TapToPayTerminal(
            appContext = container.appContext,
            sessionSource = container.sessionSource,
            entryPoint = container.configuration.entryPoint,
            scope = MainScope(),
            identity = container.sampleIdentity,
        )
    }

    /** Which activation IDs the Tap to Pay screen has acted on. Held here, so it outlives the screen. */
    val activationPlan: PendingActivationPlan = PendingActivationPlan()

    /** The token server's activation routes, at the address the container holds when each call is made. */
    val tokenServerActivation: TokenServerActivation = TokenServerActivation.over { container.tokenClient }
}
