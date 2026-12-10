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
import com.sherwood.wta.core.studio.git.MergeGuard
import kotlinx.coroutines.ensureActive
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

private fun repoRef(owner: String, repo: String) = GitRepoRef(owner = owner, name = repo)

/**
 * Resolves the host connection for a tool call.
 *
 * Production instances pass no [override] and go through [resolveGitConnection], which reads
 * the app's stored settings and authenticates the token. Tests pass a connection built from
 * a fake provider so no setting, credential or network request is involved. There is no
 * mutable global here on purpose: the seam is per instance and cannot leak between tests.
 */
private suspend fun ToolContext.gitConnection(
    override: (suspend (ToolContext) -> GitConnection)?
): GitConnection = if (override != null) override(this) else resolveGitConnection(this)

/** Resolves owner/repo from the argument or the repository Studio is pointed at. */
private fun resolveRepo(
    args: JsonObject,
    connection: GitConnection
): Pair<String, String>? {
    val raw = argString(args, "repository")?.takeIf { it.isNotBlank() }
    if (raw != null) return parseOwnerRepo(raw)
    return parseOwnerRepo(connection.repository)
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
        val ref = repoRef(owner, repo)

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
                    // The merge tool requires the reviewed head commit; without printing it
                    // here the agent has no way to supply a truthful expectHeadSha.
                    appendLine("Head SHA: ${details.headSha}")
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

class GitMergePullRequestTool internal constructor(
    /** Test seam: production uses the default and resolves from app settings. */
    private val connectionOverride: (suspend (ToolContext) -> GitConnection)? = null
) : Tool {
    override val name = "GitMergePullRequest"

    override val description = """
        Merge a pull request you have ALREADY reviewed. Mutating and irreversible on the
        remote: the user approves every merge.
        Required: `number`, `expectHead`, `expectBase` and `expectHeadSha` — the head and base
        branches and the head commit SHA exactly as reported by GitPullRequests/GitPullRequest.
        The tool re-reads the pull request immediately before merging and REFUSES when any of
        them no longer matches; the host additionally rejects the merge if the head moves in
        between. A refusal never means "retry with the new values": re-inspect and let the
        user approve the new state.
        Optional: `method` (merge, squash or rebase) and `commitTitle`.
    """.trimIndent()

    override val parametersSchema: JsonElement = jsonSchema {
        string("repository", "owner/repo. Omit to use the repository Studio is pointed at.")
        integer("number", "Pull request number to merge.", required = true)
        string("expectHead", "Head branch exactly as reviewed.", required = true)
        string("expectBase", "Base branch exactly as reviewed.", required = true)
        string("expectHeadSha", "Head commit SHA exactly as reviewed.", required = true)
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
        val connection = ctx.gitConnection(connectionOverride)
        if (!connection.hasToken) return ToolResult.ok(notConnectedMessage(connection))
        connection.failure?.let { return ToolResult.error("GitMergePullRequest: $it") }
        val provider = connection.provider
            ?: return ToolResult.error("GitMergePullRequest: ${connection.providerName} is unavailable.")
        val (owner, repo) = resolveRepo(args, connection)
            ?: return ToolResult.error("GitMergePullRequest: pass `repository` as owner/repo.")
        val number = args.get("number")?.asInt
            ?: return ToolResult.error("GitMergePullRequest: `number` is required.")
        val ref = repoRef(owner, repo)

        // What the user reviewed. All three are mandatory; a merge without them is an
        // unverified merge, which this tool no longer performs.
        val expectHead = argString(args, "expectHead")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.error(
                "GitMergePullRequest: `expectHead` is required — pass the head branch you reviewed."
            )
        val expectBase = argString(args, "expectBase")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.error(
                "GitMergePullRequest: `expectBase` is required — pass the base branch you reviewed."
            )
        val expectHeadSha = argString(args, "expectHeadSha")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.error(
                "GitMergePullRequest: `expectHeadSha` is required — pass the head commit you reviewed."
            )

        val method = argString(args, "method")?.takeIf { it.isNotBlank() } ?: "merge"
        if (method !in setOf("merge", "squash", "rebase")) {
            return ToolResult.error("GitMergePullRequest: `method` must be merge, squash or rebase.")
        }
        val title = argString(args, "commitTitle")?.takeIf { it.isNotBlank() }

        // A single fresh read decides: earlier reads describe a pull request that may since
        // have moved, and `mergeable` is host-computed from that older state.
        val live = when (val r = provider.changeRequest(ref, number)) {
            is GitResult.Success -> r.value
            is GitResult.Failure -> return ToolResult.error("GitMergePullRequest: ${r.message}")
        }
        if (live.mergeable == false) {
            return ToolResult.error(
                "GitMergePullRequest: #$number is not mergeable (conflicts or blocked checks)."
            )
        }

        // Identical rules to the Studio button, so the two paths cannot drift apart.
        val refusal = MergeGuard.check(
            expected = MergeGuard.Expected(
                repository = ref,
                number = number,
                headRef = expectHead,
                baseRef = expectBase,
                headSha = expectHeadSha
            ),
            liveRepository = ref,
            livePull = live.pull,
            liveHeadSha = live.headSha
        )
        if (refusal != null) {
            return ToolResult.error("GitMergePullRequest: ${refusal.reason}")
        }

        // The comparison above is still not atomic. Repeating the reviewed SHA makes the
        // host refuse a merge whose head moved in the window between the read and this
        // call (GitHub `sha`, Gitea `head_commit_id`, both answered with 409).
        val mergeResult = when (
            val r = provider.mergeChangeRequest(ref, number, title, method, expectHeadSha)
        ) {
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
                    "Merged #$number ($method) in $owner/$repo: " +
                        "${live.pull.headRef} (${live.headSha.take(12)}) -> ${live.pull.baseRef}"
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
        val ref = repoRef(owner, repo)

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
        val ref = repoRef(owner, repo)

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
        val ref = repoRef(owner, repo)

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

// ---------------------------------------------------------------- artifacts

class GitArtifactsTool internal constructor(
    /** Test seam: production uses the default and resolves from app settings. */
    private val connectionOverride: (suspend (ToolContext) -> GitConnection)? = null
) : Tool {
    override val name = "GitArtifacts"

    override val description = """
        List the artifacts a workflow run uploaded, or download one into this chat's
        working folder. Read-only with respect to the repository: nothing is pushed.
        Pass `runId` to list. Add `name` to download that artifact — it is written under
        `artifacts/<runId>/` in this chat's folder and the local path is returned. An
        artifact is a zip, so the downloaded file keeps the server's name.
        Large artifacts are capped; an expired artifact is refused rather than fetched.
    """.trimIndent()

    override val parametersSchema: JsonElement = jsonSchema {
        string("repository", "owner/repo. Omit to use the repository Studio is pointed at.")
        integer("runId", "The workflow run id.", required = true)
        string("name", "Download this artifact instead of listing. Must match exactly.")
    }

    // Reading the run and fetching a file the user asked for changes no repository state.
    override fun isReadOnly(): Boolean = true

    override fun activityDescription(args: JsonObject): String? {
        val name = argString(args, "name")
        return if (name != null) "Downloading artifact $name" else "Listing artifacts"
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val connection = ctx.gitConnection(connectionOverride)
        if (!connection.hasToken) return ToolResult.ok(notConnectedMessage(connection))
        connection.failure?.let { return ToolResult.error("GitArtifacts: $it") }
        val provider = connection.provider
            ?: return ToolResult.error("GitArtifacts: ${connection.providerName} is unavailable.")
        val (owner, repo) = resolveRepo(args, connection)
            ?: return ToolResult.error("GitArtifacts: pass `repository` as owner/repo.")
        val runId = args.get("runId")?.asLong
            ?: return ToolResult.error("GitArtifacts: `runId` is required.")
        val ref = repoRef(owner, repo)

        val artifacts = when (val r = provider.runArtifacts(ref, runId)) {
            is GitResult.Success -> r.value
            is GitResult.Failure -> return ToolResult.error("GitArtifacts: ${r.message}")
        }
        if (artifacts.isEmpty()) return ToolResult.ok("Run $runId in $owner/$repo has no artifacts.")

        val wanted = argString(args, "name")?.takeIf { it.isNotBlank() }
        if (wanted == null) {
            return ToolResult.ok(
                buildString {
                    appendLine("Run $runId in $owner/$repo — ${artifacts.size} artifact(s):")
                    artifacts.take(40).forEach { a ->
                        appendLine(
                            "  ${a.name} — ${formatBytes(a.sizeInBytes)}" +
                                (if (a.expired) " (expired)" else "")
                        )
                    }
                    appendLine("Pass `name` to download one.")
                }.trimEnd()
            )
        }

        val artifact = artifacts.firstOrNull { it.name == wanted }
            ?: return ToolResult.error(
                "GitArtifacts: run $runId has no artifact named '$wanted'. " +
                    "Available: " + artifacts.joinToString(", ") { it.name }
            )
        if (artifact.expired) {
            return ToolResult.error("GitArtifacts: '${artifact.name}' has expired on the host.")
        }

        // The destination is a fixed, app-controlled subfolder: the artifact name is used
        // only as a file name inside it, never as a path.
        val safeName = safeArtifactFileName(artifact.name)
        val relativeDir = "artifacts/$runId"
        val relativePath = "$relativeDir/$safeName"
        val resolved = ctx.fileManager.resolveSafe(ctx.sessionId, relativePath)
            ?: return ToolResult.error(
                "GitArtifacts: '$relativePath' is not a path inside this chat's working folder."
            )
        val sessionRoot = ctx.fileManager.getSessionRoot(ctx.sessionId).canonicalFile
        val target = resolved.canonicalFile
        if (!target.path.startsWith(sessionRoot.path + java.io.File.separator)) {
            return ToolResult.error("GitArtifacts: refusing to write outside this chat's folder.")
        }

        val targetFile = java.io.File(target.path)
        targetFile.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                return ToolResult.error("GitArtifacts: could not create '$relativeDir'.")
            }
        }
        if (targetFile.exists() && !targetFile.delete()) {
            // Refusing beats truncating a file the user may be looking at.
            return ToolResult.error(
                "GitArtifacts: '$relativePath' already exists and cannot be replaced."
            )
        }

        when (val r = provider.downloadArtifactTo(artifact, targetFile)) {
            is GitResult.Failure -> {
                runCatching { targetFile.delete() }
                return ToolResult.error("GitArtifacts: download failed — ${r.message}")
            }
            is GitResult.Success -> Unit
        }
        val written = targetFile.length()
        if (written <= 0L) {
            targetFile.delete()
            return ToolResult.error("GitArtifacts: '${artifact.name}' downloaded empty.")
        }

        return ToolResult.ok(
            "Downloaded '${artifact.name}' from run $runId in $owner/$repo " +
                "(${formatBytes(written)} on disk, ${formatBytes(artifact.sizeInBytes)} reported) " +
                "to '$relativePath' in this chat's working folder."
        )
    }
}

/**
 * Turns a host-supplied artifact name into a plain file name.
 *
 * The result is used as one path segment under a fixed `artifacts/<runId>/` directory, and
 * the caller still canonical-checks the result. This is not a substitute for that check but
 * it removes the traversal shapes before they reach a path at all: a name like
 * `../../etc/passwd` becomes `_.._.._etc_passwd`, and any run of dots is collapsed so
 * neither `..` nor `...` survives. Ordinary names (`logs`, `app-debug.apk`) are unchanged.
 */
internal fun safeArtifactFileName(raw: String): String {
    val replaced = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
    // Collapse any run of two or more dots: `..` is the traversal token, longer runs are
    // only ever cosmetic in an artifact name.
    val collapsed = replaced.replace(Regex("\\.{2,}"), "_")
    // A leading dot would make the destination hidden; a leading/trailing underscore is safe.
    val trimmed = collapsed.trimStart('.').take(120)
    return trimmed.ifBlank { "artifact" }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
}

// ---------------------------------------------------------------- workflow wait

class GitWorkflowWaitTool internal constructor(
    /** Test seam: production uses the default and resolves from app settings. */
    private val connectionOverride: (suspend (ToolContext) -> GitConnection)? = null
) : Tool {
    override val name = "GitWorkflowWait"

    override val description = """
        Wait for an ALREADY DISPATCHED workflow run to finish. Read-only: this never
        starts a run — use GitWorkflowDispatch for that, then pass the run id here.
        Polls with backoff until the run reaches a terminal state or `timeoutSeconds`
        elapses, and returns the final status with each job's conclusion. A timeout is
        reported as "still running", never as failure. Artifacts are not downloaded;
        pass the run id to GitArtifacts when you want them.
    """.trimIndent()

    override val parametersSchema: JsonElement = jsonSchema {
        string("repository", "owner/repo. Omit to use the repository Studio is pointed at.")
        integer("runId", "The run to wait for.", required = true)
        integer("timeoutSeconds", "Hard cap on the wait (default 300, max 1800).")
    }

    override fun isReadOnly(): Boolean = true

    override fun activityDescription(args: JsonObject): String? =
        args.get("runId")?.asLong?.let { "Waiting for run $it" }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val connection = ctx.gitConnection(connectionOverride)
        if (!connection.hasToken) return ToolResult.ok(notConnectedMessage(connection))
        connection.failure?.let { return ToolResult.error("GitWorkflowWait: $it") }
        val provider = connection.provider
            ?: return ToolResult.error("GitWorkflowWait: ${connection.providerName} is unavailable.")
        val (owner, repo) = resolveRepo(args, connection)
            ?: return ToolResult.error("GitWorkflowWait: pass `repository` as owner/repo.")
        val runId = args.get("runId")?.asLong
            ?: return ToolResult.error("GitWorkflowWait: `runId` is required.")
        val ref = repoRef(owner, repo)

        val timeoutMs = ((args.get("timeoutSeconds")?.asLong ?: 300L) * 1000L)
            .coerceIn(10_000L, 1_800_000L)
        // Three failed reads are enough to call the host unreachable.
        val maxConsecutiveErrors = 3
        val startedAt = System.currentTimeMillis()
        var deadline = startedAt + timeoutMs
        var interval = 5_000L
        var last: GitPipelineRun? = null
        var lastError: String? = null
        var consecutiveErrors = 0

        while (true) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            when (val r = provider.run(ref, runId)) {
                is GitResult.Success -> {
                    last = r.value
                    consecutiveErrors = 0
                    lastError = null
                    if (r.value.isTerminal) break
                }
                is GitResult.Failure -> {
                    // A transient API error must not abandon a real run, but repeated
                    // failures should stop rather than spin until the deadline.
                    consecutiveErrors++
                    lastError = r.message ?: r.kind.name
                    if (consecutiveErrors >= maxConsecutiveErrors) {
                        return ToolResult.error(
                            "GitWorkflowWait: could not read run $runId after " +
                                "$consecutiveErrors attempts — $lastError"
                        )
                    }
                    // The error budget must be reachable whatever the timeout: a provider
                    // that fails every attempt would otherwise be overtaken by the deadline,
                    // because each retry sleeps. Push the deadline out by the retry wait so
                    // three failures always resolve to an error rather than "still running".
                    deadline = maxOf(deadline, System.currentTimeMillis() + interval + 1_000L)
                }
            }
            if (System.currentTimeMillis() + interval > deadline) {
                val run = last
                return ToolResult.ok(
                    buildString {
                        appendLine("Run $runId is still ${run?.status ?: "unknown"} after " +
                            "${timeoutMs / 1000}s; it did not finish within the wait.")
                        if (run != null) appendLine(formatRunSummary(run))
                        appendLine("Call GitWorkflowWait again with a longer timeout to keep waiting.")
                    }.trimEnd()
                )
            }
            kotlinx.coroutines.delay(interval)
            interval = (interval + 2_000L).coerceAtMost(15_000L)
        }

        val finished = last ?: return ToolResult.error("GitWorkflowWait: run $runId disappeared.")
        val jobs = when (val r = provider.jobs(ref, runId)) {
            is GitResult.Success -> r.value
            is GitResult.Failure -> emptyList()
        }
        return ToolResult.ok(
            buildString {
                appendLine(formatRunSummary(finished))
                appendLine("Result: " + (if (finished.isSuccessful) "SUCCESS" else "NOT SUCCESSFUL"))
                if (jobs.isNotEmpty()) {
                    appendLine("Jobs:")
                    jobs.forEach { job ->
                        appendLine("  ${job.name} — ${job.conclusion ?: job.status}")
                    }
                }
                if (!finished.isSuccessful) {
                    appendLine("Use GitWorkflowLogs with runId $runId to read the failure.")
                }
            }.trimEnd()
        )
    }

    private fun formatRunSummary(run: GitPipelineRun): String =
        "Run #${run.id} ${run.displayTitle ?: run.name} [${run.conclusion ?: run.status}] " +
            "on ${run.branch ?: "-"}" + (run.htmlUrl?.let { " — $it" } ?: "")
}

// ---------------------------------------------------------------- checks

class GitPullRequestChecksTool internal constructor(
    /** Test seam: production uses the default and resolves from app settings. */
    private val connectionOverride: (suspend (ToolContext) -> GitConnection)? = null
) : Tool {
    override val name = "GitPullRequestChecks"

    override val description = """
        Read the CI check summary for a commit or pull request head. Read-only.
        Pass `revision` (a commit sha) or `number` of a pull request whose head should be
        checked. Returns the aggregate state with each check's conclusion, so you can tell
        whether a pull request is ready before proposing a merge.
    """.trimIndent()

    override val parametersSchema: JsonElement = jsonSchema {
        string("repository", "owner/repo. Omit to use the repository Studio is pointed at.")
        string("revision", "Commit sha to check. Omit when passing `number`.")
        integer("number", "Pull request number; its head commit is checked.")
    }

    override fun isReadOnly(): Boolean = true

    override fun activityDescription(args: JsonObject): String? = "Reading CI checks"

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val connection = ctx.gitConnection(connectionOverride)
        if (!connection.hasToken) return ToolResult.ok(notConnectedMessage(connection))
        connection.failure?.let { return ToolResult.error("GitPullRequestChecks: $it") }
        val provider = connection.provider
            ?: return ToolResult.error("GitPullRequestChecks: ${connection.providerName} is unavailable.")
        val (owner, repo) = resolveRepo(args, connection)
            ?: return ToolResult.error("GitPullRequestChecks: pass `repository` as owner/repo.")
        val ref = repoRef(owner, repo)

        val revision = argString(args, "revision")?.takeIf { it.isNotBlank() }
            ?: args.get("number")?.asInt?.let { number ->
                when (val r = provider.changeRequest(ref, number)) {
                    is GitResult.Success -> r.value.headSha
                    is GitResult.Failure -> return ToolResult.error("GitPullRequestChecks: ${r.message}")
                }
            }
            ?: return ToolResult.error(
                "GitPullRequestChecks: pass `revision` (a commit sha) or `number` (a pull request)."
            )

        val summary = when (val r = provider.checks(ref, revision)) {
            is GitResult.Success -> r.value
            is GitResult.Failure -> return ToolResult.error("GitPullRequestChecks: ${r.message}")
        }
        if (summary.checks.isEmpty()) {
            return ToolResult.ok("$owner/$repo has no checks for ${revision.take(8)}.")
        }
        return ToolResult.ok(
            buildString {
                appendLine("Checks for ${revision.take(8)} in $owner/$repo:")
                appendLine(
                    "State: ${summary.state} " +
                        "(${summary.passing} passing, ${summary.failing} failing, " +
                        "${summary.pending} pending of ${summary.total})"
                )
                summary.checks.take(40).forEach { check ->
                    appendLine("  ${check.name} — ${check.conclusion ?: check.status}")
                }
            }.trimEnd()
        )
    }
}
