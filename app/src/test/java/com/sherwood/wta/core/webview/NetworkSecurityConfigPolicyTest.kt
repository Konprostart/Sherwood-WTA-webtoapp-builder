package com.sherwood.wta.core.webview

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Regression for the Phase 3 network-security audit.
 *
 * The release policy used to set `cleartextTrafficPermitted="true"` on the base-config, and
 * the manifest set `usesCleartextTraffic="true"`, which together disabled HTTPS enforcement
 * for the whole host app. These tests pin the corrected policy: HTTPS by default, plain HTTP
 * only for loopback, and debug-only trust that cannot leak into a release build.
 *
 * These are configuration assertions parsed from the XML that ships in the APK — they are
 * NOT runtime network tests. A host is only provably blocked on a device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NetworkSecurityConfigPolicyTest {

    private fun configFile(release: Boolean): File {
        val relative = if (release) {
            "src/main/res/xml/network_security_config.xml"
        } else {
            "src/debug/res/xml/network_security_config.xml"
        }
        val fromModule = File(relative)
        if (fromModule.isFile) return fromModule
        // Robolectric runs with the module dir as cwd for these unit tests; fall back to
        // resolving from the project root when the working directory differs.
        return File("app/$relative")
    }

    private fun parse(release: Boolean): org.w3c.dom.Element {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        val doc = factory.newDocumentBuilder().parse(configFile(release))
        return doc.documentElement
    }

    private fun baseConfig(config: org.w3c.dom.Element): org.w3c.dom.Element =
        config.getElementsByTagName("base-config").item(0) as org.w3c.dom.Element

    private fun domainConfigs(config: org.w3c.dom.Element): List<org.w3c.dom.Element> {
        val nodes = config.getElementsByTagName("domain-config")
        return (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
    }

    private fun cleartextAllowed(domainConfig: org.w3c.dom.Element): List<String> {
        val domains = domainConfig.getElementsByTagName("domain")
        return (0 until domains.length).map {
            (domains.item(it) as org.w3c.dom.Element).textContent.trim()
        }
    }

    private fun trustedSources(scope: org.w3c.dom.Element): Set<String> {
        val certs = scope.getElementsByTagName("certificates")
        return (0 until certs.length)
            .map { (certs.item(it) as org.w3c.dom.Element).getAttribute("src") }
            .toSet()
    }

    // ---------------------------------------------------------------- release policy

    @Test
    fun `release base config does not permit cleartext`() {
        val base = baseConfig(parse(release = true))

        assertThat(base.getAttribute("cleartextTrafficPermitted")).isEqualTo("false")
    }

    @Test
    fun `release clears cleartext only for loopback hosts`() {
        val allowing = domainConfigs(parse(release = true))
            .filter { it.getAttribute("cleartextTrafficPermitted") == "true" }
            .flatMap { cleartextAllowed(it) }

        assertThat(allowing).containsExactly("localhost", "127.0.0.1", "10.0.2.2")
    }

    @Test
    fun `release trusts only system anchors`() {
        val config = parse(release = true)

        assertThat(trustedSources(baseConfig(config))).containsExactly("system")
        domainConfigs(config).forEach { dc ->
            assertThat(trustedSources(dc)).containsExactly("system")
        }
    }

    @Test
    fun `release policy names no public host for cleartext`() {
        val allowing = domainConfigs(parse(release = true))
            .filter { it.getAttribute("cleartextTrafficPermitted") == "true" }
            .flatMap { cleartextAllowed(it) }

        // A public host here would silently downgrade ordinary internet traffic.
        val publicHosts = allowing.filterNot { host ->
            host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2"
        }
        assertThat(publicHosts).isEmpty()
    }

    // ---------------------------------------------------------------- debug policy

    @Test
    fun `debug base config does not trust user certificates`() {
        val base = baseConfig(parse(release = false))

        assertThat(trustedSources(base)).containsExactly("system")
    }

    @Test
    fun `debug trusts user certificates only on loopback`() {
        val config = parse(release = false)
        val withUserCa = domainConfigs(config)
            .filter { "user" in trustedSources(it) }
            .flatMap { cleartextAllowed(it) }

        assertThat(withUserCa).containsExactly("localhost", "127.0.0.1", "10.0.2.2")
    }

    @Test
    fun `debug does not permit cleartext on the base config`() {
        val base = baseConfig(parse(release = false))

        assertThat(base.getAttribute("cleartextTrafficPermitted")).isEqualTo("false")
    }

    @Test
    fun `debug trust policy is strictly broader than release, never the reverse`() {
        val releaseSources = trustedSources(baseConfig(parse(release = true)))
        val debugSources = trustedSources(baseConfig(parse(release = false)))

        // Release must never pick up the debug-only user anchors.
        assertThat(debugSources.containsAll(releaseSources)).isTrue()
        assertThat(releaseSources.contains("user")).isFalse()
    }

    // ---------------------------------------------------------------- both builds

    @Test
    fun `both policies keep HTTPS working by anchoring system certificates`() {
        listOf(true, false).forEach { release ->
            assertThat(trustedSources(baseConfig(parse(release)))).contains("system")
        }
    }

    @Test
    fun `both policies keep loopback reachable for host-started services`() {
        listOf(true, false).forEach { release ->
            val allowing = domainConfigs(parse(release))
                .filter { it.getAttribute("cleartextTrafficPermitted") == "true" }
                .flatMap { cleartextAllowed(it) }
            assertThat(allowing).containsAtLeast("127.0.0.1", "localhost")
        }
    }
}
