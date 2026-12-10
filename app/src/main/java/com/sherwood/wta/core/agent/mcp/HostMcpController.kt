package com.sherwood.wta.core.agent.mcp

import android.content.Context
import com.google.gson.JsonObject
import com.sherwood.wta.core.agent.AgentPrefs
import com.sherwood.wta.core.agent.files.ProjectFileManager
import com.sherwood.wta.core.agent.permission.AgentApprovalMode
import com.sherwood.wta.core.agent.permission.PermissionChecker
import com.sherwood.wta.core.agent.permission.PermissionDecision
import com.sherwood.wta.core.agent.permission.PermissionPrompter
import com.sherwood.wta.core.agent.plan.PlanManager
import com.sherwood.wta.core.agent.todo.TodoManager
import com.sherwood.wta.core.agent.tool.ToolContext
import com.sherwood.wta.core.agent.tool.ToolRegistry
import com.sherwood.wta.core.agent.tool.ToolRegistryFactory
import com.sherwood.wta.core.agent.tool.ToolResult
import com.sherwood.wta.core.host.HostRuntimePrefs
import com.sherwood.wta.core.logging.AppLogger
import com.sherwood.wta.data.model.AiModel
import com.sherwood.wta.data.model.AiProvider
import com.sherwood.wta.data.model.ApiKeyConfig
import com.sherwood.wta.data.model.SavedModel
import com.sherwood.wta.data.repository.WebAppRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.java.KoinJavaComponent
import java.net.URI
import java.security.MessageDigest

/**
 * Loopback MCP in front of the same host tools the in-app agent runs.
 * Write tools still go through [prompter], which [com.sherwood.wta.ui.MainActivity]
 * shows no matter which screen is open.
 */
object HostMcpController {
    private const val TAG = "HostMcp"

    val prompter = PermissionPrompter()

    /**
     * The gate for MCP tool calls.
     *
     * Deliberately its own checker AND its own [prompter]: an MCP approval request must
     * never be answered by, or compete with, the main agent's dialog. What it must NOT do
     * is keep its own idea of the user's level — a second opinion that silently disagrees
     * with the composer selector. [bindApprovalMode] is the only way it changes, fed from
     * the same persisted preference the agent reads.
     */
    internal val checker = PermissionChecker(prompter)

    /** Mirrors the approval mode into [checker]; null means MCP is not running. */
    private var approvalModeJob: Job? = null

    private val lifecycle = Mutex()
    private var server: LoopbackHttpServer? = null
    private var registry: ToolRegistry? = null
    private var toolContext: ToolContext? = null

    private val _status = MutableStateFlow<Status>(Status.Stopped)
    val status: StateFlow<Status> = _status.asStateFlow()

    suspend fun restore(context: Context) {
        val settings = HostRuntimePrefs.getInstance(context).currentMcpBlocking()
        if (settings.enabled) apply(context) else stop()
    }

    suspend fun apply(context: Context) {
        lifecycle.withLock {
            val prefs = HostRuntimePrefs.getInstance(context)
            val settings = prefs.currentMcpBlocking()
            if (!settings.enabled) {
                stopLocked()
                return
            }
            if (server != null && _status.value is Status.Running) return
            stopLocked()
            var http: LoopbackHttpServer? = null
            var lastError: Exception? = null
            for (offset in 0 until 8) {
                val candidate = LoopbackHttpServer(settings.port + offset) { request -> handle(context, request) }
                try {
                    candidate.start()
                    http = candidate
                    break
                } catch (e: Exception) {
                    lastError = e
                }
            }
            val started = http
            if (started == null) {
                AppLogger.w(TAG, "bind failed: ${lastError?.message}")
                _status.value = Status.Failed(lastError?.message ?: "bind failed")
                return
            }
            if (started.boundPort != settings.port) {
                prefs.setMcpPort(started.boundPort)
            }
            server = started
            _status.value = Status.Running(started.boundPort)
            // Follow the persisted level for as long as the server runs, so a change made
            // in the composer takes effect on the next MCP call without a restart.
            bindApprovalMode(context.applicationContext)
            AppLogger.i(TAG, "listening on 127.0.0.1:${started.boundPort}")
        }
    }

    suspend fun stop() {
        lifecycle.withLock { stopLocked() }
    }

    private fun stopLocked() {
        approvalModeJob?.cancel()
        approvalModeJob = null
        server?.stop()
        server = null
        _status.value = Status.Stopped
    }

    /**
     * Keeps [checker] on the user's persisted level.
     *
     * Collection starts inside [apply] (under the lifecycle mutex) and is cancelled by
     * [stopLocked], so stopping and restarting cannot stack collectors. The flow emits the
     * stored value immediately, which is what makes the level correct before the first MCP
     * call — and the same rule the agent applies is repeated here: a level change drops
     * grants earned under the previous level, so tightening the level actually tightens it.
     *
     * A fresh [AgentPrefs] per binding is intentional; it is a thin wrapper over the shared
     * DataStore and holds no state of its own.
     */
    internal fun bindApprovalMode(context: Context, scope: CoroutineScope? = null) {
        approvalModeJob?.cancel()
        val target = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
        approvalModeJob = target.launch {
            AgentPrefs(context).approvalModeFlow.collect { mode ->
                applyApprovalMode(mode)
            }
        }
    }

    /** Applies a level the way the main agent does; separated so tests can drive it. */
    internal fun applyApprovalMode(mode: AgentApprovalMode) {
        if (checker.approvalMode == mode) return
        checker.setApprovalMode(mode)
        // A grant earned at a different level must not survive the change.
        checker.clearRememberedGrants()
    }

    /** TEST-ONLY: whether a mode collector is still bound (catches leaked collectors). */
    internal val approvalModeActiveForTest: Boolean get() = approvalModeJob?.isActive == true

    /**
     * Copy-paste MCP client config. The server key defaults to the legacy
     * `webtoapp` name so already-configured clients keep working; pass
     * `serverName = "sherwood-wta"` for the new alias (both names point to the
     * same endpoint below and are advertised in serverInfo).
     */
    fun configSnippet(port: Int, token: String, serverName: String = "webtoapp"): String = """
        {
          "mcpServers": {
            "$serverName": {
              "type": "http",
              "url": "http://127.0.0.1:$port/mcp",
              "headers": {
                "Authorization": "Bearer $token"
              }
            }
          }
        }
    """.trimIndent()

    private suspend fun handle(context: Context, request: HttpRequest): HttpResponse {
        if (request.method != "POST" || request.path != "/mcp") {
            return HttpResponse(405, "Method Not Allowed", "text/plain", "POST /mcp", mapOf("Allow" to "POST"))
        }
        if (!originAllowed(request.headers["origin"])) {
            return HttpResponse(
                403,
                "Forbidden",
                "application/json",
                """{"jsonrpc":"2.0","error":{"code":-32600,"message":"Forbidden origin"}}"""
            )
        }
        val settings = HostRuntimePrefs.getInstance(context).currentMcpBlocking()
        if (!settings.enabled || !tokenMatches(request.headers["authorization"], settings.token)) {
            return HttpResponse(401, "Unauthorized", "application/json", """{"error":"unauthorized"}""")
        }
        val dispatcher = McpDispatcher(
            tools = { registryFor(context).all },
            callTool = { name, args -> invoke(context, name, args) }
        )
        return when (val result = dispatcher.handle(request.body, request.headers)) {
            is McpDispatcher.DispatchResult.Notification ->
                HttpResponse(202, "Accepted", "application/json", "")
            is McpDispatcher.DispatchResult.Message ->
                HttpResponse(result.httpStatus, httpReason(result.httpStatus), "application/json", result.json.toString())
        }
    }

    private fun originAllowed(origin: String?): Boolean {
        if (origin.isNullOrBlank()) return true
        val host = try {
            URI(origin).host
        } catch (_: Exception) {
            return false
        } ?: return false
        return host == "localhost" || host == "127.0.0.1" || host == "::1"
    }

    private fun httpReason(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        404 -> "Not Found"
        else -> "Error"
    }

    private suspend fun invoke(context: Context, name: String, args: JsonObject): ToolResult {
        val tool = registryFor(context)[name]
            ?: return ToolResult.error("Unknown tool: $name")
        val ctx = contextFor(context)
        return when (checker.check(tool, args, ctx)) {
            PermissionDecision.Deny -> ToolResult.error("$name was denied on the device.")
            PermissionDecision.Allow -> tool.execute(args, ctx)
        }
    }

    private fun registryFor(context: Context): ToolRegistry {
        registry?.let { return it }
        val files = ProjectFileManager(context.applicationContext)
        val factory = ToolRegistryFactory(
            planManager = PlanManager(
                sessionId = "mcp",
                fileManager = files,
                permissionChecker = checker
            ),
            imageRegistry = null
        )
        return factory.buildForExternalHost().also { registry = it }
    }

    private fun contextFor(context: Context): ToolContext {
        toolContext?.let { return it }
        val appContext = context.applicationContext
        val model = SavedModel(
            model = AiModel(id = "mcp", name = "mcp", provider = AiProvider.CUSTOM),
            apiKeyId = "mcp",
            capabilities = emptyList()
        )
        val key = ApiKeyConfig(id = "mcp", provider = AiProvider.CUSTOM, apiKey = "")
        return ToolContext(
            androidContext = appContext,
            sessionId = "mcp",
            fileManager = ProjectFileManager(appContext),
            textModel = model,
            textApiKey = key,
            prompter = prompter,
            todos = TodoManager(),
            appRepository = KoinJavaComponent.get(WebAppRepository::class.java)
        ).also { toolContext = it }
    }

    private fun tokenMatches(header: String?, expected: String): Boolean {
        if (expected.isEmpty() || header.isNullOrBlank()) return false
        val prefix = "bearer "
        if (!header.startsWith(prefix, ignoreCase = true)) return false
        val presented = header.substring(prefix.length).trim()
        return MessageDigest.isEqual(
            presented.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    sealed class Status {
        object Stopped : Status()
        data class Running(val port: Int) : Status()
        data class Failed(val message: String) : Status()
    }
}
