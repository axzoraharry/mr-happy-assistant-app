package com.axzora.mrhappy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class OtaSecurityTest {

    private val validSha = "4732fbc8225b83f92303d3ed9114150ec81880cd5be05d604f5e4ff0c3750583"
    private val validApkUrl = "https://github.com/axzoraharry/mr-happy-assistant-app/releases/download/v2.1.10/MrHappy-offline-v2.1.10.apk"

    // ---------------------------------------------------------------- URL & host allowlist

    @Test
    fun allowedOtaUrls_acceptAllAllowlistedHttpsHosts() {
        val allowed = listOf(
            "https://github.com/axzoraharry/mr-happy-assistant-app/releases/download/v1.0/app.apk",
            "https://github.com:443/axzoraharry/mr-happy-assistant-app/releases/latest/download/latest.json",
            "https://objects.githubusercontent.com/github-production-release-asset-2e65be/123/app.apk?X-Amz-Signature=abc",
            "https://release-assets.githubusercontent.com/github-production-release-asset/456/app.apk",
            "https://raw.githubusercontent.com/axzoraharry/mr-happy-assistant-app/main/latest.json",
            "HTTPS://GITHUB.COM/axzoraharry/mr-happy-assistant-app/releases/download/v1/a.apk",
        )
        for (url in allowed) {
            assertTrue("Expected allowed OTA URL: $url", OtaSecurity.isAllowedOtaUrl(url))
        }
    }

    @Test
    fun allowedOtaUrls_rejectCleartextForeignAndSpoofedUrls() {
        val rejected = listOf(
            null,
            "",
            "   ",
            "http://github.com/axzoraharry/mr-happy-assistant-app/releases/download/v1/a.apk",
            "http://raw.githubusercontent.com/axzoraharry/mr-happy-assistant-app/main/latest.json",
            "https://evil.com/MrHappy.apk",
            "https://github.com.evil.com/MrHappy.apk",
            "https://evil-github.com/MrHappy.apk",
            "https://sub.github.com/MrHappy.apk",
            "https://github.com@evil.com/MrHappy.apk",
            "https://user:pass@github.com/MrHappy.apk",
            "https://github.com:8443/MrHappy.apk",
            "https://github.com\\@evil.com/MrHappy.apk",
            "file:///sdcard/evil.apk",
            "javascript:alert(1)",
        )
        for (url in rejected) {
            assertFalse("Expected rejected OTA URL: $url", OtaSecurity.isAllowedOtaUrl(url))
        }
    }

    // ---------------------------------------------------------------- redirect validation

    @Test
    fun redirectValidation_allowsHttpsAllowlistedTargetsAndRelativePaths() {
        val next1 = OtaSecurity.resolveAndValidateRedirect(
            validApkUrl,
            "https://objects.githubusercontent.com/github-production-release-asset/abc.apk?sig=1",
        )
        assertTrue(next1.startsWith("https://objects.githubusercontent.com/"))

        val next2 = OtaSecurity.resolveAndValidateRedirect(
            validApkUrl,
            "/axzoraharry/mr-happy-assistant-app/releases/download/v2.1.11/app.apk",
        )
        assertEquals(
            "https://github.com/axzoraharry/mr-happy-assistant-app/releases/download/v2.1.11/app.apk",
            next2,
        )
    }

    @Test
    fun redirectValidation_blocksCleartextDowngradeAndForeignHosts() {
        val badLocations = listOf(
            null,
            "",
            "http://objects.githubusercontent.com/downgraded.apk",
            "http://github.com/downgraded.apk",
            "https://evil.example/trojan.apk",
            "https://objects.githubusercontent.com.evil.example/trojan.apk",
            "https://github.com@evil.example/trojan.apk",
            "https://objects.githubusercontent.com:8443/weirdport.apk",
        )
        for (loc in badLocations) {
            try {
                OtaSecurity.resolveAndValidateRedirect(validApkUrl, loc)
                fail("Expected SecurityException for redirect Location=$loc")
            } catch (_: SecurityException) {
                // expected
            }
        }
    }

    // ---------------------------------------------------------------- SHA-256 & manifest validation

    @Test
    fun sha256Validation_requiresExact64HexAndNormalizesLowercase() {
        assertEquals(validSha, OtaSecurity.normalizeSha256(validSha.uppercase()))
        assertEquals(validSha, OtaSecurity.normalizeSha256("  $validSha  "))
        assertTrue(OtaSecurity.isValidSha256(validSha))

        val invalid = listOf(
            null,
            "",
            "   ",
            validSha.dropLast(1), // 63 hex
            validSha + "a", // 65 hex
            "z".repeat(64), // non-hex
            "4732fbc8...", // truncated
        )
        for (bad in invalid) {
            assertNull("Expected null for invalid sha256: $bad", OtaSecurity.normalizeSha256(bad))
            assertFalse("Expected invalid sha256: $bad", OtaSecurity.isValidSha256(bad))
        }
    }

    @Test
    fun validateUpdateForInstall_failsClosedOnMissingShaOrBadUrlOrOldVersion() {
        val valid = OtaSecurity.UpdateManifest(
            latestVersionCode = 17,
            versionName = "2.1.10-offline",
            apkUrl = validApkUrl,
            serverUrl = "https://example.ngrok-free.dev/ultron",
            notes = "Release notes",
            sha256 = validSha,
        )
        assertNull(OtaSecurity.validateUpdateForInstall(valid, installedVersionCode = 2))

        // Same or lower version code rejected
        assertNotNull(OtaSecurity.validateUpdateForInstall(valid, installedVersionCode = 17))
        assertNotNull(OtaSecurity.validateUpdateForInstall(valid, installedVersionCode = 18))

        // Missing or blank sha256 MUST fail closed
        assertNotNull(OtaSecurity.validateUpdateForInstall(valid.copy(sha256 = null), installedVersionCode = 2))
        assertNotNull(OtaSecurity.validateUpdateForInstall(valid.copy(sha256 = ""), installedVersionCode = 2))
        assertNotNull(OtaSecurity.validateUpdateForInstall(valid.copy(sha256 = "not-a-sha"), installedVersionCode = 2))

        // Cleartext or untrusted host MUST fail closed
        assertNotNull(
            OtaSecurity.validateUpdateForInstall(
                valid.copy(apkUrl = "http://github.com/axzoraharry/mr-happy-assistant-app/a.apk"),
                installedVersionCode = 2,
            ),
        )
        assertNotNull(
            OtaSecurity.validateUpdateForInstall(
                valid.copy(apkUrl = "https://evil.com/a.apk"),
                installedVersionCode = 2,
            ),
        )
    }

    @Test
    fun parseManifestJson_parsesValidAndSanitizesUnsafeFields() {
        val json = """
            {
              "latestVersionCode": 17,
              "versionName": "2.1.10-offline",
              "apkUrl": "$validApkUrl",
              "serverUrl": "https://unarrested-semilunated-verdell.ngrok-free.dev/ultron",
              "notes": "Offline voice",
              "sha256": "${validSha.uppercase()}"
            }
        """.trimIndent()
        val m = OtaSecurity.parseManifestJson(json)
        assertEquals(17, m.latestVersionCode)
        assertEquals("2.1.10-offline", m.versionName)
        assertEquals(validApkUrl, m.apkUrl)
        assertEquals("https://unarrested-semilunated-verdell.ngrok-free.dev/ultron", m.serverUrl)
        assertEquals("Offline voice", m.notes)
        assertEquals(validSha, m.sha256)
        assertNull(OtaSecurity.validateUpdateForInstall(m, installedVersionCode = 2))

        // Planted bad manifest: cleartext serverUrl + blank sha256
        val badJson = """
            {
              "latestVersionCode": 99,
              "versionName": "9.9",
              "apkUrl": "$validApkUrl",
              "serverUrl": "http://mitm.example/ultron",
              "sha256": ""
            }
        """.trimIndent()
        val bad = OtaSecurity.parseManifestJson(badJson)
        assertEquals("", bad.serverUrl)
        assertNull(bad.sha256)
        assertNotNull(OtaSecurity.validateUpdateForInstall(bad, installedVersionCode = 2))
    }

    @Test
    fun parseManifestJson_rejectsMalformedJsonAndHandlesEscapes() {
        val withEscapes = """
            {
              "latestVersionCode": 18,
              "versionName": "2.2.0",
              "apkUrl": "$validApkUrl",
              "serverUrl": "https://example.ngrok-free.dev/ultron",
              "notes": "Line 1\n\"Quoted\" \\ \u0041",
              "extra": {"nested": [1, true, null, false]},
              "sha256": "$validSha"
            }
        """.trimIndent()
        val parsed = OtaSecurity.parseManifestJson(withEscapes)
        assertEquals(18, parsed.latestVersionCode)
        assertEquals("Line 1\n\"Quoted\" \\ A", parsed.notes)

        val malformed = listOf(
            "",
            "<html>502 Bad Gateway</html>",
            "[]",
            "{\"latestVersionCode\": 17",
            "{\"latestVersionCode\": 17} trailing",
            "{\"notes\": \"unterminated}",
        )
        for (input in malformed) {
            try {
                OtaSecurity.parseManifestJson(input)
                fail("Expected IllegalArgumentException for malformed JSON: $input")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    // ---------------------------------------------------------------- bounded I/O & hashing

    @Test
    fun readBoundedUtf8_enforcesSizeCap() {
        val exact = "a".repeat(128)
        assertEquals(exact, OtaSecurity.readBoundedUtf8(ByteArrayInputStream(exact.toByteArray()), maxBytes = 128))

        val tooBig = "a".repeat(129)
        try {
            OtaSecurity.readBoundedUtf8(ByteArrayInputStream(tooBig.toByteArray()), maxBytes = 128)
            fail("Expected IOException when exceeding maxBytes")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun copyBoundedWithSha256_computesDigestAndEnforcesLimit() {
        val payload = "hello mr happy".toByteArray()
        val out = ByteArrayOutputStream()
        val res = OtaSecurity.copyBoundedWithSha256(ByteArrayInputStream(payload), out, maxBytes = 1024)
        assertEquals(payload.size.toLong(), res.bytesWritten)
        assertEquals(OtaSecurity.sha256Hex(payload), res.sha256)
        assertEquals("hello mr happy", out.toString(Charsets.UTF_8.name()))

        try {
            OtaSecurity.copyBoundedWithSha256(
                ByteArrayInputStream(ByteArray(2048)),
                ByteArrayOutputStream(),
                maxBytes = 1024,
            )
            fail("Expected IOException when APK stream exceeds maxBytes")
        } catch (_: IOException) {
            // expected
        }
    }

    // ---------------------------------------------------------------- APK package & signing cert verification

    @Test
    fun verifyArchiveMetadata_acceptsMatchingPackageAndSigner() {
        val certA = "a".repeat(64)
        assertNull(
            OtaSecurity.verifyArchiveMetadata(
                expectedPackageName = "com.axzora.mrhappy",
                archivePackageName = "com.axzora.mrhappy",
                installedCertDigests = setOf(certA),
                archiveCertDigests = setOf(certA.uppercase()),
            ),
        )
    }

    @Test
    fun verifyArchiveMetadata_rejectsMismatchedPackageOrCertOrEmptySigners() {
        val certA = "a".repeat(64)
        val certB = "b".repeat(64)

        // Wrong packageName (third-party APK attack)
        assertNotNull(
            OtaSecurity.verifyArchiveMetadata(
                expectedPackageName = "com.axzora.mrhappy",
                archivePackageName = "com.evil.trojan",
                installedCertDigests = setOf(certA),
                archiveCertDigests = setOf(certA),
            ),
        )

        // Missing packageName
        assertNotNull(
            OtaSecurity.verifyArchiveMetadata(
                expectedPackageName = "com.axzora.mrhappy",
                archivePackageName = null,
                installedCertDigests = setOf(certA),
                archiveCertDigests = setOf(certA),
            ),
        )

        // Wrong signing cert
        assertNotNull(
            OtaSecurity.verifyArchiveMetadata(
                expectedPackageName = "com.axzora.mrhappy",
                archivePackageName = "com.axzora.mrhappy",
                installedCertDigests = setOf(certA),
                archiveCertDigests = setOf(certB),
            ),
        )

        // Empty certs
        assertNotNull(
            OtaSecurity.verifyArchiveMetadata(
                expectedPackageName = "com.axzora.mrhappy",
                archivePackageName = "com.axzora.mrhappy",
                installedCertDigests = emptySet(),
                archiveCertDigests = setOf(certA),
            ),
        )
        assertNotNull(
            OtaSecurity.verifyArchiveMetadata(
                expectedPackageName = "com.axzora.mrhappy",
                archivePackageName = "com.axzora.mrhappy",
                installedCertDigests = setOf(certA),
                archiveCertDigests = emptySet(),
            ),
        )
    }

    @Test
    fun isFileInsideDirectory_blocksPathTraversal() {
        val dir = File("/tmp/mrhappy-test-updates")
        assertTrue(OtaSecurity.isFileInsideDirectory(File(dir, "app.apk"), dir))
        assertFalse(OtaSecurity.isFileInsideDirectory(File(dir, "../evil.apk"), dir))
        assertFalse(OtaSecurity.isFileInsideDirectory(File("/tmp/mrhappy-test-updates-evil/app.apk"), dir))
    }
}
