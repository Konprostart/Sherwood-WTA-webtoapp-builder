package com.sherwood.wta.core.agent.tool.builtin

import com.sherwood.wta.core.studio.git.GitBranch
import com.sherwood.wta.core.studio.git.GitCapabilities
import com.sherwood.wta.core.studio.git.GitChangeRequest
import com.sherwood.wta.core.studio.git.GitChangeRequestDetails
import com.sherwood.wta.core.studio.git.GitChangeRequestFile
import com.sherwood.wta.core.studio.git.GitChangeRequestTerm
import com.sherwood.wta.core.studio.git.GitCheck
import com.sherwood.wta.core.studio.git.GitCheckSummary
import com.sherwood.wta.core.studio.git.GitCommitSummary
import com.sherwood.wta.core.studio.git.GitCommitWriter
import com.sherwood.wta.core.studio.git.GitFileContent
import com.sherwood.wta.core.studio.git.GitMergeResult
import com.sherwood.wta.core.studio.git.GitPipeline
import com.sherwood.wta.core.studio.git.GitPipelineRun
import com.sherwood.wta.core.studio.git.GitProvider
import com.sherwood.wta.core.studio.git.GitProviderId
import com.sherwood.wta.core.studio.git.GitRelease
import com.sherwood.wta.core.studio.git.GitReleaseAsset
import com.sherwood.wta.core.studio.git.GitRepoRef
import com.sherwood.wta.core.studio.git.GitRepository
import com.sherwood.wta.core.studio.git.GitResult
import com.sherwood.wta.core.studio.git.GitFailureKind
import com.sherwood.wta.core.studio.git.GitRunJob
import com.sherwood.wta.core.studio.git.GitServerInfo
import com.sherwood.wta.core.studio.git.GitArtifact
import com.sherwood.wta.core.studio.git.GitAccount
import com.sherwood.wta.core.studio.git.NewGitChangeRequest
import com.sherwood.wta.core.studio.git.NewGitRepository
import java.io.File

/**
 * A [GitProvider] whose only real behaviour is the few calls the Phase A2 tools make.
 *
 * Every other method returns [GitFailureKind.UNSUPPORTED] rather than failing the test: a
 * tool reaching an unexpected method shows up as a provider error in the result, which is
 * exactly the behaviour under test. Nothing here performs I/O or touches the network.
 */
internal class FakeGitProvider(
    private val artifacts: List<GitArtifact> = emptyList(),
    private val runs: List<GitPipelineRun> = emptyList(),
    private val jobsByRun: Map<Long, List<GitRunJob>> = emptyMap(),
    private val checksByRevision: Map<String, GitCheckSummary> = emptyMap(),
    private val pullByNumber: Map<Int, GitChangeRequestDetails> = emptyMap(),
    private val artifactBytes: ByteArray = byteArrayOf(1, 2, 3, 4),
    private val runFailures: Int = 0,
    private val failEverything: Boolean = false,
    /** Answer each provider.run() call from this queue; the last entry repeats. */
    private val runSequence: List<GitPipelineRun> = emptyList(),
    /**
     * Answers for successive changeRequest() reads, so a test can hand the tool a stale
     * first read and a different second one — the "PR changed between inspection and
     * merge" race the merge tool now refuses. The last entry repeats.
     */
    private val changeRequestSequence: List<GitResult<GitChangeRequestDetails>> = emptyList(),
    /** Number of mergeChangeRequest() calls; proves a rejected merge never reached the host. */
    private val mergeOutcome: GitResult<GitMergeResult> =
        GitResult.Success(GitMergeResult(merged = true, sha = "mergesha1", message = null))
) : GitProvider {

    var runCallCount = 0
        private set

    /** How many times the merge endpoint was actually called. */
    var mergeCallCount = 0
        private set

    /** The reviewed SHA the host was asked to enforce, so tests can assert it was sent. */
    var lastExpectedHeadSha: String? = null
        private set

    private var changeRequestReads = 0

    override val id: GitProviderId = GitProviderId.GITHUB
    override val baseUrl: String = "https://github.com"
    override val capabilities: GitCapabilities = GitCapabilities(
        changeRequestTerm = GitChangeRequestTerm.PULL_REQUEST,
        reviews = true,
        inlineComments = true,
        checks = true,
        pipelines = true,
        pipelineDispatch = true,
        runLogs = true,
        artifacts = true,
        releases = true,
        binaryReleaseAssets = true,
        createRepository = true,
        oauthDeviceFlow = false,
        createBranches = true,
        mergeBranches = true,
        createChangeRequests = true,
        mergeChangeRequests = true,
        draftChangeRequests = true
    )

    private fun unsupported(): GitResult.Failure =
        GitResult.Failure(GitFailureKind.UNSUPPORTED, message = "not used by this fake")

    override suspend fun account(): GitResult<GitAccount> =
        GitResult.Success(GitAccount(login = "tester", name = null, avatarUrl = null))

    override suspend fun serverInfo(): GitResult<GitServerInfo> = unsupported()
    override suspend fun repositories(page: Int): GitResult<List<GitRepository>> = unsupported()
    override suspend fun repository(ref: GitRepoRef): GitResult<GitRepository> = unsupported()
    override suspend fun createRepository(request: NewGitRepository): GitResult<GitRepository> = unsupported()

    override suspend fun branches(ref: GitRepoRef): GitResult<List<GitBranch>> = unsupported()
    override suspend fun branch(ref: GitRepoRef, name: String): GitResult<GitBranch> = unsupported()
    override suspend fun createBranch(ref: GitRepoRef, name: String, fromSha: String): GitResult<GitBranch> = unsupported()

    override suspend fun mergeBranches(
        ref: GitRepoRef,
        base: String,
        head: String,
        commitTitle: String?
    ): GitResult<GitMergeResult> = unsupported()

    override suspend fun changeRequests(ref: GitRepoRef, state: String): GitResult<List<GitChangeRequest>> = unsupported()

    override suspend fun changeRequest(ref: GitRepoRef, number: Int): GitResult<GitChangeRequestDetails> {
        if (failEverything) return GitResult.Failure(GitFailureKind.NETWORK, message = "boom")
        if (changeRequestSequence.isNotEmpty()) {
            val index = changeRequestReads.coerceAtMost(changeRequestSequence.lastIndex)
            changeRequestReads++
            return changeRequestSequence[index]
        }
        val found = pullByNumber[number]
        return if (found != null) GitResult.Success(found)
        else GitResult.Failure(GitFailureKind.NOT_FOUND, message = "no pull request $number")
    }

    override suspend fun changeRequestFiles(ref: GitRepoRef, number: Int): GitResult<List<GitChangeRequestFile>> = unsupported()
    override suspend fun createChangeRequest(ref: GitRepoRef, request: NewGitChangeRequest): GitResult<GitChangeRequest> = unsupported()
    override suspend fun mergeChangeRequest(
        ref: GitRepoRef,
        number: Int,
        commitTitle: String?,
        method: String,
        expectedHeadSha: String?
    ): GitResult<GitMergeResult> {
        mergeCallCount++
        lastExpectedHeadSha = expectedHeadSha
        return mergeOutcome
    }

    override suspend fun checks(ref: GitRepoRef, revision: String): GitResult<GitCheckSummary> {
        if (failEverything) return GitResult.Failure(GitFailureKind.UNAUTHORIZED, message = "bad token")
        val found = checksByRevision[revision]
        return if (found != null) GitResult.Success(found)
        else GitResult.Failure(GitFailureKind.NOT_FOUND, message = "no checks for $revision")
    }

    override suspend fun submitReview(ref: GitRepoRef, number: Int, body: String, requestChanges: Boolean): GitResult<Unit> = unsupported()
    override suspend fun addReviewComment(
        ref: GitRepoRef,
        number: Int,
        commitId: String,
        path: String,
        line: Int,
        body: String
    ): GitResult<Unit> = unsupported()

    override suspend fun commits(ref: GitRepoRef, branch: String?, perPage: Int): GitResult<List<GitCommitSummary>> = unsupported()
    override suspend fun fileContent(ref: GitRepoRef, path: String, at: String): GitResult<GitFileContent> = unsupported()
    override suspend fun pipelines(ref: GitRepoRef): GitResult<List<GitPipeline>> = unsupported()
    override suspend fun runs(ref: GitRepoRef, branch: String?, perPage: Int): GitResult<List<GitPipelineRun>> = unsupported()

    override suspend fun run(ref: GitRepoRef, runId: Long): GitResult<GitPipelineRun> {
        runCallCount++
        if (failEverything) return GitResult.Failure(GitFailureKind.NETWORK, message = "network down")
        if (runCallCount <= runFailures) {
            return GitResult.Failure(GitFailureKind.NETWORK, message = "transient $runCallCount")
        }
        if (runSequence.isEmpty()) return GitResult.Failure(GitFailureKind.NOT_FOUND, message = "no run")
        val index = (runCallCount - runFailures - 1).coerceIn(0, runSequence.size - 1)
        return GitResult.Success(runSequence[index])
    }

    override suspend fun dispatch(
        ref: GitRepoRef,
        pipelineId: String,
        branch: String,
        inputs: Map<String, String>
    ): GitResult<Unit> = unsupported()

    override suspend fun jobs(ref: GitRepoRef, runId: Long): GitResult<List<GitRunJob>> =
        GitResult.Success(jobsByRun[runId].orEmpty())

    override suspend fun runLogs(ref: GitRepoRef, runId: Long): GitResult<String> = unsupported()
    override suspend fun runArtifacts(ref: GitRepoRef, runId: Long): GitResult<List<GitArtifact>> {
        if (failEverything) return GitResult.Failure(GitFailureKind.FORBIDDEN, message = "no access")
        return GitResult.Success(artifacts)
    }

    override suspend fun downloadArtifact(artifact: GitArtifact): GitResult<ByteArray> =
        GitResult.Success(artifactBytes)

    override suspend fun downloadArtifactTo(artifact: GitArtifact, target: File): GitResult<Unit> {
        if (failEverything) return GitResult.Failure(GitFailureKind.NETWORK, message = "download failed")
        return runCatching {
            target.writeBytes(artifactBytes)
            GitResult.Success(Unit) as GitResult<Unit>
        }.getOrElse { GitResult.Failure(GitFailureKind.NETWORK, message = it.message) }
    }

    override suspend fun releases(ref: GitRepoRef, perPage: Int): GitResult<List<GitRelease>> = unsupported()
    override suspend fun downloadReleaseAsset(asset: GitReleaseAsset): GitResult<ByteArray> = unsupported()
    override suspend fun downloadArchive(
        ref: GitRepoRef,
        branch: String,
        target: File,
        onProgress: (Float) -> Unit
    ): GitResult<Unit> = unsupported()

    override fun commitWriter(): GitCommitWriter? = null
}
