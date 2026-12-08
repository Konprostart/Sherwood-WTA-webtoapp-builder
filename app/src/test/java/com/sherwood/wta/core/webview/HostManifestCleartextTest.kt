package com.sherwood.wta.core.webview

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression for the Phase 3 audit: the host manifest granted cleartext app-wide.
 *
 * `android:usesCleartextTraffic="true"` overrides the network-security-config entirely, so
 * removing it is what makes the scoped policy in `network_security_config.xml` take effect.
 * This asserts the attribute is gone from the shipped manifest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HostManifestCleartextTest {

    private fun manifest(): File {
        val direct = File("src/main/AndroidManifest.xml")
        return if (direct.isFile) direct else File("app/src/main/AndroidManifest.xml")
    }

    @Test
    fun `the manifest does not opt out of cleartext enforcement globally`() {
        val text = manifest().readText()

        assertThat(text).doesNotContain("android:usesCleartextTraffic=\"true\"")
    }

    @Test
    fun `the manifest still points at the scoped network security config`() {
        val text = manifest().readText()

        assertThat(text).contains("android:networkSecurityConfig=\"@xml/network_security_config\"")
    }
}
