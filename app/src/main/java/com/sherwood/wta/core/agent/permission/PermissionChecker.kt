package com.sherwood.wta.core.agent.permission

import com.sherwood.wta.core.agent.tool.Tool
import com.sherwood.wta.core.agent.tool.ToolContext
import com.google.gson.JsonObject

/**
 * The permission gate for agent tool calls.
 *
 * Two axes decide a call:
 *  - [sessionMode] — the per-session overlay (Plan / Dream). It outranks the user's level.
 *  - [approvalMode] — the user's selected [AgentApprovalMode], the single source of truth
 *    that the composer selector, the persisted preference and this checker all read.
 *
 * The checker never keeps a second copy of the user's level; [setApprovalMode] is the only
 * way it changes, and [AgentViewModel] pushes the persisted value into it and into the UI
 * state from the same Flow, so the screen and the engine cannot disagree.
 */
class PermissionChecker(
    private val prompter: PermissionPrompter,
    initialApprovalMode: AgentApprovalMode = AgentApprovalMode.DEFAULT
) {

    @Volatile var approvalMode: AgentApprovalMode = initialApprovalMode
        private set

    /** Session overlay: Plan and Dream narrow what [approvalMode] would otherwise allow. */
    @Volatile var sessionMode: PermissionMode = PermissionMode.Default
        private set

    /** Kept for callers that only care whether the session is in plan mode. */
    val mode: PermissionMode get() = sessionMode

    private val alwaysAllow = mutableSetOf<String>()

    private val planAllowedTools = setOf(
        "Read", "Glob", "Grep", "ListFiles",
        "AskUserQuestion",
        "EnterPlanMode", "ExitPlanMode"
    )
    private val planWriteTools = setOf("Write", "Edit", "Delete")

    fun allowedToolNames(): Set<String>? = when (sessionMode) {
        PermissionMode.Plan -> planAllowedTools + planWriteTools
        else -> null
    }

    /**
     * Applies the user's persisted level. Only the approval axis changes; an active Plan or
     * Dream overlay is left in place so a preference update mid-plan cannot silently
     * re-allow writes the plan prompt forbids.
     */
    fun setApprovalMode(newMode: AgentApprovalMode) {
        approvalMode = newMode
    }

    /** Enters a session overlay. [PermissionMode.Default] clears it. */
    fun setMode(newMode: PermissionMode) {
        sessionMode = if (newMode == PermissionMode.AutoApprove) {
            // Legacy callers used AutoApprove to mean "full auto"; treat it as such.
            approvalMode = AgentApprovalMode.FULL_AUTO
            PermissionMode.Default
        } else {
            newMode
        }
    }

    /**
     * Backwards-compatible bridge for the retired two-state toggle. Maps onto the same
     * four-level axis instead of a separate boolean so there is still one source of truth.
     */
    fun syncAutoApprove(enabled: Boolean) {
        setApprovalMode(
            if (enabled) AgentApprovalMode.FULL_AUTO else AgentApprovalMode.CONFIRM_RISKY
        )
    }

    /** Drop any active overlay and return to ordinary execution. */
    fun resetToBaseline() {
        sessionMode = PermissionMode.Default
    }

    fun isAlwaysAllowed(toolName: String): Boolean = toolName in alwaysAllow

    /** Clears remembered "always allow" grants; called when the level changes. */
    fun clearRememberedGrants() {
        alwaysAllow.clear()
    }

    suspend fun check(tool: Tool, args: JsonObject, ctx: ToolContext): PermissionDecision {
        return when (sessionMode) {
            PermissionMode.Plan -> checkPlan(tool, args, ctx)
            PermissionMode.Dream -> checkDream(tool, args, ctx)
            PermissionMode.Default, PermissionMode.AutoApprove -> checkApproval(tool, args, ctx)
        }
    }

    private suspend fun checkApproval(
        tool: Tool,
        args: JsonObject,
        ctx: ToolContext
    ): PermissionDecision = when (approvalMode) {
        // Strictest: every call asks, including reads. Saved grants are ignored so the
        // level means what it says.
        AgentApprovalMode.CONFIRM_ALL -> checkUnsafe(tool, args, ctx, ignoreGrants = true)

        // Reads run freely; everything that changes state asks once per tool.
        AgentApprovalMode.CONFIRM_RISKY ->
            if (tool.isReadOnly()) {
                PermissionDecision.Allow
            } else {
                checkUnsafe(tool, args, ctx, ignoreGrants = false)
            }

        // Runs automatically. A push to a remote stays a fresh, unskippable approval.
        AgentApprovalMode.FULL_AUTO ->
            if (tool.requiresFreshApproval()) {
                checkUnsafe(tool, args, ctx, ignoreGrants = true)
            } else {
                PermissionDecision.Allow
            }

        // Full autonomy: no approvals at all. The guard rails live in the tool layer
        // (workspace containment and host-safety), not in this gate.
        AgentApprovalMode.FULL_ACCESS -> PermissionDecision.Allow
    }

    private fun checkPlan(tool: Tool, args: JsonObject, ctx: ToolContext): PermissionDecision {
        if (tool.name in planAllowedTools) return PermissionDecision.Allow
        if (tool.name in planWriteTools) {
            val path = args.get("path")?.asString ?: args.get("file_path")?.asString
            val resolved = path?.let { ctx.resolveSafePath(it) }
            if (resolved != null && resolved == ctx.effectivePlanFile()) return PermissionDecision.Allow
            return PermissionDecision.Deny
        }
        return PermissionDecision.Deny
    }

    private fun checkDream(tool: Tool, args: JsonObject, ctx: ToolContext): PermissionDecision {
        if (tool.isReadOnly()) return PermissionDecision.Allow
        if (tool.name in planWriteTools) {
            val path = args.get("path")?.asString ?: args.get("file_path")?.asString
            val resolved = path?.let { ctx.resolveSafePath(it) }
            if (resolved != null && resolved.startsWith(MEMORY_DIR_PREFIX)) return PermissionDecision.Allow
            return PermissionDecision.Deny
        }
        return PermissionDecision.Deny
    }

    /** Ask-the-user path shared by the interactive levels. */
    private suspend fun checkUnsafe(
        tool: Tool,
        args: JsonObject,
        ctx: ToolContext,
        ignoreGrants: Boolean
    ): PermissionDecision {
        // A tool that pushes to a remote is approved per call: a remembered grant (only
        // possible from an older build) is ignored and "Always allow" is not offered.
        val freshApprovalRequired = tool.requiresFreshApproval()
        if (!ignoreGrants && !freshApprovalRequired && tool.name in alwaysAllow) {
            return PermissionDecision.Allow
        }
        val req = PermissionRequest(
            toolCallId = "perm-${System.nanoTime()}",
            toolName = tool.name,
            // activityDescription implementations read untyped args (get("x")?.asString)
            // and can throw on JSON null / wrong types — the permission prompt must not
            // be able to kill the run.
            activity = runCatching { tool.activityDescription(args) }.getOrNull(),
            // The run's own session, not whatever the UI happens to be showing: a prompt
            // that outlives a session switch must not be answered against the new one.
            sessionId = ctx.sessionId,
            argsPreview = previewArgs(args),
            allowAlways = !freshApprovalRequired
        )
        return when (val response = prompter.request(req)) {
            is PermissionResponse.Deny -> PermissionDecision.Deny
            // Only produced while `allowAlways` was true; never remembered for a
            // fresh-approval tool even if a stale UI response arrives.
            is PermissionResponse.AlwaysAllow -> {
                if (!freshApprovalRequired) alwaysAllow += tool.name
                PermissionDecision.Allow
            }
            is PermissionResponse.Allow -> PermissionDecision.Allow
        }
    }

    private fun previewArgs(args: JsonObject): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in args.entrySet()) {
            val asString = if (v.isJsonPrimitive) v.asJsonPrimitive.asString else v.toString()
            out[k] = if (asString.length > MAX_PREVIEW_LEN) asString.take(MAX_PREVIEW_LEN) + "…" else asString
        }
        return out
    }

    companion object {
        private const val MEMORY_DIR_PREFIX = ".memory/"
        private const val MAX_PREVIEW_LEN = 200
    }
}
