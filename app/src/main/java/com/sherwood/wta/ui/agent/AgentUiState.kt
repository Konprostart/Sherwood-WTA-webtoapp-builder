package com.sherwood.wta.ui.agent

import com.sherwood.wta.core.agent.files.ProjectFileManager
import com.sherwood.wta.core.agent.permission.ChoiceRequest
import com.sherwood.wta.core.agent.permission.PermissionRequest
import com.sherwood.wta.core.agent.session.AgentSession
import com.sherwood.wta.core.agent.session.RecordedToolCall
import com.sherwood.wta.core.agent.session.UserAttachment
import com.sherwood.wta.core.agent.tool.BuiltApkInfo
import com.sherwood.wta.core.agent.todo.TodoManager
import com.sherwood.wta.core.sidekick.input.SidekickVoiceLanguage

data class AgentUiState(
    val phase: Phase = Phase.Idle,

    val sessions: List<AgentSession> = emptyList(),
    val currentSession: AgentSession? = null,

    val streamingText: String = "",
    val streamingThinkingSegments: List<ThinkingSegment> = emptyList(),

    /**
     * Message id of the assistant draft the service is currently writing, if any.
     * The UI hides this message from the history list while streaming (to avoid it
     * showing twice: once as a saved bubble and once in the live StreamingBubble).
     */
    val streamingDraftMessageId: String? = null,

    val pendingToolCalls: List<RecordedToolCall> = emptyList(),
    val currentActivity: String? = null,

    val projectFiles: List<ProjectFileManager.FileInfo> = emptyList(),
    val builtApks: List<BuiltApkInfo> = emptyList(),
    val selectedFilePath: String? = null,
    val selectedFileContent: String? = null,

    val previewFilePath: String? = null,

    val planActive: Boolean = false,
    val planFilePath: String? = null,
    val pendingPlanReview: PlanReview? = null,

    val todos: List<TodoManager.Item> = emptyList(),

    val composerText: String = "",
    val slashOpen: Boolean = false,
    val slashCommands: List<SlashCommand> = emptyList(),

    /**
     * Dictation state for the composer.
     *
     * [speechListening] drives the recording row and the microphone's "stop" state;
     * [speechTranscribing] is the window between "stopped" and "got text", which only the
     * Whisper engine has (the platform recognizer streams partials).
     */
    val speechListening: Boolean = false,
    val speechTranscribing: Boolean = false,

    /** False when the selected dictation engine cannot run right now. */
    val speechAvailable: Boolean = true,

    /** Why dictation is unavailable, in the app's own words. */
    val speechHint: String? = null,

    /**
     * Language hint used by both dictation engines.
     *
     * The same preference the Sidekick reads; changing it here changes it for the panel
     * too, because "the dictation language" is one user choice, not one per screen.
     */
    val voiceLanguage: SidekickVoiceLanguage = SidekickVoiceLanguage.AUTO,

    val pendingAttachments: List<UserAttachment> = emptyList(),

    val modelPickerOpen: Boolean = false,
    val modelProviderGroups: List<ProviderGroup> = emptyList(),
    val selectedProviderKeyId: String? = null,
    val currentModelLabel: String = "",
    /** No usable text model is configured — the model chip highlights this. */
    val modelMissing: Boolean = false,

    val mentionPickerOpen: Boolean = false,

    val mentionQuery: String = "",

    val mentionMatches: List<com.sherwood.wta.core.agent.files.ProjectFileManager.FileInfo> = emptyList(),

    val drawerOpen: Boolean = false,
    val drawerTab: DrawerTab = DrawerTab.Sessions,
    val drawerSearch: String = "",

    val previewOpen: Boolean = false,

    val editingMessageId: String? = null,

    val pendingPermission: PermissionRequest? = null,
    val pendingChoice: ChoiceRequest? = null,

    val saveAsAppDialogOpen: Boolean = false,

    val detectedArtifacts: List<com.sherwood.wta.core.agent.export.DetectedArtifact> = emptyList(),

    val selectedArtifactId: String? = null,

    val saveAsAppInFlight: Boolean = false,

    /**
     * The selected approval level — the single source of truth shared with the engine.
     * [autoApprove] is kept as a derived convenience for existing call sites and is always
     * `approvalMode.skipsPrompt`.
     */
    val approvalMode: com.sherwood.wta.core.agent.permission.AgentApprovalMode =
        com.sherwood.wta.core.agent.permission.AgentApprovalMode.DEFAULT,

    val autoApprove: Boolean = false,

    val pendingChanges: List<PendingChange> = emptyList(),

    val changesReviewExpanded: Boolean = false,

    val pendingAppChanges: List<PendingAppChange> = emptyList(),

    val appChangesExpanded: Boolean = false,

    val error: String? = null,
    val info: String? = null,

    /**
     * The summary of the last finished turn is known to be cut off: the engine's LENGTH
     * continuation budget was exhausted at some point during that turn. Kept apart from
     * [info] on purpose — [info] is consumed and cleared by the transient snackbar, which
     * is exactly how the only previous trace of truncation used to vanish.
     */
    val summaryTruncated: Boolean = false,

    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val estimatedContextTokens: Int = 0,
    val contextCapacity: Int = 0,
    val compacting: Boolean = false,

    val contextPickerOpen: Boolean = false,
    val contextAppIds: List<Long> = emptyList(),
    val contextModuleIds: List<String> = emptyList(),
    val availableContextApps: List<ContextAppItem> = emptyList(),
    val availableContextModules: List<ContextModuleItem> = emptyList(),
    val availableCategories: List<ContextCategoryItem> = emptyList()
) {
    enum class Phase { Idle, Connecting, Streaming, AwaitingTool, AwaitingUser, Error }
    enum class DrawerTab { Sessions, Files }

    /**
     * Sending is also blocked while dictating: the composer text is what the recognizer
     * is still rewriting, so an early send would submit a half-heard sentence.
     */
    val canSend: Boolean
        get() = phase == Phase.Idle && !speechListening && !speechTranscribing
    val isWorking: Boolean get() = phase != Phase.Idle && phase != Phase.Error
}

data class ContextAppItem(
    val id: Long,
    val name: String,
    val appType: String,
    val categoryId: Long? = null
)

/**
 * One turn's worth of streaming reasoning. [frozenDurationMs] is null while the
 * reasoning for this turn is still arriving (live); once the turn's thinking stream
 * ends it is frozen so the UI renders a static, collapsed block and the next turn
 * can open its own live block. [id] matches the inline marker in the streamed text
 * so the timeline can interleave this block with prose/tools.
 */
data class ThinkingSegment(
    val id: String,
    val content: String,
    val startedAt: Long,
    val frozenDurationMs: Long? = null
)

data class ContextModuleItem(
    val id: String,
    val name: String,
    val sourceType: String
)

data class ContextCategoryItem(
    val id: Long,
    val name: String,
    val icon: String
)

data class PlanReview(
    val planPath: String,
    val content: String
)

data class PendingChange(
    val path: String,
    val kind: Kind,

    val touchedAt: Long
) {
    enum class Kind { Write, Edit, Delete }
}

/**
 * An app created or updated by an agent tool this turn, pending review. Mirrors
 * [PendingChange] for the app-changes review card: shown below the conversation
 * after the turn ends, with what changed and a jump to the app's editor.
 */
data class PendingAppChange(
    val appId: Long,
    val appName: String,
    val appType: String,
    val created: Boolean,
    val changedFields: List<String>,
    val changedAt: Long
)

data class SlashCommand(
    val id: String,
    val command: String,
    val description: String,
    val icon: String,
    val iconColor: String = "9CA3AF"
)

internal val DEFAULT_SLASH_COMMANDS = listOf(
    SlashCommand("model", "/model", "Switch the model for this session", "smart_toy", "3B82F6"),
    SlashCommand("plan", "/plan", "Enter plan mode (read-only research)", "fact_check", "F97316"),
    SlashCommand("exit-plan", "/exit-plan", "Exit plan mode and submit the plan", "logout", "F97316"),
    SlashCommand("compact", "/compact", "Compress conversation context", "compress", "F59E0B"),
    SlashCommand("clear", "/clear", "Start a new empty session", "auto_delete", "EF4444"),
)

data class ModelChoice(

    val id: String,

    val label: String,

    val subtitle: String,

    val selected: Boolean
)

data class ProviderGroup(

    val apiKeyId: String,

    val displayName: String,

    val models: List<ModelChoice>
)

/**
 * The approval surfaces that belong to ONE agent session and must never be shown in
 * another: an open plan-review card, an open permission dialog and an open choice sheet.
 *
 * Switching sessions used to leave these untouched, so a prompt created by the session
 * being left behind stayed on screen after the switch — and answering it would have been
 * read against a run that is no longer the one the user is looking at.
 *
 * This is deliberately pure: it clears UI fields only. It does not answer, approve,
 * deny or cancel anything, so no tool is executed as a side effect of dropping a stale
 * dialog. The engine side keeps its own state; a switched-away request still settles on
 * its own timeout exactly as it did before.
 */
internal fun AgentUiState.withoutForeignApprovalState(): AgentUiState =
    if (pendingPlanReview == null && pendingPermission == null && pendingChoice == null) this
    else copy(pendingPlanReview = null, pendingPermission = null, pendingChoice = null)
