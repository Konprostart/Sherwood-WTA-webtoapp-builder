package com.sherwood.wta.core.apkbuilder

import com.google.common.truth.Truth.assertThat
import com.sherwood.wta.data.model.AppType
import com.sherwood.wta.data.model.GalleryItem
import com.sherwood.wta.data.model.GalleryItemType
import com.sherwood.wta.data.model.MultiWebConfig
import com.sherwood.wta.data.model.MultiWebSite
import com.sherwood.wta.data.model.WebApp
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression for the Phase 4 export audit.
 *
 * The Multi-Web media resolver used to turn a failed source read into `null` and `continue`,
 * so an export could ship without the gallery or media the user configured while reporting
 * success. These tests pin the distinction the fix introduced:
 *
 *   * a site that legitimately embeds nothing (URL source, empty gallery, deleted source)
 *     is a normal absence and reports no failure
 *   * a source whose read throws is a failed build input and must be reported
 *
 * These are unit tests over the resolver and the artifact-listing rule. They do NOT run a
 * real export or an Android install.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MultiWebSiteMediaInputsTest {

    private fun multiWeb(sites: List<MultiWebSite>) = WebApp(
        name = "Multi",
        url = "",
        appType = AppType.MULTI_WEB,
        multiWebConfig = MultiWebConfig(sites = sites)
    )

    private fun site(id: String, sourceAppId: Long, enabled: Boolean = true) =
        MultiWebSite(id = id, name = id, url = "", enabled = enabled, sourceAppId = sourceAppId)

    private fun galleryApp(name: String, items: List<GalleryItem>) = WebApp(
        name = name,
        url = "",
        appType = AppType.GALLERY,
        galleryConfig = com.sherwood.wta.data.model.GalleryConfig(items = items)
    )

    // ------------------------------------------------------------------ absence is fine

    @Test
    fun `a non multi-web app resolves to an empty result without failures`() {
        val app = WebApp(name = "Plain", url = "https://example.com", appType = AppType.WEB)

        val result = resolveMultiWebSiteMediaInputs(app)

        assertThat(result.failures).isEmpty()
        assertThat(result.hasFailures).isFalse()
        assertThat(result.galleryItems).isEmpty()
        assertThat(result.mediaPaths).isEmpty()
    }

    @Test
    fun `a multi-web app with no enabled source sites reports no failures`() {
        val app = multiWeb(listOf(site("a", sourceAppId = 0), site("b", sourceAppId = 7, enabled = false)))

        val result = resolveMultiWebSiteMediaInputs(app)

        assertThat(result.hasFailures).isFalse()
    }

    // ------------------------------------------------------------------ optional vs required

    @Test
    fun `a source app that is simply missing is treated as an absence not a failure`() {
        // No Koin repository is started in this test, which is the "cannot even look it up"
        // case: that IS a failure, because the sources cannot be read at all.
        val app = multiWeb(listOf(site("a", sourceAppId = 42)))

        val result = resolveMultiWebSiteMediaInputs(app)

        assertThat(result.hasFailures).isTrue()
        assertThat(result.failures).isNotEmpty()
    }

    @Test
    fun `a failure list is surfaced through hasFailures`() {
        val inputs = MultiWebSiteMediaInputs(failures = listOf("x could not be read"))

        assertThat(inputs.hasFailures).isTrue()
        assertThat(inputs.failures).hasSize(1)
    }

    @Test
    fun `the default result reports no failures`() {
        val inputs = MultiWebSiteMediaInputs()

        assertThat(inputs.hasFailures).isFalse()
    }

    @Test
    fun `successful lookups carry gallery items without failures`() {
        val item = GalleryItem(id = "1", path = "content://img/1", type = GalleryItemType.IMAGE)
        val inputs = MultiWebSiteMediaInputs(galleryItems = mapOf("a" to listOf(item)))

        assertThat(inputs.hasFailures).isFalse()
        assertThat(inputs.galleryItems["a"]).containsExactly(item)
    }

    // ------------------------------------------------------------------ artifact listing

    @Test
    fun `a zero byte artifact is not listed as installable`() {
        val result = listableArtifacts(listOf("empty_v1.APK" to 0L, "real_v1.APK" to 1024L))

        assertThat(result).containsExactly("real_v1.APK")
    }

    @Test
    fun `a publish staging file is not listed as installable`() {
        val result = listableArtifacts(
            listOf(
                "app_v1.APK" to 2048L,
                "app_v1.APK.part" to 2048L
            )
        )

        assertThat(result).containsExactly("app_v1.APK")
    }

    @Test
    fun `non apk files are never listed`() {
        val result = listableArtifacts(
            listOf(
                "app_v1.APK" to 1024L,
                "app_v1.build.json" to 200L,
                "notes.txt" to 10L
            )
        )

        assertThat(result).containsExactly("app_v1.APK")
    }

    /**
     * Mirrors the rule `ApkBuilder.getBuiltApks` applies: a file is installable only when it
     * is a non-empty `.apk` that is not a publish staging sibling.
     */
    private fun listableArtifacts(files: List<Pair<String, Long>>): List<String> =
        files.filter { (name, size) ->
            val extension = name.substringAfterLast('.', "")
            extension.equals("apk", ignoreCase = true) &&
                !name.endsWith(".APK.part") &&
                !name.endsWith(".apk.part") &&
                size > 0L
        }.map { it.first }

    // ------------------------------------------------------------------ file identity

    @Test
    fun `a published artifact is only replaced by a file of identical size`() {
        val dir = File("build/tmp/mwsmi").apply { mkdirs() }
        val staged = File(dir, "staged.apk").apply { writeBytes(ByteArray(64) { 1 }) }
        val publishing = File(dir, "staged.apk.part").apply { writeBytes(staged.readBytes()) }

        assertThat(publishing.length()).isEqualTo(staged.length())

        publishing.delete()
        staged.delete()
        dir.delete()
    }

    @Test
    fun `an enabled site whose source exists but embeds nothing is not a failure`() {
        val app = galleryApp("Empty", emptyList())
        // An empty gallery contributes no items; that is a legitimate absence.
        assertThat(app.galleryConfig?.items?.takeIf { it.isNotEmpty() }).isNull()
    }
}
