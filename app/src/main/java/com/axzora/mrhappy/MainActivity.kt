package com.axzora.mrhappy

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Mr Happy Assistant — Android shell.
 *
 * The UI is loaded live over HTTPS from the assistant server (serverUrl), so web/UI changes
 * arrive over the air on the next open. On launch and resume the app fetches a small JSON
 * manifest from GitHub; the manifest can move the app to a new HTTPS server address and can
 * offer a newer APK, which is verified (HTTPS allowlist, mandatory SHA-256, packageName,
 * and signing certificate match) before being handed to Android's installer.
 */
class MainActivity : Activity() {

    companion object {
        const val TAG = "MrHappy"
        const val REQ_MIC = 1001
        const val REQ_INSTALL_PERM = 1002
        val NGROK_HEADERS = mapOf("ngrok-skip-browser-warning" to "1")
        const val BG = 0xFF070B11.toInt()
        const val ACCENT = 0xFF4FC3F7.toInt()

        private const val KEY_PENDING_APK_PATH = "pendingApkPath"
        private const val KEY_PENDING_APK_SHA256 = "pendingApkSha256"
        private const val KEY_PENDING_INSTALL_AWAITING_PERM = "pendingInstallAwaitingPerm"
    }

    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private lateinit var status: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var retryBtn: Button
    private lateinit var settingsBtn: Button
    private lateinit var progress: ProgressBar

    private val prefs by lazy { getSharedPreferences("mrhappy", Context.MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())
    private val activeDialogs = mutableSetOf<AlertDialog>()
    private val downloadInProgress = AtomicBoolean(false)

    private var backInvokedCallback: OnBackInvokedCallback? = null
    private var pendingWebPermission: PermissionRequest? = null
    private var pageFailed = false
    private var pageLoaded = false
    private var currentUrl: String = ""
    private var pendingApk: File? = null
    private var updateDialogShowing = false
    private var lastManifestCheck = 0L

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        registerBackNavigation()

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }

        currentUrl = savedServerUrl()
        restorePendingApk()
        showStatus(getString(R.string.status_starting), spinner = true, buttons = false)
        checkManifest(thenLoad = true, userInitiated = false)

        if (prefs.getBoolean(KEY_PENDING_INSTALL_AWAITING_PERM, false) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())
        ) {
            prefs.edit().putBoolean(KEY_PENDING_INSTALL_AWAITING_PERM, false).apply()
            postUi { launchInstaller() }
        }
    }

    override fun onResume() {
        super.onResume()
        // Coming back to the app: re-check the manifest (throttled) so a changed tunnel
        // address or a new build is picked up without restarting the app.
        if (pageLoaded || pageFailed) {
            if (System.currentTimeMillis() - lastManifestCheck > 60_000) {
                checkManifest(thenLoad = false, userInitiated = false)
            }
        }
    }

    private fun registerBackNavigation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = OnBackInvokedCallback { handleBackNavigation() }
            backInvokedCallback = callback
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback,
            )
        }
    }

    private fun handleBackNavigation() {
        if (::web.isInitialized && web.canGoBack()) {
            web.goBack()
        } else {
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::web.isInitialized && web.canGoBack()) {
            web.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            showSettings()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showSettings()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backInvokedCallback?.let {
                runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            }
            backInvokedCallback = null
        }

        ui.removeCallbacksAndMessages(null)

        activeDialogs.toList().forEach { dlg ->
            runCatching { dlg.dismiss() }
        }
        activeDialogs.clear()
        updateDialogShowing = false

        pendingWebPermission?.let { req ->
            runCatching { req.deny() }
        }
        pendingWebPermission = null

        if (::web.isInitialized) {
            (web.parent as? ViewGroup)?.removeView(web)
            web.stopLoading()
            web.webChromeClient = null
            web.webViewClient = WebViewClient()
            web.removeAllViews()
            web.destroy()
        }
        super.onDestroy()
    }

    private fun isActivityAlive(): Boolean = !isFinishing && !isDestroyed

    private fun postUi(action: () -> Unit) {
        ui.post {
            if (!isActivityAlive()) return@post
            action()
        }
    }

    private fun showManagedDialog(
        builder: AlertDialog.Builder,
        onDismiss: (() -> Unit)? = null,
    ): AlertDialog? {
        if (!isActivityAlive()) return null
        val dialog = builder.create()
        return showManagedDialog(dialog, onDismiss)
    }

    private fun showManagedDialog(
        dialog: AlertDialog,
        onDismiss: (() -> Unit)? = null,
    ): AlertDialog? {
        if (!isActivityAlive()) return null
        dialog.setOnDismissListener {
            activeDialogs.remove(dialog)
            onDismiss?.invoke()
        }
        activeDialogs.add(dialog)
        dialog.show()
        return dialog
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(BG) }

        web = WebView(this)
        web.setBackgroundColor(BG)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Always revalidate with the server: UI changes show up on the next open.
            cacheMode = WebSettings.LOAD_NO_CACHE
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = "MrHappyAssistant/" + BuildConfig.VERSION_NAME + " (Android)"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url ?: return true
                val decision = WebSecurity.decideUrlLoad(
                    url = u.toString(),
                    trustedServerUrl = currentUrl,
                    isForMainFrame = request.isForMainFrame,
                    hasGesture = request.hasGesture(),
                )
                return when (decision) {
                    WebSecurity.UrlLoadDecision.ALLOW_IN_WEBVIEW -> false
                    WebSecurity.UrlLoadDecision.OPEN_EXTERNALLY -> {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, u))
                        } catch (e: Exception) {
                            Log.w(TAG, "No external handler for URI: $u", e)
                        }
                        // Never fall back to loading foreign/external URIs inside WebView.
                        true
                    }
                    WebSecurity.UrlLoadDecision.BLOCK -> {
                        Log.w(TAG, "Blocked URI: $u (mainFrame=${request.isForMainFrame}, gesture=${request.hasGesture()})")
                        true
                    }
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                pageFailed = false
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!pageFailed && WebSecurity.isTrustedHttpsOrigin(url, currentUrl)) {
                    pageLoaded = true
                    status.visibility = View.GONE
                    web.visibility = View.VISIBLE
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    pageFailed = true
                    showOffline(getString(R.string.offline_cant_reach, error.description))
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                    pageFailed = true
                    showOffline(getString(R.string.offline_http_error, errorResponse.statusCode))
                }
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                postUi { handleWebPermission(request) }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                postUi {
                    if (pendingWebPermission === request) pendingWebPermission = null
                }
            }
        }

        root.addView(
            web,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        // Offline / loading screen with explicit non-blocking Server settings button
        status = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(BG)
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        val title = TextView(this).apply {
            setText(R.string.app_name)
            setTextColor(ACCENT)
            textSize = 24f
            gravity = Gravity.CENTER
        }
        progress = ProgressBar(this)
        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(16))
        }
        retryBtn = Button(this).apply {
            setText(R.string.btn_retry)
            setOnClickListener { retry() }
        }
        settingsBtn = Button(this).apply {
            setText(R.string.btn_settings)
            setOnClickListener { showSettings() }
        }
        status.addView(title)
        status.addView(progress)
        status.addView(statusText)
        status.addView(retryBtn)
        status.addView(settingsBtn)
        root.addView(
            status,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        setContentView(root)
    }

    private fun showStatus(msg: String, spinner: Boolean, buttons: Boolean) {
        statusText.text = msg
        progress.visibility = if (spinner) View.VISIBLE else View.GONE
        retryBtn.visibility = if (buttons) View.VISIBLE else View.GONE
        settingsBtn.visibility = if (buttons) View.VISIBLE else View.GONE
        status.visibility = View.VISIBLE
    }

    private fun showOffline(msg: String) {
        web.visibility = View.INVISIBLE
        showStatus(getString(R.string.offline_hint, msg), spinner = false, buttons = true)
    }

    private fun retry() {
        showStatus(getString(R.string.status_connecting), spinner = true, buttons = false)
        checkManifest(thenLoad = true, userInitiated = false)
    }

    // ---------------------------------------------------------------- microphone

    private fun handleWebPermission(request: PermissionRequest) {
        val allowed = WebSecurity.canGrantAudioCapture(
            requestOrigin = request.origin?.toString(),
            mainFrameUrl = web.url,
            trustedServerUrl = currentUrl,
            requestedResources = request.resources.toList(),
            audioCaptureResource = PermissionRequest.RESOURCE_AUDIO_CAPTURE,
        )
        if (!allowed) {
            Log.w(TAG, "Denied WebView permission from origin=${request.origin} (trusted=$currentUrl)")
            runCatching { request.deny() }
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            runCatching { request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) }
        } else {
            if (pendingWebPermission != null && pendingWebPermission !== request) {
                runCatching { pendingWebPermission?.deny() }
            }
            pendingWebPermission = request
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            val idx = permissions.indexOf(Manifest.permission.RECORD_AUDIO)
            val granted = idx >= 0 && idx < grantResults.size && grantResults[idx] == PackageManager.PERMISSION_GRANTED
            val req = pendingWebPermission
            pendingWebPermission = null
            if (req != null) {
                val stillTrusted = granted && WebSecurity.canGrantAudioCapture(
                    requestOrigin = req.origin?.toString(),
                    mainFrameUrl = web.url,
                    trustedServerUrl = currentUrl,
                    requestedResources = req.resources.toList(),
                    audioCaptureResource = PermissionRequest.RESOURCE_AUDIO_CAPTURE,
                )
                runCatching {
                    if (stillTrusted) req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    else req.deny()
                }
            }
            if (!granted) {
                Toast.makeText(this, getString(R.string.mic_denied), Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------------------------------------------------------- server URL

    private fun savedServerUrl(): String {
        val saved = WebSecurity.normalizeServerUrl(prefs.getString("serverUrl", null))
        if (saved.isNotEmpty()) return saved
        return WebSecurity.normalizeServerUrl(BuildConfig.DEFAULT_SERVER_URL)
    }

    private fun loadServer(url: String) {
        val normalized = WebSecurity.normalizeServerUrl(url)
        if (normalized.isEmpty()) {
            Toast.makeText(this, getString(R.string.server_invalid_https), Toast.LENGTH_LONG).show()
            return
        }
        currentUrl = normalized
        pageFailed = false
        showStatus(getString(R.string.status_connecting), spinner = true, buttons = false)
        web.loadUrl(normalized, NGROK_HEADERS)
    }

    // ---------------------------------------------------------------- manifest / OTA

    private fun openValidatedConnection(
        initialUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        cacheBuster: Boolean,
    ): HttpURLConnection {
        if (!OtaSecurity.isAllowedOtaUrl(initialUrl)) {
            throw SecurityException("Disallowed OTA URL")
        }
        var current = if (cacheBuster) {
            val sep = if (initialUrl.contains("?")) "&" else "?"
            initialUrl + sep + "t=" + System.currentTimeMillis()
        } else {
            initialUrl
        }
        var redirects = 0
        while (true) {
            if (!OtaSecurity.isAllowedOtaUrl(current)) {
                throw SecurityException("Disallowed OTA URL")
            }
            val conn = URL(current).openConnection() as HttpURLConnection
            var handoff = false
            try {
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.setRequestProperty("Cache-Control", "no-cache")
                conn.setRequestProperty("User-Agent", "MrHappyAssistant/" + BuildConfig.VERSION_NAME)
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location")
                    current = OtaSecurity.resolveAndValidateRedirect(current, loc)
                    if (++redirects > OtaSecurity.MAX_REDIRECTS) {
                        throw IllegalStateException("Too many redirects")
                    }
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                handoff = true
                return conn
            } finally {
                if (!handoff) conn.disconnect()
            }
        }
    }

    private fun fetchText(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openValidatedConnection(
                initialUrl = url,
                connectTimeoutMs = 10_000,
                readTimeoutMs = 15_000,
                cacheBuster = true,
            )
            conn.inputStream.use { OtaSecurity.readBoundedUtf8(it, OtaSecurity.MAX_MANIFEST_BYTES) }
        } catch (e: Exception) {
            Log.w(TAG, "fetch failed $url: $e")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchManifest(): OtaSecurity.UpdateManifest? {
        for (u in listOf(BuildConfig.MANIFEST_URL, BuildConfig.MANIFEST_FALLBACK_URL)) {
            val body = fetchText(u) ?: continue
            try {
                return OtaSecurity.parseManifestJson(body)
            } catch (e: Exception) {
                Log.w(TAG, "bad manifest from $u: $e")
            }
        }
        return null
    }

    private fun checkManifest(thenLoad: Boolean, userInitiated: Boolean) {
        lastManifestCheck = System.currentTimeMillis()
        thread(name = "mrhappy-manifest") {
            val m = fetchManifest()
            postUi { applyManifest(m, thenLoad, userInitiated) }
        }
    }

    private fun applyManifest(
        m: OtaSecurity.UpdateManifest?,
        thenLoad: Boolean,
        userInitiated: Boolean,
    ) {
        if (!isActivityAlive()) return
        var url = savedServerUrl()
        if (m != null && m.serverUrl.isNotBlank()) {
            val lastManifestUrl = prefs.getString("lastManifestServerUrl", null)
            val manual = prefs.getBoolean("manualOverride", false)
            if (!manual) {
                url = m.serverUrl
            } else if (lastManifestUrl != null && lastManifestUrl != m.serverUrl) {
                // The server address changed in the manifest: follow it and drop the manual override.
                url = m.serverUrl
                prefs.edit().putBoolean("manualOverride", false).apply()
                Toast.makeText(this, getString(R.string.server_updated), Toast.LENGTH_SHORT).show()
            }
            prefs.edit().putString("lastManifestServerUrl", m.serverUrl).putString("serverUrl", url).apply()
        }
        val changed = url != currentUrl
        currentUrl = url
        if (thenLoad) {
            loadServer(url)
        } else if (changed) {
            Toast.makeText(this, getString(R.string.server_reloading), Toast.LENGTH_SHORT).show()
            loadServer(url)
        } else if (pageFailed) {
            loadServer(url)
        }

        if (m == null) {
            if (userInitiated) {
                Toast.makeText(this, getString(R.string.update_check_failed), Toast.LENGTH_LONG).show()
            }
            return
        }

        if (m.latestVersionCode <= BuildConfig.VERSION_CODE) {
            if (userInitiated) {
                Toast.makeText(
                    this,
                    getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            return
        }

        val validationError = OtaSecurity.validateUpdateForInstall(m, BuildConfig.VERSION_CODE)
        if (validationError != null) {
            Log.w(TAG, "Rejected update manifest: $validationError")
            if (userInitiated) {
                Toast.makeText(this, getString(R.string.update_manifest_invalid), Toast.LENGTH_LONG).show()
            }
            return
        }

        val skipped = prefs.getInt("skippedVersion", 0)
        if (!thenLoad && !userInitiated && skipped == m.latestVersionCode) return
        promptUpdate(m)
    }

    private fun promptUpdate(m: OtaSecurity.UpdateManifest) {
        if (updateDialogShowing || !isActivityAlive()) return
        updateDialogShowing = true
        val msg = if (m.notes.isNotBlank()) {
            getString(R.string.update_message_notes, m.versionName, BuildConfig.VERSION_NAME, m.notes)
        } else {
            getString(R.string.update_message, m.versionName, BuildConfig.VERSION_NAME)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.update_title)
            .setMessage(msg)
            .setCancelable(false)
            .setPositiveButton(R.string.update_positive) { d, _ ->
                d.dismiss()
                updateDialogShowing = false
                downloadAndInstall(m)
            }
            .setNegativeButton(R.string.update_negative) { d, _ ->
                d.dismiss()
                updateDialogShowing = false
                prefs.edit().putInt("skippedVersion", m.latestVersionCode).apply()
            }
        showManagedDialog(builder) { updateDialogShowing = false }
    }

    private fun updatesDir(): File = File(cacheDir, "updates").apply { mkdirs() }

    private fun persistPendingApk(file: File, expectedSha256: String) {
        pendingApk = file
        prefs.edit()
            .putString(KEY_PENDING_APK_PATH, file.absolutePath)
            .putString(KEY_PENDING_APK_SHA256, expectedSha256)
            .apply()
    }

    private fun clearPendingApk(deleteFile: Boolean = false) {
        val current = pendingApk ?: prefs.getString(KEY_PENDING_APK_PATH, null)?.let { File(it) }
        if (deleteFile && current != null && OtaSecurity.isFileInsideDirectory(current, updatesDir())) {
            runCatching { current.delete() }
        }
        pendingApk = null
        prefs.edit()
            .remove(KEY_PENDING_APK_PATH)
            .remove(KEY_PENDING_APK_SHA256)
            .putBoolean(KEY_PENDING_INSTALL_AWAITING_PERM, false)
            .apply()
    }

    private fun restorePendingApk() {
        val savedPath = prefs.getString(KEY_PENDING_APK_PATH, null) ?: return
        val candidate = File(savedPath)
        if (candidate.exists() && OtaSecurity.isFileInsideDirectory(candidate, updatesDir())) {
            pendingApk = candidate
        } else {
            clearPendingApk(deleteFile = false)
        }
    }

    private fun downloadAndInstall(m: OtaSecurity.UpdateManifest) {
        val validationError = OtaSecurity.validateUpdateForInstall(m, BuildConfig.VERSION_CODE)
        if (validationError != null) {
            Log.w(TAG, "Blocked OTA download: $validationError")
            Toast.makeText(this, getString(R.string.update_manifest_invalid), Toast.LENGTH_LONG).show()
            return
        }
        val expectedSha256 = OtaSecurity.normalizeSha256(m.sha256) ?: return

        if (!downloadInProgress.compareAndSet(false, true)) {
            Toast.makeText(this, getString(R.string.update_in_progress), Toast.LENGTH_SHORT).show()
            return
        }

        val dlg = showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle(R.string.update_downloading_title)
                .setMessage(R.string.update_downloading_msg)
                .setCancelable(false),
        )

        thread(name = "mrhappy-ota-download") {
            var err: String? = null
            var apk: File? = null
            var targetFile: File? = null
            var conn: HttpURLConnection? = null
            try {
                val dir = updatesDir()
                dir.listFiles()?.forEach { runCatching { it.delete() } }
                val f = File(dir, "MrHappyAssistant-" + m.latestVersionCode + ".apk")
                targetFile = f

                conn = openValidatedConnection(
                    initialUrl = m.apkUrl,
                    connectTimeoutMs = 15_000,
                    readTimeoutMs = 60_000,
                    cacheBuster = false,
                )

                val result = f.outputStream().use { out ->
                    conn.inputStream.use { input ->
                        OtaSecurity.copyBoundedWithSha256(input, out, OtaSecurity.MAX_APK_BYTES)
                    }
                }

                if (result.bytesWritten < OtaSecurity.MIN_APK_BYTES) {
                    throw IllegalStateException("Downloaded file is too small")
                }
                if (result.sha256 != expectedSha256) {
                    throw SecurityException("Checksum mismatch, please try again")
                }
                val archiveErr = verifyDownloadedApk(f)
                if (archiveErr != null) {
                    throw SecurityException(archiveErr)
                }
                apk = f
            } catch (e: Exception) {
                runCatching { targetFile?.delete() }
                err = e.message ?: "Download failed"
                Log.w(TAG, "OTA download/verification failed: $err", e)
            } finally {
                conn?.disconnect()
                downloadInProgress.set(false)
            }

            postUi {
                dlg?.let { runCatching { it.dismiss() } }
                if (apk != null) {
                    persistPendingApk(apk, expectedSha256)
                    launchInstaller()
                } else {
                    clearPendingApk(deleteFile = true)
                    showManagedDialog(
                        AlertDialog.Builder(this)
                            .setTitle(R.string.update_failed_title)
                            .setMessage(err)
                            .setPositiveButton(R.string.btn_retry) { _, _ -> downloadAndInstall(m) }
                            .setNegativeButton(R.string.update_close, null),
                    )
                }
            }
        }
    }

    private fun verifyDownloadedApk(apk: File): String? {
        val installedInfo = getInstalledPackageInfoWithSigners()
        val archiveInfo = getArchivePackageInfoWithSigners(apk)
        val installedDigests = extractSigningCertDigests(installedInfo)
        val archiveDigests = extractSigningCertDigests(archiveInfo)
        return OtaSecurity.verifyArchiveMetadata(
            expectedPackageName = BuildConfig.APPLICATION_ID,
            archivePackageName = archiveInfo?.packageName,
            installedCertDigests = installedDigests,
            archiveCertDigests = archiveDigests,
        )
    }

    private fun getInstalledPackageInfoWithSigners(): PackageInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Failed to read installed signing certs", e)
        null
    }

    private fun getArchivePackageInfoWithSigners(apk: File): PackageInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageArchiveInfo(
                apk.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Failed to read archive signing certs", e)
        null
    }

    private fun extractSigningCertDigests(info: PackageInfo?): Set<String> {
        if (info == null) return emptySet()
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            val active = signingInfo.apkContentsSigners
            if (!active.isNullOrEmpty()) {
                active
            } else {
                signingInfo.signingCertificateHistory?.lastOrNull()?.let { arrayOf(it) }
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        } ?: return emptySet()
        return sigs.map { OtaSecurity.sha256Hex(it.toByteArray()) }.toSet()
    }

    private fun launchInstaller() {
        if (!isActivityAlive()) return
        if (pendingApk == null) restorePendingApk()
        val apk = pendingApk ?: return
        val expectedSha256 = OtaSecurity.normalizeSha256(prefs.getString(KEY_PENDING_APK_SHA256, null))

        if (!apk.exists() || !OtaSecurity.isFileInsideDirectory(apk, updatesDir()) || expectedSha256 == null) {
            clearPendingApk(deleteFile = true)
            return
        }

        // Re-verify checksum, packageName, and signing certificate right before launching installer.
        val actualSha256 = runCatching { OtaSecurity.sha256Hex(apk) }.getOrNull()
        val archiveErr = verifyDownloadedApk(apk)
        if (actualSha256 != expectedSha256 || archiveErr != null) {
            Log.w(TAG, "Blocked APK install verification failure: shaMatch=${actualSha256 == expectedSha256}, archiveErr=$archiveErr")
            clearPendingApk(deleteFile = true)
            Toast.makeText(this, getString(R.string.update_manifest_invalid), Toast.LENGTH_LONG).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            prefs.edit().putBoolean(KEY_PENDING_INSTALL_AWAITING_PERM, true).apply()
            showManagedDialog(
                AlertDialog.Builder(this)
                    .setTitle(R.string.install_perm_title)
                    .setMessage(R.string.install_perm_msg)
                    .setPositiveButton(R.string.install_perm_open) { _, _ ->
                        openInstallPermissionSettings()
                    }
                    .setNegativeButton(R.string.install_perm_cancel) { _, _ ->
                        prefs.edit().putBoolean(KEY_PENDING_INSTALL_AWAITING_PERM, false).apply()
                    },
            )
            return
        }

        prefs.edit().putBoolean(KEY_PENDING_INSTALL_AWAITING_PERM, false).apply()
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.install_open_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun openInstallPermissionSettings() {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")),
                REQ_INSTALL_PERM,
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to open install permission settings", e)
                Toast.makeText(this, getString(R.string.install_settings_failed), Toast.LENGTH_LONG).show()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_INSTALL_PERM &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())
        ) {
            prefs.edit().putBoolean(KEY_PENDING_INSTALL_AWAITING_PERM, false).apply()
            launchInstaller()
        }
    }

    // ---------------------------------------------------------------- settings

    private fun showSettings() {
        if (!isActivityAlive()) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val manifestServer = prefs.getString("lastManifestServerUrl", null)
            ?: getString(R.string.settings_not_fetched)
        val manualSuffix = if (prefs.getBoolean("manualOverride", false)) {
            getString(R.string.settings_manual_on)
        } else {
            ""
        }
        val info = TextView(this).apply {
            text = getString(
                R.string.settings_info,
                BuildConfig.VERSION_NAME,
                BuildConfig.VERSION_CODE,
                currentUrl,
                manifestServer,
                manualSuffix,
            )
            textSize = 13f
        }
        val input = EditText(this).apply {
            setText(currentUrl)
            setHint(R.string.settings_url_hint)
            setSingleLine(true)
        }
        box.addView(info)
        box.addView(input)

        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setView(box)
            .setPositiveButton(R.string.settings_save) { _, _ ->
                val u = WebSecurity.normalizeServerUrl(input.text.toString())
                if (u.isNotBlank()) {
                    prefs.edit().putString("serverUrl", u).putBoolean("manualOverride", true).apply()
                    loadServer(u)
                } else {
                    Toast.makeText(this, getString(R.string.server_invalid_https), Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton(R.string.settings_auto) { _, _ ->
                prefs.edit().putBoolean("manualOverride", false).apply()
                val u = WebSecurity.normalizeServerUrl(prefs.getString("lastManifestServerUrl", null))
                    .ifBlank { WebSecurity.normalizeServerUrl(BuildConfig.DEFAULT_SERVER_URL) }
                prefs.edit().putString("serverUrl", u).apply()
                loadServer(u)
                checkManifest(thenLoad = false, userInitiated = false)
            }
            .setNegativeButton(R.string.btn_check_updates) { _, _ ->
                prefs.edit().remove("skippedVersion").apply()
                Toast.makeText(this, getString(R.string.update_checking), Toast.LENGTH_SHORT).show()
                checkManifest(thenLoad = false, userInitiated = true)
            }
        showManagedDialog(builder)
    }
}
