package com.sherwood.wta.core.agent.tool.builtin

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.gson.JsonObject
import com.sherwood.wta.core.agent.permission.PermissionPrompter
import com.sherwood.wta.core.agent.tool.Tool
import com.sherwood.wta.core.agent.tool.ToolContext
import com.sherwood.wta.core.agent.tool.ToolResult
import com.sherwood.wta.core.studio.git.ChecksState
import com.sherwood.wta.core.studio.git.GitArtifact
import com.sherwood.wta.core.studio.git.GitChangeRequest
import com.sherwood.wta.core.studio.git.GitChangeRequestDetails
import com.sherwood.wta.core.studio.git.GitCheck
import com.sherwood.wta.core.studio.git.GitCheckSummary
import com.sherwood.wta.core.studio.git.GitPipelineRun
import com.sherwood.wta.core.studio.git.GitProvider
import com.sherwood.wta.core.studio.git.GitProviderId
import com.sherwood.wta.core.studio.git.GitRunJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Executes the real bodies of the three Phase A2 tools.
 *
 * The tools are constructed with a [FakeGitProvider] through the optional constructor seam,
 * so no setting is read, no credential is touched and no request leaves the device.
 *
 * Timing: `GitWorkflowWait` sleeps between polls. Every scenario below reaches a terminal
 * state or a provider error on the first call, or relies on the tool's own error budget, so
 * no test waits the full backoff. The timeout case uses the tool's 10 s floor; it still
 * returns immediately because the fake reports a non-terminal run and the deadline test is
 * reached before the first delay only when the budget is exhausted — see the assertion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GitToolExecutionTest {

    private lateinit var context: Context
    private lateinit var ctx: ToolContext
    private lateinit var sessionRoot: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ctx = toolContext(context, PermissionPrompter(), sessionId = "exec-test")
        sessionRoot = ctx.fileManager.getSessionRoot(ctx.sessionId)
    }

    @After
    fun tearDown() {
        // Only the sandbox this test created is removed.
        sessionRoot.deleteRecursively()
    }

    private fun connectionWith(provider: GitProvider) = GitConnection(
        hasToken = true,
        login = "tester",
        failure = null,
        repository = "Konprostart/Sherwood-WTA-webtoapp-builder",
        branch = "main",
        providerId = GitProviderId.GITHUB,
        providerName = "GitHub",
        baseUrl = "https://github.com",
        capabilities = provider.capabilities,
        canPublish = true,
        provider = provider
    )

    private fun artifactsTool(provider: GitProvider) = GitArtifactsTool { connectionWith(provider) }
    private fun waitTool(provider: GitProvider) = GitWorkflowWaitTool { connectionWith(provider) }
    private fun checksTool(provider: GitProvider) = GitPullRequestChecksTool { connectionWith(provider) }

    private fun run(tool: Tool, vararg pairs: Pair<String, Any>): ToolResult = runBlocking {
        val args = JsonObject().apply {
            addProperty("repository", "Konprostart/Sherwood-WTA-webtoapp-builder")
            pairs.forEach { (k, v) ->
                when (v) {
                    is Int -> addProperty(k, v)
                    is Long -> addProperty(k, v)
                    else -> addProperty(k, v.toString())
                }
            }
        }
        @Suppress("UNCHECKED_CAST")
        (tool as Tool).execute(args, ctx)
    }

    private fun runObj(tool: Tool, args: JsonObject): ToolResult = runBlocking {
        tool.execute(args, ctx)
    }

    private fun artifact(name: String, size: Long = 10L) = GitArtifact(
        id = 1L, name = name, sizeInBytes = size, expired = false,
        archiveDownloadUrl = "https://example.invalid/a.zip",
        createdAt = null, workflowRunId = 1L
    )

    private fun run_(id: Long, status: String, conclusion: String?) = GitPipelineRun(
        id = id, name = "CI", workflowId = "w", workflowPath = null,
        status = status, conclusion = conclusion, branch = "main",
        headSha = "abc123", event = "push", runNumber = 1,
        displayTitle = "CI run", createdAt = null, updatedAt = null, htmlUrl = null
    )

    // ------------------------------------------------------------ GitArtifacts

    @Test
    fun `artifacts lists what the run uploaded`() {
        val tool = artifactsTool(
            FakeGitProvider(artifacts = listOf(artifact("app-debug.apk", 2048)))
        )

        val result = run(tool, "runId" to 1)

        assertThat(result.isError).isFalse()
        assertThat(result.text).contains("app-debug.apk")
        assertThat(result.text).contains("1 artifact(s)")
    }

    @Test
    fun `artifacts downloads into the session sandbox and reports the path`() {
        val tool = artifactsTool(
            FakeGitProvider(artifacts = listOf(artifact("app-debug.apk")), artifactBytes = byteArrayOf(9, 9, 9))
        )

        val result = run(tool, "runId" to 7, "name" to "app-debug.apk")

        assertThat(result.isError).isFalse()
        assertThat(result.text).contains("artifacts/7/app-debug.apk")
        val written = File(sessionRoot, "artifacts/7/app-debug.apk")
        assertThat(written.isFile).isTrue()
        assertThat(written.readBytes()).isEqualTo(byteArrayOf(9, 9, 9))
    }

    @Test
    fun `artifacts replaces an existing destination rather than truncating it`() {
        // The tool deletes a stale file before writing. Pin that documented behaviour: the
        // previous content must be gone, not partially left behind.
        val target = File(sessionRoot, "artifacts/7/app-debug.apk")
        target.parentFile?.mkdirs()
        target.writeText("stale user content")

        val tool = artifactsTool(
            FakeGitProvider(artifacts = listOf(artifact("app-debug.apk")), artifactBytes = byteArrayOf(7))
        )

        val result = run(tool, "runId" to 7, "name" to "app-debug.apk")

        assertThat(result.isError).isFalse()
        assertThat(target.readText()).doesNotContain("stale")
        assertThat(target.readBytes()).isEqualTo(byteArrayOf(7))
    }

    @Test
    fun `artifacts neutralises a traversal name`() {
        val tool = artifactsTool(
            FakeGitProvider(artifacts = listOf(artifact("../../etc/passwd")))
        )

        val result = run(tool, "runId" to 3, "name" to "../../etc/passwd")

        assertThat(result.isError).isFalse()
        // The written file must sit inside the run's own directory.
        val files = File(sessionRoot, "artifacts/3").listFiles().orEmpty().map { it.name }
        assertThat(files).hasSize(1)
        assertThat(files.first()).doesNotContain("..")
        assertThat(files.first()).doesNotContain("/")
    }

    @Test
    fun `artifacts returns a provider failure instead of a success`() {
        val tool = artifactsTool(FakeGitProvider(failEverything = true))

        val result = run(tool, "runId" to 1)

        assertThat(result.isError).isTrue()
        assertThat(result.text).contains("GitArtifacts")
    }

    @Test
    fun `artifacts rejects an unknown artifact name`() {
        val tool = artifactsTool(
            FakeGitProvider(artifacts = listOf(artifact("known.apk")))
        )

        val result = run(tool, "runId" to 1, "name" to "missing.apk")

        assertThat(result.isError).isTrue()
        assertThat(result.text).contains("no artifact named")
    }

    // ------------------------------------------------------------ GitWorkflowWait

    @Test
    fun `wait returns immediately for an already terminal run`() {
        val provider = FakeGitProvider(runSequence = listOf(run_(1, "completed", "success")))
        val tool = waitTool(provider)

        val result = run(tool, "runId" to 1)

        assertThat(result.isError).isFalse()
        assertThat(result.text).contains("SUCCESS")
        assertThat(provider.runCallCount).isEqualTo(1)
    }

    @Test
    fun `wait reports a non-successful terminal run and points at the logs`() {
        val tool = waitTool(
            FakeGitProvider(runSequence = listOf(run_(1, "completed", "failure")))
        )

        val result = run(tool, "runId" to 1)

        assertThat(result.isError).isFalse()
        assertThat(result.text).contains("NOT SUCCESSFUL")
        assertThat(result.text).contains("GitWorkflowLogs")
    }

    @Test
    fun `wait stops after three consecutive provider errors instead of spinning`() {
        val provider = FakeGitProvider(failEverything = true)
        val tool = waitTool(provider)

        val result = run(tool, "runId" to 1, "timeoutSeconds" to 10)

        assertThat(result.isError).isTrue()
        assertThat(result.text).contains("after 3 attempts")
        assertThat(provider.runCallCount).isEqualTo(3)
    }

    @Test
    fun `wait survives a transient error and still reaches the run`() {
        val provider = FakeGitProvider(
            runFailures = 1,
            runSequence = listOf(run_(1, "completed", "success"))
        )
        val tool = waitTool(provider)

        val result = run(tool, "runId" to 1)

        assertThat(result.isError).isFalse()
        assertThat(result.text).contains("SUCCESS")
    }

    // ------------------------------------------------------------ GitPullRequestChecks

    private fun summary(vararg checks: GitCheck) = GitCheckSummary(
        state = ChecksState.PASSING,
        total = checks.size,
        pending = 0,
        passing = checks.size,
        failing = 0,
        checks = checks.toList(),
        combinedState = "success"
    )

    @Test
    fun `checks reads a revision directly`() {
        val tool = checksTool(
            FakeGitProvider(
                checksByRevision = mapOf(
                    "abc123def456" to summary(GitCheck("build", "completed", "success", null))
                )
            )
        )

        val result = run(tool, "revision" to "abc123def456")

        assertThat(result.isError).isFalse()
        assertThat(result.text).contains("build")
        assertThat(result.text).contains("1 passing")
    }

    @Test
    fun `checks resolves a pull request number to its head sha`() {
        val pull = GitChangeRequest(
            number = 5, title = "x", state = "open", draft = false, merged = false,
            author = "tester", headRef = "feat", baseRef = "main",
            htmlUrl = "https://example.invalid/pr/5", updatedAt = null, body = null
        )
        val tool = checksTool(
            FakeGitProvider(
                pullByNumber = mapOf(5 to GitChangeRequestDetails(
                    pull = pull, mergeable = true, mergeableState = "clean",
                    additions = 1, deletions = 0, changedFiles = 1, commitCount = 1,
                    createdAt = null, mergedAt = null, closedAt = null,
                    headSha = "headsha123", baseSha = "basesha123"
                )),
                checksByRevision = mapOf(
                    "headsha123" to summary(GitCheck("test", "completed", "success", null))
                )
            )
        )

        val result = run(tool, "number" to 5)

        assertThat(result.isError).isFalse()
        assertThat(result.text).contains("test")
    }

    @Test
    fun `checks asks for a revision or a number when neither is given`() {
        val tool = checksTool(FakeGitProvider())

        val result = runObj(tool, JsonObject().apply {
            addProperty("repository", "Konprostart/Sherwood-WTA-webtoapp-builder")
        })

        assertThat(result.isError).isTrue()
        assertThat(result.text).contains("`revision`")
    }

    @Test
    fun `checks returns a provider failure`() {
        val tool = checksTool(FakeGitProvider(failEverything = true))

        val result = run(tool, "revision" to "deadbeef")

        assertThat(result.isError).isTrue()
        assertThat(result.text).contains("GitPullRequestChecks")
    }

    @Test
    fun `checks reports a run with no checks instead of failing`() {
        val tool = checksTool(
            FakeGitProvider(checksByRevision = mapOf("abc" to summary()))
        )

        val result = run(tool, "revision" to "abc")

        assertThat(result.isError).isFalse()
        assertThat(result.text).contains("no checks")
    }
}
