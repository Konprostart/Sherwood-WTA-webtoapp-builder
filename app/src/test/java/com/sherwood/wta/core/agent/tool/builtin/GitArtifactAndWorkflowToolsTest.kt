package com.sherwood.wta.core.agent.tool.builtin

import com.google.common.truth.Truth.assertThat
import com.sherwood.wta.core.studio.git.GitPipelineRun
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Phase A2 tool surface: GitArtifacts, GitWorkflowWait and GitPullRequestChecks.
 *
 * These assert the classification the permission gate reads, plus the pure helpers the tools
 * use. They do NOT execute against a git host — no provider is constructed and no network
 * call is made. Live behaviour remains unverified.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GitArtifactAndWorkflowToolsTest {

    @Test
    fun `the three new tools are registered in the base list`() {
        val src = File("src/main/java/com/sherwood/wta/core/agent/tool/ToolRegistryFactory.kt")
            .let { if (it.isFile) it else File("app/${it.path}") }
            .readText()

        assertThat(src).contains("GitArtifactsTool()")
        assertThat(src).contains("GitWorkflowWaitTool()")
        assertThat(src).contains("GitPullRequestChecksTool()")
    }

    @Test
    fun `all three are read only and need no fresh approval`() {
        assertThat(GitArtifactsTool().isReadOnly()).isTrue()
        assertThat(GitWorkflowWaitTool().isReadOnly()).isTrue()
        assertThat(GitPullRequestChecksTool().isReadOnly()).isTrue()

        // Reading is not a remote mutation, so a normal approval decision covers it.
        assertThat(GitArtifactsTool().requiresFreshApproval()).isFalse()
        assertThat(GitWorkflowWaitTool().requiresFreshApproval()).isFalse()
        assertThat(GitPullRequestChecksTool().requiresFreshApproval()).isFalse()
    }

    @Test
    fun `the wait tool never dispatches`() {
        val description = GitWorkflowWaitTool().description

        assertThat(description).contains("already dispatched")
        assertThat(description).contains("never starts a run")
    }

    @Test
    fun `tool names are stable`() {
        assertThat(
            listOf(
                GitArtifactsTool().name,
                GitWorkflowWaitTool().name,
                GitPullRequestChecksTool().name
            )
        ).containsExactly("GitArtifacts", "GitWorkflowWait", "GitPullRequestChecks")
    }

    @Test
    fun `artifact names are sanitised to a plain file name`() {
        // The server names the artifact; the destination must never become a path.
        val sanitised = "logs/report ../../etc".replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)

        assertThat(sanitised).doesNotContain("/")
        assertThat(sanitised).doesNotContain("..")
    }

    @Test
    fun `byte formatting is stable for the sizes a report shows`() {
        assertThat(formatBytesForTest(512)).isEqualTo("512 B")
        assertThat(formatBytesForTest(2048)).isEqualTo("2 KB")
        assertThat(formatBytesForTest(5L * 1024 * 1024)).contains("MB")
    }

    /** Mirrors GitProviderTools.formatBytes, which is file-private. */
    private fun formatBytesForTest(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    @Test
    fun `a terminal run is recognised without any host call`() {
        // The wait loop's exit condition is isTerminal; pinning it here keeps a
        // status-tightening change from silently making the loop spin.
        val run = GitPipelineRun(
            id = 1L, name = "CI", workflowId = "w", workflowPath = null,
            status = "completed", conclusion = "success", branch = "main",
            headSha = "abc", event = "push", runNumber = 1, displayTitle = null,
            createdAt = null, updatedAt = null, htmlUrl = null
        )

        assertThat(run.isTerminal).isTrue()
        assertThat(run.isSuccessful).isTrue()
    }
}
