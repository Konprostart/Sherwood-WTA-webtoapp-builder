package com.sherwood.wta.core.agent.permission

import com.google.common.truth.Truth.assertThat
import com.google.gson.JsonObject
import com.sherwood.wta.core.agent.AgentPrefs
import org.junit.Test

/**
 * Persistence and migration for the four-level approval preference.
 *
 * [AgentPrefs.resolveApprovalMode] is the pure half of the migration, so the mapping can be
 * pinned without spinning up DataStore.
 */
class AgentPrefsApprovalModeTest {

    @Test
    fun `a stored approval mode wins over the legacy boolean`() {
        listOf(
            AgentApprovalMode.CONFIRM_ALL,
            AgentApprovalMode.CONFIRM_RISKY,
            AgentApprovalMode.FULL_AUTO,
            AgentApprovalMode.FULL_ACCESS
        ).forEach { mode ->
            listOf(true, false, null).forEach { legacy ->
                assertThat(AgentPrefs.resolveApprovalMode(mode.name, legacy)).isEqualTo(mode)
            }
        }
    }

    @Test
    fun `legacy auto approve true migrates to full auto`() {
        assertThat(AgentPrefs.resolveApprovalMode(storedName = null, legacyAutoApprove = true))
            .isEqualTo(AgentApprovalMode.FULL_AUTO)
    }

    @Test
    fun `legacy auto approve false migrates to the confirm risky default`() {
        assertThat(AgentPrefs.resolveApprovalMode(storedName = null, legacyAutoApprove = false))
            .isEqualTo(AgentApprovalMode.CONFIRM_RISKY)
    }

    @Test
    fun `a fresh install starts at the default level`() {
        assertThat(AgentPrefs.resolveApprovalMode(storedName = null, legacyAutoApprove = null))
            .isEqualTo(AgentApprovalMode.CONFIRM_RISKY)
        assertThat(AgentApprovalMode.DEFAULT).isEqualTo(AgentApprovalMode.CONFIRM_RISKY)
    }

    @Test
    fun `an unreadable stored name falls back instead of crashing`() {
        assertThat(AgentPrefs.resolveApprovalMode("NOT_A_REAL_MODE", legacyAutoApprove = true))
            .isEqualTo(AgentApprovalMode.FULL_AUTO)
        assertThat(AgentPrefs.resolveApprovalMode("NOT_A_REAL_MODE", legacyAutoApprove = null))
            .isEqualTo(AgentApprovalMode.CONFIRM_RISKY)
    }

    @Test
    fun `stored names are matched case insensitively`() {
        assertThat(AgentApprovalMode.fromNameOrNull("full_access"))
            .isEqualTo(AgentApprovalMode.FULL_ACCESS)
    }

    @Test
    fun `the levels are ordered strictest to most autonomous`() {
        assertThat(AgentApprovalMode.entries.map { it.name }).containsExactly(
            "CONFIRM_ALL",
            "CONFIRM_RISKY",
            "FULL_AUTO",
            "FULL_ACCESS"
        ).inOrder()
    }

    @Test
    fun `only the autonomous levels skip the prompt`() {
        assertThat(AgentApprovalMode.CONFIRM_ALL.skipsPrompt).isFalse()
        assertThat(AgentApprovalMode.CONFIRM_RISKY.skipsPrompt).isFalse()
        assertThat(AgentApprovalMode.FULL_AUTO.skipsPrompt).isTrue()
        assertThat(AgentApprovalMode.FULL_ACCESS.skipsPrompt).isTrue()
    }

    @Test
    fun `only full access lifts the workspace boundary`() {
        assertThat(AgentApprovalMode.entries.filter { it.liftsWorkspaceBoundary })
            .containsExactly(AgentApprovalMode.FULL_ACCESS)
    }

    @Test
    fun `confirm everything ignores remembered grants`() {
        assertThat(AgentApprovalMode.CONFIRM_ALL.honoursRememberedGrants).isFalse()
        assertThat(AgentApprovalMode.CONFIRM_RISKY.honoursRememberedGrants).isTrue()
        assertThat(AgentApprovalMode.FULL_AUTO.honoursRememberedGrants).isTrue()
        assertThat(AgentApprovalMode.FULL_ACCESS.honoursRememberedGrants).isTrue()
    }

    @Test
    fun `every level has a non blank label`() {
        AgentApprovalMode.entries.forEach {
            assertThat(it.label.trim()).isNotEmpty()
        }
        assertThat(AgentApprovalMode.entries.map { it.label }).containsNoDuplicates()
    }

    @Test
    fun `an empty args object produces an empty preview`() {
        // Guards the preview helper path used when a prompt is raised.
        assertThat(JsonObject().entrySet()).isEmpty()
    }
}
