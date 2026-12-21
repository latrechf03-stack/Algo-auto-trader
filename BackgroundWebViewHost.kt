package com.algo.autotrader

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Owns the scanner WebView on the Android main thread.
 * Create/destroy this class only from MonitoringForegroundService.onCreate/onDestroy.
 * Do NOT attach this WebView to an Activity view hierarchy.
 *
 * The caller must attach the same native bridges used by the app before load().
 */
class BackgroundWebViewHost(
    context: Context,
    private val attachBridges: (WebView) -> Unit,
    private val onPageReady: (WebView) -> Unit,
    private val onError: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var loaded = false

    fun start() {
        main.post {
            if (webView != null) return@post
            try {
                val view = WebView(appContext)
                webView = view
                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = true
                    allowContentAccess = false
                    allowFileAccessFromFileURLs = false
                    allowUniversalAccessFromFileURLs = false
                    javaScriptCanOpenWindowsAutomatically = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    setSupportMultipleWindows(false)
                    if (android.os.Build.VERSION.SDK_INT >= 26) safeBrowsingEnabled = true
                }
                view.webChromeClient = WebChromeClient()
                view.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: android.webkit.WebResourceRequest?
                    ): Boolean {
                        val url = request?.url?.toString() ?: return true
                        return !request.isForMainFrame || url != TRUSTED_URL
                    }

                    @Suppress("DEPRECATION")
                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                        return url != TRUSTED_URL
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (url != TRUSTED_URL || loaded) return
                        loaded = true
                        onPageReady(view ?: return)
                    }
                }
                // Security: attach only bridges that are safe for the bundled local page.
                attachBridges(view)
                view.loadUrl(TRUSTED_URL)
            } catch (t: Throwable) {
                onError(t.message ?: t.javaClass.simpleName)
                destroyOnMain()
            }
        }
    }

    fun evaluate(script: String, callback: ((String?) -> Unit)? = null) {
        main.post {
            val view = webView
            if (view == null || !loaded) {
                callback?.invoke(null)
                return@post
            }
            view.evaluateJavascript(script, callback)
        }
    }

    fun isReady(): Boolean = loaded && webView != null

    fun destroy() {
        main.post { destroyOnMain() }
    }

    private fun destroyOnMain() {
        loaded = false
        webView?.apply {
            stopLoading()
            removeAllViews()
            removeJavascriptInterface("AlgoNative")
            removeJavascriptInterface("LiveTradingNative")
            removeJavascriptInterface("ReconciliationNative")
            destroy()
        }
        webView = null
    }

    companion object {
        private const val TRUSTED_URL = "file:///android_asset/index.html"
    }
}
