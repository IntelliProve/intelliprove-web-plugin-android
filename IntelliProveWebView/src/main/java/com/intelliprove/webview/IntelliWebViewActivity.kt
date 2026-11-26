package com.intelliprove.webview

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Insets
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.*
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

interface IntelliWebViewDelegate {
    fun didReceivePostMessage(postMessage: String)
}

private object IntelliWebViewDelegateHolder {
    var delegate: IntelliWebViewDelegate? = null
}

class IntelliWebViewActivity : AppCompatActivity() {
    private val CAMERA_PERMISSION_REQUEST_CODE = 100
    private var pendingPermissionRequest: PermissionRequest? = null

    private lateinit var webView: WebView;
    // Set once Android has killed the WebView's renderer: the instance is dead from then on
    private var rendererGone = false
    // Last scan uuid the web app reported, so a dismiss we send on its behalf carries it too
    @Volatile var lastScanUuid: String? = null

    companion object {
        private const val urlStringKey = "urlStringKey"

        fun start(
            context: Context,
            urlString: String,
            delegate: IntelliWebViewDelegate?
        ) {
            IntelliWebViewDelegateHolder.delegate = delegate
            val intent = Intent(context, IntelliWebViewActivity::class.java).apply {
                putExtra(urlStringKey, urlString)
            }
            context.startActivity(intent)
        }
    }

    override fun onDestroy() {
        IntelliWebViewDelegateHolder.delegate = null
        if (!rendererGone) this.webView.destroy()
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        if (rendererGone) return
        webView.onPause() // Pauses JS timers
        webView.evaluateJavascript("window.dispatchEvent(new Event('appPaused'));", null)
        Log.d("WebViewActivity", "onPause triggered")
    }

    override fun onResume() {
        super.onResume()
        if (rendererGone) return
        webView.onResume()
        webView.evaluateJavascript("window.dispatchEvent(new Event('appResumed'));", null)
        Log.d("WebViewActivity", "onResume triggered")
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_intelliwebview)

        val urlString = intent.getStringExtra(urlStringKey)
        this.webView = findViewById<WebView>(R.id.webView)

        // Android 15+ draws this activity edge to edge. WebView 144+ passes the bar sizes to the
        // page (CSS env(safe-area-inset-*)) and the web app pads itself, so leave it full screen.
        // Older WebViews pass nothing, so keep the page clear of the bars ourselves. Either way the
        // navigation bar is made dark. Platform APIs only: the .aar ships without dependency
        // metadata, so hosts add no androidx for this.
        val webViewMajor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.')?.toIntOrNull()
        } else null
        val keepClearOfBars = webViewMajor == null || webViewMajor < 144
        // Edge to edge is only enforced from Android 15, so below Android 11 there is nothing to do
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            fitSystemBars(findViewById(R.id.root), pad = keepClearOfBars)
        }

        // Ensure text zoom is never higher than 115%
        webView.settings.textZoom = minOf(webView.settings.textZoom, 115)

        // Needed to run JavaScript and use the LocalStorage API - otherwise the web app won't work
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        // Remote debugging exposes the page, storage and traffic (incl. the action token), so only
        // allow it when the host app is a debug build. The setting is process-wide: never turn it off.
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        // Add a listener for the PostMessage API
        webView.addJavascriptInterface(IntelliWebAppInterface(this), "IntelliPostMessage")

        // Add a listener for WebView events, so we can inject some JavaScript at load time
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                Log.d("WebView", "Page finished loading")
                // Disable zoom
                val disableZoomJS = """
                    var meta = document.createElement('meta');
                    meta.name = 'viewport';
                    meta.content = 'width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no';
                    var head = document.getElementsByTagName('head')[0];
                    head.appendChild(meta);
                """.trimIndent()
                view?.evaluateJavascript(disableZoomJS, null)

                // Patch PostMessage API
                val postMessageJS = """
                    window.postMessage = function(data) {
                        var jsonString = JSON.stringify(data)
                        window.IntelliPostMessage.receivePostMessage(jsonString);
                    };
                """.trimIndent()
                view?.evaluateJavascript(postMessageJS, null)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url.toString()

                // Allow the WebView to handle reloads and same-origin URLs
                if (Uri.parse(url).host == Uri.parse(view?.url).host) {
                    return false // Let WebView load it
                }

                // Otherwise, open external links in browser
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                startActivity(intent)
                return true
            }

            // Android kills the renderer under memory pressure (or it crashes). Unless every
            // WebView handles this, Chromium kills the whole host app, so close the scan instead
            // and tell the host the same way the web app does when the user closes it.
            @RequiresApi(Build.VERSION_CODES.O) // Android only calls this from 8.0 (API 26) on
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                Log.e("WebView", "Render process gone (crashed: ${detail?.didCrash()})")
                rendererGone = true
                (view?.parent as? ViewGroup)?.removeView(view)
                view?.destroy()
                val dismiss = JSONObject()
                    .put("stage", "dismiss")
                    .put("uuid", lastScanUuid)
                    .put("data", JSONObject().put("hasResults", false))
                IntelliWebViewDelegateHolder.delegate?.didReceivePostMessage(dismiss.toString())
                finish()
                return true
            }
        }

        // Add listener for permissions, so we can dispatch the Camera Permissions check to Android
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                consoleMessage?.let {
                    Log.d("WebView", "${it.sourceId()}:${it.lineNumber()} - ${it.message()}")
                }
                return super.onConsoleMessage(consoleMessage)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.resources?.forEach { resource ->
                    when (resource) {
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                            // Check if CAMERA permission is granted
                            if (ContextCompat.checkSelfPermission(
                                    this@IntelliWebViewActivity,
                                    Manifest.permission.CAMERA
                            ) == PackageManager.PERMISSION_GRANTED) {
                                // Permission already granted, grant the camera permission
                                request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                            } else {
                                // Request CAMERA permission from the user
                                pendingPermissionRequest = request
                                ActivityCompat.requestPermissions(
                                    this@IntelliWebViewActivity,
                                    arrayOf(Manifest.permission.CAMERA),
                                    CAMERA_PERMISSION_REQUEST_CODE
                                )
                            }
                        }
                        else -> {
                            // Default handling: grant permissions for other resource requests
                            request.grant(arrayOf(resource))
                        }
                    }
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val newWebView = WebView(this@IntelliWebViewActivity)
                newWebView.settings.javaScriptEnabled = true

                newWebView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val url = request?.url.toString()
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        startActivity(intent) // Opens in external browser
                        return true
                    }

                    // Shares the main WebView's renderer, so it must handle the kill too or the app dies
                    @RequiresApi(Build.VERSION_CODES.O)
                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                        view?.destroy()
                        return true
                    }
                }

                val transport = resultMsg?.obj as? WebView.WebViewTransport
                transport?.webView = newWebView
                resultMsg?.sendToTarget()

                return true
            }
        }

        // Load URL in WebView
        urlString?.let { webView.loadUrl(it) }
    }

    // Edge to edge, gives the navigation bar a dark strip with light icons. With `pad` it also
    // pads the WebView's container clear of the system bars and cutout, and darkens the status
    // bar. The WebView then gets those insets zeroed, not consumed, so a WebView that reads them
    // cannot pad a second time. The keyboard inset passes through untouched: the WebView already
    // allows for its own position. Without `pad` the insets pass through whole: the page reads them.
    // On Android 14 and older the insets are zero here: nothing changes.
    @RequiresApi(Build.VERSION_CODES.R)
    private fun fitSystemBars(root: View, pad: Boolean) {
        val types = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        val dark = ColorDrawable(Color.BLACK)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(types)
            if (bars != Insets.NONE) {
                // Dark strips with light icons, so the padding reads as intentional. A window
                // background, not the root's: edge to edge, Android takes the navigation bar's
                // colour and icon shade from it (a light one forces dark icons).
                window.setBackgroundDrawable(dark)
                // Clear the legacy light-bar flags too, as androidx does: a theme may have set them.
                // Full screen the page draws behind the status bar, so its icons are left alone.
                val light = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS or
                    (if (pad) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS else 0)
                @Suppress("DEPRECATION")
                val legacyLight = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR or
                    (if (pad) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0)
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = window.decorView.systemUiVisibility and legacyLight.inv()
                window.insetsController?.setSystemBarsAppearance(0, light)
            }
            if (!pad) return@setOnApplyWindowInsetsListener insets
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.Builder(insets).setInsets(types, Insets.NONE).build()
        }
    }

    // When we need to ask permission for camera usage, we need to eventually patch its result through to the web app
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == CAMERA_PERMISSION_REQUEST_CODE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                // Permission granted, grant the camera permission to the WebView
                pendingPermissionRequest?.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
            } else {
                // Permission denied, deny the camera permission to the WebView
                pendingPermissionRequest?.deny()
            }
            pendingPermissionRequest = null
        } else {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }
    }
}

private class IntelliWebAppInterface(val webViewActivity: IntelliWebViewActivity) {
    @JavascriptInterface
    fun receivePostMessage(postMessage: String) {
        Log.d("PostMessage", postMessage)
        uuidFromJson(postMessage)?.let { webViewActivity.lastScanUuid = it }

        val stage = stageFromJson(postMessage)
        if (stage == "dismiss") {
            IntelliWebViewDelegateHolder.delegate?.didReceivePostMessage(postMessage)
            webViewActivity.finish()
        } else {
            IntelliWebViewDelegateHolder.delegate?.didReceivePostMessage(postMessage)
        }
    }

    private fun uuidFromJson(jsonString: String): String? {
        return try {
            JSONObject(jsonString).optString("uuid").ifEmpty { null }
        } catch (e: Exception) {
            null
        }
    }

    private fun stageFromJson(jsonString: String): String? {
        return try {
            val jsonObject = JSONObject(jsonString)
            jsonObject.getString("stage")
        } catch (e: Exception) {
            null
        }
    }
}
