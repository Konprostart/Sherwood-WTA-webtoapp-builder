package com.sherwood.wta.core.agent.permission

/**
 * The four agent approval levels, ordered from strictest to most autonomous.
 *
 * The labels and their progression mirror the upstream harness reference implementation
 * (`PermissionMode` in Mobile Harness / Codiffia Harness):
 *
 * 1. [CONFIRM_ALL]   — every tool action asks, including reads.
 * 2. [CONFIRM_RISKY] — reads run freely; edits and commands ask. This is the default.
 * 3. [FULL_AUTO]     — every tool runs automatically, but workspace containment and the
 *                      fresh-approval guard on irreversible remote actions still apply.
 * 4. [FULL_ACCESS]   — full autonomy: no approvals at all. The workspace boundary is lifted
 *                      for file tools; credentials, app-private state, the other projects and
 *                      host-safety rules remain out of reach.
 *
 * The enum is the single source of truth: the UI selector, the persisted preference and
 * [PermissionChecker] all read the same value, so the screen can never show one level while
 * the engine enforces another.
 */
enum class AgentApprovalMode(val label: String) {
    CONFIRM_ALL("Confirm everything"),
    CONFIRM_RISKY("Confirm risky actions"),
    FULL_AUTO("Full auto"),
    FULL_ACCESS("Full access");

    /** True when the level may skip the permission prompt entirely. */
    val skipsPrompt: Boolean get() = this == FULL_AUTO || this == FULL_ACCESS

    /** True when this level lifts the workspace boundary for file and shell tools. */
    val liftsWorkspaceBoundary: Boolean get() = this == FULL_ACCESS

    /**
     * True when a fine-grained grant ("always allow") earned at this level should be
     * honoured by a later check. Confirm-everything deliberately ignores saved grants so
     * the strictest level really does ask every time.
     */
    val honoursRememberedGrants: Boolean get() = this != CONFIRM_ALL

    companion object {
        val DEFAULT = CONFIRM_RISKY

        /** Unknown persisted names fall back to the default instead of crashing a run. */
        fun fromNameOrNull(name: String?): AgentApprovalMode? =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }
}
