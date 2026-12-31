package com.axzora.mrhappy

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.security.MessageDigest

/**
 * Pure-Kotlin OTA manifest & download security invariants:
 * - HTTPS-only with strict GitHub host allowlist on initial URLs and every redirect hop
 * - Mandatory 64-hex SHA-256 verification (fail closed)
 * - Bounded manifest (256 KB) and APK (150 MB) stream reads
 * - Downloaded APK packageName & signing certificate SHA-256 matching
 */
object OtaSecurity {

    val ALLOWED_OTA_HOSTS: Set<String> = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "raw.githubusercontent.com",
    )

    const val MAX_MANIFEST_BYTES: Int = 256 * 1024
    const val MIN_APK_BYTES: Long = 50_000L
    const val MAX_APK_BYTES: Long = 150L * 1024L * 1024L
    const val MAX_REDIRECTS: Int = 8

    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

    data class UpdateManifest(
        val latestVersionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val serverUrl: String,
        val notes: String,
        val sha256: String?,
    )

    data class DownloadResult(
        val bytesWritten: Long,
        val sha256: String,
    )

    fun normalizeSha256(raw: String?): String? {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (SHA256_REGEX.matches(candidate)) candidate else null
    }

    fun isValidSha256(raw: String?): Boolean = normalizeSha256(raw) != null

    /**
     * Returns true iff [rawUrl] is an HTTPS URL on one of [ALLOWED_OTA_HOSTS] with
     * default HTTPS port (-1 or 443) and no userinfo or unsafe characters.
     */
    fun isAllowedOtaUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (trimmed.any { it.isISOControl() || it.isWhitespace() || it == '\\' }) return false

        val uri = try {
            URI(trimmed)
        } catch (_: URISyntaxException) {
            return false
        }

        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) return false
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return false
        if (host !in ALLOWED_OTA_HOSTS) return false
        if (uri.port != -1 && uri.port != 443) return false
        return true
    }

    /**
     * Resolves an HTTP redirect [locationHeader] relative to [currentUrl] and enforces
     * that both the current URL and resolved target satisfy [isAllowedOtaUrl].
     */
    fun resolveAndValidateRedirect(currentUrl: String, locationHeader: String?): String {
        if (!isAllowedOtaUrl(currentUrl)) {
            throw SecurityException("Disallowed OTA base URL")
        }
        val loc = locationHeader?.trim().orEmpty()
        if (loc.isEmpty() || loc.any { it.isISOControl() || it == '\\' }) {
            throw SecurityException("Redirect missing valid Location header")
        }
        val resolved = try {
            URL(URL(currentUrl), loc).toString()
        } catch (e: Exception) {
            throw SecurityException("Malformed redirect Location header", e)
        }
        if (!isAllowedOtaUrl(resolved)) {
            throw SecurityException("Disallowed OTA redirect target")
        }
        return resolved
    }

    /**
     * Parses a manifest JSON object into [UpdateManifest] using a strict pure-Kotlin JSON parser.
     * Non-HTTPS serverUrl becomes empty; missing or malformed sha256 becomes null.
     * Throws [IllegalArgumentException] on malformed JSON.
     */
    fun parseManifestJson(json: String): UpdateManifest {
        val map = JsonObjectParser(json).parseRootObject()
        val versionCode = when (val v = map["latestVersionCode"]) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull() ?: 0
            else -> 0
        }
        return UpdateManifest(
            latestVersionCode = versionCode,
            versionName = (map["versionName"] as? String)?.trim().orEmpty(),
            apkUrl = (map["apkUrl"] as? String)?.trim().orEmpty(),
            serverUrl = WebSecurity.normalizeServerUrl(map["serverUrl"] as? String),
            notes = (map["notes"] as? String)?.trim().orEmpty(),
            sha256 = normalizeSha256(map["sha256"] as? String),
        )
    }

    /**
     * Validates an [UpdateManifest] before prompting or downloading an OTA APK.
     * Fails closed if version is not newer, apkUrl is not an allowlisted HTTPS URL,
     * or sha256 is missing/malformed. Returns null when valid, or an error description.
     */
    fun validateUpdateForInstall(manifest: UpdateManifest, installedVersionCode: Int): String? {
        if (manifest.latestVersionCode <= installedVersionCode) {
            return "No newer version available"
        }
        if (!isAllowedOtaUrl(manifest.apkUrl)) {
            return "Update URL is not an allowed HTTPS release host"
        }
        if (normalizeSha256(manifest.sha256) == null) {
            return "Update manifest is missing a valid SHA-256 checksum"
        }
        return null
    }

    /**
     * Reads UTF-8 text from [input], enforcing a hard upper limit of [maxBytes].
     */
    fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_MANIFEST_BYTES): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("Response exceeds maximum allowed size ($maxBytes bytes)")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /**
     * Streams [input] into [output] while computing SHA-256 and enforcing [maxBytes].
     */
    fun copyBoundedWithSha256(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long = MAX_APK_BYTES,
    ): DownloadResult {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("Download exceeds maximum allowed size ($maxBytes bytes)")
            }
            md.update(buf, 0, n)
            output.write(buf, 0, n)
        }
        return DownloadResult(total, bytesToHex(md.digest()))
    }

    fun sha256Hex(bytes: ByteArray): String =
        bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return bytesToHex(md.digest())
    }

    /**
     * Verifies downloaded APK packageName and signing certificate SHA-256 digests
     * against the currently installed application. Returns null if valid, or an error message.
     */
    fun verifyArchiveMetadata(
        expectedPackageName: String,
        archivePackageName: String?,
        installedCertDigests: Set<String>,
        archiveCertDigests: Set<String>,
    ): String? {
        if (archivePackageName.isNullOrBlank() || archivePackageName != expectedPackageName) {
            return "Downloaded APK package mismatch (expected $expectedPackageName, got ${archivePackageName ?: "unknown"})"
        }
        if (installedCertDigests.isEmpty() || archiveCertDigests.isEmpty()) {
            return "Could not read APK signing certificates"
        }
        val normalizedInstalled = installedCertDigests.mapNotNull { normalizeSha256(it) }.toSet()
        val normalizedArchive = archiveCertDigests.mapNotNull { normalizeSha256(it) }.toSet()
        if (normalizedInstalled.size != installedCertDigests.size ||
            normalizedArchive.size != archiveCertDigests.size
        ) {
            return "Malformed signing certificate digest"
        }
        if (normalizedInstalled != normalizedArchive) {
            return "Downloaded APK signing certificate does not match installed app"
        }
        return null
    }

    /**
     * Confines a persisted APK path inside the expected updates cache directory.
     */
    fun isFileInsideDirectory(file: File, directory: File): Boolean = try {
        val dirPath = directory.canonicalPath
        val filePath = file.canonicalPath
        filePath.startsWith(dirPath + File.separator)
    } catch (_: IOException) {
        false
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    /**
     * Minimal, strict RFC 8259 JSON parser (no external dependencies) so manifest parsing
     * behaves identically on Android and JVM unit tests.
     */
    private class JsonObjectParser(private val src: String) {
        private var pos = 0

        fun parseRootObject(): Map<String, Any?> {
            skipWhitespace()
            val obj = parseObject(depth = 0)
            skipWhitespace()
            if (pos != src.length) {
                throw IllegalArgumentException("Unexpected trailing JSON content at index $pos")
            }
            return obj
        }

        private fun parseValue(depth: Int): Any? {
            if (depth > 32) throw IllegalArgumentException("JSON nesting too deep")
            skipWhitespace()
            if (pos >= src.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (src[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected character '${src[pos]}' at index $pos")
            }
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') throw IllegalArgumentException("Expected string key at index $pos")
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue(depth)
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue(depth))
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape sequence")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) {
                                    throw IllegalArgumentException("Incomplete unicode escape at index $pos")
                                }
                                val hex = src.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw IllegalArgumentException("Invalid unicode escape \\u$hex")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc' at index ${pos - 1}")
                        }
                    }
                    else -> {
                        if (c.code < 0x20) {
                            throw IllegalArgumentException("Unescaped control character in string at index ${pos - 1}")
                        }
                        sb.append(c)
                    }
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek() == '-') pos++
            if (pos >= src.length || src[pos] !in '0'..'9') {
                throw IllegalArgumentException("Invalid number at index $start")
            }
            if (src[pos] == '0') {
                pos++
            } else {
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                pos++
                if (pos >= src.length || src[pos] !in '0'..'9') {
                    throw IllegalArgumentException("Invalid fractional number at index $start")
                }
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                pos++
                if (peek() == '+' || peek() == '-') pos++
                if (pos >= src.length || src[pos] !in '0'..'9') {
                    throw IllegalArgumentException("Invalid exponent at index $start")
                }
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw IllegalArgumentException("Invalid float: $token")
            } else {
                token.toLongOrNull() ?: throw IllegalArgumentException("Invalid integer: $token")
            }
        }

        private fun <T> parseLiteral(expected: String, value: T): T {
            if (!src.startsWith(expected, pos)) {
                throw IllegalArgumentException("Expected '$expected' at index $pos")
            }
            pos += expected.length
            return value
        }

        private fun expect(ch: Char) {
            if (pos >= src.length || src[pos] != ch) {
                throw IllegalArgumentException("Expected '$ch' at index $pos")
            }
            pos++
        }

        private fun peek(): Char? = if (pos < src.length) src[pos] else null

        private fun skipWhitespace() {
            while (pos < src.length && src[pos] in charArrayOf(' ', '\t', '\r', '\n')) {
                pos++
            }
        }
    }
}
