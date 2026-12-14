package com.axzora.mrhappy

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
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
import android.view.MotionEvent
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
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Mr Happy Assistant — Android shell.
 *
 * The UI is always loaded live from the assistant server (serverUrl), so web/UI changes
 * arrive over the air on the next open. On every launch the app fetches a small JSON
 * manifest from GitHub; the manifest can move the app to a new server address and can
 * offer a newer APK, which is downloaded and handed to Android's installer.
 */
class MainActivity : Activity() {

    companion object {
        const val TAG = "MrHappy"
        const val REQ_MIC = 1001
        const val REQ_INSTALL_PERM = 1002
        const val REQ_INSTALL = 1003
        val NGROK_HEADERS = mapOf("ngrok-skip-browser-warning" to "1")
        const val BG = 0xFF070B11.toInt()
        const val ACCENT = 0xFF4FC3F7.toInt()
    }

    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private lateinit var status: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var retryBtn: Button
    private lateinit var settingsBtn: Button
    private lateinit var progress: ProgressBar
    private lateinit var hotspot: View

    private val prefs by lazy { getSharedPreferences("mrhappy", Context.MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())

    private var pendingWebPermission: PermissionRequest? = null
    private var pageFailed = false
    private var pageLoaded = false
    private var currentUrl: String = ""
    private var pendingApk: File? = null
    private var updateDialogShowing = false
    private var lastManifestCheck = 0L

    private data class UpdateManifest(
        val latestVersionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val serverUrl: String,
        val notes: String,
        val sha256: String?,
    )

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.MODIFY_AUDIO_SETTINGS), REQ_MIC)
        }
        currentUrl = savedServerUrl()
        showStatus("Starting Mr Happy Assistant…", spinner = true, buttons = false)
        checkManifest(thenLoad = true)
    }

    override fun onResume() {
        super.onResume()
        // Coming back to the app: re-check the manifest (throttled) so a changed tunnel
        // address or a new build is picked up without restarting the app.
        if (pageLoaded || pageFailed) {
            if (System.currentTimeMillis() - lastManifestCheck > 60_000) checkManifest(thenLoad = false)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) { showSettings(); return true }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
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
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // Always revalidate with the server: UI changes show up on the next open.
            cacheMode = WebSettings.LOAD_NO_CACHE
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = "MrHappyAssistant/" + BuildConfig.VERSION_NAME + " (Android)"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                val scheme = u.scheme ?: ""
                if (scheme == "http" || scheme == "https") {
                    // Keep the assistant itself inside the app; open foreign sites in the browser.
                    val host = Uri.parse(currentUrl).host
                    if (!request.isForMainFrame || u.host == host) return false
                    return try { startActivity(Intent(Intent.ACTION_VIEW, u)); true } catch (e: Exception) { false }
                }
                return try { startActivity(Intent(Intent.ACTION_VIEW, u)); true } catch (e: Exception) { true }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                pageFailed = false
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!pageFailed && url != null && url.startsWith("http")) {
                    pageLoaded = true
                    status.visibility = View.GONE
                    web.visibility = View.VISIBLE
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    pageFailed = true
                    showOffline("Can't reach Mr Happy Assistant\n(" + error.description + ")")
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (request.isForMainFrame && errorResponse.statusCode >= 500) {
                    pageFailed = true
                    showOffline("Mr Happy Assistant server error (" + errorResponse.statusCode + ")")
                }
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                ui.post { handleWebPermission(request) }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingWebPermission == request) pendingWebPermission = null
            }
        }

        // Long-press on the page opens the hidden settings (server URL override, updates).
        web.setOnLongClickListener { showSettings(); true }

        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Offline / loading screen
        status = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(BG)
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        val title = TextView(this).apply {
            text = "Mr Happy Assistant"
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
        retryBtn = Button(this).apply { text = "Retry"; setOnClickListener { retry() } }
        settingsBtn = Button(this).apply { text = "Server settings"; setOnClickListener { showSettings() } }
        status.addView(title)
        status.addView(progress)
        status.addView(statusText)
        status.addView(retryBtn)
        status.addView(settingsBtn)
        status.setOnLongClickListener { showSettings(); true }
        root.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Invisible long-press hotspot in the top-left corner (works even if the page swallows long presses).
        hotspot = View(this)
        hotspot.setOnLongClickListener { showSettings(); true }
        val hp = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.START)
        root.addView(hotspot, hp)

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
        showStatus(msg + "\n\nThe assistant runs on Harry's server through a tunnel. Check your internet, then tap Retry. If the address changed, the app picks up the new one automatically; you can also set it in Server settings.", spinner = false, buttons = true)
    }

    private fun retry() {
        showStatus("Connecting…", spinner = true, buttons = false)
        checkManifest(thenLoad = true)
    }

    // ---------------------------------------------------------------- microphone

    private fun handleWebPermission(request: PermissionRequest) {
        val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        if (!wantsAudio) { request.deny(); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        } else {
            pendingWebPermission = request
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            pendingWebPermission?.let {
                if (granted) it.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) else it.deny()
            }
            pendingWebPermission = null
            if (!granted) Toast.makeText(this, "Microphone denied: voice won't work. Allow it in App info > Permissions.", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- server URL

    private fun normalize(u: String): String {
        var s = u.trim()
        if (s.isEmpty()) return s
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://" + s
        return s
    }

    private fun savedServerUrl(): String =
        prefs.getString("serverUrl", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_SERVER_URL

    private fun loadServer(url: String) {
        currentUrl = url
        pageFailed = false
        showStatus("Connecting…", spinner = true, buttons = false)
        web.clearCache(true)
        web.loadUrl(url, NGROK_HEADERS)
    }

    // ---------------------------------------------------------------- manifest / OTA

    private fun fetchText(url: String): String? = try {
        val sep = if (url.contains("?")) "&" else "?"
        val c = URL(url + sep + "t=" + System.currentTimeMillis()).openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 15000
        c.instanceFollowRedirects = true
        c.useCaches = false
        c.setRequestProperty("Cache-Control", "no-cache")
        c.setRequestProperty("User-Agent", "MrHappyAssistant/" + BuildConfig.VERSION_NAME)
        val ok = c.responseCode in 200..299
        val body = if (ok) c.inputStream.bufferedReader().readText() else null
        c.disconnect()
        body
    } catch (e: Exception) {
        Log.w(TAG, "fetch failed $url: $e"); null
    }

    private fun fetchManifest(): UpdateManifest? {
        for (u in listOf(BuildConfig.MANIFEST_URL, BuildConfig.MANIFEST_FALLBACK_URL)) {
            val body = fetchText(u) ?: continue
            try {
                val o = JSONObject(body)
                return UpdateManifest(
                    o.optInt("latestVersionCode", 0),
                    o.optString("versionName", ""),
                    o.optString("apkUrl", ""),
                    normalize(o.optString("serverUrl", "")),
                    o.optString("notes", ""),
                    o.optString("sha256", "").trim().lowercase().ifBlank { null },
                )
            } catch (e: Exception) { Log.w(TAG, "bad manifest from $u: $e") }
        }
        return null
    }

    private fun checkManifest(thenLoad: Boolean) {
        lastManifestCheck = System.currentTimeMillis()
        thread {
            val m = fetchManifest()
            ui.post { applyManifest(m, thenLoad) }
        }
    }

    private fun applyManifest(m: UpdateManifest?, thenLoad: Boolean) {
        if (isFinishing) return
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
                Toast.makeText(this, "Server address updated", Toast.LENGTH_SHORT).show()
            }
            prefs.edit().putString("lastManifestServerUrl", m.serverUrl).putString("serverUrl", url).apply()
        }
        val changed = url != currentUrl
        currentUrl = url
        if (thenLoad) loadServer(url)
        else if (changed) {
            Toast.makeText(this, "Server address changed, reloading", Toast.LENGTH_SHORT).show()
            loadServer(url)
        } else if (pageFailed) {
            loadServer(url)
        }

        if (m != null && m.latestVersionCode > BuildConfig.VERSION_CODE && m.apkUrl.isNotBlank()) {
            val skipped = prefs.getInt("skippedVersion", 0)
            if (!thenLoad && skipped == m.latestVersionCode) return
            promptUpdate(m)
        }
    }

    private fun promptUpdate(m: UpdateManifest) {
        if (updateDialogShowing) return
        updateDialogShowing = true
        val msg = "Version " + m.versionName + " is available (you have " + BuildConfig.VERSION_NAME + ")." +
            (if (m.notes.isNotBlank()) "\n\n" + m.notes else "")
        AlertDialog.Builder(this)
            .setTitle("Update available")
            .setMessage(msg)
            .setCancelable(false)
            .setPositiveButton("Update") { d, _ -> d.dismiss(); updateDialogShowing = false; downloadAndInstall(m) }
            .setNegativeButton("Later") { d, _ ->
                d.dismiss(); updateDialogShowing = false
                prefs.edit().putInt("skippedVersion", m.latestVersionCode).apply()
            }
            .setOnDismissListener { updateDialogShowing = false }
            .show()
    }

    private fun downloadAndInstall(m: UpdateManifest) {
        val dlg = AlertDialog.Builder(this).setTitle("Downloading update…").setMessage("Please wait").setCancelable(false).create()
        dlg.show()
        thread {
            var err: String? = null
            var apk: File? = null
            try {
                val dir = File(cacheDir, "updates").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val f = File(dir, "MrHappyAssistant-" + m.latestVersionCode + ".apk")
                var url = m.apkUrl
                var conn: HttpURLConnection
                var redirects = 0
                while (true) {
                    conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 15000
                    conn.readTimeout = 60000
                    conn.instanceFollowRedirects = false
                    val code = conn.responseCode
                    if (code in 301..308) {
                        val loc = conn.getHeaderField("Location") ?: throw Exception("redirect without location")
                        conn.disconnect()
                        url = URL(URL(url), loc).toString()
                        if (++redirects > 8) throw Exception("too many redirects")
                        continue
                    }
                    if (code !in 200..299) throw Exception("download failed (HTTP $code)")
                    break
                }
                f.outputStream().use { out -> conn.inputStream.use { it.copyTo(out, 64 * 1024) } }
                conn.disconnect()
                if (f.length() < 50_000) throw Exception("downloaded file is too small")
                if (m.sha256 != null && sha256(f) != m.sha256) throw Exception("checksum mismatch, please try again")
                apk = f
            } catch (e: Exception) {
                err = e.message ?: "download failed"
            }
            ui.post {
                runCatching { dlg.dismiss() }
                if (apk != null) { pendingApk = apk; launchInstaller() }
                else AlertDialog.Builder(this).setTitle("Update failed").setMessage(err)
                    .setPositiveButton("Retry") { _, _ -> downloadAndInstall(m) }
                    .setNegativeButton("Close", null).show()
            }
        }
    }

    private fun launchInstaller() {
        val apk = pendingApk ?: return
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("Allow updates")
                .setMessage("To install updates, allow \"Install unknown apps\" for Mr Happy Assistant, then come back.")
                .setPositiveButton("Open settings") { _, _ ->
                    try {
                        startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")), REQ_INSTALL_PERM)
                    } catch (e: Exception) { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        try { startActivity(intent) } catch (e: Exception) {
            Toast.makeText(this, "Couldn't open the installer: " + e.message, Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_INSTALL_PERM && (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls())) launchInstaller()
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var n: Int
            while (input.read(buf).also { n = it } > 0) md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------------- hidden settings

    private fun showSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        val info = TextView(this).apply {
            text = "App version " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")\n" +
                "Current server: " + currentUrl + "\n" +
                "Manifest server: " + (prefs.getString("lastManifestServerUrl", null) ?: "(not fetched yet)") +
                (if (prefs.getBoolean("manualOverride", false)) "\nManual override is ON" else "")
            textSize = 13f
        }
        val input = EditText(this).apply {
            setText(currentUrl)
            hint = "https://…/ultron"
            setSingleLine(true)
        }
        box.addView(info); box.addView(input)
        AlertDialog.Builder(this)
            .setTitle("Mr Happy Assistant settings")
            .setView(box)
            .setPositiveButton("Save & open") { _, _ ->
                val u = normalize(input.text.toString())
                if (u.isNotBlank()) {
                    prefs.edit().putString("serverUrl", u).putBoolean("manualOverride", true).apply()
                    loadServer(u)
                }
            }
            .setNeutralButton("Use automatic") { _, _ ->
                prefs.edit().putBoolean("manualOverride", false).apply()
                val u = prefs.getString("lastManifestServerUrl", null) ?: BuildConfig.DEFAULT_SERVER_URL
                prefs.edit().putString("serverUrl", u).apply()
                loadServer(u)
                checkManifest(thenLoad = false)
            }
            .setNegativeButton("Check updates") { _, _ ->
                prefs.edit().remove("skippedVersion").apply()
                checkManifest(thenLoad = false)
                Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show()
            }
            .show()
    }
}
