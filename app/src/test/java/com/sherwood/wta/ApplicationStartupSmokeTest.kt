package com.sherwood.wta

import android.app.Activity
import android.os.Looper
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * Runtime startup smoke test.
 *
 * This is NOT an instrumentation test: there is no emulator in this repository's CI
 * (plain ubuntu-latest runner, no KVM setup, no androidTest source set). It runs the real
 * [SherwoodStudioApplication] and a real Activity under Robolectric's Android runtime on the
 * JVM, which executes actual lifecycle code and framework calls rather than only compiling.
 *
 * What it does NOT prove: behaviour on a physical or emulated device, native library loading,
 * real WebView rendering, or anything involving the NDK. Those remain unverified — see the
 * Phase 5 report.
 *
 * The application class performs substantial startup work (Koin modules, notification
 * channels, logging, image loader). Creating it here verifies that path throws nothing and
 * leaves the process in a usable state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class ApplicationStartupSmokeTest {

    @Test
    fun `the application initialises without throwing`() {
        val app = RuntimeEnvironment.getApplication()

        assertThat(app).isNotNull()
        assertThat(app.applicationContext).isNotNull()
        assertThat(app.packageName).isEqualTo("com.sherwood.wta")
    }

    @Test
    fun `the manifest application class is the one the app ships`() {
        val app = RuntimeEnvironment.getApplication()

        // Guards against the manifest pointing somewhere else after a refactor.
        assertThat(app).isInstanceOf(SherwoodStudioApplication::class.java)
    }

    @Test
    fun `an activity can be created and reach the resumed state`() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        val activity = controller.setup().get()

        shadowOf(Looper.getMainLooper()).idle()

        assertThat(activity).isNotNull()
        assertThat(activity.isFinishing).isFalse()
        assertThat(activity.isDestroyed).isFalse()

        controller.pause().stop().destroy()
    }

    @Test
    fun `the application survives a configuration change`() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()

        controller.configurationChange()
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(controller.get().isFinishing).isFalse()
        controller.pause().stop().destroy()
    }
}
