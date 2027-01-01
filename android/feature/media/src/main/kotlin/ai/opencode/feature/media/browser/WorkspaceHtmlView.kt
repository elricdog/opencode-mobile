package ai.opencode.feature.media

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.view.ViewGroup
import android.webkit.ClientCertRequest
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Renders one workspace HTML document in a fresh, confined WebView. */
@Composable
fun WorkspaceHtmlView(document: WorkspaceHtmlDocument, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { context -> WorkspaceHtmlContainer(context).apply { show(document) } },
        update = { container -> container.show(document) },
        onRelease = { container -> container.release() },
        modifier = modifier.fillMaxSize(),
    )
}

private class WorkspaceHtmlContainer(context: Context) : FrameLayout(context) {
    private var document: WorkspaceHtmlDocument? = null
    private var renderer: WorkspaceHtmlRenderer? = null

    fun show(next: WorkspaceHtmlDocument) {
        if (renderer != null && document === next) return
        release()
        document = next
        val created = WorkspaceHtmlRenderer(context, next, ::rendererGone)
        renderer = created
        addView(
            created.view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        created.start()
    }

    private fun rendererGone(failed: WorkspaceHtmlRenderer) {
        if (renderer !== failed) return
        val next = document
        renderer = null
        removeAllViews()
        if (next != null) {
            post {
                if (document === next && renderer == null) show(next)
            }
        }
    }

    fun release() {
        val current = renderer
        renderer = null
        document = null
        current?.release()
        removeAllViews()
    }
}

private class WorkspaceHtmlRenderer(
    context: Context,
    private val document: WorkspaceHtmlDocument,
    private val onGone: (WorkspaceHtmlRenderer) -> Unit,
) {
    private val origin = WorkspaceHtmlOrigin(document)
    private val released = AtomicBoolean(false)
    private val initialHtml = WorkspaceHtmlCsp.inject(document.html)

    val view: WebView = WebView(context)

    init {
        configure(view)
        view.webViewClient = Client()
    }

    fun start() {
        if (!released.get()) {
            view.loadDataWithBaseURL(origin.baseUrl, initialHtml, "text/html", "UTF-8", null)
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        view.stopLoading()
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun configure(view: WebView) {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            mediaPlaybackRequiresUserGesture = true
            // Intercepted HTTPS responses are local; every other network load stays blocked.
            blockNetworkLoads = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = false
            setGeolocationEnabled(false)
        }
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            !allowsNavigation(request.url.toString(), request.isForMainFrame)

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
            !allowsNavigation(url, isMainFrame = true)

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            intercept(request.url.toString(), request.isForMainFrame, request.requestHeaders)

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun shouldInterceptRequest(view: WebView, url: String): WebResourceResponse? =
            intercept(url, isForMainFrame = true, requestHeaders = emptyMap())

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            release()
            onGone(this@WorkspaceHtmlRenderer)
            return true
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
        }

        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
            handler.cancel()
        }

        override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) {
            request.cancel()
        }

    }

    private fun allowsNavigation(url: String, isMainFrame: Boolean): Boolean {
        if (released.get() || !isMainFrame) return false
        // The interceptor serves confined HTML and rejects every other main-frame response.
        return WorkspaceHtmlPaths.isConfinedNavigationUrl(url, origin.host)
    }

    private fun intercept(
        url: String,
        isForMainFrame: Boolean,
        requestHeaders: Map<String, String>,
    ): WebResourceResponse? {
        if (released.get()) return blocked()
        if (url.startsWith("data:", ignoreCase = true)) {
            return if (isDataResource(isForMainFrame, requestHeaders)) null else blocked()
        }
        val path = WorkspaceHtmlPaths.pathFromUrl(url, origin.host) ?: return blocked()
        if (isForMainFrame && path == document.normalizedVirtualPath) return htmlResponse(initialHtml)

        val mimeType = runCatching { document.source.mimeType(path) }.getOrNull() ?: return blocked()
        if (isForMainFrame && !WorkspaceHtmlPaths.isHtmlMime(mimeType)) return blocked()
        val bytes = read(path)
        if (released.get()) return blocked()
        if (bytes == null) return notFound()
        val html = WorkspaceHtmlPaths.isHtmlMime(mimeType)
        val body = if (html) {
            WorkspaceHtmlCsp.inject(String(bytes, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
        } else {
            bytes
        }
        return response(baseMimeType(mimeType), body, html = html)
    }

    /** WebView invokes interception off the UI thread; the source remains suspending for other callers. */
    private fun read(path: String): ByteArray? = try {
        runBlocking(Dispatchers.IO) { document.source.read(path) }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }

    private fun isDataResource(isForMainFrame: Boolean, requestHeaders: Map<String, String>): Boolean {
        if (isForMainFrame) return false
        val destination = requestHeaders.entries
            .firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }
            ?.value?.trim()?.lowercase(Locale.ROOT)
        return destination == null || destination in dataResourceDestinations
    }

    private fun htmlResponse(html: String): WebResourceResponse =
        response("text/html", html.toByteArray(Charsets.UTF_8), html = true)

    private fun response(
        mimeType: String,
        bytes: ByteArray,
        status: Int = 200,
        reason: String = "OK",
        html: Boolean = false,
    ): WebResourceResponse {
        val headers = mutableMapOf(
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
        )
        if (html) headers["Content-Security-Policy"] = WorkspaceHtmlCsp.POLICY
        return WebResourceResponse(
            mimeType,
            if (isTextMime(mimeType)) "utf-8" else null,
            status,
            reason,
            headers,
            ByteArrayInputStream(bytes),
        )
    }

    private fun blocked(): WebResourceResponse = response("text/plain", ByteArray(0), 403, "Forbidden")

    private fun notFound(): WebResourceResponse = response("text/plain", ByteArray(0), 404, "Not Found")

    private fun baseMimeType(mimeType: String): String =
        mimeType.substringBefore(';').trim().ifEmpty { "application/octet-stream" }

    private fun isTextMime(mimeType: String): Boolean {
        val base = baseMimeType(mimeType).lowercase(Locale.ROOT)
        return base.startsWith("text/") || base in textMimeTypes
    }

    private companion object {
        val dataResourceDestinations = setOf("image", "font", "audio", "video", "empty")
        val textMimeTypes = setOf(
            "application/javascript",
            "application/json",
            "application/xml",
            "image/svg+xml",
        )
    }
}
