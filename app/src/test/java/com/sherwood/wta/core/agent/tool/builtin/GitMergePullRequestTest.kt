package com.sherwood.wta.core.agent.tool.builtin

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.gson.JsonObject
import com.sherwood.wta.core.agent.permission.PermissionPrompter
import com.sherwood.wta.core.agent.tool.Tool
import com.sherwood.wta.core.agent.tool.ToolContext
import com.sherwood.wta.core.agent.tool.ToolResult
import com.sherwood.wta.core.studio.git.GitChangeRequest
import com.sherwood.wta.core.studio.git.GitChangeRequestDetails
import com.sherwood.wta.core.studio.git.GitFailureKind
import com.sherwood.wta.core.studio.git.GitProvider
import com.sherwood.wta.core.studio.git.GitProviderId
import com.sherwood.wta.core.studio.git.GitResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Executes the real [GitMergePullRequestTool] body against a [FakeGitProvider].
 *
 * A merge is irreversible on the remote, so the tool must never merge code the user did
 * not review. These tests pin that: when the pull request looked different at merge time
 * than when it was inspected — a retargeted base, a renamed head, a force-push — the merge
 * is refused and the host's merge endpoint is never called.
 *
 * No network, no credentials, no real repository: the provider is faked and every
 * assertion about "nothing was merged" is backed by [FakeGitProvider.mergeCallCount].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GitMergePullRequestTest {

    private lateinit var ctx: ToolContext
    private lateinit var sessionRoot: File

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        ctx = toolContext(context, PermissionPrompter(), sessionId = "merge-test")
        sessionRoot = ctx.fileManager.getSessionRoot(ctx.sessionId)
    }

    @After
    fun tearDown() {
        sessionRoot.deleteRecursively()
    }

    // --- fixtures -------------------------------------------------------------

    private fun pull(
        number: Int = 7,
        headRef: String = "feature/x",
        baseRef: String = "main",
        merged: Boolean = false,
        state: String = "open"
    ) = GitChangeRequest(
        number = number,
        title = "Add a thing",
        state = state,
        draft = false,
        merged = merged,
        author = "tester",
        headRef = headRef,
        baseRef = baseRef,
        htmlUrl = "https://github.com/Konprostart/Sherwood-WTA-webtoapp-builder/pull/$number",
        updatedAt = null,
        body = null
    )

    private fun details(
        headSha: String = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        baseSha: String? = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        mergeable: Boolean? = true,
        number: Int = 7,
        headRef: String = "feature/x",
        baseRef: String = "main",
        merged: Boolean = false
    ) = GitChangeRequestDetails(
        pull = pull(number = number, headRef = headRef, baseRef = baseRef, merged = merged),
        mergeable = mergeable,
        mergeableState = "clean",
        additions = 1,
        deletions = 0,
        changedFiles = 1,
        commitCount = 1,
        createdAt = null,
        mergedAt = null,
        closedAt = null,
        headSha = headSha,
        baseSha = baseSha
    )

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

    private fun mergeTool(provider: GitProvider) = GitMergePullRequestTool { connectionWith(provider) }

    private fun run(tool: Tool, vararg pairs: Pair<String, Any>): ToolResult = runBlocking {
        val args = JsonObject().apply {
            addProperty("repository", "Konprostart/Sherwood-WTA-webtoapp-builder")
            pairs.forEach { (k, v) -> addProperty(k, v.toString()) }
        }
        tool.execute(args, ctx)
    }

    /** A request is rejected when it errors AND the message names the failing field. */
    private fun assertRefused(result: ToolResult, fragment: String) {
        assertThat(result.isError).isTrue()
        assertThat(result.text).contains(fragment)
    }

    // --- the allowed case -----------------------------------------------------

    @Test
    fun `matching head base and sha are merged`() {
        val fake = FakeGitProvider(pullByNumber = mapOf(7 to details()))
        val result = run(
            mergeTool(fake),
            "number" to 7,
            "expectHead" to "feature/x",
            "expectBase" to "main",
            "expectHeadSha" to "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )

        assertThat(result.isError).isFalse()
        assertThat(fake.mergeCallCount).isEqualTo(1)
        assertThat(result.text).contains("Merged #7")
    }

    // --- the rejected cases ---------------------------------------------------

    @Test
    fun `a changed head branch is refused`() {
        val fake = FakeGitProvider(pullByNumber = mapOf(7 to details()))
        val result = run(
            mergeTool(fake),
            "number" to 7,
            "expectHead" to "feature/old",
            "expectBase" to "main",
            "expectHeadSha" to "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )

        assertRefused(result, "head branch changed since review")
        assertThat(fake.mergeCallCount).isEqualTo(0)
    }

    @Test
    fun `a changed base branch is refused`() {
        val fake = FakeGitProvider(pullByNumber = mapOf(7 to details()))
        val result = run(
            mergeTool(fake),
            "number" to 7,
            "expectHead" to "feature/x",
            "expectBase" to "release",
            "expectHeadSha" to "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )

        assertRefused(result, "base branch changed since review")
        assertThat(fake.mergeCallCount).isEqualTo(0)
    }

    @Test
    fun `a force-pushed head commit is refused`() {
        val fake = FakeGitProvider(pullByNumber = mapOf(7 to details()))
        val result = run(
            mergeTool(fake),
            "number" to 7,
            "expectHead" to "feature/x",
            "expectBase" to "main",
            "expectHeadSha" to "cccccccccccccccccccccccccccccccccccccccc"
        )

        assertRefused(result, "head commit changed since review")
        assertThat(fake.mergeCallCount).isEqualTo(0)
    }

    /**
     * The race this whole change exists for: the pull request looked correct when the agent
     * inspected it, and a different one is in place by the time the merge runs. The tool's
     * own re-read is what catches it, so only the second read differs.
     */
    @Test
    fun `a pull request that changed between inspection and merge is refused`() {
        val reviewed = details(headSha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        val movedOn = details(headSha = "dddddddddddddddddddddddddddddddddddddddd")
        val fake = FakeGitProvider(
            pullByNumber = mapOf(7 to reviewed),
            changeRequestSequence = listOf(GitResult.Success(movedOn))
        )

        val result = run(
            mergeTool(fake),
            "number" to 7,
            "expectHead" to "feature/x",
            "expectBase" to "main",
            "expectHeadSha" to "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )

        assertRefused(result, "head commit changed since review")
        assertThat(fake.mergeCallCount).isEqualTo(0)
    }

    @Test
    fun `a pull request number that does not exist is refused`() {
        val fake = FakeGitProvider(pullByNumber = mapOf(7 to details()))
        val result = run(
            mergeTool(fake),
            "number" to 99,
            "expectHead" to "feature/x",
            "expectBase" to "main",
            "expectHeadSha" to "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )

        assertThat(result.isError).isTrue()
        assertThat(fake.mergeCallCount).isEqualTo(0)
    }

    @Test
    fun `a host error while re-reading refuses the merge`() {
        val fake = FakeGitProvider(
            changeRequestSequence = listOf(
                GitResult.Failure(GitFailureKind.NETWORK, message = "connection reset")
            )
        )
        val result = run(
            mergeTool(fake),
            "number" to 7,
            "expectHead" to "feature/x",
            "expectBase" to "main",
            "expectHeadSha" to "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )

        assertThat(result.isError).isTrue()
        assertThat(fake.mergeCallCount).isEqualTo(0)
    }

    @Test
    fun `an unmergeable pull request never reaches the merge endpoint`() {
        val fake = FakeGitProvider(pullByNumber = mapOf(7 to details(mergeable = false)))
        val result = run(
            mergeTool(fake),
            "number" to 7,
            "expectHead" to "feature/x",
            "expectBase" to "main",
            "expectHeadSha" to "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )

        assertRefused(result, "not mergeable")
        assertThat(fake.mergeCallCount).isEqualTo(0)
    }

    @Test
    fun `an already merged pull request is refused`() {
        val fake = FakeGitProvider(pullByNumber = mapOf(7 to details(merged = true)))
        val result = run(
            mergeTool(fake),
            "number" to 7,
            "expectHead" to "feature/x",
            "expectBase" to "main",
            "expectHeadSha" to "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )

        assertRefused(result, "already merged")
        assertThat(fake.mergeCallCount).isEqualTo(0)
    }

    @Test
    fun `omitting the reviewed head is refused rather than merged unverified`() {
        // The expectations are mandatory: an unverified merge is not a supported outcome.
        val fake = FakeGitProvider(pullByNumber = mapOf(7 to details()))
        val result = run(mergeTool(fake), "number" to 7)

        assertRefused(result, "expectHead")
        assertThat(fake.mergeCallCount).isEqualTo(0)
    }

    @Test
    fun `the reviewed sha is handed to the host for its atomic check`() {
        // A passing local comparison is not enough on its own: the host must also reject a
        // head that moves between this read and the merge call.
        val fake = FakeGitProvider(pullByNumber = mapOf(7 to details()))
        val sha = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val result = run(
            mergeTool(fake),
            "number" to 7,
            "expectHead" to "feature/x",
            "expectBase" to "main",
            "expectHeadSha" to sha
        )

        assertThat(result.isError).isFalse()
        assertThat(fake.lastExpectedHeadSha).isEqualTo(sha)
    }

    @Test
    fun `a merge keeps its fresh approval requirement`() {
        // Regression guard: the validation work must not weaken the permission model.
        assertThat(GitMergePullRequestTool().requiresFreshApproval()).isTrue()
        assertThat(GitMergePullRequestTool().isReadOnly()).isFalse()
    }
}
