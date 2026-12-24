package com.payabli.example.app.demo.config

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the Tap to Pay screen gets a waiting device's activation code from the local token server and activates
 * with it, rather than reporting the activation ID and asking for the code in a sheet.
 *
 * On until turned off, and remembered across launches.
 *
 * @param initial whether it starts on.
 * @param save keeps each change, so the next launch starts from it.
 */
class AutomaticActivationSetting(
    initial: Boolean = true,
    private val save: (Boolean) -> Unit = {},
) {
    private val _enabled = MutableStateFlow(initial)

    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /**
     * Turns automatic activation on or off, and saves the choice.
     *
     * @param enabled whether the screen fetches the code and activates by itself.
     */
    fun setEnabled(enabled: Boolean) {
        _enabled.value = enabled
        save(enabled)
    }
}
