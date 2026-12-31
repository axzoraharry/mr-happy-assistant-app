package com.axzora.mrhappy

import com.axzora.mrhappy.WebSecurity.UrlLoadDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSecurityTest {

    private val trustedServer = "https://assistant.ngrok-free.dev/ultron"
    private val audioResource = "android.webkit.resource.AUDIO_CAPTURE"
    private val videoResource = "android.webkit.resource.VIDEO_CAPTURE"

    // ---------------------------------------------------------------- server URL normalization

    @Test
    fun normalizeServerUrl_acceptsHttpsAndPrependsHttpsForBareHost() {
        assertEquals(
            "https://assistant.ngrok-free.dev/ultron",
            WebSecurity.normalizeServerUrl("  https://assistant.ngrok-free.dev/ultron  "),
        )
        assertEquals(
            "https://assistant.ngrok-free.dev/ultron",
            WebSecurity.normalizeServerUrl("assistant.ngrok-free.dev/ultron"),
        )
        assertEquals(
            "https://assistant.ngrok-free.dev:8443/ultron",
            WebSecurity.normalizeServerUrl("https://assistant.ngrok-free.dev:8443/ultron"),
        )
    }

    @Test
    fun normalizeServerUrl_rejectsCleartextAndDangerousSchemes() {
        val bad = listOf(
            null,
            "",
            "   ",
            "http://assistant.ngrok-free.dev/ultron",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "content://com.axzora.mrhappy/secret",
            "https://user@assistant.ngrok-free.dev/ultron",
            "https://assistant.ngrok-free.dev/ultron with space",
            "https://assistant.ngrok-free.dev\\@evil.com/ultron",
        )
        for (url in bad) {
            assertEquals("Expected empty normalized URL for: $url", "", WebSecurity.normalizeServerUrl(url))
        }
    }

    // ---------------------------------------------------------------- origin matching & mic gating

    @Test
    fun isTrustedHttpsOrigin_matchesExactSchemeHostAndPort() {
        assertTrue(WebSecurity.isTrustedHttpsOrigin("https://assistant.ngrok-free.dev", trustedServer))
        assertTrue(WebSecurity.isTrustedHttpsOrigin("https://ASSISTANT.NGROK-FREE.DEV:443/chat", trustedServer))
        assertTrue(
            WebSecurity.isTrustedHttpsOrigin(
                "https://assistant.ngrok-free.dev:8443/voice",
                "https://assistant.ngrok-free.dev:8443/ultron",
            ),
        )

        // Scheme, port, host, subdomain, userinfo, and opaque origin mismatches must all fail
        assertFalse(WebSecurity.isTrustedHttpsOrigin("http://assistant.ngrok-free.dev/ultron", trustedServer))
        assertFalse(WebSecurity.isTrustedHttpsOrigin("https://assistant.ngrok-free.dev:8443/ultron", trustedServer))
        assertFalse(WebSecurity.isTrustedHttpsOrigin("https://sub.assistant.ngrok-free.dev/ultron", trustedServer))
        assertFalse(WebSecurity.isTrustedHttpsOrigin("https://assistant.ngrok-free.dev.evil.com/", trustedServer))
        assertFalse(WebSecurity.isTrustedHttpsOrigin("https://assistant.ngrok-free.dev@evil.com/", trustedServer))
        assertFalse(WebSecurity.isTrustedHttpsOrigin("https://evil.com/", trustedServer))
        assertFalse(WebSecurity.isTrustedHttpsOrigin("about:blank", trustedServer))
        assertFalse(WebSecurity.isTrustedHttpsOrigin("null", trustedServer))
        assertFalse(WebSecurity.isTrustedHttpsOrigin("data:text/html,hi", trustedServer))
        assertFalse(WebSecurity.isTrustedHttpsOrigin(null, trustedServer))
        assertFalse(WebSecurity.isTrustedHttpsOrigin(trustedServer, "http://assistant.ngrok-free.dev/ultron"))
    }

    @Test
    fun canGrantAudioCapture_grantsOnlyTrustedHttpsOriginAndMainFrame() {
        assertTrue(
            WebSecurity.canGrantAudioCapture(
                requestOrigin = "https://assistant.ngrok-free.dev/",
                mainFrameUrl = "https://assistant.ngrok-free.dev/ultron",
                trustedServerUrl = trustedServer,
                requestedResources = listOf(audioResource),
                audioCaptureResource = audioResource,
            ),
        )

        // Third-party iframe attempting silent mic capture -> DENIED
        assertFalse(
            WebSecurity.canGrantAudioCapture(
                requestOrigin = "https://evil-iframe.example/",
                mainFrameUrl = "https://assistant.ngrok-free.dev/ultron",
                trustedServerUrl = trustedServer,
                requestedResources = listOf(audioResource),
                audioCaptureResource = audioResource,
            ),
        )

        // Sandboxed / opaque iframe -> DENIED
        assertFalse(
            WebSecurity.canGrantAudioCapture(
                requestOrigin = "null",
                mainFrameUrl = "https://assistant.ngrok-free.dev/ultron",
                trustedServerUrl = trustedServer,
                requestedResources = listOf(audioResource),
                audioCaptureResource = audioResource,
            ),
        )

        // Cleartext HTTP origin -> DENIED
        assertFalse(
            WebSecurity.canGrantAudioCapture(
                requestOrigin = "http://assistant.ngrok-free.dev/",
                mainFrameUrl = "https://assistant.ngrok-free.dev/ultron",
                trustedServerUrl = trustedServer,
                requestedResources = listOf(audioResource),
                audioCaptureResource = audioResource,
            ),
        )

        // Main frame drifted to foreign site -> DENIED
        assertFalse(
            WebSecurity.canGrantAudioCapture(
                requestOrigin = "https://assistant.ngrok-free.dev/",
                mainFrameUrl = "https://evil.example/",
                trustedServerUrl = trustedServer,
                requestedResources = listOf(audioResource),
                audioCaptureResource = audioResource,
            ),
        )

        // Non-audio resource -> DENIED
        assertFalse(
            WebSecurity.canGrantAudioCapture(
                requestOrigin = "https://assistant.ngrok-free.dev/",
                mainFrameUrl = "https://assistant.ngrok-free.dev/ultron",
                trustedServerUrl = trustedServer,
                requestedResources = listOf(videoResource),
                audioCaptureResource = audioResource,
            ),
        )
    }

    // ---------------------------------------------------------------- URL & URI scheme allowlist

    @Test
    fun decideUrlLoad_allowsTrustedHttpsAndBlocksForeignSubframes() {
        assertEquals(
            UrlLoadDecision.ALLOW_IN_WEBVIEW,
            WebSecurity.decideUrlLoad(
                url = "https://assistant.ngrok-free.dev/ultron/settings",
                trustedServerUrl = trustedServer,
                isForMainFrame = true,
                hasGesture = false,
            ),
        )
        assertEquals(
            UrlLoadDecision.ALLOW_IN_WEBVIEW,
            WebSecurity.decideUrlLoad(
                url = "https://assistant.ngrok-free.dev/embed",
                trustedServerUrl = trustedServer,
                isForMainFrame = false,
                hasGesture = false,
            ),
        )

        // Foreign HTTPS on main frame opens externally (never falls back into WebView)
        assertEquals(
            UrlLoadDecision.OPEN_EXTERNALLY,
            WebSecurity.decideUrlLoad(
                url = "https://example.com/docs",
                trustedServerUrl = trustedServer,
                isForMainFrame = true,
                hasGesture = true,
            ),
        )

        // Foreign HTTPS in subframe is blocked
        assertEquals(
            UrlLoadDecision.BLOCK,
            WebSecurity.decideUrlLoad(
                url = "https://evil.example/iframe",
                trustedServerUrl = trustedServer,
                isForMainFrame = false,
                hasGesture = false,
            ),
        )

        // Cleartext HTTP is never allowed in WebView; only external on main frame with gesture
        assertEquals(
            UrlLoadDecision.OPEN_EXTERNALLY,
            WebSecurity.decideUrlLoad(
                url = "http://example.com/",
                trustedServerUrl = trustedServer,
                isForMainFrame = true,
                hasGesture = true,
            ),
        )
        assertEquals(
            UrlLoadDecision.BLOCK,
            WebSecurity.decideUrlLoad(
                url = "http://assistant.ngrok-free.dev/ultron",
                trustedServerUrl = trustedServer,
                isForMainFrame = true,
                hasGesture = false,
            ),
        )
    }

    @Test
    fun decideUrlLoad_restrictsNonHttpSchemesToSafeAllowlistMainFrameWithGesture() {
        val safeUris = listOf(
            "tel:+911234567890",
            "mailto:hello@example.com",
            "sms:+911234567890",
            "geo:28.6139,77.2090",
        )
        for (uri in safeUris) {
            // Allowed ONLY on main frame WITH user gesture
            assertEquals(
                "Expected OPEN_EXTERNALLY for $uri on mainFrame+gesture",
                UrlLoadDecision.OPEN_EXTERNALLY,
                WebSecurity.decideUrlLoad(uri, trustedServer, isForMainFrame = true, hasGesture = true),
            )
            // Blocked without gesture
            assertEquals(
                "Expected BLOCK for $uri without gesture",
                UrlLoadDecision.BLOCK,
                WebSecurity.decideUrlLoad(uri, trustedServer, isForMainFrame = true, hasGesture = false),
            )
            // Blocked from subframe even with gesture
            assertEquals(
                "Expected BLOCK for $uri from subframe",
                UrlLoadDecision.BLOCK,
                WebSecurity.decideUrlLoad(uri, trustedServer, isForMainFrame = false, hasGesture = true),
            )
        }

        val dangerousUris = listOf(
            "file:///etc/passwd",
            "content://com.axzora.mrhappy.fileprovider/updates/a.apk",
            "intent://scan/#Intent;scheme=zxing;end",
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "market://details?id=com.evil.app",
            "customscheme://payload",
        )
        for (uri in dangerousUris) {
            assertEquals(
                "Expected BLOCK for dangerous URI $uri even on mainFrame+gesture",
                UrlLoadDecision.BLOCK,
                WebSecurity.decideUrlLoad(uri, trustedServer, isForMainFrame = true, hasGesture = true),
            )
            assertEquals(
                "Expected BLOCK for dangerous URI $uri on subframe",
                UrlLoadDecision.BLOCK,
                WebSecurity.decideUrlLoad(uri, trustedServer, isForMainFrame = false, hasGesture = false),
            )
        }
    }
}
