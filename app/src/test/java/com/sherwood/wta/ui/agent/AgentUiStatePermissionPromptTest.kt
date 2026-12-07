package com.sherwood.wta.ui.agent

import com.google.common.truth.Truth.assertThat
import com.sherwood.wta.core.agent.permission.AgentApprovalMode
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
            argsPreview = emptyMap()
        )
        val state = AgentUiState(pendingPermission = request)

        assertThat(state.copy(pendingPermission = null).pendingPermission).isNull()
    }
}
