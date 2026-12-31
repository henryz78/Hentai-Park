package com.hentaipark.hentai_park

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.ViewGroup
import android.webkit.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.SiteDocumentSession
import java.io.ByteArrayInputStream
import java.net.URI
import kotlin.coroutines.resume

internal fun isLoginChallenge(status: Int, headers: Map<String, String>?): Boolean =
    status in setOf(403, 429, 503) && headers?.any { (name, value) ->
        name.equals("cf-mitigated", ignoreCase = true) && value.trim().equals("challenge", ignoreCase = true)
    } == true

// HTTP 错误回调可能早于 onPageStarted。只有同一文档的下一次主请求才能清除验证状态。
internal class LoginChallenges {
    private val pending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun requested(url: String) { pending.remove(url.substringBefore('#')) }
    fun challenged(url: String) { pending.add(url.substringBefore('#')) }
    fun blocked(url: String) = url.substringBefore('#') in pending
}

// The page may navigate between the native origin check and script execution.
internal suspend fun WebView.loginStorage(address: String, keys: List<String>): Map<String, String> {
    val origin = "https://" + requireNotNull(URI(address).host).lowercase()
    val script = """
        (() => {
            if (location.origin !== ${JSONObject.quote(origin)}) return null;
            return ${JSONArray(keys)}.map(key => {
                const value = localStorage.getItem(key);
                return value && value.length <= 262144 ? value : null;
            });
        })()
    """.trimIndent()
    val result = withTimeoutOrNull(5000L) {
        suspendCancellableCoroutine<String?> { cont ->
            evaluateJavascript(script) { if (cont.isActive) cont.resume(it) }
        }
    }
    val currentOrigin = runCatching {
        val parsed = URI(url ?: return@runCatching null)
        if (parsed.scheme.equals("https", true) && parsed.port in listOf(-1, 443)) {
            "https://" + (parsed.host?.lowercase() ?: return@runCatching null)
        } else null
    }.getOrNull()
    if (currentOrigin != origin || result == null || result == "null") return emptyMap()
    val rows = JSONArray(result)
    return buildMap {
        keys.forEachIndexed { index, key ->
            (rows.opt(index) as? String)?.takeIf { it.isNotBlank() }?.let { put(key, it) }
        }
    }
}

internal fun WebView.siteSessionCookies(address: String): List<String> {
    val host = requireNotNull(URI(address).host)
    val manager = sourceCookieManager()
    return CookieManagerCompat.getCookieInfo(manager, address).map { header ->
        // Chromium 会在 host-only 条目中写入无前导点的 Domain。导入时恢复其主机范围。
        header.split(';').filterIndexed { index, field ->
            val hostOnlyDomain = field.substringBefore('=').trim().equals("domain", ignoreCase = true) &&
                field.substringAfter('=', "").trim().equals(host, ignoreCase = true)
            index == 0 || !hostOnlyDomain
        }.joinToString(";")
    }
}

@Composable
internal fun SiteDocumentPage(
    source: String,
    site: JSONObject,
    address: String,
    login: Boolean,
    prefs: ReaderPreferences,
    back: () -> Unit,
    completed: () -> Unit = back,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val siteName = site.optString("name").ifBlank { source }
    val supported = remember {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
            (!login || WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO))
    }
    val authHosts = remember(site, login) {
        if (login) site.optJSONObject("account")?.optJSONArray("loginDomains").strings() else emptyList()
    }
    var attempt by remember { mutableIntStateOf(0) }
    var session by remember { mutableStateOf<SiteDocumentSession?>(null) }
    var failure by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var pageTitle by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var hasRequestHeaders by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var main by remember { mutableStateOf<WebView?>(null) }
    var popup by remember { mutableStateOf<WebView?>(null) }
    var profile by remember { mutableStateOf<String?>(null) }
    var external by remember { mutableStateOf<String?>(null) }
    var page by remember { mutableStateOf(address) }
    var parentReady by remember { mutableStateOf(false) }
    var parentFailed by remember { mutableStateOf(false) }
    var autoCheckTrigger by remember { mutableIntStateOf(0) }
    val exit by rememberUpdatedState(back)

    LaunchedEffect(source, address, attempt) {
        var acquired: SiteDocumentSession? = null
        failure = false
        notice = null
        loaded = false
        progress = 0
        parentReady = false
        parentFailed = false
        if (!supported) return@LaunchedEffect
        try {
            sourceCall(context) { s, r -> acquired = s.siteDocument(source, address, login, r) }
            val grant = requireNotNull(acquired)
            session = grant
            while (grant.active() || checking) {
                delay(350)
            }
            failure = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure = true
        } finally {
            session = null
            acquired?.close()
        }
    }

    val grant = session
    fun siteUrl(raw: String): Boolean = runCatching {
        grant?.allows(raw) == true && allowedSiteDocument(URI(raw), site)
    }.getOrDefault(false)

    fun permitted(raw: String): Boolean {
        if (siteUrl(raw)) return true
        return login && grant?.active() == true && runCatching {
            allowedSiteDocument(URI(raw), JSONObject().put("domains", org.json.JSONArray(authHosts)))
        }.getOrDefault(false)
    }

    fun closePopup() {
        val previous = popup
        popup = null
        previous?.stopLoading()
        page = main?.url ?: address
        failure = parentFailed
        loaded = parentReady && siteUrl(page)
        if (loaded && login) autoCheckTrigger++
    }

    fun shutdown(view: WebView) {
        view.webChromeClient = null
        view.webViewClient = WebViewClient()
        view.stopLoading()
        view.destroy()
    }

    fun setup(view: WebView, child: Boolean) {
        // AndroidView 默认使用 WRAP_CONTENT，Chromium 可能把 CSS 视口高度算成 0。
        view.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(login)
            javaScriptCanOpenWindowsAutomatically = login
        }
        // 登录会话运行在独立站点 WebView Profile 中，仅登录流程允许第三方验证/SSO Cookie。
        WebViewCompat.getProfile(view).cookieManager.setAcceptThirdPartyCookies(view, login)
        view.setDownloadListener { _, _, _, _, _ -> }
        view.webViewClient = object : WebViewClient() {
            private val challenges = LoginChallenges()

            override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                val raw = req.url.toString()
                if (!req.isForMainFrame && raw == "about:blank") return false
                if (req.isForMainFrame && req.isRedirect && hasRequestHeaders &&
                    !req.url.host.equals(Uri.parse(address).host, true)
                ) return true
                val challengeSubresource = !req.isForMainFrame &&
                    (if (login) isLoginCaptchaResource(raw) else isCloudflareChallengeResource(raw))
                if (permitted(raw) || challengeSubresource) return false
                if (!login && req.isForMainFrame && req.hasGesture() && webAddress(raw) != null) external = raw
                return true
            }

            override fun shouldInterceptRequest(v: WebView, req: WebResourceRequest): WebResourceResponse? {
                val raw = req.url.toString()
                if (req.isForMainFrame) challenges.requested(raw)
                if (!req.isForMainFrame) {
                    val dest = req.requestHeaders.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value
                    val isSubframe = dest in setOf("iframe", "frame", "embed", "object")
                    if (!isSubframe) {
                        val httpsOrData = raw.startsWith("https://", true) || raw.startsWith("data:", true) || raw.startsWith("blob:", true)
                        if (httpsOrData) return null
                    }
                    if (raw == "about:blank") return null
                    val challengeSubresource = if (login) isLoginCaptchaResource(raw) else isCloudflareChallengeResource(raw)
                    if (challengeSubresource || runCatching { permitted(raw) }.getOrDefault(false)) return null
                    return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                }
                val allowMain = runCatching { permitted(raw) }.getOrDefault(false)
                if (allowMain) return null
                return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
            }

            override fun onPageStarted(v: WebView, url: String, icon: Bitmap?) {
                if (child && url == "about:blank") return
                if (!permitted(url)) {
                    v.stopLoading()
                    return
                }
                if (!child) {
                    parentReady = false
                    parentFailed = false
                }
                if (child || popup == null) {
                    loaded = false
                    failure = false
                    progress = 0
                    page = url
                    notice = null
                }
            }

            override fun onPageFinished(v: WebView, url: String) {
                if (challenges.blocked(url) || v.url != url || !permitted(url)) return
                if (!child && !parentFailed) parentReady = true
                if ((child || popup == null) && !failure) {
                    page = url
                    loaded = true
                    progress = 100
                    if (login && siteUrl(url)) autoCheckTrigger++
                }
            }

            fun pageFailed() {
                if (!child) {
                    parentFailed = true
                    parentReady = false
                }
                if (child || popup == null) {
                    failure = true
                    loaded = false
                }
            }

            override fun onReceivedError(v: WebView, req: WebResourceRequest, e: WebResourceError) {
                if (req.isForMainFrame) pageFailed()
            }

            override fun onReceivedHttpError(v: WebView, req: WebResourceRequest, r: WebResourceResponse) {
                if (!req.isForMainFrame) return
                // Keep an interactive challenge visible, without accepting it as a completed login.
                if (permitted(req.url.toString()) && isLoginChallenge(r.statusCode, r.responseHeaders)) {
                    challenges.challenged(req.url.toString())
                    if (!child) parentReady = false
                    if (child || popup == null) loaded = false
                } else if (!login) {
                    pageFailed()
                } else {
                    challenges.challenged(req.url.toString())
                    if (!child) parentReady = false
                    if (child || popup == null) loaded = false
                }
            }

            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                pageFailed()
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(req: PermissionRequest) { req.deny() }
            override fun onProgressChanged(v: WebView?, newProgress: Int) {
                if (child || popup == null) progress = newProgress.coerceIn(0, 100)
            }
            override fun onReceivedTitle(v: WebView?, title: String?) {
                if ((child || popup == null) && !title.isNullOrBlank()) pageTitle = title
            }
            override fun onCreateWindow(v: WebView, dialog: Boolean, gesture: Boolean, result: Message): Boolean {
                if (!login || child || popup != null || !siteUrl(v.url.orEmpty())) return false
                val transport = result.obj as? WebView.WebViewTransport ?: return false
                val name = profile ?: return false
                val next = WebView(context)
                WebViewCompat.setProfile(next, name)
                setup(next, true)
                popup = next
                loaded = false
                failure = false
                transport.webView = next
                result.sendToTarget()
                return true
            }
            override fun onCloseWindow(v: WebView) {
                if (v === popup) closePopup()
            }
        }
    }

    LaunchedEffect(main, grant) {
        val view = main ?: return@LaunchedEffect
        val current = grant ?: return@LaunchedEffect
        try {
            current.userAgent()?.let { view.settings.userAgentString = it }
            val manager = WebViewCompat.getProfile(view).cookieManager
            val rows = withContext(Dispatchers.IO) { current.forWebview() }
            for (row in rows) {
                val ok = suspendCancellableCoroutine<Boolean> { cont ->
                    manager.setCookie(row.address, row.header) { if (cont.isActive) cont.resume(it) }
                }
                check(ok)
            }
            val headers = current.requestHeaders()
            hasRequestHeaders = headers.isNotEmpty()
            if (current.active()) view.loadUrl(address, headers)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure = true
        }
    }

    fun checkLogin(reportFailure: Boolean = true) {
        val view = (popup ?: main) ?: return
        val current = grant ?: return
        val actual = view.url ?: return
        if (checking || !loaded || failure || !siteUrl(actual)) return
        fun samePage() = session === current && (popup ?: main) === view && view.url == actual && loaded && !failure
        fun stillActive() = samePage() && current.active()
        checking = true
        if (reportFailure) notice = null
        scope.launch {
            try {
                val keys = current.loginStorageKeys(actual)
                val values = if (keys.isEmpty()) emptyMap() else view.loginStorage(actual, keys)
                if (!stillActive()) return@launch
                if (!reportFailure && keys.isNotEmpty() && values.isEmpty()) return@launch
                val cookieInfo = view.siteSessionCookies(actual)
                val userAgent = view.settings.userAgentString
                if (!stillActive()) return@launch
                val loggedIn = sourceCall(context) { s, r ->
                    current.finishVerification(actual, cookieInfo, userAgent)
                    HomeSnapshots.invalidate(context, source)
                    if (keys.isEmpty()) s.siteAccount(source, r).loggedIn
                    else current.confirmWebLogin(actual, values, r)
                }
                if (loggedIn && samePage() && (keys.isNotEmpty() || current.active())) {
                    completed()
                } else if (reportFailure && stillActive()) {
                    notice = "尚未识别到登录，请确认网页显示账号后点击完成；如有验证提示，请先完成验证"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (reportFailure && stillActive()) notice = "站点加载失败，请重试"
            } finally {
                checking = false
            }
        }
    }

    // 对齐 v0.15.6 WebVerifyPage：每 1500ms 及加载完成时自动检测登录状态，无需反复手动点完成
    LaunchedEffect(login, grant, loaded, popup, autoCheckTrigger) {
        if (!login || grant == null || !loaded || popup != null) return@LaunchedEffect
        checkLogin(reportFailure = false)
        while (true) {
            delay(1500)
            if (loaded && !checking && !failure && popup == null && siteUrl(page)) {
                checkLogin(reportFailure = false)
            }
        }
    }

    fun navigateBack() {
        val view = popup ?: main
        when {
            view != null && view.canGoBack() -> view.goBack()
            popup != null -> closePopup()
            else -> exit()
        }
    }

    val headerTitle = if (login) {
        prefs.tr("登录 {value0}", mapOf("value0" to siteName))
    } else {
        pageTitle.ifBlank { siteName }
    }

    Dialog(onDismissRequest = ::navigateBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .padding(horizontal = ParkGap.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ParkBackButton(prefs, onClick = ::navigateBack)
                    Text(
                        text = headerTitle,
                        modifier = Modifier.weight(1f).padding(horizontal = ParkGap.xs),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(
                        enabled = !checking && supported,
                        onClick = { if (failure) attempt++ else (popup ?: main)?.reload() },
                    ) {
                        Icon(painterResource(R.drawable.refresh_action), prefs.tr("刷新"))
                    }
                    if (login) {
                        TextButton(
                            enabled = loaded && !checking && !failure && siteUrl(page),
                            onClick = { checkLogin(reportFailure = true) },
                        ) { Text(prefs.tr("完成")) }
                    } else {
                        IconButton(onClick = { external = page }) {
                            Icon(painterResource(R.drawable.open_external), prefs.tr("在浏览器中打开"))
                        }
                    }
                }

                // 3dp progress bar matching v0.15.6 SourceWebPage & WebVerifyPage
                if (progress in 1..99 && !failure) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                    )
                } else {
                    Spacer(Modifier.height(3.dp))
                }

                // Styled login status banner matching v0.15.6 WebVerifyPage
                if (login) {
                    val bannerText = notice ?: "请在页面中登录；已看到账号或正常资源页时，可点击完成重新检查登录状态"
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                            .padding(horizontal = ParkGap.page, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painterResource(R.drawable.nav_account),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = prefs.tr(bannerText),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                    }
                } else if (notice != null) {
                    Text(
                        text = prefs.tr(notice!!),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.xs),
                    )
                }

                when {
                    !supported -> Box(Modifier.fillMaxSize().padding(ParkGap.page), contentAlignment = Alignment.Center) {
                        Text(prefs.tr("当前设备无法隔离此站点的浏览器会话"))
                    }
                    failure -> Box(Modifier.fillMaxSize().padding(ParkGap.page), contentAlignment = Alignment.Center) {
                        SourceReadFailure(source, "站点加载失败，请重试", prefs) { attempt++ }
                    }
                    grant == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    else -> key(grant) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            AndroidView(
                                factory = { ctx ->
                                    WebView(ctx).also { view ->
                                        profile = PlayerProfiles.open(view, true)
                                        setup(view, false)
                                        main = view
                                    }
                                },
                                onRelease = { view ->
                                    if (main === view) main = null
                                    val name = WebViewCompat.getProfile(view).name
                                    shutdown(view)
                                    PlayerProfiles.release(name, context.applicationContext)
                                },
                                modifier = Modifier.fillMaxSize(),
                            )
                            val child = popup
                            if (child != null) key(child) {
                                AndroidView(
                                    factory = { child },
                                    onRelease = { v ->
                                        if (popup === v) popup = null
                                        shutdown(v)
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    external?.let { raw ->
        AlertDialog(
            onDismissRequest = { external = null },
            title = { Text(prefs.tr("在浏览器中打开")) },
            text = { Text(Uri.parse(raw).host.orEmpty()) },
            dismissButton = { TextButton(onClick = { external = null }) { Text(prefs.tr("取消")) } },
            confirmButton = {
                ParkButton(onClick = {
                    external = null
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(raw)))
                    } catch (_: android.content.ActivityNotFoundException) {
                        showParkToast(context, prefs.tr("无法打开原站"))
                    }
                }) { Text(prefs.tr("打开")) }
            },
        )
    }
}
