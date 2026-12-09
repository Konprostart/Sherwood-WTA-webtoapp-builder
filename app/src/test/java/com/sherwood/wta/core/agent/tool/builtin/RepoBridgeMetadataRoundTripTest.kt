package com.sherwood.wta.core.agent.tool.builtin

import com.google.common.truth.Truth.assertThat
import com.sherwood.wta.core.frontend.RepoBridgeMetadata
import com.sherwood.wta.core.frontend.RepoBridgeMetadataStore
import com.sherwood.wta.core.studio.git.GitProviderId
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression for the confirmed import/publish metadata failure.
 *
 * `copyIntoSession` copied a repository's files but never wrote `repo_bridge.json`, so
 * `GitOpenChangeRequest` refused a folder the import had just reported as successful. The
 * import now writes the record and validates it by reading back.
 *
 * These tests exercise the store contract directly — schema handling, read-back identity and
 * failure modes — without any network or git host.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RepoBridgeMetadataRoundTripTest {

    private lateinit var dir: File
    private val store = RepoBridgeMetadataStore()

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "rb-${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun metadata(
        provider: GitProviderId = GitProviderId.GITHUB,
        baseSha: String? = "d1c795d32e05eeed044e44817d87850382b3e62e"
    ) = RepoBridgeMetadata(
        provider = provider.storageId,
        host = "github.com",
        owner = "Konprostart",
        repo = "Sherwood-WTA-webtoapp-builder",
        ref = "main",
        baseSha = baseSha
    )

    @Test
    fun `a written record reads back with the same identity`() {
        store.write(dir, metadata())

        val read = store.read(dir)

        assertThat(read).isNotNull()
        assertThat(read!!.owner).isEqualTo("Konprostart")
        assertThat(read.repo).isEqualTo("Sherwood-WTA-webtoapp-builder")
        assertThat(read.ref).isEqualTo("main")
        assertThat(read.baseSha).isEqualTo("d1c795d32e05eeed044e44817d87850382b3e62e")
        assertThat(read.providerId).isEqualTo(GitProviderId.GITHUB)
    }

    @Test
    fun `the record lands in repo_bridge_json next to the files`() {
        store.write(dir, metadata())

        assertThat(File(dir, RepoBridgeMetadataStore.FILE_NAME).isFile).isTrue()
    }

    @Test
    fun `a host switch is preserved through the record`() {
        store.write(dir, metadata(provider = GitProviderId.GITEA))

        assertThat(store.read(dir)!!.providerId).isEqualTo(GitProviderId.GITEA)
    }

    @Test
    fun `a null base commit is recorded rather than rejected`() {
        // Offline imports and rate-limited hosts legitimately cannot resolve a base sha.
        store.write(dir, metadata(baseSha = null))

        val read = store.read(dir)
        assertThat(read).isNotNull()
        assertThat(read!!.baseSha).isNull()
    }

    @Test
    fun `no file means no record`() {
        assertThat(store.read(dir)).isNull()
    }

    @Test
    fun `a malformed record reads as absent instead of throwing`() {
        File(dir, RepoBridgeMetadataStore.FILE_NAME).writeText("{ not json")

        assertThat(store.read(dir)).isNull()
    }

    @Test
    fun `a record missing required fields reads as absent`() {
        File(dir, RepoBridgeMetadataStore.FILE_NAME)
            .writeText("""{"schemaVersion":2,"host":"https://github.com"}""")

        // owner/repo/ref are mandatory; a partial record must not be trusted.
        assertThat(store.read(dir)).isNull()
    }

    @Test
    fun `writing into a missing directory fails loudly`() {
        val missing = File(dir, "nope")

        val thrown = runCatching { store.write(missing, metadata()) }.exceptionOrNull()

        assertThat(thrown).isNotNull()
    }

    @Test
    fun `a schema 1 record is upgraded to the current schema on read`() {
        // Schema 1 predates multi-provider support, so it can only have come from GitHub.
        File(dir, RepoBridgeMetadataStore.FILE_NAME).writeText(
            """{"schemaVersion":1,"host":"github.com","owner":"a","repo":"b","ref":"main"}"""
        )

        val read = store.read(dir)

        assertThat(read).isNotNull()
        assertThat(read!!.schemaVersion).isEqualTo(RepoBridgeMetadata.SCHEMA_VERSION)
        assertThat(read.providerId).isEqualTo(GitProviderId.GITHUB)
    }

    @Test
    fun `a mismatched owner is detectable before a push`() {
        store.write(dir, metadata())

        val read = store.read(dir)!!

        // This is the check GitOpenChangeRequest performs before uploading anything.
        assertThat(read.owner.equals("someoneelse", ignoreCase = true)).isFalse()
    }
}
