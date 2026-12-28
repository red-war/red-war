package com.redwar.flashbrowser

import android.net.Uri
import android.text.TextUtils
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.redwar.core.GameLink
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** Which Flash content fills the screen: none, only what makes up most of its page, or the largest on any page. */
enum class FlashFit { OFF, AUTO, ALWAYS }

/**
 * Plays Flash content by running the bundled Ruffle player (assets/ruffle, https://ruffle.rs) in every page.
 *
 * Calls [onConnectionChange] when the content has opened a connection to a server, or closed its last one.
 */
class FlashSupport(private val webView: WebView, onConnectionChange: (connected: Boolean) -> Unit) {
    private val assets = webView.context.assets
    private val sockets = FlashSockets(webView, onConnectionChange)
    private var injection: ScriptHandler? = null

    /** Ruffle needs WebAssembly features that came with Chromium 96. */
    val isSupported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
        chromiumVersion() >= 96

    val isEnabled get() = injection != null

    /** Whether content has a connection to a server, or is opening one. */
    val isConnected get() = sockets.isConnected

    private val latency get() = sockets.latency

    init {
        // This must never be removed again. WebViews crash when a page that is still open sends another message.
        if (isSupported) WebViewCompat.addWebMessageListener(webView, "flashSockets", ALL_ORIGINS, sockets)
    }

    /**
     * Applies to pages loaded afterwards.
     *
     * The script has to run ahead of the page's own, which often look for the Flash plugin as soon as they load. It leaves
     * out the game if there is a [NativeGame] for that.
     */
    fun configure(enabled: Boolean, fit: FlashFit, withoutGame: Boolean) {
        injection?.remove()
        injection = null
        if (enabled) {
            val flash = readAsset("flash.js").replace("/* ruffle.js */", readAsset("ruffle/ruffle.js"))
            val fitting = readAsset("fit.js").replace("/* mode */", fit.name.lowercase()).replace("/* game */", GameLink.HOST)
            val script = "if (!$withoutGame || location.host !== '${GameLink.HOST}') (() => {\n$flash\n$fitting\n})();"
            injection = WebViewCompat.addDocumentStartJavaScript(webView, script, ALL_ORIGINS)
        }
    }

    /** Applies to the current page. Passes on the size of the content that fills the screen, if there is any. */
    fun fit(fit: FlashFit, onFitted: (width: Int, height: Int) -> Unit = { _, _ -> }) {
        webView.evaluateJavascript("window.flashFit && flashFit('${fit.name.lowercase()}')") { result ->
            if (result != "null") JSONObject(result).run { onFitted(getInt("width"), getInt("height")) }
        }
    }

    /** Reserves some room below the content that fills the screen of the current page, given in its own pixels. */
    fun setFooter(width: Float, height: Float) =
        webView.evaluateJavascript("window.flashFooter && flashFooter($width, $height)", null)

    /** Shows the content that fills the screen of the current page larger than usual, with 1 as the usual size. */
    fun setScale(scale: Float) = webView.evaluateJavascript("window.flashScale && flashScale($scale)", null)

    /** Has the content of the current page expect a [VirtualMouse], or no longer do so. */
    fun setMouse(enabled: Boolean) = webView.evaluateJavascript("window.flashMouse && flashMouse($enabled)", null)

    /** Has the content of the current page go on quietly and at a low rate, until this is called with `false`. */
    fun setInBackground(inBackground: Boolean) = webView.evaluateJavascript("window.flashBackground && flashBackground($inBackground)", null)

    /** Passes on figures about how well the content of the current page runs, if there is any. */
    fun measure(onMeasured: (Figures?) -> Unit) = webView.evaluateJavascript("window.flashPerformance && flashPerformance()") { result ->
        val figures = if (result == "null") null else JSONObject(result).run {
            // The page draws each frame once, right after its script.
            Figures(
                time = getDouble("time"),
                pictures = getLong("framesDrawn"),
                drawingTime = null,
                frames = getLong("framesDrawn"),
                frameTime = getDouble("frameTime"),
                frameRate = getDouble("frameRate"),
                reactionTime = optDouble("reactionTime").takeUnless(Double::isNaN)?.toLong(),
                memory = getLong("memory"),
                latency = latency,
            )
        }
        onMeasured(figures)
    }

    fun close() = sockets.closeAll()

    /** Answers the requests that Ruffle can't make through the network. Runs on a background thread. */
    fun intercept(request: WebResourceRequest): WebResourceResponse? = when {
        request.url.host == ASSET_HOST -> openAsset(request.url.path.orEmpty().removePrefix("/"))
        isEnabled && isCrossOriginSwf(request) -> fetch(request)
        else -> null
    }

    fun isSwf(url: String, mimeType: String?) = mimeType == SWF_MIME_TYPE || hasSwfExtension(Uri.parse(url))

    /** Shows a SWF that was opened directly rather than embedded in a page. */
    fun play(url: String) {
        val page = """
            <!DOCTYPE html>
            <meta name="viewport" content="width=device-width">
            <style>html, body { height: 100%; margin: 0; background: #000; overflow: hidden }</style>
            <embed src="${TextUtils.htmlEncode(url)}" type="$SWF_MIME_TYPE" width="100%" height="100%">
        """.trimIndent()
        webView.loadDataWithBaseURL(url, page, "text/html", "utf-8", url)
    }

    private fun chromiumVersion() = Regex("""Chrome/(\d+)""")
        .find(WebSettings.getDefaultUserAgent(webView.context))?.groupValues?.get(1)?.toInt() ?: 0

    private fun readAsset(path: String) = assets.open(path).bufferedReader().use { it.readText() }

    private fun openAsset(path: String): WebResourceResponse {
        val stream = try {
            assets.open(path)
        } catch (_: FileNotFoundException) {
            return WebResourceResponse("text/plain", null, 404, "Not Found", null, null)
        }
        val mimeType = if (path.endsWith(".wasm")) "application/wasm" else "text/javascript"
        val headers = CORS_HEADERS + ("Content-Length" to stream.available().toString())
        return WebResourceResponse(mimeType, null, 200, "OK", headers, stream)
    }

    /**
     * Flash Player could load a SWF from any host, and sites commonly keep them on a separate one. Ruffle's requests
     * are subject to CORS, so those SWFs have to be fetched for it. This is done without the user's cookies.
     */
    private fun isCrossOriginSwf(request: WebResourceRequest): Boolean {
        if (request.isForMainFrame || request.method != "GET" || !hasSwfExtension(request.url)) return false
        val referer = request.requestHeaders["Referer"]?.let(Uri::parse) ?: return true
        return referer.scheme != request.url.scheme || referer.authority != request.url.authority
    }

    private fun fetch(request: WebResourceRequest): WebResourceResponse? = try {
        val connection = URL(request.url.toString()).openConnection() as HttpURLConnection
        request.requestHeaders.forEach(connection::setRequestProperty)
        if (connection.responseCode == HttpURLConnection.HTTP_OK) {
            WebResourceResponse(SWF_MIME_TYPE, null, 200, "OK", CORS_HEADERS, connection.inputStream)
        } else {
            connection.disconnect()
            null
        }
    } catch (_: IOException) {
        null
    }

    private fun hasSwfExtension(url: Uri) = url.path.orEmpty().endsWith(".swf", ignoreCase = true)

    companion object {
        /** Reserved by Android for serving app assets, so it never collides with a real site. */
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private const val SWF_MIME_TYPE = "application/x-shockwave-flash"
        private val ALL_ORIGINS = setOf("*")
        private val CORS_HEADERS = mapOf("Access-Control-Allow-Origin" to "*")
    }
}
