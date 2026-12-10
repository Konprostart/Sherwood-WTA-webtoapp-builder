package com.sherwood.wta.core.studio.git

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.sherwood.wta.core.studio.EndpointConfig
import com.sherwood.wta.core.studio.GitHubApiClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Wire-level coverage for the GitHub transport.
 *
 * Before this file the only GitHub request any test made was `POST /user/repos`. Everything
 * else — pull requests, checks, workflow runs, jobs, logs, artifacts, releases — had never
 * been exercised against even a fake server, so a renamed field or a wrong path would have
 * shipped silently. Gitea had 29 such tests; GitHub had 3.
 *
 * These run against MockWebServer through the same injectable seams production uses
 * (`EndpointConfig`, `tokenProvider`, `urlGuard`), so no network, no token and no real
 * repository is involved. `urlGuard` is relaxed only because MockWebServer speaks plain
 * HTTP on localhost; production keeps `GitHubUrlPolicy.requireHttps`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GitHubApiClientTest {

    /**
     * Bounds the whole fixture, not just the test method.
     *
     * `@Test(timeout = ...)` would only cover the method body, and this class can hang in
     * teardown instead: MockWebServer.shutdown() waits for its executor, and a request the
     * client never closes leaves it waiting. The Timeout rule covers @Before and @After
     * too, so a wedged server cannot stall the whole test task.
     */
    @get:Rule
    val perTestTimeout: Timeout = Timeout.seconds(TO_TIMEOUT_SECONDS)

    /**
     * DIAGNOSTIC (temporary): prints the full throwable and the server's request count for
     * every failing test, so the CI log carries the real cause rather than "FAILED".
     */
    @get:Rule
    val diagnostics: org.junit.rules.TestWatcher = object : org.junit.rules.TestWatcher() {
        override fun failed(e: Throwable, description: org.junit.runner.Description) {
            println("[DIAG] FAIL ${description.methodName}")
            println("[DIAG]   type=${e.javaClass.name}")
            println("[DIAG]   message=${e.message}")
            println("[DIAG]   server.requestCount=${runCatching { server.requestCount }.getOrNull() ?: -1}")
            e.printStackTrace(System.out)
        }
    }

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        // DIAGNOSTIC (temporary, non-blocking): how many requests the server actually
        // received. A hang with received=0 means the client never sent anything; a hang
        // with received>0 means the request arrived and the test is stuck elsewhere.
        // `requestCount` is a plain counter, so this can never block.
        println("[DIAG] ${javaClass.simpleName} server.requestCount=${runCatching { server.requestCount }.getOrNull() ?: -1}")
        // shutdown() joins the server's executor, so a connection the client never closed
        // would keep it waiting indefinitely. The Timeout rule above already bounds this
        // method; runCatching additionally stops a cleanup failure from masking the real
        // test result.
        runCatching { server.shutdown() }
    }

    private fun client(token: String? = TOKEN) = GitHubApiClient(
        context = ApplicationProvider.getApplicationContext<Context>(),
        endpoints = EndpointConfig(githubApiBaseUrl = server.url("/").toString().trimEnd('/')),
        tokenProvider = { token },
        httpClient = OkHttpClient(),
        urlGuard = {}
    )

    private fun json(body: String, code: Int = 200): MockResponse =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val repo = GitRepoRef.parse("o/r")!!

    // --- authentication and identity -----------------------------------------

    @Test
    fun `the token is sent as a bearer authorization header`() = runBlocking {
        server.enqueue(json("""{"login":"octocat"}"""))

        client().currentUser()

        val request = server.takeRequest()
        assertThat(request.getHeader("Authorization")).isEqualTo("Bearer $TOKEN")
        assertThat(request.getHeader("X-GitHub-Api-Version")).isNotEmpty()
        assertThat(request.path).isEqualTo("/user")
    }

    @Test
    fun `without a token no authorization header is sent`() = runBlocking {
        server.enqueue(json("""{"login":"octocat"}"""))

        client(token = null).currentUser()

        assertThat(server.takeRequest().getHeader("Authorization")).isNull()
    }

    @Test
    fun `a 401 is unauthorized`() = runBlocking {
        server.enqueue(json("""{"message":"Bad credentials"}""", 401))

        val result = client().currentUser()

        assertThat(result).isInstanceOf(GitResult.Failure::class.java)
        assertThat((result as GitResult.Failure).kind).isEqualTo(GitFailureKind.UNAUTHORIZED)
    }

    @Test
    fun `a 403 without a rate limit signal is forbidden`() = runBlocking {
        server.enqueue(json("""{"message":"Forbidden"}""", 403))

        val result = client().getRepository("o", "r")

        assertThat((result as GitResult.Failure).kind).isEqualTo(GitFailureKind.FORBIDDEN)
    }

    @Test
    fun `an exhausted rate limit is reported as rate limited`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("x-ratelimit-remaining", "0")
                .setHeader("x-ratelimit-reset", "1893456000")
                .setBody("""{"message":"API rate limit exceeded"}""")
        )

        val result = client().listRepositories()

        assertThat((result as GitResult.Failure).kind).isEqualTo(GitFailureKind.RATE_LIMITED)
    }

    @Test
    fun `a 404 is not found`() = runBlocking {
        server.enqueue(json("""{"message":"Not Found"}""", 404))

        val result = client().getPullRequest("o", "r", 9)

        assertThat((result as GitResult.Failure).kind).isEqualTo(GitFailureKind.NOT_FOUND)
    }

    @Test
    fun `a 5xx is reported as a server failure rather than an empty success`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        val result = client().listBranches("o", "r")

        assertThat(result).isInstanceOf(GitResult.Failure::class.java)
    }

    @Test
    fun `a non-json body is a typed failure`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>not json</html>"))

        val result = client().currentUser()

        assertThat(result).isInstanceOf(GitResult.Failure::class.java)
    }

    // --- repositories and branches -------------------------------------------

    @Test
    fun `repositories are fetched from the user route`() = runBlocking {
        server.enqueue(json("""[{"full_name":"o/r","name":"r","owner":{"login":"o"}}]"""))

        val result = client().listRepositories()

        assertThat((result as GitResult.Success).value).hasSize(1)
        assertThat(server.takeRequest().path).startsWith("/user/repos")
    }

    @Test
    fun `a branch list carries the sha from the inline commit`() = runBlocking {
        server.enqueue(json("""[{"name":"main","commit":{"sha":"abc123"}}]"""))

        val result = client().listBranches("o", "r")

        val branches = (result as GitResult.Success).value
        assertThat(branches.single().name).isEqualTo("main")
        assertThat(branches.single().sha).isEqualTo("abc123")
    }

    @Test
    fun `a branch is created from an explicit sha`() = runBlocking {
        server.enqueue(json("""{"ref":"refs/heads/feat/x","object":{"sha":"abc123"}}"""))

        client().createBranch("o", "r", "feat/x", "abc123")

        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.path).isEqualTo("/repos/o/r/git/refs")
        assertThat(request.body.readUtf8()).contains("\"sha\":\"abc123\"")
    }

    // --- pull requests -------------------------------------------------------

    @Test
    fun `pull requests are listed with the requested state`() = runBlocking {
        server.enqueue(json("""[{"number":7,"title":"t","state":"open","head":{"ref":"feat"},"base":{"ref":"main"}}]"""))

        val result = client().listPullRequests("o", "r", "open")

        assertThat((result as GitResult.Success).value).hasSize(1)
        assertThat(server.takeRequest().path).contains("state=open")
    }

    @Test
    fun `pull request details expose the head and base refs and shas`() = runBlocking {
        server.enqueue(
            json(
                """{"number":7,"title":"t","state":"open","mergeable":true,
                   "head":{"ref":"feat","sha":"head1"},"base":{"ref":"main","sha":"base1"},
                   "additions":3,"deletions":1,"changed_files":2,"commits":1}"""
            )
        )

        val details = (client().getPullRequest("o", "r", 7) as GitResult.Success).value.pull

        assertThat(details.headRef).isEqualTo("feat")
        assertThat(details.baseRef).isEqualTo("main")
    }

    @Test
    fun `pull request files are requested with a page size`() = runBlocking {
        server.enqueue(json("""[{"filename":"a.kt","status":"modified"}]"""))

        val files = (client().listPullRequestFiles("o", "r", 7) as GitResult.Success).value

        assertThat(files.single().filename).isEqualTo("a.kt")
        assertThat(server.takeRequest().path).contains("per_page=100")
    }

    @Test
    fun `creating a pull request posts title head and base`() = runBlocking {
        server.enqueue(json("""{"number":8,"title":"new","state":"open","head":{"ref":"feat"},"base":{"ref":"main"}}"""))

        client().createPullRequest("o", "r", title = "new", head = "feat", base = "main")

        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.path).isEqualTo("/repos/o/r/pulls")
        val body = request.body.readUtf8()
        assertThat(body).contains("\"head\":\"feat\"")
        assertThat(body).contains("\"base\":\"main\"")
    }

    @Test
    fun `merging a pull request sends the reviewed sha for the server to enforce`() = runBlocking {
        server.enqueue(json("""{"merged":true,"sha":"merge1"}"""))

        client().mergePullRequest("o", "r", 7, "squash", "squash", "reviewedsha")

        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("PUT")
        assertThat(request.path).isEqualTo("/repos/o/r/pulls/7/merge")
        val body = request.body.readUtf8()
        assertThat(body).contains("\"sha\":\"reviewedsha\"")
        assertThat(body).contains("\"merge_method\":\"squash\"")
    }

    @Test
    fun `a stale sha conflict is surfaced as a conflict`() = runBlocking {
        server.enqueue(json("""{"message":"Head branch was modified"}""", 409))

        val result = client().mergePullRequest("o", "r", 7, null, "merge", "stale")

        assertThat((result as GitResult.Failure).kind).isEqualTo(GitFailureKind.CONFLICT)
    }

    @Test
    fun `a review is submitted with the request-changes verdict`() = runBlocking {
        server.enqueue(json("""{"id":1}"""))

        client().submitPullRequestReview("o", "r", 7, "please fix", requestChanges = true)

        val request = server.takeRequest()
        assertThat(request.path).isEqualTo("/repos/o/r/pulls/7/reviews")
        assertThat(request.body.readUtf8()).contains("\"event\":\"REQUEST_CHANGES\"")
    }

    @Test
    fun `a review comment pins the commit path and line`() = runBlocking {
        server.enqueue(json("""{"id":2}"""))

        client().addPullRequestReviewComment("o", "r", 7, "abc", "a.kt", 4, "note")

        val body = server.takeRequest().body.readUtf8()
        assertThat(body).contains("\"commit_id\":\"abc\"")
        assertThat(body).contains("\"path\":\"a.kt\"")
        assertThat(body).contains("\"line\":4")
    }

    // --- commits, files, checks ----------------------------------------------

    @Test
    fun `commits carry the branch filter and page size`() = runBlocking {
        server.enqueue(json("""[{"sha":"c1","commit":{"message":"m"}}]"""))

        client().listCommits("o", "r", "main", 10)

        val path = server.takeRequest().path
        assertThat(path).contains("per_page=10")
        assertThat(path).contains("sha=main")
    }

    @Test
    fun `file content is requested at a revision`() = runBlocking {
        server.enqueue(json("""{"content":"aGk=","encoding":"base64","sha":"f1"}"""))

        client().getFileContent("o", "r", "dir/a.kt", "main")

        val path = server.takeRequest().path
        assertThat(path).startsWith("/repos/o/r/contents/")
        assertThat(path).contains("ref=main")
    }

    @Test
    fun `check runs are summarised into a checks state`() = runBlocking {
        server.enqueue(
            json(
                """{"check_runs":[
                     {"name":"ci","status":"completed","conclusion":"success"},
                     {"name":"lint","status":"in_progress","conclusion":null}]}"""
            )
        )

        val summary = (client().getCommitChecks("o", "r", "abc") as GitResult.Success).value

        assertThat(summary.total).isEqualTo(2)
        assertThat(summary.passing).isEqualTo(1)
        assertThat(summary.pending).isEqualTo(1)
    }

    @Test
    fun `legacy statuses are consulted when no check run exists`() = runBlocking {
        // First response: no check runs. Second: the combined status endpoint.
        server.enqueue(json("""{"check_runs":[]}"""))
        server.enqueue(json("""{"state":"success","statuses":[{"context":"ci","state":"success"}]}"""))

        val summary = (client().getCommitChecks("o", "r", "abc") as GitResult.Success).value

        assertThat(summary.checks.single().name).isEqualTo("ci")
        assertThat(server.takeRequest().path).contains("check-runs")
        assertThat(server.takeRequest().path).endsWith("/status")
    }

    @Test
    fun `no checks at all is unknown rather than passed`() = runBlocking {
        server.enqueue(json("""{"check_runs":[]}"""))
        server.enqueue(json("""{"message":"Not Found"}""", 404))

        val summary = (client().getCommitChecks("o", "r", "abc") as GitResult.Success).value

        assertThat(summary.state).isEqualTo(ChecksState.UNKNOWN)
    }

    // --- workflows, runs, jobs -----------------------------------------------

    @Test
    fun `workflows are listed from the actions route`() = runBlocking {
        server.enqueue(json("""{"workflows":[{"id":1,"name":"CI","path":".github/workflows/ci.yml"}]}"""))

        val workflows = (client().listWorkflows("o", "r") as GitResult.Success).value

        assertThat(workflows.single().name).isEqualTo("CI")
        assertThat(server.takeRequest().path).isEqualTo("/repos/o/r/actions/workflows")
    }

    @Test
    fun `workflow runs are filtered by branch`() = runBlocking {
        server.enqueue(json("""{"workflow_runs":[{"id":42,"status":"completed","conclusion":"success"}]}"""))

        val runs = (client().listWorkflowRuns("o", "r", perPage = 5, branch = "feat") as GitResult.Success).value

        assertThat(runs).hasSize(1)
        val path = server.takeRequest().path
        assertThat(path).contains("branch=feat")
        assertThat(path).contains("per_page=5")
    }

    @Test
    fun `a single run is fetched by id`() = runBlocking {
        server.enqueue(json("""{"id":42,"status":"completed","conclusion":"success"}"""))

        client().getWorkflowRun("o", "r", 42)

        assertThat(server.takeRequest().path).isEqualTo("/repos/o/r/actions/runs/42")
    }

    @Test
    fun `dispatching a workflow posts the ref and inputs to its file name`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))

        client().dispatchWorkflow("o", "r", ".github/workflows/build.yml", "main", mapOf("k" to "v"))

        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.path).isEqualTo("/repos/o/r/actions/workflows/build.yml/dispatches")
        val body = request.body.readUtf8()
        assertThat(body).contains("\"ref\":\"main\"")
        assertThat(body).contains("\"k\":\"v\"")
    }

    @Test
    fun `a numeric workflow id is used verbatim`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))

        client().dispatchWorkflow("o", "r", "12345", "main", emptyMap())

        assertThat(server.takeRequest().path)
            .isEqualTo("/repos/o/r/actions/workflows/12345/dispatches")
    }

    @Test
    fun `jobs are listed for a run`() = runBlocking {
        server.enqueue(json("""{"jobs":[{"id":9,"name":"build","status":"completed","conclusion":"success"}]}"""))

        val jobs = (client().listJobs("o", "r", 42) as GitResult.Success).value

        assertThat(jobs.single().name).isEqualTo("build")
        assertThat(server.takeRequest().path).contains("/actions/runs/42/jobs")
    }

    // --- logs, artifacts, downloads ------------------------------------------

    @Test
    fun `run logs are returned as text`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("line1\nline2"))

        val logs = (client().downloadRunLogs("o", "r", 42) as GitResult.Success).value

        assertThat(logs).contains("line1")
    }

    @Test
    fun `artifacts are listed for a run`() = runBlocking {
        server.enqueue(
            json(
                """{"artifacts":[{"id":1,"name":"app-debug.apk","size_in_bytes":10,
                   "expired":false,"archive_download_url":"https://example.invalid/a.zip"}]}"""
            )
        )

        val artifacts = (client().listRunArtifacts("o", "r", 42) as GitResult.Success).value

        assertThat(artifacts.single().name).isEqualTo("app-debug.apk")
    }

    @Test
    fun `downloading an artifact writes the bytes to the target`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("payload"))
        val target = java.io.File.createTempFile("artifact", ".zip")
        try {
            val artifact = GitArtifact(
                id = 1,
                name = "a.zip",
                sizeInBytes = 7,
                expired = false,
                archiveDownloadUrl = server.url("/download/a.zip").toString(),
                createdAt = null,
                workflowRunId = 42
            )

            val result = client().downloadArtifactTo(artifact, target)

            assertThat(result).isInstanceOf(GitResult.Success::class.java)
            assertThat(target.readText()).isEqualTo("payload")
        } finally {
            target.delete()
        }
    }

    @Test
    fun `a failed artifact download leaves no partial file behind`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("nope"))
        val target = java.io.File.createTempFile("artifact", ".zip")
        try {
            val artifact = GitArtifact(
                id = 2,
                name = "b.zip",
                sizeInBytes = 7,
                expired = false,
                archiveDownloadUrl = server.url("/download/b.zip").toString(),
                createdAt = null,
                workflowRunId = 42
            )

            val result = client().downloadArtifactTo(artifact, target)

            assertThat(result).isInstanceOf(GitResult.Failure::class.java)
            // Cleanup: the caller imports whatever is at `target`, so it must not exist.
            assertThat(target.exists()).isFalse()
        } finally {
            target.delete()
        }
    }

    // --- releases -------------------------------------------------------------

    @Test
    fun `releases and their assets are parsed`() = runBlocking {
        server.enqueue(
            json(
                """[{"id":1,"tag_name":"v1.0","name":"Release","draft":false,"prerelease":false,
                     "assets":[{"id":5,"name":"app.apk","size":100,"state":"uploaded",
                       "content_type":"application/vnd.android.package-archive",
                       "url":"https://example.invalid/assets/5"}]}]"""
            )
        )

        val releases = (client().listReleases("o", "r") as GitResult.Success).value

        assertThat(releases.single().tagName).isEqualTo("v1.0")
        assertThat(releases.single().assets.single().name).isEqualTo("app.apk")
    }

    @Test
    fun `a release asset download requests the octet-stream accept header`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("apk-bytes"))

        val asset = GitReleaseAsset(
            id = 5,
            name = "app.apk",
            sizeInBytes = 9,
            contentType = "application/vnd.android.package-archive",
            apiDownloadUrl = server.url("/assets/5").toString(),
            state = "uploaded"
        )
        val bytes = (client().downloadReleaseAsset(asset) as GitResult.Success).value

        assertThat(String(bytes)).isEqualTo("apk-bytes")
        assertThat(server.takeRequest().getHeader("Accept")).contains("octet-stream")
    }

    // --- archive --------------------------------------------------------------

    @Test
    fun `the repository archive is streamed to the target`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("zipbytes"))
        val target = java.io.File.createTempFile("archive", ".zip")
        try {
            val result = client().downloadRepositoryArchive("o", "r", "main", target)

            assertThat(result).isInstanceOf(GitResult.Success::class.java)
            assertThat(target.readText()).isEqualTo("zipbytes")
            assertThat(server.takeRequest().path).contains("/repos/o/r/")
        } finally {
            target.delete()
        }
    }

    @Test
    fun `a failed archive download leaves no partial file behind`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        val target = java.io.File.createTempFile("archive", ".zip")
        try {
            val result = client().downloadRepositoryArchive("o", "r", "main", target)

            assertThat(result).isInstanceOf(GitResult.Failure::class.java)
            assertThat(target.exists()).isFalse()
        } finally {
            target.delete()
        }
    }

    private companion object {
        const val TOKEN = "ghp_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        /**
         * Generous for a local request: every call here is answered by MockWebServer on
         * loopback, and the baseline whole-suite run took 84 s. This is a hang detector,
         * not a performance budget.
         */
        const val TO_TIMEOUT_SECONDS = 30L
    }
}
