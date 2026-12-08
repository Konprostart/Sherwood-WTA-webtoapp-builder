package com.sherwood.wta.core.apkbuilder

import com.google.common.truth.Truth.assertThat
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * Regression for audit finding S-01.
 *
 * The stored keystore and its password are one signing identity. When the password could
 * not open the keystore the old code swallowed the failure and generated a replacement
 * password, silently re-wrapping (and later replacing) the identity, so the next export
 * produced an APK that could never update the previous one.
 *
 * These tests pin the rule: an existing identity that cannot be opened fails loudly and
 * leaves every file on disk byte-for-byte untouched, while a genuine first-time creation
 * still works.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class JarSignerPasswordSafetyTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private val keystoreFile get() = File(app.filesDir, "webtoapp_keystore.p12")
    private val passwordFile get() = File(app.filesDir, ".ks_credential")

    private fun legacyPassword(): CharArray = ("webtoapp" + "_sign").toCharArray()

    private fun generateKeyPair() =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun selfSignedCertificate(keyPair: java.security.KeyPair): java.security.cert.X509Certificate {
        val now = System.currentTimeMillis()
        val subject = X500Principal("CN=Password Safety Test")
        val holder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(now),
            Date(now - 1000L),
            Date(now + 1000L * 60 * 60 * 24),
            subject,
            keyPair.public
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private))
        return JcaX509CertificateConverter().getCertificate(holder)
    }

    /** Writes a PKCS12 keystore the way the app stores its automatic identity. */
    private fun writeKeystore(password: CharArray) {
        val keyPair = generateKeyPair()
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry("WebToAppFallback", keyPair.private, password, arrayOf(selfSignedCertificate(keyPair)))
        keystoreFile.outputStream().use { ks.store(it, password) }
    }

    // Key initialisation runs in the JarSigner constructor, so constructing it is the
    // operation under test.
    private fun initialise(): JarSigner = JarSigner(app)

    /** True when the signer has no usable identity, i.e. initialisation refused to build one. */
    private fun JarSigner.hasNoIdentity() = getCertificateInfo() == null

    @Test
    fun `a stored password opens an existing keystore and keeps the identity`() {
        writeKeystore("correct-horse".toCharArray())
        passwordFile.writeText("correct-horse")

        val signer = initialise()

        assertThat(signer.getCertificateInfo()).isNotNull()
        // The password on disk is exactly what it was; nothing was rotated.
        assertThat(passwordFile.readText()).isEqualTo("correct-horse")
        assertThat(signer.getSignerType()).isEqualTo(JarSigner.SignerType.PKCS12_AUTO)
    }

    @Test
    fun `an incorrect stored password never rewrites the password file`() {
        writeKeystore("real-password".toCharArray())
        passwordFile.writeText("wrong-password")
        val before = passwordFile.readBytes()

        val signer = initialise()

        // Failed to open the identity, so it must not have built a replacement one.
        assertThat(signer.hasNoIdentity()).isTrue()
        assertThat(passwordFile.readBytes()).isEqualTo(before)
    }

    @Test
    fun `an incorrect stored password never replaces the keystore`() {
        writeKeystore("real-password".toCharArray())
        passwordFile.writeText("wrong-password")
        val before = keystoreFile.readBytes()

        val signer = initialise()

        assertThat(signer.hasNoIdentity()).isTrue()
        assertThat(keystoreFile.readBytes()).isEqualTo(before)
    }

    @Test
    fun `a corrupted keystore is left untouched and fails loudly`() {
        keystoreFile.writeBytes(byteArrayOf(0x30, 0x00, 0x01) + ByteArray(64) { 0x7F })
        val keystoreBefore = keystoreFile.readBytes()
        val hadPasswordFile = passwordFile.exists()
        val passwordBefore = if (hadPasswordFile) passwordFile.readBytes() else null

        val signer = initialise()

        assertThat(signer.hasNoIdentity()).isTrue()
        assertThat(keystoreFile.readBytes()).isEqualTo(keystoreBefore)
        assertThat(passwordFile.exists()).isEqualTo(hadPasswordFile)
        if (passwordBefore != null) {
            assertThat(passwordFile.readBytes()).isEqualTo(passwordBefore)
        }
    }

    @Test
    fun `a missing password file with an existing keystore does not invent a new one`() {
        writeKeystore("some-password".toCharArray())
        passwordFile.delete()
        val keystoreBefore = keystoreFile.readBytes()

        val signer = initialise()

        assertThat(signer.hasNoIdentity()).isTrue()
        // No password may be minted for a keystore whose password is unknown.
        assertThat(passwordFile.exists()).isFalse()
        assertThat(keystoreFile.readBytes()).isEqualTo(keystoreBefore)
    }

    @Test
    fun `an existing legacy keystore is re-wrapped and the password recorded`() {
        writeKeystore(legacyPassword())
        passwordFile.delete()

        val signer = initialise()

        assertThat(passwordFile.exists()).isTrue()
        val recorded = passwordFile.readText()
        assertThat(recorded).isNotEmpty()
        assertThat(recorded).isNotEqualTo(String(legacyPassword()))
        // The recorded password really opens the re-wrapped keystore and the file is a
        // readable PKCS12 container with the expected alias. Recovery past that point
        // depends on the key entry's own password, which re-wrapping the store does not
        // change; that behaviour is pre-existing and out of scope for this regression.
        val ks = KeyStore.getInstance("PKCS12")
        keystoreFile.inputStream().use { ks.load(it, recorded.toCharArray()) }
        assertThat(ks.containsAlias("WebToAppFallback")).isTrue()
    }

    @Test
    fun `a first-time keystore creation still works`() {
        keystoreFile.delete()
        passwordFile.delete()

        val signer = initialise()

        assertThat(keystoreFile.exists()).isTrue()
        assertThat(passwordFile.exists()).isTrue()
        assertThat(signer.getCertificateInfo()).isNotNull()
        assertThat(signer.getSignerType()).isEqualTo(JarSigner.SignerType.PKCS12_AUTO)
    }
}
