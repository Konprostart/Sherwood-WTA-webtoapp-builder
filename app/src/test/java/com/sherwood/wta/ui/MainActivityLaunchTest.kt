package com.sherwood.wta.ui

import android.os.Looper
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * Launch smoke test for the real [MainActivity].
 *
 * NOT an instrumentation test. There is no emulator in this repository's CI — the runner is a
 * plain ubuntu-latest with no KVM setup and no android-emulator-runner action — so nothing
 * here executes on a device. What it does is drive the actual Activity class through the real
 * Android lifecycle on Robolectric's runtime, which catches the class of defect a unit test
 * cannot: a missing manifest component, a crash in onCreate before setContent, or a
 * registration that only happens at launch.
 *
 * Explicitly NOT covered: WebView rendering, native libraries, the shell template APK, and
 * anything that needs a real device. See the Phase 6C report.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityLaunchTest {

    @Test
    fun `MainActivity is declared in the manifest as the launcher`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val pm = context.packageManager
        val resolved = pm.getLaunchIntentForPackage(context.packageName)

        // A missing or misnamed launcher entry would make the app unopenable on a device.
        assertThat(resolved).isNotNull()
        assertThat(resolved!!.component!!.className).isEqualTo(MainActivity::class.java.name)
    }

    @Test
    fun `MainActivity reaches the created state without crashing`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.create().get()
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(activity.isFinishing).isFalse()
        assertThat(activity.isDestroyed).isFalse()

        controller.pause().stop().destroy()
    }

    @Test
    fun `MainActivity survives a recreate cycle`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        shadowOf(Looper.getMainLooper()).idle()

        // A recreate is what a rotation or a theme change does; a crash here is a real bug
        // that only shows up once the activity actually exists.
        val recreated = controller.recreate().get()
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(recreated.isFinishing).isFalse()
        recreated.isDestroyed
    }
}
