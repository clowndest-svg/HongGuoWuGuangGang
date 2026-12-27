// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.jar.JarFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Api21CompatTest {
    private fun locateCoreMainSources(): File {
        val candidates = listOf(
            File("src/main/kotlin"),
            File("core/src/main/kotlin"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Unable to locate core/src/main/kotlin from ${File(".").absolutePath}")
    }

    @Test
    fun base64UrlNoPadMatchesJvmUrlEncoderAcrossLengthsAndEdgeBytes() {
        val random = SecureRandom()
        val samples = mutableListOf<ByteArray>(
            byteArrayOf(),
            byteArrayOf(0xFB.toByte(), 0xFF.toByte()),
            byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0xFE.toByte()),
            ByteArray(18).also(random::nextBytes),
        )
        for (len in 1..64) {
            samples += ByteArray(len) { (it * 37 + 0xFB).toByte() }
        }
        val jvmEncoder = Base64.getUrlEncoder().withoutPadding()
        for (sample in samples) {
            val encoded = sample.base64UrlNoPad()
            assertEquals("length=${sample.size}", jvmEncoder.encodeToString(sample), encoded)
            assertFalse("padding leaked", '=' in encoded)
            assertFalse("'+' leaked", '+' in encoded)
            assertFalse("'/' leaked", '/' in encoded)
            assertArrayEquals(sample, decode64(encoded))
        }
    }

    @Test
    fun signerDefaultProcessNonceWorksWithoutJavaUtilBase64ForV4AndV5() {
        val nonceField = Signer::class.java.getDeclaredField("processNonce").apply { isAccessible = true }
        val urlSafe24 = Regex("^[A-Za-z0-9_-]{24}$")
        for (mobileV5 in listOf(false, true)) {
            val first = Signer(clock = { 1_800_000_000_000L }, mobileV5 = mobileV5)
            val second = Signer(clock = { 1_800_000_000_000L }, mobileV5 = mobileV5)
            val nonce1 = nonceField.get(first) as String
            val nonce2 = nonceField.get(second) as String
            assertTrue("invalid nonce format ($mobileV5): $nonce1", urlSafe24.matches(nonce1))
            assertTrue("invalid nonce format ($mobileV5): $nonce2", urlSafe24.matches(nonce2))
            assertNotEquals("nonces should be freshly random", nonce1, nonce2)

            val signed = first.signPlayback(
                base = "https://example.test/model",
                values = VendorConstants.device,
                body = null,
                now = 1_800_000_000_000L,
            )
            assertEquals("1800000000", signed.headers["x-khronos"])
            assertTrue(signed.headers["x-medusa"]?.isNotBlank() == true)
            assertTrue(signed.headers["x-helios"]?.isNotBlank() == true)
            if (!mobileV5) {
                assertTrue(signed.headers["x-gorgon"]?.isNotBlank() == true)
            }
        }
    }

    @Test
    fun coreMainSourcesAndBytecodeDoNotReferenceJavaUtilBase64OrRemoveIf() {
        val sourceRoot = locateCoreMainSources()
        val ktFiles = sourceRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("expected core main Kotlin sources", ktFiles.isNotEmpty())
        val base64Violations = mutableListOf<String>()
        val removeIfViolations = mutableListOf<String>()
        for (file in ktFiles) {
            val text = file.readText(Charsets.UTF_8)
            if ("java.util.Base64" in text) base64Violations += file.path
            if (".removeIf" in text) removeIfViolations += file.path
        }
        assertEquals("java.util.Base64 forbidden in core/src/main (API 21-25 crash)", emptyList<String>(), base64Violations)
        assertEquals("Collection.removeIf forbidden in core/src/main (API 21-23 compat)", emptyList<String>(), removeIfViolations)

        val codeLocation = Signer::class.java.protectionDomain?.codeSource?.location
        if (codeLocation != null) {
            val target = File(codeLocation.toURI())
            val bytecodeViolations = mutableListOf<String>()
            if (target.isDirectory) {
                target.walkTopDown()
                    .filter { it.isFile && it.extension == "class" }
                    .forEach { classFile ->
                        val raw = classFile.readBytes().toString(Charsets.ISO_8859_1)
                        if ("java/util/Base64" in raw) bytecodeViolations += classFile.path
                    }
            } else if (target.isFile && target.extension == "jar") {
                JarFile(target).use { jar ->
                    val entries = jar.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (!entry.isDirectory && entry.name.endsWith(".class")) {
                            val raw = jar.getInputStream(entry).use { it.readBytes().toString(Charsets.ISO_8859_1) }
                            if ("java/util/Base64" in raw) bytecodeViolations += entry.name
                        }
                    }
                }
            }
            assertEquals("java/util/Base64 found in compiled :core bytecode", emptyList<String>(), bytecodeViolations)
        }
    }
}
