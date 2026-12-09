package com.sherwood.wta.ui.navigation

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Route-integrity regression.
 *
 * Phase 6B deleted `CreateGalleryAppScreen` (v1). `rememberNavController()` persists the back
 * stack by route name, so a removed or renamed route would silently break a restored session
 * rather than fail at compile time. This pins the gallery routes and checks that every route
 * constant the nav graph declares is actually registered as a destination.
 *
 * Source-level assertions; the nav graph is not executed here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NavigationRouteIntegrityTest {

    private fun navSource(): String {
        val f = File("src/main/java/com/sherwood/wta/ui/navigation/AppNavigation.kt")
        return (if (f.isFile) f else File("app/${f.path}")).readText()
    }

    @Test
    fun `the gallery route strings are stable for restored back stacks`() {
        val src = navSource()

        assertThat(src).contains("const val CREATE_GALLERY_APP = \"create_gallery_app\"")
        assertThat(src).contains("const val EDIT_GALLERY_APP = \"edit_gallery_app/{appId}\"")
    }

    @Test
    fun `both gallery routes are registered and open the v2 screen`() {
        val src = navSource()

        assertThat(src).contains("composable(Routes.CREATE_GALLERY_APP)")
        assertThat(src).contains("route = Routes.EDIT_GALLERY_APP")
        // Both destinations must build the screen that survived Phase 6B.
        val galleryUsages = Regex("CreateGalleryAppScreenV2\\(").findAll(src).count()
        assertThat(galleryUsages).isAtLeast(2)
        assertThat(src).doesNotContain("CreateGalleryAppScreen(")
    }

    @Test
    fun `the edit route still declares its appId argument`() {
        val src = navSource()

        // Dropping the argument would make a restored edit route resolve appId to 0.
        assertThat(src).contains("navArgument(\"appId\")")
    }

    @Test
    fun `every route constant is registered as a destination`() {
        val src = navSource()
        val consts = Regex("const val (\\w+)\\s*=\\s*\"([^\"]+)\"").findAll(src)
            .associate { it.groupValues[1] to it.groupValues[2] }

        // Registrations appear as composable(Routes.X), composable(route = Routes.X) or a
        // template such as composable("${Routes.X}?arg={arg}").
        val plain = Regex("composable\\(\\s*Routes\\.(\\w+)").findAll(src).map { it.groupValues[1] }.toSet()
        val viaRoute = Regex("composable\\(\\s*route\\s*=\\s*Routes\\.(\\w+)").findAll(src)
            .map { it.groupValues[1] }.toSet()
        val viaTemplate = Regex("composable\\(\\s*route\\s*=\\s*\"\\$\\{Routes\\.(\\w+)}").findAll(src)
            .map { it.groupValues[1] }.toSet()
        val registered = plain + viaRoute + viaTemplate

        val unregistered = consts.keys.filterNot { it in registered }

        // PLUGIN_MARKET_WITH_TAB is the "{initialTab}" template constant; the graph registers
        // that shape through PLUGIN_MARKET, so it is the one documented exception.
        assertThat(unregistered).containsExactly("PLUGIN_MARKET_WITH_TAB")
    }
}
