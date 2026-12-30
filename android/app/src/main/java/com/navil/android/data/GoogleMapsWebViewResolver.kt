package com.navil.android.data

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.navil.android.model.GeoCoord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * Fallback resolver for Google Maps links (like CID-only `maps.app.goo.gl` shares)
 * where exact `!3d…!4d…` pin coordinates only appear after Google Maps JS updates
 * the URL client-side via `history.replaceState`.
 */
object GoogleMapsWebViewResolver {
    private const val TIMEOUT_MS = 12_000L
    private const val POLL_INTERVAL_MS = 350L

    suspend fun resolve(context: Context, initialUrl: String, timeoutMs: Long = TIMEOUT_MS): GeoCoord? {
        if (!SharedPlaceParser.isMapsLink(initialUrl)) return null
        val appContext = context.applicationContext
        return withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                val handler = Handler(Looper.getMainLooper())
                var finished = false
                var webView: WebView? = null
                var pollRunnable: Runnable? = null

                fun cleanup() {
                    pollRunnable?.let { handler.removeCallbacks(it) }
                    handler.removeCallbacksAndMessages(null)
                    webView?.let { view ->
                        runCatching {
                            view.stopLoading()
                            view.loadUrl("about:blank")
                            view.webViewClient = WebViewClient()
                            view.destroy()
                        }
                    }
                    webView = null
                }

                fun finish(coord: GeoCoord?) {
                    if (finished) return
                    finished = true
                    cleanup()
                    if (continuation.isActive) {
                        continuation.resume(coord)
                    }
                }

                fun inspectUrl(candidateUrl: String?): Boolean {
                    if (candidateUrl.isNullOrBlank() || !SharedPlaceParser.isMapsLink(candidateUrl)) return false
                    if (!finished) {
                        val exact = SharedPlaceParser.parseLink(candidateUrl, allowCameraFallback = false).coord
                        if (exact != null) {
                            finish(exact)
                        }
                    }
                    return true
                }

                val timeoutRunnable = Runnable { finish(null) }
                handler.postDelayed(timeoutRunnable, timeoutMs)

                try {
                    @SuppressLint("SetJavaScriptEnabled")
                    val view = WebView(appContext).apply {
                        settings.javaScriptEnabled = true
                        // Required by Google Maps JS to bootstrap client-side routing / history.replaceState.
                        settings.domStorageEnabled = true
                        settings.loadsImagesAutomatically = false
                        settings.blockNetworkImage = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.userAgentString =
                            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val nextUrl = request?.url?.toString() ?: return true
                                return !inspectUrl(nextUrl)
                            }

                            override fun doUpdateVisitedHistory(
                                view: WebView?,
                                url: String?,
                                isReload: Boolean
                            ) {
                                super.doUpdateVisitedHistory(view, url, isReload)
                                inspectUrl(url)
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                inspectUrl(url)
                            }
                        }
                    }
                    webView = view

                    val poller = object : Runnable {
                        override fun run() {
                            if (finished) return
                            val activeView = webView ?: return
                            inspectUrl(activeView.url)
                            if (finished) return
                            runCatching {
                                activeView.evaluateJavascript("window.location.href") { raw ->
                                    if (finished || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                                    val unquoted = runCatching {
                                        JSONTokener(raw).nextValue() as? String
                                    }.getOrNull() ?: raw.trim('"')
                                    inspectUrl(unquoted)
                                }
                            }
                            if (!finished) {
                                handler.postDelayed(this, POLL_INTERVAL_MS)
                            }
                        }
                    }
                    pollRunnable = poller
                    view.loadUrl(initialUrl)
                    handler.postDelayed(poller, POLL_INTERVAL_MS)
                } catch (_: Exception) {
                    finish(null)
                } catch (_: UnsatisfiedLinkError) {
                    finish(null)
                }

                continuation.invokeOnCancellation {
                    handler.post { finish(null) }
                }
            }
        }
    }
}
