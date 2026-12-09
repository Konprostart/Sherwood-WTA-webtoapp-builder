package com.sherwood.wta.core.agent.tool.builtin

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase A tool-surface tests.
 *
 * These check registration, read-only classification and approval requirements, plus the
 * log redaction used before any workflow output reaches the agent. No network call, no git
 * host and no repository mutation is involved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GitProviderToolsTest {

    @Test
    fun `read tools are read only and mutating tools are not`() {
        assertThat(GitPullRequestsTool().isReadOnly()).isTrue()
        assertThat(GitWorkflowRunsTool().isReadOnly()).isTrue()
        assertThat(GitWorkflowLogsTool().isReadOnly()).isTrue()

        assertThat(GitMergePullRequestTool().isReadOnly()).isFalse()
        assertThat(GitWorkflowDispatchTool().isReadOnly()).isFalse()
    }

    @Test
    fun `merge and dispatch require a fresh approval every call`() {
        // A saved "always allow" must never pre-authorise moving a remote branch or
        // spending CI minutes.
        assertThat(GitMergePullRequestTool().requiresFreshApproval()).isTrue()
        assertThat(GitWorkflowDispatchTool().requiresFreshApproval()).isTrue()

        assertThat(GitWorkflowLogsTool().requiresFreshApproval()).isFalse()
    }

    @Test
    fun `tool names are stable and distinct`() {
        val names = listOf(
            GitPullRequestsTool().name,
            GitMergePullRequestTool().name,
            GitWorkflowRunsTool().name,
            GitWorkflowLogsTool().name,
            GitWorkflowDispatchTool().name
        )

        assertThat(names).containsExactly(
            "GitPullRequests", "GitMergePullRequest",
            "GitWorkflowRuns", "GitWorkflowLogs", "GitWorkflowDispatch"
        )
    }

    @Test
    fun `the dispatch activity description names the workflow`() {
        val args = com.google.gson.JsonObject().apply {
            addProperty("workflow", "android-ci.yml")
        }

        assertThat(GitWorkflowDispatchTool().activityDescription(args))
            .contains("android-ci.yml")
    }

    // ------------------------------------------------------------ redaction

    @Test
    fun `github tokens are redacted from logs`() {
        val raw = "step failed using token ghp_abcdefghijklmnopqrstuvwxyz0123456789"

        val clean = redactSecrets(raw)

        assertThat(clean).doesNotContain("ghp_abcdefghijklmnopqrstuvwxyz0123456789")
        assertThat(clean).contains("[redacted-token]")
    }

    @Test
    fun `authorization headers are redacted`() {
        val raw = "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig"

        val clean = redactSecrets(raw)

        assertThat(clean).doesNotContain("eyJhbGciOiJIUzI1NiJ9")
        assertThat(clean).contains("[redacted]")
    }

    @Test
    fun `credentials embedded in a url are redacted`() {
        val raw = "fatal: could not read from https://user:s3cret@github.com/o/r.git"

        val clean = redactSecrets(raw)

        assertThat(clean).doesNotContain("s3cret")
        assertThat(clean).contains("https://[redacted]@github.com")
    }

    @Test
    fun `key value secrets in ci output are redacted`() {
        val raw = """
            ANDROID_KEYSTORE_PASSWORD=hunter2
            API_TOKEN=abc123
        """.trimIndent()

        val clean = redactSecrets(raw)

        assertThat(clean).doesNotContain("hunter2")
        assertThat(clean).doesNotContain("abc123")
    }

    @Test
    fun `ordinary log text is left intact`() {
        val raw = "BUILD SUCCESSFUL in 4m 12s\nTests: 2632 passed"

        assertThat(redactSecrets(raw)).isEqualTo(raw)
    }

    @Test
    fun `the harness never trusts a dispatch as success`() {
        // Guards the documented contract: dispatch is accepted-or-not, not pass-or-fail.
        val description = GitWorkflowDispatchTool().description
        assertThat(description).contains("does not mean the workflow succeeded")
    }
}
