package com.sherwood.wta.ui.screens

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression for the Phase 6B dead-code removal.
 *
 * `CreateGalleryAppScreen` (v1) and `WordPressSettingsScreen` had no callers anywhere in the
 * module — no navigation route, no test, no reflective lookup, no copy in the shell module —
 * while `CreateGalleryAppScreenV2` is the one wired to `create_gallery_app`. Removing v1 also
 * removed an isolated cluster of private helpers it alone used.
 *
 * These are source-level assertions. They do not exercise the screens; they keep the dead
 * copy from creeping back and confirm the live entry point still exists.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GalleryScreenDeadCodeTest {

    private fun file(relative: String) = File(relative).let {
        if (it.isFile) it else File("app/$relative")
    }

    private val galleryScreen
        get() = file("src/main/java/com/sherwood/wta/ui/screens/CreateGalleryAppScreen.kt")

    @Test
    fun `the routable gallery screen still exists`() {
        val src = galleryScreen.readText()

        assertThat(src).contains("fun CreateGalleryAppScreenV2(")
    }

    @Test
    fun `the unroutable v1 gallery screen is gone`() {
        val src = galleryScreen.readText()

        // A bare `CreateGalleryAppScreen(` would only match v1; v2 has the version suffix.
        assertThat(src).doesNotContain("fun CreateGalleryAppScreen(")
    }

    @Test
    fun `navigation targets v2 and never v1`() {
        val nav = file("src/main/java/com/sherwood/wta/ui/navigation/AppNavigation.kt").readText()

        assertThat(nav).contains("CreateGalleryAppScreenV2(")
        assertThat(nav).doesNotContain("CreateGalleryAppScreen(")
    }

    @Test
    fun `the gallery route constant is unchanged`() {
        val nav = file("src/main/java/com/sherwood/wta/ui/navigation/AppNavigation.kt").readText()

        // Existing saved navigation state depends on this string never changing.
        assertThat(nav).contains("\"create_gallery_app\"")
        assertThat(nav).contains("\"edit_gallery_app/{appId}\"")
    }

    @Test
    fun `the dead WordPress settings screen file is removed`() {
        assertThat(file("src/main/java/com/sherwood/wta/ui/screens/WordPressSettingsScreen.kt").exists())
            .isFalse()
    }

    @Test
    fun `the live WordPress creation screen is untouched`() {
        val src = file("src/main/java/com/sherwood/wta/ui/screens/CreateWordPressAppScreen.kt").readText()

        assertThat(src).contains("WordPressConfig")
    }

    @Test
    fun `both agent tools remain registered and distinct`() {
        val registry = file("src/main/java/com/sherwood/wta/core/agent/tool/ToolRegistryFactory.kt").readText()

        // DuplicateApp copies a Sherwood web app; CloneApp clones an installed APK. They take
        // different inputs and are not interchangeable, so both stay registered.
        assertThat(registry).contains("DuplicateAppTool()")
        assertThat(registry).contains("CloneAppTool()")
    }
}
