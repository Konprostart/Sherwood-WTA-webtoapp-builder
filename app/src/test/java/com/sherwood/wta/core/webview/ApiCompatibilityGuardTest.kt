package com.sherwood.wta.core.webview

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression for the Phase 6A.1 API-compatibility triage.
 *
 * minSdk is 24, but the code called APIs that only exist from a later level. Each of these
 * would throw at runtime on older devices — `NoSuchMethodError` for the ALPN properties,
 * `SecurityException` for the missing VIBRATE permission — and several were inside
 * `catch (_: Exception)` blocks that cannot intercept an `Error`.
 *
 * These are source-level assertions: they check the guard exists in the shipped source. They
 * do NOT execute on an API 24 device, so they prove the fix is present, not that it runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ApiCompatibilityGuardTest {

    private fun source(relative: String) = java.io.File(relative).let {
        if (it.isFile) it else java.io.File("app/$relative")
    }

    private fun read(relative: String): String = source(relative).readText()

    @Test
    fun `ALPN usage in the TLS bridge is gated on API 29`() {
        val src = read("src/main/java/com/sherwood/wta/core/webview/TlsMitmBridge.kt")

        // applicationProtocol is API 29; on API 24-28 it throws NoSuchMethodError, which an
        // `catch (_: Exception)` does not intercept.
        assertThat(src).contains("VERSION_CODES.Q")
        assertThat(src).contains("if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)")
    }

    @Test
    fun `ALPN usage in the upstream connector is gated on API 29`() {
        val src = read("src/main/java/com/sherwood/wta/core/webview/TlsUpstreamConnector.kt")
        val guards = Regex("SDK_INT >= Build.VERSION_CODES.Q").findAll(src).count()

        // Three distinct ALPN call sites: sslParameters set, applicationProtocol get, and the
        // ALPN selector template.
        assertThat(guards).isAtLeast(3)
    }

    @Test
    fun `core library desugaring is enabled for the java APIs used below API 26`() {
        val src = read("build.gradle.kts")

        assertThat(src).contains("isCoreLibraryDesugaringEnabled = true")
        assertThat(src).contains("desugar_jdk_libs")
    }

    @Test
    fun `VIBRATE is declared because the web bridge exposes vibration`() {
        val manifest = read("src/main/AndroidManifest.xml")

        assertThat(manifest).contains("android.permission.VIBRATE")
    }

    @Test
    fun `long version code access is guarded for API below 28`() {
        val src = read("src/main/java/com/sherwood/wta/core/apkbuilder/BuildMetadataWriter.kt")

        assertThat(src).contains("VERSION_CODES.P")
        assertThat(src).contains("hostInfo.versionCode")
    }

    @Test
    fun `process wait with a timeout is guarded for API below 26`() {
        val src = read("src/main/java/com/sherwood/wta/core/wordpress/WordPressManager.kt")

        assertThat(src).contains("VERSION_CODES.O")
        assertThat(src).contains("process.waitFor()")
    }

    @Test
    fun `byte buffer reads avoid the API 35 overload`() {
        val src = read("src/main/java/com/sherwood/wta/core/apkbuilder/ArscPackageGrafter.kt")

        // ByteBuffer.get(int, byte[]) is API 35; duplicate() + position() works everywhere.
        assertThat(src).contains("duplicate().apply")
    }

    @Test
    fun `geolocation providers are gated on a location permission grant`() {
        val src = read("src/main/java/com/sherwood/wta/core/webview/GeolocationBridge.kt")

        assertThat(src).contains("ACCESS_COARSE_LOCATION")
        assertThat(src).contains("coarseGranted")
    }
}
