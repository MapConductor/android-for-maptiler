package com.mapconductor.maptiler.raster

import com.mapconductor.core.raster.RasterHeaderRuleSet
import com.mapconductor.core.raster.RasterLayerState
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.WeakHashMap
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * [RasterLayerState] の `userAgent` / `extraHeaders` を MapTiler のタイル要求に載せる。
 *
 * MapTiler Android は WebView（MapLibre GL JS）でタイルを取る。ページの `fetch` には
 * User-Agent を差し替える口が無いので、WebView の [WebViewClient.shouldInterceptRequest] で
 * ラスタの配信ホスト宛の要求だけを横取りし、ヘッダを付けて取り直した応答を返す。
 *
 * WebViewClient は SDK が自分で差している（ページ読み込み完了を待つため）。奪わずに
 * [HeaderInterceptingClient] で包み、横取りしない要求と他のコールバックはすべて元へ流す。
 *
 * 規則は [RasterHeaderRuleSet.shared] に置く（MapLibre / Mappls と同じ置き場）。
 * ヘッダはラスタタイルの**配信ホスト宛にだけ**載せる。スタイルやベースマップのタイルは
 * 横取りしない。
 *
 * ios-sdk の `MapTilerRasterHeaderInjector` と同じ役割。
 */
object MapTilerRasterHeaderInjector {
    private const val TAG = "MapConductor"

    /** 地図を載せているビュー階層の根。ここから MapTiler の WebView を探す。 */
    private val roots: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())

    private val main = Handler(Looper.getMainLooper())

    /** 地図の準備ができたときに呼ぶ。根の下にある MapTiler の WebView を包む。 */
    fun attach(root: View) {
        roots += root
        if (wrapWebViews(root) == 0) {
            // 包めなかったまま黙っていると「ヘッダが載らない」とだけ見える。SDK の
            // WebViewClient のクラス名が変わったときにここへ来る。
            Log.w(TAG, "MapTiler: no MapTiler WebView found; raster userAgent/extraHeaders will not be sent")
        }
    }

    fun detach(root: View) {
        roots -= root
    }

    /** 登録元 1 つ分の規則を差し替える。 */
    @Synchronized
    fun apply(
        states: List<RasterLayerState>,
        owner: Any,
    ) {
        RasterHeaderRuleSet.shared.setRules(RasterHeaderRuleSet.makeRules(states), owner)
        // SDK はビューの付け直しで WebViewClient を差し直すことがある。規則が変わる
        // たびに包み直しておく（包み済みなら何もしない）。
        main.post { roots.toList().forEach { wrapWebViews(it) } }
    }

    /** 登録元 1 つ分の規則を外す。 */
    @Synchronized
    fun remove(owner: Any) {
        RasterHeaderRuleSet.shared.removeRules(owner)
    }

    /** [root] の下の MapTiler の WebView を包み、見つかった数を返す。 */
    private fun wrapWebViews(root: View): Int {
        var found = 0
        forEachWebView(root) { webView ->
            val client = webView.webViewClient
            if (client is HeaderInterceptingClient) {
                found++
            } else if (client.javaClass.name.startsWith(MAPTILER_PACKAGE)) {
                webView.webViewClient = HeaderInterceptingClient(client)
                found++
            }
        }
        return found
    }

    private fun forEachWebView(
        view: View,
        block: (WebView) -> Unit,
    ) {
        if (view is WebView) {
            block(view)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) forEachWebView(view.getChildAt(i), block)
        }
    }

    /**
     * 規則に合う GET を取り直す。失敗したら null（WebView 自身に取らせる）。
     *
     * WebView が付けたヘッダ（Accept, Referer, Origin など）はそのまま送り、規則の
     * ヘッダで上書きする。CORS の判定はこの応答のヘッダでページ側が行うので、
     * サーバの応答ヘッダもそのまま返す。
     */
    internal fun fetch(request: WebResourceRequest): WebResourceResponse? {
        if (!request.method.equals("GET", ignoreCase = true)) return null
        val url = request.url.toString()
        val rule = RasterHeaderRuleSet.shared.headersFor(url) ?: return null
        return try {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = true
            request.requestHeaders.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            rule.userAgent?.let { connection.setRequestProperty("User-Agent", it) }
            rule.extraHeaders.forEach { (key, value) -> connection.setRequestProperty(key, value) }

            val status = connection.responseCode
            val body: InputStream = (if (status >= 400) connection.errorStream else connection.inputStream) ?: EMPTY
            val headers =
                connection.headerFields
                    .filterKeys { it != null }
                    .mapValues { (_, values) -> values.joinToString(", ") }
            val contentType = connection.contentType
            val mimeType = contentType?.substringBefore(';')?.trim()?.ifEmpty { null } ?: "application/octet-stream"
            val encoding =
                contentType
                    ?.split(';')
                    ?.map { it.trim() }
                    ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
                    ?.substringAfter('=')
            // reasonPhrase は空だと例外になる。
            val reason = connection.responseMessage?.ifEmpty { null } ?: "OK"
            WebResourceResponse(mimeType, encoding, status, reason, headers, body)
        } catch (e: IOException) {
            Log.w(TAG, "MapTiler: raster tile fetch with headers failed for $url", e)
            null
        }
    }

    private const val MAPTILER_PACKAGE = "com.maptiler.maptilersdk."

    private val EMPTY: InputStream get() = ByteArray(0).inputStream()
}

/**
 * SDK の WebViewClient を包み、規則に合うタイル要求だけヘッダ付きで取り直す。
 * それ以外はすべて元の client へ渡す。
 */
private class HeaderInterceptingClient(
    private val inner: WebViewClient,
) : WebViewClient() {
    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest,
    ): WebResourceResponse? = MapTilerRasterHeaderInjector.fetch(request) ?: inner.shouldInterceptRequest(view, request)

    override fun shouldOverrideUrlLoading(
        view: WebView,
        request: WebResourceRequest,
    ): Boolean = inner.shouldOverrideUrlLoading(view, request)

    override fun onPageStarted(
        view: WebView,
        url: String?,
        favicon: Bitmap?,
    ) = inner.onPageStarted(view, url, favicon)

    override fun onPageFinished(
        view: WebView,
        url: String?,
    ) = inner.onPageFinished(view, url)

    override fun onLoadResource(
        view: WebView,
        url: String?,
    ) = inner.onLoadResource(view, url)

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError,
    ) = inner.onReceivedError(view, request, error)

    override fun onReceivedHttpError(
        view: WebView,
        request: WebResourceRequest,
        errorResponse: WebResourceResponse,
    ) = inner.onReceivedHttpError(view, request, errorResponse)

    override fun onReceivedSslError(
        view: WebView,
        handler: SslErrorHandler,
        error: SslError,
    ) = inner.onReceivedSslError(view, handler, error)

    override fun onRenderProcessGone(
        view: WebView,
        detail: RenderProcessGoneDetail,
    ): Boolean = inner.onRenderProcessGone(view, detail)
}
