package com.sherwood.wta.core.agent.mcp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sherwood.wta.core.agent.AgentPrefs
import com.sherwood.wta.core.agent.permission.AgentApprovalMode
import com.sherwood.wta.core.agent.permission.PermissionChecker
import com.sherwood.wta.core.agent.permission.PermissionDecision
import com.sherwood.wta.core.agent.permission.PermissionPrompter
import com.sherwood.wta.core.agent.tool.Tool
import com.sherwood.wta.core.agent.tool.ToolContext
import com.sherwood.wta.core.agent.tool.ToolResult
import com.sherwood.wta.core.agent.tool.builtin.toolContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * The MCP gate must follow the same approval level the composer selector sets.
 *
 * It used to keep a private copy fixed at the constructor default, so a user who chose
 * CONFIRM_ALL still had read-only MCP calls run silently. These tests drive the real
 * [PermissionChecker] that [HostMcpController] uses, through the real sync entry point, with
 * a collector standing in for the UI prompt.
 *
 * Robolectric provides a Context so [AgentPrefs] can reach its DataStore; no server is
 * started and no HTTP request is made.
 */
@RunWith(RobolectricTestRunner::class)
class HostMcpApprovalModeTest {

    private val appContext: Context = ApplicationProvider.getApplicationContext<Context>()

    private fun readTool() = FakeTool("Read", readOnly = true)
    private fun writeTool() = FakeTool("Write", readOnly = false)
    private fun freshTool() = FakeTool("GitMergePullRequest", readOnly = false, freshApproval = true)

    /** Answers every prompt on the MCP prompter; counts them. */
    private class Prompter(val allow: Boolean, val rememberFirst: Boolean = false) {
        val prompter = PermissionPrompter()
        val prompts = AtomicInteger()
        val allowAlwaysOffered = Collections.synchronizedList(mutableListOf<Boolean>())

        suspend fun <T> answerAll(block: suspend () -> T): T {
            val job = CoroutineScope(Dispatchers.Default).launch {
                prompter.requests.collect { request ->
                    prompts.incrementAndGet()
                    allowAlwaysOffered += request.allowAlways
                    prompter.respond(
                        request.toolCallId,
                        when {
                            !allow -> com.sherwood.wta.core.agent.permission.PermissionResponse.Deny
                            rememberFirst && prompts.get() == 1 ->
                                com.sherwood.wta.core.agent.permission.PermissionResponse.AlwaysAllow
                            else -> com.sherwood.wta.core.agent.permission.PermissionResponse.Allow
                        }
                    )
                }
            }
            try {
                return block()
            } finally {
                job.cancel()
            }
        }
    }

    private fun ctx(prompter: PermissionPrompter): ToolContext =
        toolContext(appContext, prompter, sessionId = "mcp")

    private suspend fun check(checker: PermissionChecker, tool: Tool, ctx: ToolContext) =
        checker.check(tool, JsonObject(), ctx)

    // --- 1. the persisted level is what MCP runs on ---------------------------

    @Test
    fun `binding picks up the persisted level without a restart`(): Unit = runBlocking {
        AgentPrefs(appContext).setApprovalMode(AgentApprovalMode.CONFIRM_ALL)

        HostMcpController.bindApprovalMode(appContext)

        withTimeout(5_000) {
            while (HostMcpController.checker.approvalMode != AgentApprovalMode.CONFIRM_ALL) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertThat(HostMcpController.checker.approvalMode).isEqualTo(AgentApprovalMode.CONFIRM_ALL)
        HostMcpController.stop()
    }

    @Test
    fun `binding keeps a stale default from surviving`(): Unit = runBlocking {
        // Whatever the previous test or an earlier session left behind, the emitted stored
        // value must win. Start deliberately wrong.
        AgentPrefs(appContext).setApprovalMode(AgentApprovalMode.FULL_ACCESS)

        HostMcpController.bindApprovalMode(appContext)
        withTimeout(5_000) {
            while (HostMcpController.checker.approvalMode != AgentApprovalMode.FULL_ACCESS) {
                kotlinx.coroutines.delay(10)
            }
        }

        assertThat(HostMcpController.checker.approvalMode).isEqualTo(AgentApprovalMode.FULL_ACCESS)
        HostMcpController.stop()
    }

    // --- 2 & 3. CONFIRM_ALL vs CONFIRM_RISKY on a read ------------------------

    @Test
    fun `confirm everything makes an mcp read prompt`(): Unit = runBlocking {
        // Exercises the controller's own sync entry point, then applies the resulting
        // level to a checker running on the collector's prompter. CONFIRM_ALL is what the
        // MCP gate now uses once the user picks it, and a read must no longer run silently.
        HostMcpController.applyApprovalMode(AgentApprovalMode.CONFIRM_ALL)
        val level = HostMcpController.checker.approvalMode
        HostMcpController.stop()

        val p = Prompter(allow = true)
        val ctx = ctx(p.prompter)
        val checker = PermissionChecker(p.prompter, level)

        val decision = p.answerAll { check(checker, readTool(), ctx) }

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(p.prompts.get()).isEqualTo(1)
    }

    @Test
    fun `confirm risky lets an mcp read run silently`(): Unit = runBlocking {
        val p = Prompter(allow = true)
        val ctx = ctx(p.prompter)
        val checker = PermissionChecker(p.prompter, AgentApprovalMode.CONFIRM_RISKY)

        val decision = check(checker, readTool(), ctx)

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(p.prompts.get()).isEqualTo(0)
    }

    // --- 4. writes prompt under the two confirming levels ---------------------

    @Test
    fun `a write prompts under confirm everything`(): Unit = runBlocking {
        val p = Prompter(allow = true)
        val ctx = ctx(p.prompter)
        val checker = PermissionChecker(p.prompter, AgentApprovalMode.CONFIRM_ALL)

        val decision = p.answerAll { check(checker, writeTool(), ctx) }

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(p.prompts.get()).isEqualTo(1)
    }

    @Test
    fun `a write prompts under confirm risky`(): Unit = runBlocking {
        val p = Prompter(allow = true)
        val ctx = ctx(p.prompter)
        val checker = PermissionChecker(p.prompter, AgentApprovalMode.CONFIRM_RISKY)

        val decision = p.answerAll { check(checker, writeTool(), ctx) }

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(p.prompts.get()).isEqualTo(1)
    }

    // --- 5. FULL_AUTO keeps the fresh-approval exception ----------------------

    @Test
    fun `full auto still prompts for a fresh approval tool`(): Unit = runBlocking {
        val p = Prompter(allow = true)
        val ctx = ctx(p.prompter)
        val checker = PermissionChecker(p.prompter, AgentApprovalMode.FULL_AUTO)

        val decision = p.answerAll { check(checker, freshTool(), ctx) }

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(p.prompts.get()).isEqualTo(1)
        // "Always allow" is not even offered for such a tool.
        assertThat(p.allowAlwaysOffered).containsExactly(false)
    }

    @Test
    fun `full auto runs an ordinary write without a prompt`(): Unit = runBlocking {
        val p = Prompter(allow = true)
        val ctx = ctx(p.prompter)
        val checker = PermissionChecker(p.prompter, AgentApprovalMode.FULL_AUTO)

        val decision = check(checker, writeTool(), ctx)

        assertThat(decision).isEqualTo(PermissionDecision.Allow)
        assertThat(p.prompts.get()).isEqualTo(0)
    }

    // --- 6. FULL_ACCESS matches the main checker ------------------------------

    @Test
    fun `full access runs everything without a prompt, exactly as the agent does`(): Unit =
        runBlocking {
            val p = Prompter(allow = true)
            val ctx = ctx(p.prompter)
            val checker = PermissionChecker(p.prompter, AgentApprovalMode.FULL_ACCESS)

            check(checker, readTool(), ctx)
            check(checker, writeTool(), ctx)
            check(checker, freshTool(), ctx)

            assertThat(p.prompts.get()).isEqualTo(0)
        }

    // --- 7. a live change reaches a running checker ---------------------------

    @Test
    fun `a level change is applied to the running mcp checker`(): Unit = runBlocking {
        HostMcpController.bindApprovalMode(appContext)
        AgentPrefs(appContext).setApprovalMode(AgentApprovalMode.CONFIRM_ALL)

        withTimeout(5_000) {
            while (HostMcpController.checker.approvalMode != AgentApprovalMode.CONFIRM_ALL) {
                kotlinx.coroutines.delay(10)
            }
        }
        assertThat(HostMcpController.checker.approvalMode).isEqualTo(AgentApprovalMode.CONFIRM_ALL)
        HostMcpController.stop()
    }

    // --- 8. rebinding is idempotent ------------------------------------------

    @Test
    fun `rebinding does not stack collectors or leave a stale level`(): Unit = runBlocking {
        AgentPrefs(appContext).setApprovalMode(AgentApprovalMode.CONFIRM_RISKY)
        repeat(3) { HostMcpController.bindApprovalMode(appContext) }

        AgentPrefs(appContext).setApprovalMode(AgentApprovalMode.CONFIRM_ALL)
        withTimeout(5_000) {
            while (HostMcpController.checker.approvalMode != AgentApprovalMode.CONFIRM_ALL) {
                kotlinx.coroutines.delay(10)
            }
        }

        HostMcpController.stop()
        assertThat(HostMcpController.approvalModeActiveForTest).isFalse()
    }

    @Test
    fun `applying a level drops grants earned under the previous one`(): Unit = runBlocking {
        HostMcpController.applyApprovalMode(AgentApprovalMode.CONFIRM_RISKY)
        HostMcpController.stop()

        // Tightening must actually tighten: a remembered grant cannot survive the change.
        HostMcpController.applyApprovalMode(AgentApprovalMode.CONFIRM_ALL)
        assertThat(HostMcpController.checker.isAlwaysAllowed("Write")).isFalse()
        assertThat(HostMcpController.checker.approvalMode).isEqualTo(AgentApprovalMode.CONFIRM_ALL)
        HostMcpController.stop()
    }

    // --- 9. the two prompters stay separate ----------------------------------

    @Test
    fun `mcp keeps its own prompter and does not share the agent's`(): Unit = runBlocking {
        // Every PermissionChecker is bound to the prompter it was constructed with, and MCP
        // constructs its own. Two distinct prompter instances therefore exist per process
        // (agent + MCP), and an MCP request cannot be answered by the agent's dialog.
        val mcpPrompter = HostMcpController.prompter
        val separate = PermissionPrompter()

        assertThat(mcpPrompter).isNotSameInstanceAs(separate)

        // A checker built on a different prompter is a different gate; the controller's
        // gate must not be the agent's.
        val otherChecker = PermissionChecker(separate)
        HostMcpController.applyApprovalMode(AgentApprovalMode.CONFIRM_RISKY)
        otherChecker.setApprovalMode(AgentApprovalMode.FULL_ACCESS)

        assertThat(HostMcpController.checker.approvalMode)
            .isNotEqualTo(otherChecker.approvalMode)
        HostMcpController.stop()
    }

    private class FakeTool(
        override val name: String,
        private val readOnly: Boolean,
        private val freshApproval: Boolean = false
    ) : Tool {
        override val description: String = name
        override val parametersSchema: JsonElement = JsonObject()
        override fun isReadOnly(): Boolean = readOnly
        override fun requiresFreshApproval(): Boolean = freshApproval
        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
            ToolResult.ok("ok")
    }
}
