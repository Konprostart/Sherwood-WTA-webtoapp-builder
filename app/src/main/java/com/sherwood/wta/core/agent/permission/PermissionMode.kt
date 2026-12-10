package com.sherwood.wta.core.agent.permission

/**
 * Session-level mode of the agent run.
 *
 * The user-facing permission choice lives in [AgentApprovalMode]; this type only carries
 * the per-session plan/dream overlays. [Default] is the ordinary execution state and takes
 * its allow/deny behaviour from the selected [AgentApprovalMode].
 */
enum class PermissionMode { Default, AutoApprove, Plan, Dream }

enum class PermissionDecision { Allow, Deny }

data class PermissionRequest(
    val toolCallId: String,
    val toolName: String,
    val activity: String?,

    /**
     * The agent session this request belongs to, taken from the run's ToolContext. The UI
     * uses it to refuse a prompt that belongs to a session the user has switched away
     * from: a request buffered while no collector was attached is otherwise replayed into
     * whichever session happens to be on screen next.
     */
    val sessionId: String,

    val argsPreview: Map<String, String>,

    /**
     * False for a tool that must be approved on every call (see
     * `Tool.requiresFreshApproval`): the dialog hides "Always allow" and the decision is
     * never remembered, so a push to a remote is never pre-authorized.
     */
    val allowAlways: Boolean = true
)

sealed class PermissionResponse {
    object Allow : PermissionResponse()
    object Deny : PermissionResponse()

    object AlwaysAllow : PermissionResponse()
}
