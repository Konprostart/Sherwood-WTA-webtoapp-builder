package com.sherwood.wta.core.agent.permission

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sherwood.wta.core.agent.tool.Tool
import com.sherwood.wta.core.agent.tool.ToolContext
import com.sherwood.wta.core.agent.tool.ToolResult
import com.sherwood.wta.core.agent.tool.builtin.toolContext
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Behaviour of each of the four approval levels at the permission gate.
 *
 * Every check runs against a real [PermissionChecker] driven by a real [PermissionPrompter],
 * with a collector standing in for the UI, so a "prompt happened" assertion means the engine
 * really suspended waiting for an answer.
 */
@RunWith(RobolectricTestRunner::class)
class ApprovalModePermissionTest {

    /**
     * Passed into [Harness] explicitly: the harness is a static nested class so JUnit can
     * instantiate the test class, which it cannot do while a private inner class captures
     * the outer test instance (InvalidTestClassError at initialization).
     */
    private val appContext: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `confirm everything asks even for read only tools`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.CONFIRM_ALL, appContext)
        val read = FakeTool("Read", readOnly = true)

        val decision = harness.answerAll(allow = true) { harness.check(read) }

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(harness.prompts.get()).isEqualTo(1)
    }

    @Test
    fun `confirm everything ignores a remembered grant`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.CONFIRM_ALL, appContext)
        val write = FakeTool("Write", readOnly = false)

        harness.checker.clearRememberedGrants()
        harness.answerAll(allow = true, rememberFirst = true) {
            harness.check(write)
            harness.check(write)
        }

        // Both calls prompted: the first "always allow" was not carried over.
        assertThat(harness.prompts.get()).isEqualTo(2)
    }

    @Test
    fun `confirm risky lets reads run without a prompt`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.CONFIRM_RISKY, appContext)

        val decision = harness.check(FakeTool("Read", readOnly = true))

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(harness.prompts.get()).isEqualTo(0)
    }

    @Test
    fun `confirm risky prompts before a write`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.CONFIRM_RISKY, appContext)

        val decision = harness.answerAll(allow = true) {
            harness.check(FakeTool("Write", readOnly = false))
        }

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(harness.prompts.get()).isEqualTo(1)
    }

    @Test
    fun `confirm risky honours a deny`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.CONFIRM_RISKY, appContext)

        val decision = harness.answerAll(allow = false) {
            harness.check(FakeTool("Write", readOnly = false))
        }

        assertThat(decision).isEqualTo(PermissionDecision.Deny)
    }

    @Test
    fun `full auto runs ordinary writes without a prompt`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.FULL_AUTO, appContext)

        val decision = harness.check(FakeTool("Write", readOnly = false))

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(harness.prompts.get()).isEqualTo(0)
    }

    @Test
    fun `full auto still asks before an irreversible remote action`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.FULL_AUTO, appContext)
        val push = FakeTool("Edit", readOnly = false, freshApproval = true)

        val decision = harness.answerAll(allow = true) { harness.check(push) }

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(harness.prompts.get()).isEqualTo(1)
    }

    @Test
    fun `full auto keeps asking on every irreversible remote action`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.FULL_AUTO, appContext)
        val push = FakeTool("Edit", readOnly = false, freshApproval = true)

        harness.answerAll(allow = true, rememberFirst = true) {
            harness.check(push)
            harness.check(push)
        }

        assertThat(harness.prompts.get()).isEqualTo(2)
        assertThat(harness.allowAlwaysOffered).containsExactly(false, false)
    }

    @Test
    fun `full access never prompts`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.FULL_ACCESS, appContext)
        val push = FakeTool("Edit", readOnly = false, freshApproval = true)

        val write = harness.check(FakeTool("Write", readOnly = false))
        val remote = harness.check(push)

        assertThat(write).isEqualTo(PermissionDecision.Allow)
        assertThat(remote).isEqualTo(PermissionDecision.Allow)
        assertThat(harness.prompts.get()).isEqualTo(0)
    }

    @Test
    fun `plan mode outranks full access and restricts the tool list`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.FULL_ACCESS, appContext)
        assertThat(harness.checker.allowedToolNames()).isNull()

        harness.checker.setMode(PermissionMode.Plan)

        // Full access would otherwise run everything, but the plan overlay narrows the
        // exposed tools back to the read-only plan set.
        val allowed = harness.checker.allowedToolNames()
        assertThat(allowed).isNotNull()
        assertThat(allowed).contains("Read")
        assertThat(allowed).doesNotContain("Bash")

        harness.checker.resetToBaseline()
        assertThat(harness.checker.allowedToolNames()).isNull()
        assertThat(harness.checker.approvalMode).isEqualTo(AgentApprovalMode.FULL_ACCESS)
    }

    @Test
    fun `changing the level mid run changes the gate immediately`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.CONFIRM_RISKY, appContext)
        val write = FakeTool("Write", readOnly = false)

        harness.answerAll(allow = true) { harness.check(write) }
        assertThat(harness.prompts.get()).isEqualTo(1)

        harness.checker.setApprovalMode(AgentApprovalMode.FULL_ACCESS)
        harness.check(write)

        // No second prompt: the engine follows the same value the UI shows.
        assertThat(harness.prompts.get()).isEqualTo(1)
    }

    @Test
    fun `clearing remembered grants restores prompting`(): Unit = runBlocking {
        val harness = Harness(AgentApprovalMode.CONFIRM_RISKY, appContext)
        val write = FakeTool("Write", readOnly = false)

        harness.answerAll(allow = true, rememberFirst = true) {
            harness.check(write)
            harness.check(write)
            assertThat(harness.checker.isAlwaysAllowed("Write")).isTrue()
            harness.checker.clearRememberedGrants()
            harness.check(write)
        }

        assertThat(harness.checker.isAlwaysAllowed("Write")).isFalse()
        assertThat(harness.prompts.get()).isEqualTo(2)
    }

    private class Harness(mode: AgentApprovalMode, context: Context) {
        val prompter = PermissionPrompter()
        val checker = PermissionChecker(prompter, initialApprovalMode = mode)
        val prompts = AtomicInteger()
        val allowAlwaysOffered = Collections.synchronizedList(mutableListOf<Boolean>())
        val ctx: ToolContext = toolContext(context, prompter, sessionId = "approval-mode-test")

        fun check(tool: Tool): PermissionDecision = runBlocking {
            checker.check(tool, JsonObject(), ctx)
        }

        /** Runs [block] with a collector that answers every prompt. */
        suspend fun <T> answerAll(
            allow: Boolean,
            rememberFirst: Boolean = false,
            block: suspend () -> T
        ): T {
            val job = CoroutineScope(Dispatchers.Default).launch {
                prompter.requests.collect { request ->
                    allowAlwaysOffered += request.allowAlways
                    val seen = prompts.incrementAndGet()
                    val response = when {
                        !allow -> PermissionResponse.Deny
                        rememberFirst && seen == 1 && request.allowAlways ->
                            PermissionResponse.AlwaysAllow
                        else -> PermissionResponse.Allow
                    }
                    prompter.respond(request.toolCallId, response)
                }
            }
            return try {
                block()
            } finally {
                job.cancel()
            }
        }
    }

    private class FakeTool(
        override val name: String,
        private val readOnly: Boolean,
        private val freshApproval: Boolean = false
    ) : Tool {
        override val description: String = "approval mode test tool"
        override val parametersSchema: JsonElement = JsonObject()
        override fun isReadOnly(): Boolean = readOnly
        override fun requiresFreshApproval(): Boolean = freshApproval
        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
            ToolResult.ok("ok")
    }
}
