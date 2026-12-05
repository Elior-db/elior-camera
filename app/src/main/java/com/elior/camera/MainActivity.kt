package com.elior.camera   // must match the package name you chose when creating the project

import android.Manifest
import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Bitmap
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Rational
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * ELIOR Camera.
 *
 * A thin native shell around the sender page that ELIOR Studio (serve.py) serves on your PC.
 * Everything you see in the camera screen (image controls, director messages, voice, on-air light)
 * is that page, so updating the page on the PC updates the app too.
 *
 * The shell adds: the app icon and name, a setup screen that remembers (or finds) your PC,
 * camera/microphone permission handling, keep-screen-on, and "keep streaming" helpers
 * (a notification while live, plus a small floating window if you press Home).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var root: View
    private lateinit var setup: View
    private lateinit var hostEt: EditText
    private lateinit var msgTv: TextView
    private lateinit var connectBtn: Button
    private lateinit var findBtn: Button

    private val prefs by lazy { getSharedPreferences("elior", MODE_PRIVATE) }
    private var serverHost = ""
    private var isLive = false
    private var pendingPermission: PermissionRequest? = null
    private var pendingUrl: String? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var diagnosed = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val req = pendingPermission
            pendingPermission = null
            if (req != null) {
                if (result.values.all { it }) {
                    req.grant(mediaResources(req))
                } else {
                    req.deny()
                    if (cameraDeniedForGood()) offerSettings()
                }
            }
        }

    /** Asks Android for the camera first, so the page finds it already allowed. */
    private val cameraLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted && cameraDeniedForGood()) offerSettings()
            val url = pendingUrl
            pendingUrl = null
            if (url != null) web.loadUrl(url)
            askNotificationPermission()
        }

    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        root = findViewById(R.id.main)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        web = findViewById(R.id.web)
        setup = findViewById(R.id.setup)
        hostEt = findViewById(R.id.host)
        msgTv = findViewById(R.id.msg)
        connectBtn = findViewById(R.id.connect)
        findBtn = findViewById(R.id.find)

        setupWebView()

        connectBtn.setOnClickListener { connect(hostEt.text.toString()) }
        findBtn.setOnClickListener { findMyPc() }
        hostEt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                connect(hostEt.text.toString())
                true
            } else false
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.visibility == View.VISIBLE) requestLeave() else finish()
            }
        })

        val saved = prefs.getString("host", "") ?: ""
        hostEt.setText(saved)
        if (saved.isNotEmpty()) connect(saved) else showSetup(null)
    }

    override fun onPause() {
        if (isLive || pendingPermission != null || pendingUrl != null) web.resumeTimers() else web.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    /** Pressing Home while live shrinks the camera into a floating window so it keeps streaming. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (isLive && web.visibility == View.VISIBLE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
                )
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        setLive(false)
        web.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ setup screen

    private fun showSetup(message: String?) {
        setLive(false)
        web.loadUrl("about:blank")
        web.visibility = View.GONE
        root.setBackgroundResource(R.drawable.elior_bg)
        setup.visibility = View.VISIBLE
        msgTv.text = message ?: ""
    }

    private fun connect(input: String) {
        var h = input.trim().removePrefix("https://").removePrefix("http://").substringBefore("/")
        var port = prefs.getInt("port", 8443)
        if (h.contains(":")) {
            port = h.substringAfter(":").toIntOrNull() ?: 8443
            h = h.substringBefore(":")
        }
        if (h.isEmpty()) {
            msgTv.text = "Enter your PC's address first."
            return
        }
        serverHost = h
        prefs.edit().putString("host", h).putInt("port", port).apply()
        hostEt.setText(h)
        msgTv.text = ""
        diagnosed = false
        setup.visibility = View.GONE
        root.setBackgroundColor(Color.BLACK)
        web.visibility = View.VISIBLE
        val url = "https://$h:$port/sender.html"
        if (hasCamera()) {
            web.loadUrl(url)
            askNotificationPermission()
        } else {
            pendingUrl = url
            cameraLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun findMyPc() {
        val base = Discovery.subnetBase()
        if (base == null) {
            msgTv.text = "Join the same wifi as your PC first."
            return
        }
        setBusy(true)
        msgTv.setTextColor(0xCCFFFFFF.toInt())
        msgTv.text = "Searching ${base}x …"
        Thread {
            val found = Discovery.find(base)
            runOnUiThread { showFindResult(found) }
        }.start()
    }

    private fun showFindResult(found: Discovery.Found?) {
        setBusy(false)
        msgTv.setTextColor(0xFFFFD6D2.toInt())
        if (found == null) {
            msgTv.text = "Couldn't find ELIOR Studio. Check that serve.py is running and that this phone is on the same wifi, or type the address."
            return
        }
        if (!found.https) {
            msgTv.text = "Found your PC at ${found.ip}, but HTTPS is off. On the PC run: pip install cryptography, then restart serve.py."
            return
        }
        prefs.edit().putInt("port", found.httpsPort).apply()
        connect(found.ip)
    }

    private fun setBusy(busy: Boolean) {
        findBtn.isEnabled = !busy
        connectBtn.isEnabled = !busy
    }

    private fun requestLeave() {
        if (isLive) {
            AlertDialog.Builder(this)
                .setTitle("Stop streaming?")
                .setMessage("Leaving now stops your camera feed.")
                .setPositiveButton("Stop and leave") { _, _ -> showSetup(null) }
                .setNegativeButton("Keep streaming", null)
                .show()
        } else {
            showSetup(null)
        }
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ------------------------------------------------------------------ the camera page

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false   // lets the director's voice play without a tap
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_NO_CACHE      // always load the newest page from the PC
            userAgentString = userAgentString + " ELIOR/1.0"
        }
        web.setBackgroundColor(0xFF000000.toInt())
        web.addJavascriptInterface(Bridge(), "Elior")
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        web.webViewClient = object : WebViewClient() {
            // ELIOR Studio uses a self-signed certificate on your own network.
            // Trust it for your PC's address only, never for anything else.
            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                val host = Uri.parse(error?.url ?: "").host
                if (host != null && host == serverHost) handler?.proceed() else handler?.cancel()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return request?.url?.host != serverHost    // stay on your PC; block everything else
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (diagnosed || view == null || url == null || Uri.parse(url).host != serverHost) return
                diagnosed = true
                view.evaluateJavascript(
                    "(function(){return String(window.isSecureContext) + ',' + String(!!(navigator.mediaDevices && navigator.mediaDevices.getUserMedia));})()"
                ) { result ->
                    if (result == null || !result.contains("true,true")) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Camera is blocked by Android")
                            .setMessage("This phone's built-in browser engine says the page from your PC is not secure, so it refuses camera access.\n\nPlease send this line to your developer: $result")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                setLive(false)                              // a fresh page is never live yet
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true && web.visibility == View.VISIBLE) {
                    showSetup("Can't reach your PC at $serverHost. Is serve.py running, and is this phone on the same wifi?")
                }
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread { handlePermission(request) }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (pendingPermission == request) pendingPermission = null
            }
        }
    }

    private fun hasCamera(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** True when Android will no longer show the camera prompt (denied twice or "don't ask again"). */
    private fun cameraDeniedForGood(): Boolean =
        !hasCamera() && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)

    private fun offerSettings() {
        AlertDialog.Builder(this)
            .setTitle("Camera access is off")
            .setMessage("ELIOR needs the camera. Tap Open settings, then Permissions, then Camera, and choose Allow. Then reopen ELIOR.")
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun mediaResources(req: PermissionRequest): Array<String> =
        req.resources.filter {
            it == PermissionRequest.RESOURCE_VIDEO_CAPTURE || it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
        }.toTypedArray()

    private fun handlePermission(req: PermissionRequest) {
        if (req.origin.host != serverHost) {
            req.deny()
            return
        }
        val wanted = mediaResources(req)
        if (wanted.isEmpty()) {
            req.deny()
            return
        }
        val needed = mutableListOf<String>()
        if (wanted.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) needed += Manifest.permission.CAMERA
        if (wanted.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) needed += Manifest.permission.RECORD_AUDIO
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            req.grant(wanted)
        } else {
            pendingPermission?.deny()
            pendingPermission = req
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun setLive(on: Boolean) {
        if (on == isLive) return
        isLive = on
        holdLocks(on)
        val intent = android.content.Intent(this, LiveService::class.java)
        if (on) {
            try {
                ContextCompat.startForegroundService(this, intent)
            } catch (_: Exception) {
            }
        } else {
            stopService(intent)
        }
    }

    /**
     * While live, ask Android not to put the wifi radio into power-saving sleep (the usual cause of
     * sudden lag spikes on phones) and keep the processor awake.
     */
    private fun holdLocks(on: Boolean) {
        try {
            if (on) {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wifi.createWifiLock(mode, "elior:wifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                val power = getSystemService(Context.POWER_SERVICE) as PowerManager
                cpuLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "elior:live").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } else {
                wifiLock?.let { if (it.isHeld) it.release() }
                cpuLock?.let { if (it.isHeld) it.release() }
                wifiLock = null
                cpuLock = null
            }
        } catch (_: Exception) {
        }
    }

    /** What the camera page can ask the app to do. Only your own PC's page can reach this. */
    private inner class Bridge {
        @JavascriptInterface
        fun live(on: Boolean) {
            runOnUiThread { setLive(on) }
        }

        @JavascriptInterface
        fun changeServer() {
            runOnUiThread { requestLeave() }
        }

        @JavascriptInterface
        fun version(): String = "1.0"
    }
}
