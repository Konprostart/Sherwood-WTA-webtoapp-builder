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

        // The wording wraps across a line break in the production string.
        assertThat(description.replace(Regex("\\s+"), " ")).contains("never starts a run")
        assertThat(description).contains("ALREADY DISPATCHED")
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

    // ------------------------------------------------------------ artifact file names

    @Test
    fun `ordinary artifact names are preserved`() {
        assertThat(safeArtifactFileName("app-debug.apk")).isEqualTo("app-debug.apk")
        assertThat(safeArtifactFileName("logs")).isEqualTo("logs")
        assertThat(safeArtifactFileName("release-2.15.7.aab")).isEqualTo("release-2.15.7.aab")
    }

    @Test
    fun `forward-slash traversal is neutralised`() {
        val sanitised = safeArtifactFileName("../../etc/passwd")

        assertThat(sanitised).doesNotContain("/")
        assertThat(sanitised).doesNotContain("..")
    }

    @Test
    fun `backslash traversal is neutralised`() {
        val sanitised = safeArtifactFileName("..\\..\\windows\\system32")

        assertThat(sanitised).doesNotContain("\\")
        assertThat(sanitised).doesNotContain("..")
    }

    @Test
    fun `a bare double-dot segment is neutralised`() {
        assertThat(safeArtifactFileName("..")).doesNotContain("..")
        assertThat(safeArtifactFileName("...")).doesNotContain("..")
    }

    @Test
    fun `nested traversal in the middle is neutralised`() {
        val sanitised = safeArtifactFileName("logs/report ../../etc")

        assertThat(sanitised).doesNotContain("/")
        assertThat(sanitised).doesNotContain("..")
    }

    @Test
    fun `a leading dot cannot hide the file`() {
        assertThat(safeArtifactFileName(".hidden")).startsWith("h")
        assertThat(safeArtifactFileName("..hidden")).doesNotContain("..")
    }

    @Test
    fun `an unusable name falls back instead of producing an empty path`() {
        assertThat(safeArtifactFileName("")).isEqualTo("artifact")
        assertThat(safeArtifactFileName("...")).isNotEmpty()
    }

    @Test
    fun `the sanitiser never yields a path separator or traversal token`() {
        val hostile = listOf(
            "../../etc/passwd", "..\\..\\x", ".", "..", "....", "a/../../b", "/etc/passwd",
            "C:\\Windows\\system32", "logs/../secret", "%2e%2e/secret"
        )
        hostile.forEach { raw ->
            val safe = safeArtifactFileName(raw)
            assertThat(safe).doesNotContain("/")
            assertThat(safe).doesNotContain("\\")
            assertThat(safe).doesNotContain("..")
            assertThat(safe).isNotEmpty()
        }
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
