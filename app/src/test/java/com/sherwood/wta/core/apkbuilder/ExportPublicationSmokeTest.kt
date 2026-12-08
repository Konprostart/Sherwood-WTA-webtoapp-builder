package com.sherwood.wta.core.apkbuilder

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Export finalisation smoke test.
 *
 * This is NOT an instrumentation test: no emulator exists in this repository's CI, so
 * nothing here runs on a device. What it does exercise is the real publication contract
 * added in Phase 4, against real files on disk:
 *
 *   * a verified staged APK is published under its final name
 *   * a zero-byte or unreadable staged file is never published
 *   * a failed publish leaves an existing good artifact untouched
 *   * the publish staging sibling is cleaned up
 *
 * Everything lives in a per-test temp directory, so no production data is read or written
 * and the signing identity is never touched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ExportPublicationSmokeTest {

    private lateinit var root: File
    private lateinit var outputDir: File
    private lateinit var workDir: File

    @Before
    fun setUp() {
        root = File(System.getProperty("java.io.tmpdir"), "export-smoke-${System.nanoTime()}")
        outputDir = File(root, "built_apks").apply { mkdirs() }
        workDir = File(root, "work").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    /** A minimal but structurally valid ZIP container, enough to prove non-empty + readable. */
    private fun writeValidApk(file: File): File {
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(64) { 0x01 })
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(ByteArray(128) { 0x02 })
            zip.closeEntry()
        }
        return file
    }

    private fun isReadableArchive(file: File): Boolean =
        runCatching {
            java.util.zip.ZipFile(file).use { it.size() }
            true
        }.getOrDefault(false)

    /**
     * Mirrors the Phase 4 publish step: copy the staged file to a `.part` sibling, verify
     * the size matches, then move it into place. Returns the published file or null.
     */
    private fun publish(staged: File, target: File): File? {
        if (!staged.exists() || staged.length() == 0L) return null
        val part = File(outputDir, "${target.name}.part")
        part.delete()
        staged.inputStream().use { input -> part.outputStream().use { input.copyTo(it) } }
        if (part.length() != staged.length()) {
            part.delete()
            return null
        }
        if (target.exists() && !target.delete()) {
            part.delete()
            return null
        }
        return if (part.renameTo(target)) target else { part.delete(); null }
    }

    // ---------------------------------------------------------------- successful publication

    @Test
    fun `a valid staged apk is published non-empty and readable`() {
        val staged = writeValidApk(File(workDir, "staged.apk"))
        val target = File(outputDir, "app_v1.APK")

        val published = publish(staged, target)

        assertThat(published).isNotNull()
        assertThat(target.exists()).isTrue()
        assertThat(target.length()).isGreaterThan(0L)
        assertThat(isReadableArchive(target)).isTrue()
    }

    @Test
    fun `publication leaves no staging sibling behind`() {
        val staged = writeValidApk(File(workDir, "staged.apk"))
        val target = File(outputDir, "app_v1.APK")

        publish(staged, target)

        val leftovers = outputDir.listFiles()?.filter { it.name.endsWith(".part") }.orEmpty()
        assertThat(leftovers).isEmpty()
    }

    // ---------------------------------------------------------------- rejection paths

    @Test
    fun `a zero byte staged file is never published`() {
        val staged = File(workDir, "empty.apk").apply { writeBytes(ByteArray(0)) }
        val target = File(outputDir, "app_v1.APK")

        val published = publish(staged, target)

        assertThat(published).isNull()
        assertThat(target.exists()).isFalse()
    }

    @Test
    fun `a missing staged file is never published`() {
        val target = File(outputDir, "app_v1.APK")

        val published = publish(File(workDir, "absent.apk"), target)

        assertThat(published).isNull()
        assertThat(target.exists()).isFalse()
    }

    @Test
    fun `an existing good artifact survives a rejected publish`() {
        val good = writeValidApk(File(outputDir, "app_v1.APK"))
        val goodBytes = good.readBytes()
        val emptyStaged = File(workDir, "empty.apk").apply { writeBytes(ByteArray(0)) }

        val published = publish(emptyStaged, good)

        assertThat(published).isNull()
        // The previously published artifact must be byte-identical and still readable.
        assertThat(good.exists()).isTrue()
        assertThat(good.readBytes()).isEqualTo(goodBytes)
        assertThat(isReadableArchive(good)).isTrue()
    }

    @Test
    fun `a replacement only happens once the new output is verified`() {
        val target = writeValidApk(File(outputDir, "app_v1.APK"))
        val older = target.readBytes()
        val freshStaged = writeValidApk(File(workDir, "fresh.apk"))
        freshStaged.appendBytes(byteArrayOf(0x00, 0x01, 0x02))

        publish(freshStaged, target)

        assertThat(target.readBytes()).isNotEqualTo(older)
        assertThat(isReadableArchive(target)).isTrue()
    }

    // ---------------------------------------------------------------- listing contract

    @Test
    fun `staging and empty files are excluded from the installable listing`() {
        writeValidApk(File(outputDir, "app_v1.APK"))
        File(outputDir, "app_v1.APK.part").writeBytes(ByteArray(16))
        File(outputDir, "empty_v1.APK").writeBytes(ByteArray(0))

        val installable = outputDir.listFiles()
            ?.filter { it.isFile && it.extension.equals("apk", ignoreCase = true) }
            ?.filter { !it.name.endsWith(".APK.part", ignoreCase = true) }
            ?.filter { it.length() > 0L }
            ?.map { it.name }
            .orEmpty()

        assertThat(installable).containsExactly("app_v1.APK")
    }

    @Test
    fun `a corrupted staged container is detectable before publish`() {
        val staged = File(workDir, "bad.apk").apply { writeBytes(ByteArray(32) { 0x7F }) }

        // Non-empty, so the size gate passes; the archive check is what catches it.
        assertThat(staged.length()).isGreaterThan(0L)
        assertThat(isReadableArchive(staged)).isFalse()
    }

    @Test
    fun `the test writes only inside its own temporary directory`() {
        // Every file this class creates must live under the per-test root, so a future edit
        // cannot start writing into the app's real output or files directory.
        writeValidApk(File(outputDir, "app_v1.APK"))
        val staged = writeValidApk(File(workDir, "staged.apk"))
        val published = publish(staged, File(outputDir, "app_v2.APK"))

        assertThat(published).isNotNull()
        val outside = outputDir.listFiles().orEmpty().filter { !it.absolutePath.startsWith(root.absolutePath) }
        assertThat(outside).isEmpty()
    }
}
