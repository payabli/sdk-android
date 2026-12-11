package com.payabli.example.app.demo.ui.taptopay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the Tap to Pay screen does for a session waiting for an activation code, once per activation ID and mode, from
 * the main thread. A failed report or a step cut off before any answer runs again, turning the switch acts in the new
 * mode, nothing runs for an ID sent back to setup, and nothing is fetched for an ID a code was sent for.
 */
class PendingActivationPlan {
    /** What to run. */
    sealed interface Step {
        /**
         * Fetch the code from the token server and activate with it.
         *
         * @property activationId the ID the code is fetched for.
         */
        data class ActivateAutomatically(
            val activationId: String,
        ) : Step {
            /** Without the ID, which the screen shows and a log line does not. */
            override fun toString(): String = "ActivateAutomatically"
        }

        /**
         * Report the activation ID to the token server and ask for the code in the sheet.
         *
         * @property activationId the ID reported.
         */
        data class ReportActivationId(
            val activationId: String,
        ) : Step {
            /** Without the ID, which the screen shows and a log line does not. */
            override fun toString(): String = "ReportActivationId"
        }
    }

    /** Why the screen is asking. */
    enum class Trigger {
        Appeared,
        SessionChanged,
        WorkEnded,
        SwitchChanged,
        CodeRequested,
    }

    private var handledId: String? = null
    private var handledAutomatically = false
    private var failedReportId: String? = null
    private var unansweredStep: Step? = null
    private var heldForSetup = false
    private var setupFailedSinceHold = false
    private var setupAskedId: String? = null
    private var setupAskedReason: String? = null
    private val codeSentIds = mutableSetOf<String>()
    private var refusal: AutomaticRefusal? = null
    private val revisions = MutableStateFlow(0)

    /**
     * Counts the changes a screen shows: a refusal recorded or retired, a hold for setup asked, failed or answered. Every
     * screen alive reads the plan again on each, so a screen that did not cause the change shows it too. One change
     * counts once, after the plan holds all of it.
     */
    val changes: StateFlow<Int> = revisions.asStateFlow()

    /**
     * An automatic code refused while the session took another. Not a data class, so no generated `toString` names the
     * ID, and a screen tells a new refusal from one it has shown by identity.
     *
     * @property activationId the ID the refused code was sent for.
     * @property line the refusal, as the sheet shows it.
     */
    class AutomaticRefusal(
        val activationId: String,
        val line: String,
    )

    /**
     * Decides what to run, and records it as run.
     *
     * @param pendingActivationId the session's activation ID while it is waiting for activation, otherwise null.
     * @param activatesAutomatically whether "Activate automatically" is on.
     * @param trigger why the screen is asking.
     * @return the step to run, or null when there is nothing to do.
     */
    fun step(
        pendingActivationId: String?,
        activatesAutomatically: Boolean,
        trigger: Trigger,
    ): Step? {
        val activationId = pendingActivationId ?: return null
        if (waitsForSetup(activationId)) return null
        if (activatesAutomatically && activationId in codeSentIds) return null
        val next =
            when (activatesAutomatically) {
                true -> Step.ActivateAutomatically(activationId)
                false -> Step.ReportActivationId(activationId)
            }
        val isHandled = activationId == handledId && activatesAutomatically == handledAutomatically
        val retriesReport = !activatesAutomatically && failedReportId == activationId && trigger != Trigger.WorkEnded
        val resumes = next == unansweredStep && trigger != Trigger.WorkEnded
        if (isHandled && !retriesReport && !resumes) return null
        handledId = activationId
        handledAutomatically = activatesAutomatically
        failedReportId = null
        unansweredStep = null
        return next
    }

    /**
     * Records that reporting [activationId] failed, so the next trigger other than work ending sends it again.
     *
     * @param activationId the ID whose report failed.
     */
    fun reportFailed(activationId: String) {
        failedReportId = activationId
    }

    /**
     * Records that [step] has no answer yet, so if the screen running it goes away, the next trigger other than work
     * ending runs it again, as a failed report is sent again. Recorded before the request, because a request cut off
     * by its screen can still be running when the next screen asks.
     *
     * @param step a report, or an automatic step whose code has not been fetched.
     */
    fun awaitingAnswer(step: Step) {
        unansweredStep = step
    }

    /**
     * Records that the token server answered [step], so no later screen runs it again.
     *
     * @param step the step [awaitingAnswer] recorded.
     */
    fun answered(step: Step) {
        if (unansweredStep == step) unansweredStep = null
    }

    /**
     * Records that an activation was refused with a request to set the terminal up again, so every screen asks for
     * setup and no step runs for [activationId] until [setupAnswered].
     *
     * @param activationId the session's activation ID after the refusal, or null once it no longer waits for one.
     * @param reason the refusal's line, which the setup step shows on every screen.
     */
    fun setupAsked(
        activationId: String?,
        reason: String?,
    ) {
        heldForSetup = true
        setupFailedSinceHold = false
        setupAskedId = activationId
        setupAskedReason = reason
        changed()
    }

    /**
     * Whether a refusal asked for setup and nothing has answered it since, whatever the session waits under now. A
     * screen's setup step reads [showsHold].
     */
    val holdsForSetup: Boolean get() = heldForSetup

    /** The line of the refusal that asked for setup, or null when nothing holds for setup. */
    val holdReason: String? get() = setupAskedReason.takeIf { heldForSetup }

    /**
     * Whether every screen's setup step asks for setup on the hold's reason. Not once a setup has failed and left the
     * session not waiting: the session's own failure is the reason then.
     *
     * @param pendingActivationId the session's activation ID while it waits for activation, otherwise null.
     * @return true while the hold is what the setup step shows.
     */
    fun showsHold(pendingActivationId: String?): Boolean =
        heldForSetup && (pendingActivationId != null || !setupFailedSinceHold)

    /** Records that a setup failed while the plan holds for setup, which leaves the hold in place. */
    fun setupFailed() {
        if (!heldForSetup) return
        setupFailedSinceHold = true
        changed()
    }

    /**
     * Takes the one automatic send for [activationId], as [codeSent] records it, unless a code was already sent for it.
     * Two screens can run the automatic step at once while one is leaving, and only one of them sends.
     *
     * @param activationId the session's activation ID when the code is sent.
     * @return whether the caller may send the code.
     */
    fun claimCodeSend(activationId: String): Boolean {
        if (activationId in codeSentIds) return false
        codeSent(activationId)
        return true
    }

    /**
     * Records that a code is being sent for [activationId], typed or fetched, so the automatic step never runs for it
     * again. Typed codes are not limited: the operator can send another after this one.
     *
     * @param activationId the session's activation ID when the code is sent.
     */
    fun codeSent(activationId: String) {
        codeSentIds += activationId
        if (retireRefusal()) changed()
    }

    /**
     * Records that the automatic code for [activationId] was refused while the session took another, for every screen
     * to show until a code is sent, a setup ends or the sheet is dismissed.
     *
     * @param activationId the ID the code was sent for.
     * @param line the refusal, as the sheet shows it.
     */
    fun automaticCodeRefused(
        activationId: String,
        line: String,
    ) {
        refusal = AutomaticRefusal(activationId, line)
        changed()
    }

    /**
     * The automatic refusal a screen shows while the session waits under [activationId].
     *
     * @param activationId the session's activation ID.
     * @return the refusal recorded for that ID, or null.
     */
    fun refusalFor(activationId: String): AutomaticRefusal? = refusal?.takeIf { it.activationId == activationId }

    /** Retires the refusal once the operator dismisses the sheet showing it, so a screen opened later stays closed. */
    fun refusalDismissed() {
        if (retireRefusal()) changed()
    }

    /**
     * Drops the recorded refusal. The caller tells every screen once its whole change is made.
     *
     * @return whether there was a refusal to drop.
     */
    private fun retireRefusal(): Boolean {
        if (refusal == null) return false
        refusal = null
        return true
    }

    private fun changed() {
        revisions.value += 1
    }

    /**
     * Records that a setup, or an activation that did not ask for one, has ended, so steps run again. A setup that
     * answers a refusal for setup starts a new wait, so its ID counts as not yet handled and no code as sent for it.
     *
     * @param setUp whether a setup ended, rather than an activation.
     */
    fun setupAnswered(setUp: Boolean) {
        // A setup starts the session again, so a refusal from before it no longer describes it.
        val retired = setUp && retireRefusal()
        if (heldForSetup) {
            val answered = setupAskedId
            if (setUp && answered != null) codeSentIds -= answered
            if (setUp && answered != null && answered == handledId) handledId = null
            heldForSetup = false
            setupFailedSinceHold = false
            setupAskedId = null
            setupAskedReason = null
        } else if (!retired) {
            return
        }
        changed()
    }

    /**
     * Records that the session waits under [activationId]. A wait under another ID than the hold's, or after a hold
     * taken once the session stopped waiting, is a new one, which only a setup starts, so it answers the hold as a setup
     * does, for the ID the session now waits under when the hold named none.
     *
     * @param activationId the session's activation ID while it waits for activation.
     */
    fun sessionWaits(activationId: String) {
        if (!heldForSetup || activationId == setupAskedId) return
        if (setupAskedId == null) setupAskedId = activationId
        setupAnswered(setUp = true)
    }

    /**
     * Whether a refusal sent [activationId] back to setup, and nothing has answered it since.
     *
     * @param activationId the session's activation ID.
     * @return true while no step may run for it.
     */
    fun waitsForSetup(activationId: String): Boolean = activationId == setupAskedId

    /**
     * Whether [activationId] has already been acted on in some mode.
     *
     * @param activationId the session's activation ID.
     * @return true when a step has run for it.
     */
    fun hasHandled(activationId: String): Boolean = handledId == activationId

    companion object {
        /**
         * Whether [step] still fits the session after a suspension: the same ID is pending, in the same mode.
         *
         * @param step the step being run.
         * @param pendingActivationId the session's activation ID while it is waiting for activation, otherwise null.
         * @param activatesAutomatically whether "Activate automatically" is on now.
         * @return true when the step may go on.
         */
        fun isCurrent(
            step: Step,
            pendingActivationId: String?,
            activatesAutomatically: Boolean,
        ): Boolean =
            when (step) {
                is Step.ActivateAutomatically -> activatesAutomatically && pendingActivationId == step.activationId
                is Step.ReportActivationId -> !activatesAutomatically && pendingActivationId == step.activationId
            }

        /**
         * Whether a refused activation leaves a session that takes another code, so the code sheet is worth showing.
         *
         * @param asksForSetup whether the refusal sends the operator back to setting the terminal up.
         * @param pendingActivationId the session's activation ID after the refusal, or null once it no longer waits.
         * @return true only for a refusal about the code while the session still waits for one.
         */
        fun asksForAnotherCode(
            asksForSetup: Boolean,
            pendingActivationId: String?,
        ): Boolean = !asksForSetup && pendingActivationId != null

        /**
         * Whether the code sheet still takes the answer to a request it made for [activationId].
         *
         * @param activationId the ID the code was requested for.
         * @param sheetIsOpen whether the code sheet is showing now.
         * @param pendingActivationId the session's activation ID while it is waiting for activation, otherwise null.
         * @return true only while the sheet is open on a session still waiting for a code for that ID.
         */
        fun sheetTakesAnswer(
            activationId: String,
            sheetIsOpen: Boolean,
            pendingActivationId: String?,
        ): Boolean = sheetIsOpen && pendingActivationId == activationId
    }
}
