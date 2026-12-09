package com.sherwood.wta.core.agent.engine

import com.sherwood.wta.core.agent.tool.AppChange
import com.sherwood.wta.core.agent.tool.BuiltApkInfo
import com.sherwood.wta.core.agent.tool.FileChange
import com.sherwood.wta.core.agent.tool.ToolResult

sealed class AgentEvent {
    object Started : AgentEvent()

    data class TextDelta(val delta: String, val accumulated: String) : AgentEvent()

    data class ThinkingDelta(val segmentId: String, val delta: String, val accumulated: String) : AgentEvent()

    /**
     * Emitted once the current turn's reasoning stream has finished and the model is
     * about to move on to text / tool calls. Lets the UI freeze that turn's thinking
     * block so the next turn can open a fresh live one, instead of every turn piling
     * into a single buffer with one shared timestamp.
     */
    object ThinkingTurnEnded : AgentEvent()

    data class ToolCallStarted(val toolCallId: String, val name: String) : AgentEvent()

    data class ToolCallArgsDelta(val toolCallId: String, val delta: String) : AgentEvent()

    data class ToolProgress(
        val toolCallId: String,
        val name: String,
        val delta: String,
        val accumulated: String
    ) : AgentEvent()

    data class ToolExecuting(val toolCallId: String, val name: String, val activity: String?) : AgentEvent()

    data class ToolFinished(
        val toolCallId: String,
        val name: String,
        val argumentsJson: String,
        val result: ToolResult,
        val thoughtSignature: String? = null
    ) : AgentEvent()

    data class FileChanged(val change: FileChange) : AgentEvent()

    /** An app was created or updated by a tool; surfaced as a review card below the chat. */
    data class AppChanged(val change: AppChange) : AgentEvent()

    /** An APK was built by a tool; surfaced as a virtual file in the Files sidebar. */
    data class ApkBuilt(val info: BuiltApkInfo) : AgentEvent()

    data class PermissionDenied(val toolCallId: String, val name: String) : AgentEvent()

    data class Usage(
        val inputTokens: Int,
        val outputTokens: Int,
        val cacheReadTokens: Int = 0,
        val cacheCreationTokens: Int = 0
    ) : AgentEvent()

    data class Notice(val message: String) : AgentEvent()

    /**
     * [summaryTruncated] is a TURN-level fact, not a description of the final iteration:
     * true once the LENGTH continuation budget has been exhausted at any point during
     * this user turn. It stays true across every later tool round of the same turn and
     * is only reset when a genuinely new user turn starts (or the session changes).
     */
    data class Completed(
        val summary: String,
        val toolCallCount: Int,
        val summaryTruncated: Boolean = false
    ) : AgentEvent()

    data class PlanReviewRequired(val planPath: String) : AgentEvent()

    object Aborted : AgentEvent()

    data class Failed(val message: String) : AgentEvent()
}
