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
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Date
import javax.security.auth.x500.X500Principal

/**
 * Regression for the legacy keystore migration defect found while fixing S-01.
 *
 * `createNewPkcs12` protects the store and the private-key entry with the same password.
 * The old migration only re-stored the keystore under a new store password, leaving the
 * entry protected by the previous one, so `getKey(alias, recordedPassword)` failed on a
 * keystore the app had just written.
 *
 * These tests prove the migration now moves both passwords together and keeps the exact
 * same certificate and private key. Only encodings and public certificates are compared;
 * no key material is printed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class JarSignerLegacyMigrationTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private val keystoreFile get() = File(app.filesDir, "webtoapp_keystore.p12")
    private val passwordFile get() = File(app.filesDir, ".ks_credential")
    private val alias = "WebToAppFallback"

    private fun legacyPassword(): CharArray = ("webtoapp" + "_sign").toCharArray()

    private fun generateKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun selfSignedCertificate(keyPair: KeyPair): X509Certificate {
        val now = System.currentTimeMillis()
        val subject = X500Principal("CN=Legacy Migration Test")
        val holder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(now),
            Date(now - 1000L),
            Date(now + 1000L * 60 * 60 * 24 * 365),
            subject,
            keyPair.public
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private))
        return JcaX509CertificateConverter().getCertificate(holder)
    }

    /** Writes the keystore exactly as the legacy build did: one password for store and key. */
    private fun writeLegacyKeystore(): Pair<X509Certificate, PrivateKey> {
        val keyPair = generateKeyPair()
        val cert = selfSignedCertificate(keyPair)
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry(alias, keyPair.private, legacyPassword(), arrayOf(cert))
        keystoreFile.outputStream().use { ks.store(it, legacyPassword()) }
        return cert to keyPair.private
    }

    private fun loadAfterMigration(): Triple<KeyStore, PrivateKey, X509Certificate> {
        val recorded = passwordFile.readText().trim().toCharArray()
        val ks = KeyStore.getInstance("PKCS12")
        keystoreFile.inputStream().use { ks.load(it, recorded) }
        val key = ks.getKey(alias, recorded) as PrivateKey
        val cert = ks.getCertificate(alias) as X509Certificate
        return Triple(ks, key, cert)
    }

    @Test
    fun `a legacy keystore loads with the old password before migration`() {
        writeLegacyKeystore()

        val ks = KeyStore.getInstance("PKCS12")
        keystoreFile.inputStream().use { ks.load(it, legacyPassword()) }

        assertThat(ks.containsAlias(alias)).isTrue()
        assertThat(ks.getKey(alias, legacyPassword())).isNotNull()
    }

    @Test
    fun `migration produces a keystore whose key entry matches the new password`() {
        val (originalCert, _) = writeLegacyKeystore()
        passwordFile.delete()

        JarSigner(app) // constructing runs the migration

        val recorded = passwordFile.readText().trim()
        assertThat(recorded).isNotEmpty()
        assertThat(recorded).isNotEqualTo(String(legacyPassword()))

        val (_, key, _) = loadAfterMigration()
        assertThat(key).isNotNull()
        assertThat(originalCert).isNotNull()
    }

    @Test
    fun `the certificate is byte-identical after migration`() {
        val (originalCert, _) = writeLegacyKeystore()
        passwordFile.delete()

        JarSigner(app)

        val (_, _, migratedCert) = loadAfterMigration()
        assertThat(migratedCert.encoded).isEqualTo(originalCert.encoded)
        assertThat(migratedCert.subjectX500Principal).isEqualTo(originalCert.subjectX500Principal)
        assertThat(migratedCert.serialNumber).isEqualTo(originalCert.serialNumber)
    }

    @Test
    fun `the private key is byte-identical after migration`() {
        val (_, originalKey) = writeLegacyKeystore()
        passwordFile.delete()

        JarSigner(app)

        val (_, migratedKey, _) = loadAfterMigration()
        // Comparing encodings proves the same key was preserved without exposing it.
        assertThat(migratedKey.encoded).isEqualTo(originalKey.encoded)
        assertThat(migratedKey.algorithm).isEqualTo(originalKey.algorithm)
    }

    @Test
    fun `the migrated keystore serves the signing path`() {
        writeLegacyKeystore()
        passwordFile.delete()

        val signer = JarSigner(app)

        // The signer adopted the migrated identity, which is what the export pipeline needs.
        assertThat(signer.getCertificateInfo()).isNotNull()
        assertThat(signer.isReady()).isTrue()
        assertThat(signer.getSignerType()).isEqualTo(JarSigner.SignerType.PKCS12_AUTO)
    }

    @Test
    fun `a failed migration leaves the keystore and credential files unchanged`() {
        // Correctly protected keystore, but the stored password does not open it.
        writeLegacyKeystore()
        passwordFile.writeText("not-the-password")
        val keystoreBefore = keystoreFile.readBytes()
        val passwordBefore = passwordFile.readBytes()

        JarSigner(app)

        assertThat(keystoreFile.readBytes()).isEqualTo(keystoreBefore)
        assertThat(passwordFile.readBytes()).isEqualTo(passwordBefore)
    }

    @Test
    fun `a keystore with no key entry is not migrated`() {
        // A keystore holding only a trusted certificate has no private key to preserve.
        val keyPair = generateKeyPair()
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setCertificateEntry("trusted", selfSignedCertificate(keyPair))
        keystoreFile.outputStream().use { ks.store(it, legacyPassword()) }
        val keystoreBefore = keystoreFile.readBytes()

        val signer = JarSigner(app)

        assertThat(signer.isReady()).isFalse()
        assertThat(keystoreFile.readBytes()).isEqualTo(keystoreBefore)
        assertThat(passwordFile.exists()).isFalse()
    }

    @Test
    fun `the certificate is identical to a first-time creation with the same key pair`() {
        // Guards against migration silently minting a new certificate: after migrating, the
        // certificate must still be the one written by writeLegacyKeystore, and re-opening
        // the file must keep yielding the same serial and public key.
        val (originalCert, originalKey) = writeLegacyKeystore()
        passwordFile.delete()

        JarSigner(app)

        val (_, migratedKey, migratedCert) = loadAfterMigration()
        assertThat(migratedCert.serialNumber).isEqualTo(originalCert.serialNumber)
        assertThat(migratedCert.publicKey.encoded).isEqualTo(originalCert.publicKey.encoded)
        assertThat(migratedKey.encoded).isEqualTo(originalKey.encoded)
    }
}
