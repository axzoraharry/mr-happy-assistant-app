package com.axzora.mrhappy

import java.net.URI
import java.net.URISyntaxException

/**
 * Pure-Kotlin WebView security rules for origin matching, URL navigation policy,
 * and microphone permission gating. Designed for JVM unit testing.
 */
object WebSecurity {

    enum class UrlLoadDecision {
        ALLOW_IN_WEBVIEW,
        OPEN_EXTERNALLY,
        BLOCK,
    }

    val SAFE_EXTERNAL_SCHEMES: Set<String> = setOf("tel", "mailto", "sms", "geo")

    /**
     * Normalizes a server URL and enforces HTTPS-only.
     * Returns an empty string if the input is blank, malformed, or uses a non-HTTPS scheme.
     */
    fun normalizeServerUrl(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        if (hasUnsafeChars(trimmed)) return ""

        val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val uri = parseStrictUri(candidate) ?: return ""
        if (!uri.scheme.equals("https", ignoreCase = true)) return ""
        if (uri.host.isNullOrBlank()) return ""
        if (hasUserInfo(uri)) return ""
        if (uri.port != -1 && uri.port !in 1..65535) return ""
        return candidate
    }

    /**
     * Strictly compares [candidateUrl] against [trustedServerUrl] on HTTPS scheme,
     * host (case-insensitive), and effective port. Rejects HTTP, opaque origins,
     * userinfo spoofing, and subdomains/foreign hosts.
     */
    fun isTrustedHttpsOrigin(candidateUrl: String?, trustedServerUrl: String?): Boolean {
        if (candidateUrl.isNullOrBlank() || trustedServerUrl.isNullOrBlank()) return false
        val candTrimmed = candidateUrl.trim()
        val trustTrimmed = trustedServerUrl.trim()
        if (hasUnsafeChars(candTrimmed) || hasUnsafeChars(trustTrimmed)) return false

        val cand = parseStrictUri(candTrimmed) ?: return false
        val trust = parseStrictUri(trustTrimmed) ?: return false

        if (!cand.scheme.equals("https", ignoreCase = true)) return false
        if (!trust.scheme.equals("https", ignoreCase = true)) return false
        if (hasUserInfo(cand) || hasUserInfo(trust)) return false

        val candHost = cand.host?.takeIf { it.isNotBlank() } ?: return false
        val trustHost = trust.host?.takeIf { it.isNotBlank() } ?: return false
        if (!candHost.equals(trustHost, ignoreCase = true)) return false

        val candPort = effectivePort(cand.scheme, cand.port)
        val trustPort = effectivePort(trust.scheme, trust.port)
        return candPort > 0 && candPort == trustPort
    }

    /**
     * Decides whether a WebView PermissionRequest for audio capture may be granted.
     * Both the requesting frame origin and the current main-frame URL must match the
     * trusted HTTPS server origin (exact scheme, host, and port).
     */
    fun canGrantAudioCapture(
        requestOrigin: String?,
        mainFrameUrl: String?,
        trustedServerUrl: String?,
        requestedResources: Collection<String>,
        audioCaptureResource: String,
    ): Boolean {
        if (audioCaptureResource !in requestedResources) return false
        if (!isTrustedHttpsOrigin(requestOrigin, trustedServerUrl)) return false
        if (!isTrustedHttpsOrigin(mainFrameUrl, trustedServerUrl)) return false
        return true
    }

    /**
     * Determines how WebViewClient.shouldOverrideUrlLoading should handle a navigation.
     *
     * - Same trusted HTTPS origin: allowed inside WebView.
     * - Foreign HTTPS on main frame: open externally (never fall back to WebView).
     * - Foreign HTTP on main frame with user gesture: open externally (never in WebView).
     * - Safe external schemes (tel, mailto, sms, geo): only on main frame WITH user gesture.
     * - Subframe foreign URLs and all other schemes (file, content, intent, javascript, etc.): BLOCK.
     */
    fun decideUrlLoad(
        url: String?,
        trustedServerUrl: String?,
        isForMainFrame: Boolean,
        hasGesture: Boolean,
    ): UrlLoadDecision {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty() || hasControlChars(trimmed)) return UrlLoadDecision.BLOCK

        val uri = parseStrictUri(trimmed) ?: return UrlLoadDecision.BLOCK
        val scheme = uri.scheme?.lowercase() ?: return UrlLoadDecision.BLOCK

        return when (scheme) {
            "https" -> {
                if (isTrustedHttpsOrigin(trimmed, trustedServerUrl)) {
                    UrlLoadDecision.ALLOW_IN_WEBVIEW
                } else if (isForMainFrame) {
                    UrlLoadDecision.OPEN_EXTERNALLY
                } else {
                    UrlLoadDecision.BLOCK
                }
            }
            "http" -> {
                if (isForMainFrame && hasGesture) {
                    UrlLoadDecision.OPEN_EXTERNALLY
                } else {
                    UrlLoadDecision.BLOCK
                }
            }
            in SAFE_EXTERNAL_SCHEMES -> {
                if (isForMainFrame && hasGesture) {
                    UrlLoadDecision.OPEN_EXTERNALLY
                } else {
                    UrlLoadDecision.BLOCK
                }
            }
            else -> UrlLoadDecision.BLOCK
        }
    }

    private fun effectivePort(scheme: String?, port: Int): Int {
        if (port in 1..65535) return port
        if (port != -1) return -1
        return when (scheme?.lowercase()) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
    }

    private fun hasControlChars(s: String): Boolean = s.any { it.isISOControl() }

    private fun hasUnsafeChars(s: String): Boolean =
        s.any { it.isISOControl() || it.isWhitespace() || it == '\\' }

    private fun hasUserInfo(uri: URI): Boolean =
        uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true

    private fun parseStrictUri(raw: String): URI? = try {
        URI(raw)
    } catch (_: URISyntaxException) {
        null
    }
}
