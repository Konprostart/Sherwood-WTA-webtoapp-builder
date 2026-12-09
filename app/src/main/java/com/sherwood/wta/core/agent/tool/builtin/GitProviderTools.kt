package com.sherwood.wta.core.agent.tool.builtin

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sherwood.wta.core.agent.tool.Tool
import com.sherwood.wta.core.agent.tool.ToolContext
import com.sherwood.wta.core.agent.tool.ToolResult
import com.sherwood.wta.core.studio.git.GitChangeRequest
import com.sherwood.wta.core.studio.git.GitPipeline
import com.sherwood.wta.core.studio.git.GitPipelineRun
import com.sherwood.wta.core.studio.git.GitRepoRef
import com.sherwood.wta.core.studio.git.GitResult
import com.sherwood.wta.core.studio.git.GitRunJob

/**
 * Phase A agent tools over the existing multi-provider Git layer.
 *
 * Every tool here delegates to [com.sherwood.wta.core.studio.git.GitProvider]; none of them
 * speaks HTTP or re-implements a host API. The same calls already back Studio's Inbox and
 * Builds tabs, so an agent and the UI take identical paths.
 *
 * Read tools are [isReadOnly]. The two mutating ones — merging a pull request and
 * dispatching a workflow — return true from [Tool.requiresFreshApproval], the mechanism this
 * project actually has, so a saved "always allow" can never pre-authorise them.
 */

// ---------------------------------------------------------------- shared helpers

private fun repoRef(connection: GitConnection, owner: String, repo: String) =
    GitRepoRef(providerId = connection.providerId, owner = owner, repo = repo, baseUrl = connection.baseUrl)

/** Resolves owner/repo from the argument or the repository Studio is pointed at. */
private fun resolveRepo(
    args: JsonObject,
    connection: GitConnection
): Pair<String, String>? {
    val raw = argString(args, "repository")?.takeIf { it.isNotBlank() }
    if (raw != null) return parseOwnerRepo(raw)
    return parseOwnerRepo(connection.repository)
}

private suspend fun requireProvider(ctx: ToolContext): Pair<GitConnection, com.sherwood.wta.core.studio.git.GitProvider>? {
    val connection = resolveGitConnection(ctx)
    val provider = connection.provider ?: return null
    return connection to provider
}

/**
 * Redacts anything that looks like a credential before text reaches the agent.
 *
 * Job logs are arbitrary remote output: a misconfigured workflow can echo a token. The
 * agent's context is persisted and replayed, so a leaked secret there outlives the run.
 */
internal fun redactSecrets(raw: String): String {
    var out = raw
    // GitHub/Gitea/Forgejo personal access tokens and GitHub installation tokens.
    out = out.replace(Regex("\\b(gh[pousr]_[A-Za-z0-9]{16,})"), "[redacted-token]")
    out = out.replace(Regex("\\b(gitea_[A-Za-z0-9]{16,})"), "[redacted-token]")
    // Authorization headers echoed by a failing step.
    out = out.replace(
        Regex("(?i)(authorization\\s*:\\s*)(?:bearer|token|basic)\\s+\\S+"),
        "$1[redacted]"
    )
    // url-embedded credentials: https://user:pass@host
    out = out.replace(Regex("(?i)(https?://)[^/\\s:@]+:[^/\\s@]+@"), "$1[redacted]@")
    // Key/value style secrets in CI output.
    out = out.replace(
        Regex("(?i)\\b([A-Z0-9_]*(?:TOKEN|SECRET|PASSWORD|KEYSTORE_BASE64)\\s*=\\s*)\\S+"),
        "$1[redacted]"
    )
    return out
}

// ---------------------------------------------------------------- pull requests

class GitPullRequestsTool : Tool {
    override val name = "GitPullRequests"

    override val description = """
        List pull requests (merge requests) on the configured host, or inspect one in
        detail. Read-only.
        With no arguments it lists open pull requests for the repository Studio is pointed
        at. Pass `number` to get one pull request with its changed files and mergeability.
        Use GitMergePullRequest to merge one.
    """.trimIndent()

    override val parametersSchema: JsonElement = jsonSchema {
        string("repository", "owner/repo. Omit to use the repository Studio is pointed at.")
        integer("number", "Inspect this pull request number instead of listing.")
        string("state", "open (default), closed or all.")
    }

    override fun isReadOnly(): Boolean = true

    override fun activityDescription(args: JsonObject): String? =
        args.get("number")?.asInt?.let { "Reading pull request #$it" } ?: "Listing pull requests"

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val connection = resolveGitConnection(ctx)
        if (!connection.hasToken) return ToolResult.ok(notConnectedMessage(connection))
        connection.failure?.let { return ToolResult.error("GitPullRequests: $it") }
        val provider = connection.provider
            ?: return ToolResult.error("GitPullRequests: ${connection.providerName} is unavailable.")
        val (owner, repo) = resolveRepo(args, connection)
            ?: return ToolResult.error("GitPullRequests: pass `repository` as owner/repo.")
        val ref = repoRef(connection, owner, repo)

        val number = args.get("number")?.asInt
        if (number != null) {
            val details = when (val r = provider.changeRequest(ref, number)) {
                is GitResult.Success -> r.value
                is GitResult.Failure -> return ToolResult.error("GitPullRequests: ${r.message}")
            }
            val files = when (val r = provider.changeRequestFiles(ref, number)) {
                is GitResult.Success -> r.value
                is GitResult.Failure -> emptyList()
            }
            return ToolResult.ok(
                buildString {
                    val pull = details.pull
                    appendLine("#${pull.number} ${pull.title}")
                    appendLine("State: ${pull.state}  Head: ${pull.headRef} -> ${pull.baseRef}")
                    appendLine("Author: ${pull.author}")
                    if (details.mergeable != null) {
                        appendLine("Mergeable: ${details.mergeable} (${details.mergeableState ?: "-"})")
                    }
                    pull.body?.takeIf { it.isNotBlank() }?.let { appendLine(it.take(2000)) }
                    appendLine("Files (${files.size}):")
                    files.take(50).forEach {
                        appendLine("  ${it.filename} (+${it.additions} -${it.deletions})")
                    }
                }.trimEnd()
            )
        }

        val state = argString(args, "state")?.takeIf { it.isNotBlank() } ?: "open"
        val list = when (val r = provider.changeRequests(ref, state)) {
            is GitResult.Success -> r.value
            is GitResult.Failure -> return ToolResult.error("GitPullRequests: ${r.message}")
        }
        if (list.isEmpty()) return ToolResult.ok("No $state pull requests in $owner/$repo.")

        return ToolResult.ok(
            buildString {
                appendLine("$owner/$repo — ${list.size} $state pull request(s):")
                list.take(30).forEach { cr: GitChangeRequest ->
                    appendLine("  #${cr.number} ${cr.title} (${cr.headRef} -> ${cr.baseRef})")
                }
                if (list.size > 30) appendLine("  … ${list.size - 30} more")
            }.trimEnd()
        )
    }
}

class GitMergePullRequestTool : Tool {
    override val name = "GitMergePullRequest"

    override val description = """
        Merge an existing pull request on the configured host. Mutating and irreversible on
        the remote: the user approves every merge.
        Pass `number`, and optionally `method` (merge, squash or rebase — whichever the host
        reports supporting) and `commitTitle`. The tool names the repository, the pull
        request, and its head and base before merging, and reports the resulting merge
        state.
    """.trimIndent()

    override val parametersSchema: JsonElement = jsonSchema {
        string("repository", "owner/repo. Omit to use the repository Studio is pointed at.")
        integer("number", "Pull request number to merge.", required = true)
        string("method", "merge (default), squash or rebase.")
        string("commitTitle", "Optional merge commit title.")
    }

    override fun isReadOnly(): Boolean = false

    // A merge moves the default branch on the remote. A remembered "always allow" must
    // never cover the next one.
    override fun requiresFreshApproval(): Boolean = true

    override fun activityDescription(args: JsonObject): String? =
        args.get("number")?.asInt?.let { "Merging pull request #$it" }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val connection = resolveGitConnection(ctx)
        if (!connection.hasToken) return ToolResult.ok(notConnectedMessage(connection))
        connection.failure?.let { return ToolResult.error("GitMergePullRequest: $it") }
        val provider = connection.provider
            ?: return ToolResult.error("GitMergePullRequest: ${connection.providerName} is unavailable.")
        val (owner, repo) = resolveRepo(args, connection)
            ?: return ToolResult.error("GitMergePullRequest: pass `repository` as owner/repo.")
        val number = args.get("number")?.asInt
            ?: return ToolResult.error("GitMergePullRequest: `number` is required.")
        val ref = repoRef(connection, owner, repo)

        // Read first so the description states what is about to be merged, and so an
        // already-closed or unmergeable pull request fails before any remote change.
        val details = when (val r = provider.changeRequest(ref, number)) {
            is GitResult.Success -> r.value
            is GitResult.Failure -> return ToolResult.error("GitMergePullRequest: ${r.message}")
        }
        val pull = details.pull
        if (details.mergeable == false) {
            return ToolResult.error(
                "GitMergePullRequest: #$number is not mergeable (conflicts or blocked checks)."
            )
        }

        val method = argString(args, "method")?.takeIf { it.isNotBlank() } ?: "merge"
        if (method !in setOf("merge", "squash", "rebase")) {
            return ToolResult.error("GitMergePullRequest: `method` must be merge, squash or rebase.")
        }
        val title = argString(args, "commitTitle")?.takeIf { it.isNotBlank() }

        val mergeResult = when (val r = provider.mergeChangeRequest(ref, number, title, method)) {
            is GitResult.Failure -> return ToolResult.error("GitMergePullRequest: ${r.message}")
            is GitResult.Success -> r.value
        }

        // Verify the remote actually moved rather than trusting the call's return value.
        val after = when (val r = provider.changeRequest(ref, number)) {
            is GitResult.Success -> r.value
            is GitResult.Failure -> null
        }
        return ToolResult.ok(
            buildString {
                appendLine(
                    "Merged #$number ($method) in $owner/$repo: ${pull.headRef} -> ${pull.baseRef}"
                )
                mergeResult.sha?.let { appendLine("Merge commit: $it") }
                mergeResult.message?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
                if (after != null) {
                    appendLine("State now: ${after.pull.state}, merged: ${after.pull.merged}")
                } else {
                    appendLine("Merge accepted; re-reading the pull request failed, so the " +
                        "resulting state is unverified.")
                }
            }.trimEnd()
        )
    }
}

// ---------------------------------------------------------------- workflows

class GitWorkflowRunsTool : Tool {
    override val name = "GitWorkflowRuns"

    override val description = """
        List workflows and their recent runs on the configured host, or inspect one run's
        jobs. Read-only.
        With no arguments it lists workflows with the newest run for each. Pass `branch` to
        narrow, or `runId` to get one run's job list and per-job conclusions.
        Use GitWorkflowLogs to read a failed run's output.
    """.trimIndent()

    override val parametersSchema: JsonElement = jsonSchema {
        string("repository", "owner/repo. Omit to use the repository Studio is pointed at.")
        string("branch", "Only runs for this branch.")
        integer("runId", "Inspect this run's jobs instead of listing.")
        integer("limit", "How many runs to list (default 15, max 40).")
    }

    override fun isReadOnly(): Boolean = true

    override fun activityDescription(args: JsonObject): String? =
        args.get("runId")?.asLong?.let { "Reading run $it" } ?: "Listing workflow runs"

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val connection = resolveGitConnection(ctx)
        if (!connection.hasToken) return ToolResult.ok(notConnectedMessage(connection))
        connection.failure?.let { return ToolResult.error("GitWorkflowRuns: $it") }
        val provider = connection.provider
            ?: return ToolResult.error("GitWorkflowRuns: ${connection.providerName} is unavailable.")
        val (owner, repo) = resolveRepo(args, connection)
            ?: return ToolResult.error("GitWorkflowRuns: pass `repository` as owner/repo.")
        val ref = repoRef(connection, owner, repo)

        val runId = args.get("runId")?.asLong
        if (runId != null) {
            val run = when (val r = provider.run(ref, runId)) {
                is GitResult.Success -> r.value
                is GitResult.Failure -> return ToolResult.error("GitWorkflowRuns: ${r.message}")
            }
            val jobs = when (val r = provider.jobs(ref, runId)) {
                is GitResult.Success -> r.value
                is GitResult.Failure -> emptyList()
            }
            return ToolResult.ok(formatRun(run, jobs))
        }

        val branch = argString(args, "branch")?.takeIf { it.isNotBlank() }
        val limit = (args.get("limit")?.asInt ?: 15).coerceIn(1, 40)
        val workflows: List<GitPipeline> = when (val r = provider.pipelines(ref)) {
            is GitResult.Success -> r.value
            is GitResult.Failure -> return ToolResult.error("GitWorkflowRuns: ${r.message}")
        }
        val runs: List<GitPipelineRun> = when (val r = provider.runs(ref, branch, limit)) {
            is GitResult.Success -> r.value
            is GitResult.Failure -> return ToolResult.error("GitWorkflowRuns: ${r.message}")
        }
        if (workflows.isEmpty() && runs.isEmpty()) {
            return ToolResult.ok("$owner/$repo has no workflows or runs.")
        }
        return ToolResult.ok(
            buildString {
                appendLine("$owner/$repo workflows (${workflows.size}):")
                workflows.take(20).forEach { appendLine("  ${it.id}  ${it.name}") }
                appendLine()
                appendLine("Recent runs (${runs.size}):")
                runs.forEach { appendLine("  ${formatRunLine(it)}") }
            }.trimEnd()
        )
    }

    private fun formatRunLine(run: GitPipelineRun): String =
        "#${run.id} ${run.displayTitle ?: run.name} [${run.conclusion ?: run.status}] " +
            "${run.branch ?: "-"} @${run.headSha?.take(8) ?: "-"}"

    private fun formatRun(run: GitPipelineRun, jobs: List<GitRunJob>): String =
        buildString {
            appendLine(formatRunLine(run))
            if (run.htmlUrl != null) appendLine("URL: ${run.htmlUrl}")
            if (jobs.isEmpty()) {
                appendLine("No jobs reported yet (the run may still be queued).")
            } else {
                appendLine("Jobs (${jobs.size}):")
                jobs.forEach { job ->
                    appendLine("  ${job.name} — ${job.conclusion ?: job.status}")
                    job.steps.filter { it.conclusion != null && it.conclusion !in setOf("success", "skipped") }
                        .forEach { step ->
                            appendLine("    failed step: ${step.name} (${step.conclusion})")
                        }
                }
            }
        }.trimEnd()
}

class GitWorkflowLogsTool : Tool {
    override val name = "GitWorkflowLogs"

    override val description = """
        Read one workflow run's logs. Read-only.
        Pass `runId`. Returns the tail of the log with credentials redacted. Pass `find` to
        pull only the lines matching an error keyword, which is usually far more useful than
        the whole log.
    """.trimIndent()

    override val parametersSchema: JsonElement = jsonSchema {
        string("repository", "owner/repo. Omit to use the repository Studio is pointed at.")
        integer("runId", "The workflow run id.", required = true)
        string("find", "Only return lines matching this text (case-insensitive).")
        integer("maxLines", "How many lines to return (default 200, max 1000).")
    }

    override fun isReadOnly(): Boolean = true

    override fun activityDescription(args: JsonObject): String? =
        args.get("runId")?.asLong?.let { "Reading logs for run $it" }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val connection = resolveGitConnection(ctx)
        if (!connection.hasToken) return ToolResult.ok(notConnectedMessage(connection))
        connection.failure?.let { return ToolResult.error("GitWorkflowLogs: $it") }
        val provider = connection.provider
            ?: return ToolResult.error("GitWorkflowLogs: ${connection.providerName} is unavailable.")
        val (owner, repo) = resolveRepo(args, connection)
            ?: return ToolResult.error("GitWorkflowLogs: pass `repository` as owner/repo.")
        val runId = args.get("runId")?.asLong
            ?: return ToolResult.error("GitWorkflowLogs: `runId` is required.")
        val ref = repoRef(connection, owner, repo)

        val raw = when (val r = provider.runLogs(ref, runId)) {
            is GitResult.Success -> r.value
            is GitResult.Failure -> return ToolResult.error("GitWorkflowLogs: ${r.message}")
        }
        if (raw.isBlank()) return ToolResult.ok("Run $runId has no logs yet.")

        // Redact before any filtering or truncation: a secret must not survive in a window.
        val clean = redactSecrets(raw)
        val needle = argString(args, "find")?.takeIf { it.isNotBlank() }
        val lines = clean.lines()
        val selected = if (needle != null) {
            lines.filter { it.contains(needle, ignoreCase = true) }
        } else {
            lines
        }
        val limit = (args.get("maxLines")?.asInt ?: 200).coerceIn(1, 1000)
        val shown = if (selected.size > limit) selected.takeLast(limit) else selected

        return ToolResult.ok(
            buildString {
                appendLine("Run $runId in $owner/$repo — showing ${shown.size} of " +
                    "${selected.size} matching line(s)" +
                    (needle?.let { " for '$it'" } ?: "") + ":")
                shown.forEach { appendLine(it) }
            }.trimEnd()
        )
    }
}

class GitWorkflowDispatchTool : Tool {
    override val name = "GitWorkflowDispatch"

    override val description = """
        Trigger a workflow on the configured host. Mutating: the user approves every
        dispatch.
        Pass `workflow` (a workflow id, file name or path as listed by GitWorkflowRuns),
        `branch`, and optionally `inputs` as a JSON object string. The tool confirms the
        dispatch was accepted and, when the host lists runs, that a new run appeared.
        Dispatching does not mean the workflow succeeded — poll GitWorkflowRuns for that.
    """.trimIndent()

    override val parametersSchema: JsonElement = jsonSchema {
        string("repository", "owner/repo. Omit to use the repository Studio is pointed at.")
        string("workflow", "Workflow id, file name or path.", required = true)
        string("branch", "Ref to run on. Defaults to the branch Studio is pointed at.")
        string("inputs", "Optional JSON object of workflow inputs, e.g. {\"ref\":\"main\"}.")
    }

    override fun isReadOnly(): Boolean = false

    // Starting CI costs remote minutes and can deploy; never pre-authorised.
    override fun requiresFreshApproval(): Boolean = true

    override fun activityDescription(args: JsonObject): String? =
        argString(args, "workflow")?.let { "Dispatching workflow $it" }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val connection = resolveGitConnection(ctx)
        if (!connection.hasToken) return ToolResult.ok(notConnectedMessage(connection))
        connection.failure?.let { return ToolResult.error("GitWorkflowDispatch: $it") }
        val provider = connection.provider
            ?: return ToolResult.error("GitWorkflowDispatch: ${connection.providerName} is unavailable.")
        val (owner, repo) = resolveRepo(args, connection)
            ?: return ToolResult.error("GitWorkflowDispatch: pass `repository` as owner/repo.")
        val workflow = argString(args, "workflow")?.takeIf { it.isNotBlank() }
            ?: return ToolResult.error("GitWorkflowDispatch: `workflow` is required.")
        val branch = argString(args, "branch")?.takeIf { it.isNotBlank() } ?: connection.branch
        val ref = repoRef(connection, owner, repo)

        val inputs = parseStringMap(argString(args, "inputs"))
            ?: return ToolResult.error(
                "GitWorkflowDispatch: `inputs` must be a JSON object of string values."
            )

        // Snapshot the known runs so the new one can be identified afterwards.
        val before = when (val r = provider.runs(ref, branch, 50)) {
            is GitResult.Success -> r.value.map { it.id }.toSet()
            is GitResult.Failure -> return ToolResult.error("GitWorkflowDispatch: ${r.message}")
        }

        when (val r = provider.dispatch(ref, workflow, branch, inputs)) {
            is GitResult.Failure -> return ToolResult.error("GitWorkflowDispatch: ${r.message}")
            is GitResult.Success -> Unit
        }

        // Poll briefly: a dispatch can take a moment to appear, and not seeing it is
        // reported rather than assumed to be success.
        var appeared: Long? = null
        repeat(6) {
            kotlinx.coroutines.delay(2000)
            val now = provider.runs(ref, branch, 50)
            if (now is GitResult.Success) {
                appeared = now.value.firstOrNull { it.id !in before }?.id
                if (appeared != null) return@repeat
            }
        }

        return ToolResult.ok(
            buildString {
                appendLine("Dispatched '$workflow' on $branch in $owner/$repo.")
                if (inputs.isNotEmpty()) {
                    appendLine("Inputs: ${inputs.keys.sorted().joinToString(", ")}")
                }
                if (appeared != null) {
                    appendLine("New run: #$appeared. Use GitWorkflowRuns with runId $appeared " +
                        "to follow it, and GitWorkflowLogs if it fails.")
                } else {
                    appendLine("Dispatch accepted, but no new run appeared within ~12s. " +
                        "Check GitWorkflowRuns before assuming it started.")
                }
            }.trimEnd()
        )
    }

    private fun parseStringMap(raw: String?): Map<String, String>? {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = com.google.gson.JsonParser.parseString(raw).asJsonObject
            obj.entrySet().associate { (k, v) ->
                k to (if (v.isJsonPrimitive) v.asJsonPrimitive.asString else v.toString())
            }
        }.getOrNull()
    }
}
