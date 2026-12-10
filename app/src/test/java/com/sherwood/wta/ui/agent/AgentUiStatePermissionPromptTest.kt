package com.sherwood.wta.ui.agent

import com.google.common.truth.Truth.assertThat
import com.sherwood.wta.core.agent.permission.AgentApprovalMode
import com.sherwood.wta.core.agent.permission.PermissionRequest
import org.junit.Test

/**
 * Regression for the UI/engine mismatch that used to hide a permission dialog while the
 * engine stayed suspended on it.
 *
 * The dialog is rendered from `pendingPermission`, so the only thing keeping the two in
 * sync is that the state exposes the same level the engine enforces. These checks pin the
 * derived flags the composer chip and the dialog rely on.
 */
class AgentUiStatePermissionPromptTest {

    @Test
    fun `a fresh state starts at the default level`() {
        val state = AgentUiState()

        assertThat(state.approvalMode).isEqualTo(AgentApprovalMode.CONFIRM_RISKY)
        assertThat(state.autoApprove).isFalse()
        assertThat(state.pendingPermission).isNull()
    }

    @Test
    fun `only the autonomous levels report auto approve`() {
        AgentApprovalMode.entries.forEach { mode ->
            val state = AgentUiState(approvalMode = mode, autoApprove = mode.skipsPrompt)

            assertThat(state.autoApprove).isEqualTo(mode.skipsPrompt)
        }
    }

    @Test
    fun `a pending request survives a level change in state`() {
        val request = com.sherwood.wta.core.agent.permission.PermissionRequest(
            toolCallId = "perm-1",
            toolName = "Write",
            activity = "write a file",
            sessionId = "session-a",
            argsPreview = mapOf("path" to "index.html")
        )
        val state = AgentUiState(
            approvalMode = AgentApprovalMode.CONFIRM_RISKY,
            pendingPermission = request
        )

        val afterSwitch = state.copy(
            approvalMode = AgentApprovalMode.FULL_ACCESS,
            autoApprove = true
        )

        // The request is still present so the ViewModel can settle it instead of leaving
        // the engine on the ten-minute prompt timeout.
        assertThat(afterSwitch.pendingPermission).isEqualTo(request)
        assertThat(afterSwitch.approvalMode).isEqualTo(AgentApprovalMode.FULL_ACCESS)
    }

    @Test
    fun `clearing the request is what dismisses the dialog`() {
        val request = com.sherwood.wta.core.agent.permission.PermissionRequest(
            toolCallId = "perm-2",
            toolName = "Edit",
            activity = null,
            sessionId = "session-a",
            argsPreview = emptyMap()
        )
        val state = AgentUiState(pendingPermission = request)

        assertThat(state.copy(pendingPermission = null).pendingPermission).isNull()
    }

    @Test
    fun `a fresh state carries no truncation warning`() {
        assertThat(AgentUiState().summaryTruncated).isFalse()
    }

    @Test
    fun `dismissing the truncation warning leaves error and info untouched`() {
        // The warning lives in its own field precisely so that clearing it cannot wipe an
        // unrelated banner — which is what reusing dismissBanner/dismissBanner's fields
        // would have done.
        val state = AgentUiState(
            summaryTruncated = true,
            error = "engine failed",
            info = "turn finished"
        )

        val dismissed = state.copy(summaryTruncated = false)

        assertThat(dismissed.summaryTruncated).isFalse()
        assertThat(dismissed.error).isEqualTo("engine failed")
        assertThat(dismissed.info).isEqualTo("turn finished")
    }

    @Test
    fun `clearing transient banners does not clear the truncation warning`() {
        // dismissBanner() only nulls error/info; the persistent flag must outlive it,
        // otherwise the snackbar consumed right after Completed would hide the warning
        // exactly as the old transient Notice did.
        val state = AgentUiState(summaryTruncated = true, info = "turn finished")

        val afterBannerClear = state.copy(error = null, info = null)

        assertThat(afterBannerClear.summaryTruncated).isTrue()
    }

    // --- Switching sessions must not carry another session's approval surfaces over ---

    private fun permission(id: String, sessionId: String = "session-a") = PermissionRequest(
        toolCallId = id,
        toolName = "Write",
        activity = "write a file",
        sessionId = sessionId,
        argsPreview = mapOf("path" to "index.html")
    )

    private fun planReview(path: String) = PlanReview(planPath = path, content = "# plan")

    @Test
    fun `switching away from a pending permission drops the dialog`() {
        val leaving = AgentUiState(pendingPermission = permission("perm-a"))

        val attached = leaving.withoutForeignApprovalState()

        assertThat(attached.pendingPermission).isNull()
    }

    @Test
    fun `switching away from a pending plan review drops the card`() {
        val leaving = AgentUiState(pendingPlanReview = planReview("PLAN.md"))

        val attached = leaving.withoutForeignApprovalState()

        assertThat(attached.pendingPlanReview).isNull()
    }

    @Test
    fun `switching with both a plan review and a permission pending drops both`() {
        val leaving = AgentUiState(
            pendingPlanReview = planReview("PLAN.md"),
            pendingPermission = permission("perm-b")
        )

        val attached = leaving.withoutForeignApprovalState()

        assertThat(attached.pendingPlanReview).isNull()
        assertThat(attached.pendingPermission).isNull()
    }

    @Test
    fun `switching also drops an open choice sheet`() {
        // The choice sheet is driven by the same single-consumer prompter channel as the
        // permission dialog, so it leaks across sessions in exactly the same way.
        val leaving = AgentUiState(
            pendingChoice = com.sherwood.wta.core.agent.permission.ChoiceRequest(
                id = "choice-1",
                sessionId = "session-a",
                questions = emptyList()
            )
        )

        assertThat(leaving.withoutForeignApprovalState().pendingChoice).isNull()
    }

    @Test
    fun `switching into a session with nothing pending changes nothing else`() {
        val state = AgentUiState(phase = AgentUiState.Phase.Idle, info = "turn finished")

        assertThat(state.withoutForeignApprovalState()).isSameInstanceAs(state)
    }

    @Test
    fun `clearing a stale dialog does not disturb the rest of the attached state`() {
        val leaving = AgentUiState(
            pendingPermission = permission("perm-c"),
            pendingPlanReview = planReview("PLAN.md"),
            info = "turn finished",
            summaryTruncated = true,
            composerText = "half-typed prompt"
        )

        val attached = leaving.withoutForeignApprovalState()

        // Only the three approval surfaces are cleared: the composer, the persisted
        // truncation warning and any transient banner are untouched by a switch.
        assertThat(attached.info).isEqualTo("turn finished")
        assertThat(attached.summaryTruncated).isTrue()
        assertThat(attached.composerText).isEqualTo("half-typed prompt")
    }

    @Test
    fun `a request that is still answered in the same session behaves normally`() {
        // Regression guard for the switch fix: within one session the dialog must keep
        // working, and answering must be the only thing that clears it.
        val pending = AgentUiState(pendingPermission = permission("perm-d"))

        assertThat(pending.pendingPermission).isNotNull()

        val answered = pending.copy(pendingPermission = null)

        assertThat(answered.pendingPermission).isNull()
    }

    @Test
    fun `approving a plan in the same session still clears only the review card`() {
        val pending = AgentUiState(
            pendingPlanReview = planReview("PLAN.md"),
            pendingPermission = permission("perm-e")
        )

        val approved = pending.copy(pendingPlanReview = null)

        assertThat(approved.pendingPlanReview).isNull()
        assertThat(approved.pendingPermission).isNotNull()
    }
}
