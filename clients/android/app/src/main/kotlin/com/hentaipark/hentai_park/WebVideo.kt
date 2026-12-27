package com.hentaipark.hentai_park

import android.graphics.Bitmap
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.*
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import org.json.JSONObject
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.util.UUID
import uniffi.park_ffi.WebPlayback
import uniffi.park_ffi.WebPlaybackInterface
import java.util.concurrent.atomic.AtomicBoolean

// 只在主线程操作配置。进程被结束遗留的临时配置在下一次打开时回收。
internal object PlayerProfiles {
    private const val prefix = "park_web_video_"
    private const val confirmationPrefix = "park_source_confirmation_"
    private fun temporary(name: String) = name.startsWith(prefix) || name.startsWith(confirmationPrefix)
    private val active = mutableSetOf<String>()
    fun cleanup(context: Context, scan: Boolean = false) {
        val prefs = context.getSharedPreferences("web_playback",Context.MODE_PRIVATE)
        if ((!scan && !prefs.getBoolean("pending",false)) || !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        val profiles = ProfileStore.getInstance()
        val inactive = profiles.allProfileNames.filter { temporary(it) && it !in active }
        for (name in inactive) {
            // 先清理临时配置内的 Cookie 与 WebStorage，再删除配置（对齐 v0.15.6 WebVideoProfiles）
            try {
                profiles.getProfile(name)?.let { profile ->
                    runCatching { profile.cookieManager.removeAllCookies(null) }
                    runCatching { profile.webStorage.deleteAllData() }
                }
            } catch (_: Exception) {}
            // 部分 WebView 会延迟到进程退出才释放已载入的配置。
            try { profiles.deleteProfile(name) } catch (_: IllegalStateException) { continue }
        }
        if (profiles.allProfileNames.none(::temporary)) prefs.edit().remove("pending").apply()
    }
    fun open(view: WebView, siteConfirmation: Boolean = false): String {
        val context = view.context.applicationContext
        cleanup(context, scan = true)
        context.getSharedPreferences("web_playback",Context.MODE_PRIVATE).edit().putBoolean("pending",true).apply()
        val name = (if (siteConfirmation) confirmationPrefix else prefix) + UUID.randomUUID()
        WebViewCompat.setProfile(view, name)
        active.add(name)
        return name
    }
    fun release(name: String, context: Context) {
        active.remove(name)
        Handler(Looper.getMainLooper()).post { cleanup(context) }
    }
}

// 仅遍历 WebView 本身可读取的文档。位置与暂停意图只属于当前章节。
private suspend fun WebView.mediaState(operation: String): String? {
    val script = """
        (() => {
          function collect(root, out) {
            for (const el of root.querySelectorAll('video,audio')) out.push(el);
            if (!out.some(el => el.readyState > 0)) {
              for (const el of root.querySelectorAll('*')) {
                if (el.shadowRoot) collect(el.shadowRoot, out);
              }
            }
          }
          function visit(w) {
            try {
              const list = [];
              collect(w.document, list);
              list.sort((a, b) => Number(b.readyState > 0) - Number(a.readyState > 0) ||
                Number(!b.paused) - Number(!a.paused));
              for (const m of list) {
                const value = (() => { $operation })();
                if (value != null && value !== false) return value;
              }
              for (let i = 0; i < w.frames.length; i++) {
                const value = visit(w.frames[i]);
                if (value != null && value !== false) return value;
              }
            } catch (_) {}
            return null;
          }
          return visit(window);
        })()
    """.trimIndent()
    return evaluateMediaScript(script)
}

private suspend fun WebView.evaluateMediaScript(script: String): String? =
    suspendCancellableCoroutine { continuation ->
        evaluateJavascript(script) { result -> if (continuation.isActive) continuation.resume(result) }
    }

private const val pauseDocumentMedia = """
    (() => { function pause(w) {
        try {
            w.document.querySelectorAll('video,audio').forEach(m => m.pause());
            for (let i=0; i<w.frames.length; i++) pause(w.frames[i]);
        } catch (_) {}
    } pause(window); })()
"""

@Composable
internal fun WebVideo(target: WebPlayback, source: String, prefs: ReaderPreferences, savedPosition: Double?, savedPaused: Boolean,
                      onPosition: (Double, Boolean) -> Unit, onFullscreen: (Boolean) -> Unit, onFailure: (String) -> Unit) {
    DisposableEffect(target) { onDispose { target.close() } }
    val context = LocalContext.current
    suspend fun manifest(): JSONObject? {
        if (!prefs.confirmed) return null
        return try {
            JSONObject(sourceCall(context) { service, request -> service.sourceManifest(source, request) })
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
          catch (_: Exception) { null }
    }
    if (!remember { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }) {
        var play by remember(target) { mutableStateOf(true) }
        if (play) {
            InteractiveBrowser(prefs, source, video = target, savedPosition = savedPosition, savedPaused = savedPaused,
                manifest = { manifest() }, onPosition = onPosition, done = { play = false }, failed = onFailure)
        } else {
            androidx.compose.foundation.layout.Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                androidx.compose.material3.Button(onClick = { play = true }) { androidx.compose.material3.Text(prefs.tr("播放")) }
            }
        }
        return
    }
    VideoBrowser(target, prefs.confirmed, { manifest() }, savedPosition, savedPaused, onPosition, onFullscreen, onFailure)
}

@Composable
internal fun VideoBrowser(target: WebPlaybackInterface, confirmed: Boolean, loadManifest: suspend () -> JSONObject?,
                          savedPosition: Double?, savedPaused: Boolean, onPosition: (Double, Boolean) -> Unit,
                          onFullscreen: (Boolean) -> Unit, onFailure: (String) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appLocked = LocalAppLocked.current
    val active = remember(target) { AtomicBoolean(true) }
    DisposableEffect(target) { onDispose { synchronized(active) { active.set(false) } } }
    fun navigation(url: String, frame: Boolean) = synchronized(active) {
        active.get() && target.allowsNavigation(url, frame)
    }
    var browser by remember { mutableStateOf<WebView?>(null) }
    var profile by remember { mutableStateOf<String?>(null) }
    var document by remember(target) { mutableIntStateOf(0) }
    var backgroundDocument by remember(target) { mutableIntStateOf(-1) }
    var initialized by remember(target) { mutableStateOf(false) }
    var loadProgress by remember(target) { mutableIntStateOf(0) }
    LaunchedEffect(browser, document, target, confirmed) {
        val view = browser ?: return@LaunchedEffect
        val address = view.url ?: return@LaunchedEffect
        val observedDocument = document
        if (!confirmed || observedDocument == 0) return@LaunchedEffect
        val manifest = loadManifest() ?: return@LaunchedEffect
        val uri = runCatching { android.net.Uri.parse(address) }.getOrNull() ?: return@LaunchedEffect
        val host = uri.host ?: return@LaunchedEffect
        val domains = manifest.optJSONArray("domains") ?: return@LaunchedEffect
        if (!uri.scheme.equals("https", true) || (uri.port != -1 && uri.port != 443) ||
            (0 until domains.length()).none { i ->
                val domain = domains.optString(i).trim('.').lowercase()
                domain.isNotEmpty() && (host.equals(domain, true) || host.endsWith(".$domain", true))
            }) return@LaunchedEffect
        val confirmation = manifest.optJSONObject("network")?.optJSONObject("confirmation") ?: return@LaunchedEffect
        if (!active.get() || view.url != address) return@LaunchedEffect
        runDeclarativeConfirmation(view, address, confirmation, Handler(Looper.getMainLooper()),
            { !active.get() || view.url != address || document != observedDocument || !confirmed },
            timeoutMs = 15_000L, documentGeneration = { document.toLong() }) { _ -> }
    }
    var fullscreenView by remember { mutableStateOf<View?>(null) }
    var fullscreenCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    val fullscreenChanged by rememberUpdatedState(onFullscreen)
    fun exitFullscreen() {
        val callback = fullscreenCallback ?: return
        fullscreenCallback = null
        fullscreenView = null
        fullscreenChanged(false)
        callback.onCustomViewHidden()
    }
    BackHandler(enabled = fullscreenView != null) { exitFullscreen() }
    val visible by lifecycle.currentStateFlow.collectAsState()
    val positionCallback by rememberUpdatedState(onPosition)
    LaunchedEffect(browser, document, visible.isAtLeast(Lifecycle.State.STARTED), appLocked) {
        val view = browser ?: return@LaunchedEffect
        if (document == 0) return@LaunchedEffect
        if (!visible.isAtLeast(Lifecycle.State.STARTED) || appLocked) {
            view.evaluateMediaScript(pauseDocumentMedia)
            backgroundDocument = document
            // 切后台保留当前文档。返回时由网页决定是否继续，重建文档才恢复快照。
            view.onPause()
            return@LaunchedEffect
        }
        view.onResume()
        if (backgroundDocument == document) {
            // Chromium 可能随 WebView 恢复自行重启系统媒体会话。当前文档沿用显式暂停。
            view.evaluateMediaScript(pauseDocumentMedia)
            backgroundDocument = -1
        }
        var requestedPlayback = false
        while (true) {
            // 网页可在加载结束后才添加播放器。恢复成功前不以空时间轴覆盖已有位置。
            if (!initialized && savedPosition != null && savedPosition.isFinite() && savedPosition >= 0) {
                val status = view.mediaState("""
                    if (w.document.hidden) return false;
                    // 部分网页禁用预加载。仅恢复此前正在播放的媒体，当前文档最多请求一次。
                    if (!m.readyState) {
                      if ($savedPaused || $requestedPlayback || m.error || !m.currentSrc || !m.paused) return false;
                      m.play().catch(() => {});
                      return "requested";
                    }
                    if (Math.abs(m.currentTime - $savedPosition) > 0.25) m.currentTime = $savedPosition;
                    if ($savedPaused) m.pause(); else if (m.paused && !$requestedPlayback) m.play().catch(() => {});
                    return m.paused === $savedPaused ? true : "blocked";
                """.trimIndent())
                if (status == "\"requested\"") requestedPlayback = true
                if (status != "true" && status != "\"blocked\"") { delay(1000); continue }
            }
            initialized = true
            val raw = view.mediaState("return m.readyState ? {position:m.currentTime, paused:m.paused} : null;")
            val state = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
            val position = state?.optDouble("position") ?: Double.NaN
            if (state != null && position.isFinite() && position >= 0) positionCallback(position, state.optBoolean("paused", true))
            delay(1000)
        }
    }
    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
        AndroidView(factory = { context ->
            videoView(context, target).apply {
            val view = this
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            try {
                if (view !is SingleProfileWebView) profile = PlayerProfiles.open(view)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    allowContentAccess = false
                    allowFileAccess = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically = false
                }
                view.sourceCookieManager().setAcceptThirdPartyCookies(view, false)
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(
                            view,
                            """
                                document.addEventListener('visibilitychange', () => {
                                  if (document.hidden) document.querySelectorAll('video,audio').forEach(m => m.pause());
                                }, true);
                            """.trimIndent(),
                            setOf("*"),
                        )
                    }
                }
                setDownloadListener { _, _, _, _, _ -> }
                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        loadProgress = newProgress.coerceIn(0, 100)
                    }
                    override fun onShowCustomView(customView: View, callback: CustomViewCallback) {
                        if (fullscreenView != null || !active.get()) {
                            callback.onCustomViewHidden()
                            return
                        }
                        fullscreenCallback = callback
                        fullscreenView = customView
                        fullscreenChanged(true)
                    }
                    override fun onHideCustomView() = exitFullscreen()
                    override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                    override fun onCreateWindow(view: WebView?, dialog: Boolean, gesture: Boolean, result: Message?) = false
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                        !(!request.isForMainFrame && isCloudflareChallengeResource(request.url.toString())) &&
                            !navigation(request.url.toString(), !request.isForMainFrame)
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url.toString()
                        val allowed = when {
                            request.isForMainFrame -> navigation(url, false)
                            isCloudflareChallengeResource(url) -> true
                            request.requestHeaders.any { (k,v) -> k.equals("Sec-Fetch-Dest", true) && v in setOf("frame","iframe","object","embed") } ->
                                navigation(url, true)
                            else -> synchronized(active) { active.get() && target.allowsResource(url) }
                        }
                        return if (allowed) null else WebResourceResponse("text/plain","UTF-8",403,"Blocked",emptyMap(),ByteArrayInputStream(byteArrayOf()))
                    }
                    override fun onPageStarted(view: WebView, url: String, icon: Bitmap?) {
                        if (active.get() && !navigation(url, false)) {
                            view.stopLoading()
                            onFailure("播放器跳转地址未获授权")
                        }
                    }
                    override fun onPageFinished(view: WebView, url: String) {
                        if (active.get() && navigation(url, false)) {
                            // Chromium 的独立媒体文档有时将百分比布局解析为零高。
                            // 仅修正浏览器生成的空画面，嵌有播放器的普通网页自行布局。
                            view.evaluateJavascript("""
                                (() => {
                                  if (!document.contentType.startsWith('video/')) return;
                                  const m = document.querySelector('video');
                                  if (!m || m.getBoundingClientRect().height > 0) return;
                                  Object.assign(m.style, {inset:'0', width:'100vw', height:'100vh', objectFit:'contain'});
                                })()
                            """.trimIndent(), null)
                            initialized = false
                            document++
                        }
                    }
                    override fun onReceivedError(view: WebView, req: WebResourceRequest, error: WebResourceError) {
                        if (active.get() && req.isForMainFrame) onFailure("媒体播放失败")
                    }
                    override fun onReceivedHttpError(view: WebView, req: WebResourceRequest, errorResponse: WebResourceResponse) {
                        if (active.get() && req.isForMainFrame && errorResponse.statusCode >= 400) {
                            val cfMitigated = errorResponse.responseHeaders?.entries?.any {
                                it.key.equals("cf-mitigated", true) && it.value.contains("challenge", true)
                            } == true
                            if (!cfMitigated) onFailure("媒体播放失败")
                        }
                    }
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        onFailure("媒体播放失败")
                        return true
                    }
                }
                browser = view
                loadUrl(target.url())
            } catch (_: RuntimeException) { onFailure("请更新 Android System WebView 后重试网页播放") }
        }
    }, onRelease = { view ->
        exitFullscreen()
        view.webViewClient = WebViewClient()
        view.webChromeClient = null
        view.stopLoading()
        view.onPause()
        view.removeAllViews()
        view.destroy()
        browser = null
        profile?.let { PlayerProfiles.release(it, view.context.applicationContext) }
    }, modifier = Modifier.fillMaxSize())
        if (loadProgress in 0..99) {
            if (loadProgress == 0) {
                androidx.compose.material3.LinearProgressIndicator(
                    modifier = Modifier
                        .align(androidx.compose.ui.Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(3.dp),
                )
            } else {
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { loadProgress / 100f },
                    modifier = Modifier
                        .align(androidx.compose.ui.Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(3.dp),
                )
            }
        }
        fullscreenView?.let { customView ->
            AndroidView(factory = { context ->
                FrameLayout(context).apply {
                    setBackgroundColor(android.graphics.Color.BLACK)
                    addView(customView, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                    ))
                }
            }, onRelease = { it.removeAllViews() }, modifier = Modifier.fillMaxSize())
        }
    }

}
