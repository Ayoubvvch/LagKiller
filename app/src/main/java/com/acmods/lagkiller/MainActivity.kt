package com.acmods.lagkiller

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.view.View
import android.webkit.*
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var monitor: SystemMonitor
    private lateinit var controller: AppActionController
    private var lastBackPressTime = 0L
    private var isFirstResume = true

    // RAM cache for compact 96x96 PNG app icons
    private val iconCache = object : LruCache<String, ByteArray>(200) {}
    private lateinit var iconDiskDir: File

    private val immutableIconHeaders = mapOf(
        "Cache-Control" to "public, max-age=31536000, immutable"
    )

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Deep OLED Obsidian Bars (#070A12)
        val bgColor = Color.parseColor("#070A12")
        window.statusBarColor = bgColor
        window.navigationBarColor = bgColor
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        iconDiskDir = File(cacheDir, "app_icons_v2").apply { if (!exists()) mkdirs() }
        monitor = SystemMonitor(this)
        controller = AppActionController(this)

        webView = WebView(this).apply {
            setBackgroundColor(bgColor)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                offscreenPreRaster = true
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(false)
                displayZoomControls = false
            }
        }
        setContentView(webView)

        webView.addJavascriptInterface(
            LagKillerBridge(this, webView, monitor, controller),
            "LagKillerBridge"
        )

        val assetLoader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val url = request.url.toString()

                if (url.contains("/app-icon/")) {
                    val pkg = url.substringAfter("/app-icon/").substringBefore(".png")
                    val iconBytes = getAppIconBytes(pkg)
                    if (iconBytes != null) {
                        return WebResourceResponse(
                            "image/png",
                            null,
                            200,
                            "OK",
                            immutableIconHeaders,
                            ByteArrayInputStream(iconBytes)
                        )
                    }
                    return WebResourceResponse("image/png", null, 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }

                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean = false
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("LagKiller")
                    .setMessage(message ?: "")
                    .setPositiveButton("موافق") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("LagKiller")
                    .setMessage(message ?: "")
                    .setPositiveButton("تأكيد") { _, _ -> result?.confirm() }
                    .setNegativeButton("إلغاء") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.handleBackPressed && window.handleBackPressed();") { res ->
                    if (res == "true") return@evaluateJavascript
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressTime < 2000) {
                        finish()
                    } else {
                        lastBackPressTime = now
                        Toast.makeText(this@MainActivity, "اضغط رجوع مرة أخرى للخروج", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })

        // ZERO automatic system scan or su spawn on launch!
        // Only load the UI instantaneously; Pinned app states hydrate via <2ms PackageManager check.
        webView.loadUrl("https://appassets.androidplatform.net/assets/web/index.html")
    }

    private fun getAppIconBytes(packageName: String): ByteArray? {
        if (!RootShell.isValidPackageName(packageName)) return null

        // 1. RAM LruCache (<0.1ms)
        iconCache.get(packageName)?.let { return it }

        // 2. Compact 96x96 Disk Cache (~0.5ms)
        val diskFile = File(iconDiskDir, "$packageName.png")
        if (diskFile.exists() && diskFile.length() > 0) {
            try {
                val bytes = diskFile.readBytes()
                iconCache.put(packageName, bytes)
                return bytes
            } catch (_: Exception) {}
        }

        // 3. Extract once (including disabled apps!), downscale to 96x96 for 85% less RAM/decode cost
        return try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                PackageManager.MATCH_DISABLED_COMPONENTS
            } else {
                0
            }
            val appInfo = packageManager.getApplicationInfo(packageName, flags)
            val drawable = packageManager.getApplicationIcon(appInfo)
            val bitmap = drawableToCompactBitmap(drawable, 96)
            val stream = ByteArrayOutputStream(8192)
            bitmap.compress(Bitmap.CompressFormat.PNG, 85, stream)
            bitmap.recycle()
            val bytes = stream.toByteArray()
            try { diskFile.writeBytes(bytes) } catch (_: Exception) {}
            iconCache.put(packageName, bytes)
            bytes
        } catch (_: Exception) {
            null
        }
    }

    private fun drawableToCompactBitmap(drawable: Drawable, maxSize: Int): Bitmap {
        val rawW = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else maxSize
        val rawH = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else maxSize

        val scale = minOf(1f, maxSize.toFloat() / maxOf(rawW, rawH).toFloat())
        val targetW = (rawW * scale).toInt().coerceAtLeast(1)
        val targetH = (rawH * scale).toInt().coerceAtLeast(1)

        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            val src = drawable.bitmap
            return Bitmap.createScaledBitmap(src, targetW, targetH, true)
        }

        val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, targetW, targetH)
        drawable.draw(canvas)
        return bitmap
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        // Keep pinned app states fresh on return (e.g., after using WhatsApp Business)
        // Takes <2ms via in-process PackageManager — ZERO root shell, ZERO lag!
        if (!isFirstResume) {
            lifecycleScope.launch(Dispatchers.IO) {
                val pinnedJson = monitor.getPinnedAppsLiveStatus().toString()
                withContext(Dispatchers.Main) {
                    webView.evaluateJavascript("window.onPinnedStatusReceived && window.onPinnedStatusReceived($pinnedJson);", null)
                }
            }
        }
        isFirstResume = false
    }

    override fun onPause() {
        super.onPause()
        webView.onPause()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }

    class LagKillerBridge(
        private val activity: MainActivity,
        private val webView: WebView,
        private val monitor: SystemMonitor,
        private val controller: AppActionController
    ) {

        private fun dispatchJs(code: String) {
            activity.runOnUiThread {
                if (!activity.isDestroyed) {
                    webView.evaluateJavascript(code, null)
                }
            }
        }

        @JavascriptInterface
        fun getBootPayload(): String = monitor.getBootPayload()

        @JavascriptInterface
        fun getInstantCachedStats(): String = monitor.getLastSavedStats()

        @JavascriptInterface
        fun requestPinnedStatusAsync() {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val pinnedJson = monitor.getPinnedAppsLiveStatus().toString()
                dispatchJs("window.onPinnedStatusReceived && window.onPinnedStatusReceived($pinnedJson);")
            }
        }

        @JavascriptInterface
        fun togglePin(pkg: String): String {
            monitor.togglePin(pkg)
            return monitor.getPinnedAppsLiveStatus().toString()
        }

        @JavascriptInterface
        fun requestLightAppsAsync() {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val json = monitor.getLightInstalledApps()
                dispatchJs("window.onLightAppsReceived && window.onLightAppsReceived($json);")
            }
        }

        @JavascriptInterface
        fun requestScanAsync() {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val statsJson = monitor.getSystemStats()
                dispatchJs("window.onSystemStatsReceived && window.onSystemStatsReceived($statsJson);")
            }
        }

        @JavascriptInterface
        fun checkRootAsync() {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val granted = RootShell.isRootAvailable(forceRecheck = false)
                dispatchJs("window.onRootStatusReceived && window.onRootStatusReceived($granted);")
            }
        }

        @JavascriptInterface
        fun forceStopAsync(pkg: String, reqId: String) {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val res = controller.forceStop(pkg)
                val safeReq = JSONObject.quote(reqId)
                dispatchJs("window.onActionResult && window.onActionResult($safeReq, $res);")
            }
        }

        @JavascriptInterface
        fun suspendAppAsync(pkg: String, reqId: String) {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val res = controller.suspendApp(pkg)
                val safeReq = JSONObject.quote(reqId)
                dispatchJs("window.onActionResult && window.onActionResult($safeReq, $res);")
            }
        }

        @JavascriptInterface
        fun unsuspendAppAsync(pkg: String, reqId: String) {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val res = controller.unsuspendApp(pkg)
                val safeReq = JSONObject.quote(reqId)
                dispatchJs("window.onActionResult && window.onActionResult($safeReq, $res);")
            }
        }

        @JavascriptInterface
        fun freezeAppAsync(pkg: String, reqId: String) {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val res = controller.freezeApp(pkg)
                val safeReq = JSONObject.quote(reqId)
                dispatchJs("window.onActionResult && window.onActionResult($safeReq, $res);")
            }
        }

        @JavascriptInterface
        fun unfreezeAppAsync(pkg: String, reqId: String) {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val res = controller.unfreezeApp(pkg)
                val safeReq = JSONObject.quote(reqId)
                dispatchJs("window.onActionResult && window.onActionResult($safeReq, $res);")
            }
        }

        @JavascriptInterface
        fun unfreezeAndLaunchAsync(pkg: String, reqId: String) {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val res = controller.unfreezeAndLaunch(pkg)
                val safeReq = JSONObject.quote(reqId)
                dispatchJs("window.onActionResult && window.onActionResult($safeReq, $res);")
            }
        }

        @JavascriptInterface
        fun launchApp(pkg: String): String {
            return controller.launchApp(pkg)
        }

        @JavascriptInterface
        fun freezeBatchAsync(pkgsJson: String, reqId: String) {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val res = controller.freezeBatch(pkgsJson)
                val safeReq = JSONObject.quote(reqId)
                dispatchJs("window.onBatchFreezeResult && window.onBatchFreezeResult($safeReq, $res);")
            }
        }

        @JavascriptInterface
        fun quickBoostAsync() {
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val res = controller.quickBoost()
                dispatchJs("window.onQuickBoostResult && window.onQuickBoostResult($res);")
            }
        }

        @JavascriptInterface
        fun getAppVersion(): String {
            return try {
                activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "2.0.0"
            } catch (_: Exception) {
                "2.0.0"
            }
        }

        // Legacy compatibility stubs (non-blocking if ever called)
        @JavascriptInterface
        fun forceStop(pkg: String): String {
            forceStopAsync(pkg, "")
            return JSONObject().put("success", true).toString()
        }

        @JavascriptInterface
        fun freezeApp(pkg: String): String {
            freezeAppAsync(pkg, "")
            return JSONObject().put("success", true).toString()
        }

        @JavascriptInterface
        fun unfreezeApp(pkg: String): String {
            unfreezeAppAsync(pkg, "")
            return JSONObject().put("success", true).toString()
        }

        @JavascriptInterface
        fun isRootGranted(): Boolean = RootShell.getCachedRootStatus() ?: false
    }
}
