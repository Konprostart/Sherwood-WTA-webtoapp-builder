package com.sherwood.wta.core.apkbuilder

import com.google.common.truth.Truth.assertThat
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.math.BigInteger
import java.security.KeyStore
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * Regression for the silent signing-identity fallback after a backup restore.
 *
 * A backup carries `custom_keystore.p12` but deliberately omits its password sidecar. On a
 * clean device the old code saw "keystore present, password missing" and returned false
 * without recording an error, so `initializeKey()` fell through to the automatic keystore
 * and signed the build with a different certificate — with no failure and no warning.
 *
 * These tests pin the corrected rule: a keystore that exists but cannot be opened is a
 * refusal, while a device with no custom keystore at all is still free to use the built-in
 * identity. No test reads, writes or generates a real production key; every keystore here
 * is created inside Robolectric's temporary files directory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class JarSignerMissingPasswordTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private val customKeystore get() = File(app.filesDir, "custom_keystore.p12")
    private val customPassword get() = File(app.filesDir, "custom_keystore_password.txt")

    @Before
    fun clearSigningState() {
        // Start every case from an empty signing state so one test cannot decide another.
        app.filesDir.listFiles()?.forEach { file ->
            if (file.name.startsWith("custom_keystore") ||
                file.name.startsWith("webtoapp_keystore") ||
                file.name == ".ks_credential"
            ) {
                file.delete()
            }
        }
    }

    private fun generateKeyPair() =
        java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun selfSignedCertificate(keyPair: java.security.KeyPair): java.security.cert.X509Certificate {
        val now = System.currentTimeMillis()
        val subject = X500Principal("CN=Missing Password Test")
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

    /** Writes the user's custom keystore exactly as an import would, minus the sidecar. */
    private fun writeCustomKeystore(password: CharArray) {
        val keyPair = generateKeyPair()
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry("CustomAlias", keyPair.private, password, arrayOf(selfSignedCertificate(keyPair)))
        customKeystore.outputStream().use { ks.store(it, password) }
    }

    private fun initialise(): JarSigner = JarSigner(app)

    /** True when the signer ended up with no usable identity. */
    private fun JarSigner.hasNoIdentity() = getCertificateInfo() == null

    @Test
    fun `no custom keystore still allows the automatic identity`() {
        // Nothing on disk: a fresh installation keeps the behaviour it always had.
        assertThat(customKeystore.exists()).isFalse()

        val signer = initialise()

        assertThat(signer.getCertificateInfo()).isNotNull()
        assertThat(signer.getSignerType())
            .isAnyOf(JarSigner.SignerType.PKCS12_AUTO, JarSigner.SignerType.ANDROID_KEYSTORE)
    }

    @Test
    fun `a custom keystore without its password file refuses to initialise`() {
        writeCustomKeystore("restored-backup-password".toCharArray())
        // The sidecar a backup deliberately omits.
        assertThat(customPassword.exists()).isFalse()

        val signer = initialise()

        // Refused: no identity was adopted.
        assertThat(signer.hasNoIdentity()).isTrue()
    }

    @Test
    fun `a custom keystore without its password never falls back to the automatic identity`() {
        writeCustomKeystore("restored-backup-password".toCharArray())

        initialise()

        // The whole point of the fix: the automatic identity must NOT have been adopted.
        // If it had, an existing webtoapp_keystore.p12 would now be on disk / in use.
        assertThat(File(app.filesDir, "webtoapp_keystore.p12").exists()).isFalse()
    }

    @Test
    fun `the refused keystore is left byte-for-byte intact`() {
        writeCustomKeystore("restored-backup-password".toCharArray())
        val before = customKeystore.readBytes()

        initialise()

        // A refusal must never delete, rewrite or re-wrap the user's identity.
        assertThat(customKeystore.exists()).isTrue()
        assertThat(customKeystore.readBytes()).isEqualTo(before)
        assertThat(customPassword.exists()).isFalse()
    }

    @Test
    fun `a wrong password on an existing keystore still fails closed`() {
        // The pre-existing rule this fix must not weaken.
        writeCustomKeystore("real-password".toCharArray())
        customPassword.writeText("wrong-password")
        val before = customPassword.readBytes()

        val signer = initialise()

        assertThat(signer.hasNoIdentity()).isTrue()
        // The stored password is never rotated to make an unopenable keystore work.
        assertThat(customPassword.readBytes()).isEqualTo(before)
    }

    @Test
    fun `a correct password still loads the custom identity`() {
        // The happy path is unchanged by the fix.
        writeCustomKeystore("correct-password".toCharArray())
        customPassword.writeText("correct-password")

        val signer = initialise()

        assertThat(signer.getCertificateInfo()).isNotNull()
        assertThat(signer.getSignerType()).isEqualTo(JarSigner.SignerType.PKCS12_CUSTOM)
    }
}
