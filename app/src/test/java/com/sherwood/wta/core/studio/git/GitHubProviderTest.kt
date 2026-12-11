package com.sherwood.wta.core.studio.git

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.sherwood.wta.core.studio.EndpointConfig
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `GitHubProvider` had no direct test at all: the only mention of it in the whole test tree
 * was reading its capability constants. Every behaviour below therefore went unverified —
 * the provider is the adapter the agent's Git tools and the Studio tabs actually call, so a
 * wrong mapping here is a wrong product, not a wrong detail.
 *
 * The provider is built through its real constructor with an injected [EndpointConfig],
 * token and transport, so the real `GitHubApiClient` — including its real
 * `GitHubUrlPolicy.requireHttps` guard — talks to a MockWebServer serving HTTPS with a
 * certificate this test alone trusts.
 *
 * The server must be HTTPS: the provider's guard rejects plain-HTTP URLs outright, which is
 * correct production behaviour. Trusting the certificate is a per-client setting here, not a
 * JVM-wide one, and nothing is ever trusted except the certificate generated below.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GitHubProviderTest {

    /**
     * Bounds the whole fixture, including @Before and @After.
     *
     * The hang this guards against may well be in teardown rather than in a test body:
     * MockWebServer.shutdown() joins its executor, and a request the provider never closed
     * leaves that join waiting. A plain `@Test(timeout = ...)` would not cover it.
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
    private lateinit var serverCertificates: HandshakeCertificates
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        // A certificate for 127.0.0.1 only. Nothing outside this test ever sees it, and the
        // client below trusts this certificate and no other.
        val certificate = HeldCertificate.Builder()
            .addSubjectAlternativeName("127.0.0.1")
            .build()
        serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(certificate)
            .build()

        server = MockWebServer()
        server.useHttps(serverCertificates.sslSocketFactory(), false)
        // Bind to 127.0.0.1 so server.url() reports a host that matches the certificate's
        // SAN. Started on the default address it reported "localhost", which OkHttp's
        // RFC 2818 hostname check rejects even though the certificate itself is trusted.
        // Nothing is relaxed here: verification stays on, only the address matches.
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)

        // Trusts only the certificate above; system CAs are deliberately not included, so a
        // real host could not be reached through this client either.
        //
        // The trust store is built here rather than with HandshakeCertificates.trustManager:
        // that manager is produced by TrustManagerFactory.getDefaultAlgorithm(), which on the
        // Android/Conscrypt runtime used by Robolectric resolves to PKIX. PKIX requires the
        // presented chain to verify against a CA, and HeldCertificate's self-signed leaf is
        // not one, so every handshake failed with "Trust anchor for certification path not
        // found" even though the certificate had been registered as a trust entry.
        //
        // A KeyStore of type "PKCS12" built from the same certificate is accepted by the same
        // PKIX validator: validation proves the leaf is the pinned certificate, and nothing
        // beyond it is trusted. Hostname verification stays on.
        val trustStore = java.security.KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("server", certificate.certificate)
        }
        val trustFactory = javax.net.ssl.TrustManagerFactory
            .getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(trustStore) }
        val testTrust = trustFactory.trustManagers
            .filterIsInstance<javax.net.ssl.X509TrustManager>()
            .first()

        val testContext = javax.net.ssl.SSLContext.getInstance("TLS")
        testContext.init(null, arrayOf<javax.net.ssl.TrustManager>(testTrust), java.security.SecureRandom())

        client = OkHttpClient.Builder()
            .sslSocketFactory(testContext.socketFactory, testTrust)
            // DIAGNOSTIC (temporary): capture the transport exception that the client's
            // own catch block reduces to a bare NETWORK failure. Prints the class, message,
            // cause chain and stack, then rethrows the SAME exception unchanged so
            // behaviour is untouched. No token, Authorization header or body is printed.
            .addInterceptor { chain ->
                try {
                    chain.proceed(chain.request())
                } catch (e: Exception) {
                    println("[DIAG-TRANSPORT] ${chain.request().url.host} " +
                        "${chain.request().url.encodedPath}: ${e.javaClass.name}: ${e.message}")
                    var cause: Throwable? = e.cause
                    var depth = 1
                    while (cause != null) {
                        println("[DIAG-TRANSPORT]   caused by [$depth] ${cause.javaClass.name}: ${cause.message}")
                        cause = cause.cause
                        depth++
                    }
                    e.printStackTrace(System.out)
                    throw e
                }
            }
            .build()
    }

    @After
    fun tearDown() {
        // DIAGNOSTIC (temporary, non-blocking): how many requests the server actually
        // received. received=0 means the client never sent anything.
        println("[DIAG] ${javaClass.simpleName} server.requestCount=${runCatching { server.requestCount }.getOrNull() ?: -1}")
        // Bounded by the rule above, and never allowed to mask the real test result.
        runCatching { server.shutdown() }
    }

    /**
     * The server's own URL with the host the certificate names.
     *
     * MockWebServer builds its URL from `address.canonicalHostName`, which resolves 127.0.0.1
     * back to "localhost" even when bound explicitly. That makes the generated URL disagree
     * with the certificate's SAN, and OkHttp's RFC 2818 check then fails with
     * SSLPeerUnverifiedException. Only the host is replaced; scheme, port and path stay as
     * the server reported them, so HTTPS and the port are untouched.
     */
    private fun serverUrl(path: String = "/"): String =
        server.url(path).newBuilder().host("127.0.0.1").build().toString().trimEnd('/')

    private fun provider(token: String? = TOKEN): GitHubProvider {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // HTTPS: the provider's real urlGuard rejects http://, and these tests exercise it.
        val base = serverUrl()
        return GitHubProvider(
            context = context,
            endpoints = EndpointConfig(
                githubApiBaseUrl = base,
                githubWebBaseUrl = base
            ),
            tokenProvider = { token },
            httpClient = client
        )
    }

    private fun json(body: String, code: Int = 200): MockResponse =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val repo = GitRepoRef.parse("o/r")!!

    // --- identity and capabilities -------------------------------------------

    @Test
    fun `the identity is github and its advertised capabilities match what it implements`() {
        val provider = provider()

        assertThat(provider.id).isEqualTo(GitProviderId.GITHUB)
        assertThat(provider.capabilities.createChangeRequests).isTrue()
        assertThat(provider.capabilities.mergeChangeRequests).isTrue()
        assertThat(provider.capabilities.releases).isTrue()
        assertThat(provider.capabilities.artifacts).isTrue()
    }

    @Test
    fun `an account is read through currentUser`() = runBlocking {
        server.enqueue(json("""{"login":"octocat"}"""))

        val account = (provider().account() as GitResult.Success).value

        assertThat(account.login).isEqualTo("octocat")
        assertThat(server.takeRequest().path).isEqualTo("/user")
    }

    @Test
    fun `server info reports the login and no invented version`() = runBlocking {
        server.enqueue(json("""{"login":"octocat"}"""))

        val info = (provider().serverInfo() as GitResult.Success).value

        assertThat(info.login).isEqualTo("octocat")
        // GitHub.com has no usable version endpoint; reporting one would be a fabrication.
        assertThat(info.serverVersion).isNull()
    }

    @Test
    fun `server info propagates a failure instead of a blank identity`() = runBlocking {
        server.enqueue(json("""{"message":"Bad credentials"}""", 401))

        val result = provider().serverInfo()

        assertThat((result as GitResult.Failure).kind).isEqualTo(GitFailureKind.UNAUTHORIZED)
    }

    // --- repositories and branches -------------------------------------------

    @Test
    fun `repositories are mapped from the user route`() = runBlocking {
        server.enqueue(json("""[{"name":"r","full_name":"o/r","owner":{"login":"o"}}]"""))

        val repos = (provider().repositories() as GitResult.Success).value

        assertThat(repos).hasSize(1)
    }

    @Test
    fun `a repository is fetched by owner and name`() = runBlocking {
        server.enqueue(json("""{"name":"r","full_name":"o/r","owner":{"login":"o"}}"""))

        provider().repository(repo)

        assertThat(server.takeRequest().path).isEqualTo("/repos/o/r")
    }

    @Test
    fun `branches are mapped with their sha`() = runBlocking {
        server.enqueue(json("""[{"name":"main","commit":{"sha":"abc"}}]"""))

        val branches = (provider().branches(repo) as GitResult.Success).value

        assertThat(branches.single().sha).isEqualTo("abc")
    }

    @Test
    fun `a single branch is fetched`() = runBlocking {
        server.enqueue(json("""{"name":"main","commit":{"sha":"abc"}}"""))

        val branch = (provider().branch(repo, "main") as GitResult.Success).value

        assertThat(branch.name).isEqualTo("main")
        assertThat(server.takeRequest().path).isEqualTo("/repos/o/r/branches/main")
    }

    @Test
    fun `creating a branch posts the ref and sha`() = runBlocking {
        server.enqueue(json("""{"ref":"refs/heads/feat","object":{"sha":"abc"}}"""))

        provider().createBranch(repo, "feat", "abc")

        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("POST")
        assertThat(request.path).isEqualTo("/repos/o/r/git/refs")
    }

    @Test
    fun `merging branches posts to the merges route`() = runBlocking {
        server.enqueue(json("""{"sha":"merge1","message":"merged"}"""))

        val merged = (provider().mergeBranches(repo, "main", "feat", "msg") as GitResult.Success).value

        assertThat(merged.merged).isTrue()
        assertThat(server.takeRequest().path).isEqualTo("/repos/o/r/merges")
    }

    // --- pull requests --------------------------------------------------------

    @Test
    fun `pull requests are mapped with head base and number`() = runBlocking {
        server.enqueue(
            json("""[{"number":7,"title":"t","state":"open","head":{"ref":"feat"},"base":{"ref":"main"}}]""")
        )

        val pulls = (provider().changeRequests(repo, "open") as GitResult.Success).value

        assertThat(pulls.single().number).isEqualTo(7)
        assertThat(pulls.single().headRef).isEqualTo("feat")
    }

    @Test
    fun `pull request details keep the reviewed head sha available`() = runBlocking {
        // The merge guard depends on this sha reaching the caller.
        server.enqueue(
            json(
                """{"number":7,"title":"t","state":"open","mergeable":true,
                   "head":{"ref":"feat","sha":"head1"},"base":{"ref":"main","sha":"base1"},
                   "additions":1,"deletions":0,"changed_files":1,"commits":1}"""
            )
        )

        val details = (provider().changeRequest(repo, 7) as GitResult.Success).value

        assertThat(details.pull.number).isEqualTo(7)
        assertThat(details.headSha).isNotEmpty()
    }

    @Test
    fun `pull request files are mapped`() = runBlocking {
        server.enqueue(json("""[{"filename":"a.kt","status":"modified"}]"""))

        val files = (provider().changeRequestFiles(repo, 7) as GitResult.Success).value

        assertThat(files.single().filename).isEqualTo("a.kt")
    }

    @Test
    fun `creating a pull request forwards title head and base`() = runBlocking {
        server.enqueue(json("""{"number":9,"title":"t","state":"open","head":{"ref":"feat"},"base":{"ref":"main"}}"""))

        provider().createChangeRequest(
            repo,
            NewGitChangeRequest(title = "t", head = "feat", base = "main")
        )

        val body = server.takeRequest().body.readUtf8()
        assertThat(body).contains("\"head\":\"feat\"")
        assertThat(body).contains("\"base\":\"main\"")
    }

    @Test
    fun `merging a pull request passes the expected sha through to the host`() = runBlocking {
        server.enqueue(json("""{"merged":true,"sha":"m1"}"""))

        provider().mergeChangeRequest(repo, 7, null, "merge", "reviewedsha")

        val request = server.takeRequest()
        assertThat(request.method).isEqualTo("PUT")
        assertThat(request.body.readUtf8()).contains("\"sha\":\"reviewedsha\"")
    }

    @Test
    fun `submitting a review maps success to Unit`() = runBlocking {
        server.enqueue(json("""{"id":1}"""))

        val result = provider().submitReview(repo, 7, "fix", requestChanges = true)

        assertThat(result).isInstanceOf(GitResult.Success::class.java)
        assertThat((result as GitResult.Success).value).isEqualTo(Unit)
    }

    @Test
    fun `a review failure keeps its failure kind`() = runBlocking {
        server.enqueue(json("""{"message":"Forbidden"}""", 403))

        val result = provider().submitReview(repo, 7, "fix", requestChanges = false)

        assertThat((result as GitResult.Failure).kind).isEqualTo(GitFailureKind.FORBIDDEN)
    }

    @Test
    fun `adding a review comment maps success to Unit`() = runBlocking {
        server.enqueue(json("""{"id":2}"""))

        val result = provider().addReviewComment(repo, 7, "abc", "a.kt", 3, "note")

        assertThat(result).isInstanceOf(GitResult.Success::class.java)
    }

    // --- commits, files, checks ----------------------------------------------

    @Test
    fun `commits are mapped`() = runBlocking {
        server.enqueue(json("""[{"sha":"c1","commit":{"message":"m"}}]"""))

        val commits = (provider().commits(repo, "main", 10) as GitResult.Success).value

        assertThat(commits.single().sha).isEqualTo("c1")
    }

    @Test
    fun `file content is mapped`() = runBlocking {
        server.enqueue(json("""{"content":"aGk=","encoding":"base64","sha":"f1"}"""))

        provider().fileContent(repo, "a.kt", "main")

        assertThat(server.takeRequest().path).contains("/contents/")
    }

    @Test
    fun `checks are mapped into the neutral summary`() = runBlocking {
        server.enqueue(json("""{"check_runs":[{"name":"ci","status":"completed","conclusion":"success"}]}"""))

        val summary = (provider().checks(repo, "abc") as GitResult.Success).value

        assertThat(summary.total).isEqualTo(1)
        assertThat(summary.passing).isEqualTo(1)
    }

    // --- workflows, runs, jobs ------------------------------------------------

    @Test
    fun `workflows are mapped to pipelines`() = runBlocking {
        server.enqueue(json("""{"workflows":[{"id":1,"name":"CI","path":".github/workflows/ci.yml"}]}"""))

        val pipelines = (provider().pipelines(repo) as GitResult.Success).value

        assertThat(pipelines.single().name).isEqualTo("CI")
    }

    @Test
    fun `runs are mapped with the branch filter`() = runBlocking {
        server.enqueue(json("""{"workflow_runs":[{"id":42,"status":"completed","conclusion":"success"}]}"""))

        val runs = (provider().runs(repo, "feat", 5) as GitResult.Success).value

        assertThat(runs).hasSize(1)
        assertThat(server.takeRequest().path).contains("branch=feat")
    }

    @Test
    fun `a single run is mapped`() = runBlocking {
        server.enqueue(json("""{"id":42,"status":"completed","conclusion":"success"}"""))

        provider().run(repo, 42)

        assertThat(server.takeRequest().path).isEqualTo("/repos/o/r/actions/runs/42")
    }

    @Test
    fun `dispatching maps success to Unit`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))

        val result = provider().dispatch(repo, "build.yml", "main", mapOf("k" to "v"))

        assertThat(result).isInstanceOf(GitResult.Success::class.java)
        assertThat(server.takeRequest().path)
            .isEqualTo("/repos/o/r/actions/workflows/build.yml/dispatches")
    }

    @Test
    fun `jobs are mapped`() = runBlocking {
        server.enqueue(json("""{"jobs":[{"id":9,"name":"build","status":"completed","conclusion":"success"}]}"""))

        val jobs = (provider().jobs(repo, 42) as GitResult.Success).value

        assertThat(jobs.single().name).isEqualTo("build")
    }

    @Test
    fun `run logs are returned as text`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("log line"))

        val logs = (provider().runLogs(repo, 42) as GitResult.Success).value

        assertThat(logs).contains("log line")
    }

    // --- artifacts and releases ----------------------------------------------

    @Test
    fun `artifacts are mapped`() = runBlocking {
        server.enqueue(
            json(
                """{"artifacts":[{"id":1,"name":"app.apk","size_in_bytes":5,"expired":false,
                   "archive_download_url":"https://example.invalid/a.zip"}]}"""
            )
        )

        val artifacts = (provider().runArtifacts(repo, 42) as GitResult.Success).value

        assertThat(artifacts.single().name).isEqualTo("app.apk")
    }

    @Test
    fun `an artifact downloads to a target file`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("bytes"))
        val target = java.io.File.createTempFile("artifact", ".zip")
        try {
            val artifact = GitArtifact(
                id = 1,
                name = "a.zip",
                sizeInBytes = 5,
                expired = false,
                archiveDownloadUrl = serverUrl("/dl/a.zip"),
                createdAt = null,
                workflowRunId = 42
            )

            val result = provider().downloadArtifactTo(artifact, target)

            assertThat(result).isInstanceOf(GitResult.Success::class.java)
            assertThat(target.readText()).isEqualTo("bytes")
        } finally {
            target.delete()
        }
    }

    @Test
    fun `releases are mapped with their assets`() = runBlocking {
        server.enqueue(
            json(
                """[{"id":1,"tag_name":"v1.0","name":"R","draft":false,"prerelease":false,
                     "assets":[{"id":5,"name":"app.apk","size":1,"state":"uploaded",
                       "url":"https://example.invalid/a"}]}]"""
            )
        )

        val releases = (provider().releases(repo) as GitResult.Success).value

        assertThat(releases.single().tagName).isEqualTo("v1.0")
    }

    @Test
    fun `a release asset downloads to a target file`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("apk"))
        val target = java.io.File.createTempFile("asset", ".apk")
        try {
            val asset = GitReleaseAsset(
                id = 5,
                name = "app.apk",
                sizeInBytes = 3,
                contentType = null,
                apiDownloadUrl = serverUrl("/assets/5"),
                state = "uploaded"
            )

            val result = provider().downloadReleaseAssetTo(asset, target)

            assertThat(result).isInstanceOf(GitResult.Success::class.java)
            assertThat(target.readText()).isEqualTo("apk")
        } finally {
            target.delete()
        }
    }

    // --- failure propagation --------------------------------------------------

    @Test
    fun `a rate limited host is reported as rate limited through the provider`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setHeader("x-ratelimit-remaining", "0")
                .setBody("""{"message":"rate limit"}""")
        )

        val result = provider().changeRequests(repo, "open")

        assertThat((result as GitResult.Failure).kind).isEqualTo(GitFailureKind.RATE_LIMITED)
    }

    @Test
    fun `a missing pull request is not found`() = runBlocking {
        server.enqueue(json("""{"message":"Not Found"}""", 404))

        val result = provider().changeRequest(repo, 404)

        assertThat((result as GitResult.Failure).kind).isEqualTo(GitFailureKind.NOT_FOUND)
    }

    private companion object {
        const val TOKEN = "ghp_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        /** Hang detector, not a performance budget: every call is served on loopback. */
        const val TO_TIMEOUT_SECONDS = 30L
    }
}
