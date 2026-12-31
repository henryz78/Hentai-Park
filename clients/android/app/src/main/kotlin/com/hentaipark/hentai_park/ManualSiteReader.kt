package com.hentaipark.hentai_park

import android.content.Context
import android.graphics.Bitmap
import android.webkit.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.park_ffi.*
import java.io.ByteArrayInputStream
import java.net.URI
import kotlin.coroutines.resume

internal class ManualSiteReader {
    internal enum class Decision { DISMISS, REVIEWED, READ_AGAIN }
    internal class Prompt(val page: ManualRead, val answer: CompletableDeferred<Decision>)
    private val queue = Mutex()
    private val verifiedAtByOrigin = mutableMapOf<String, Long>()
    private val dismissedAtByOrigin = mutableMapOf<String, Long>()
    var prompt by mutableStateOf<Prompt?>(null)
        private set

    private fun originKey(url: String): String? = runCatching {
        verificationHost(url)?.let { "https://$it" }
    }.getOrNull()

    suspend fun read(context: Context, load: (SourceService, Request) -> BrowseResult): String =
        read(context, true, load)

    suspend fun read(context: Context, interactive: Boolean, load: (SourceService, Request) -> BrowseResult): String {
        return resolve(context, interactive) { deliver ->
            sourceCall(context) { service, request -> deliver(load(service, request)) }
        }
    }

    suspend fun homePage(
        context: Context, source: String, arguments: String, interactive: Boolean,
    ): String = resolve(context, interactive) { deliver ->
        var page: HomeFeedPage? = null
        try {
            HomeFeedQueue.run({ page?.canRetry() == true }) {
                sourceCall(context) { service, request ->
                    val current = page ?: service.homeFeedPage(source, arguments, request).also { page = it }
                    deliver(current.read(request))
                }
            }
        } finally {
            page?.close()
        }
    }

    private suspend fun resolve(
        context: Context, interactive: Boolean,
        load: suspend ((BrowseResult) -> Unit) -> Unit,
    ): String {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        var result: BrowseResult? = null
        try {
            // Assign before returning from IO so cancellation can't leak the confirmation handle.
            load { result = it }
            result?.content?.let { return it }
            val page = checkNotNull(result?.confirmation)
            if (!interactive) throw SourceFailure.ConfirmationRequired()
            val origin = originKey(page.url())?.let { "${page.confirmationPartition()}:$it" }
            val decision = queue.withLock {
                if (origin != null) {
                    val verifiedAt = verifiedAtByOrigin[origin]
                    if (verifiedAt != null && verifiedAt >= startedAt && page.canReadAgain()) {
                        return@withLock Decision.READ_AGAIN
                    }
                    val dismissedAt = dismissedAtByOrigin[origin]
                    if (dismissedAt != null && dismissedAt >= startedAt) {
                        return@withLock Decision.DISMISS
                    }
                }
                val ask = Prompt(page, CompletableDeferred())
                prompt = ask
                val choice = try { ask.answer.await() } finally { prompt = null }
                val now = android.os.SystemClock.elapsedRealtime()
                if (origin != null) {
                    when (choice) {
                        Decision.READ_AGAIN -> verifiedAtByOrigin[origin] = now
                        Decision.DISMISS -> dismissedAtByOrigin[origin] = now
                        Decision.REVIEWED -> {}
                    }
                }
                choice
            }
            if (decision != Decision.READ_AGAIN) throw ManualReadDismissed(decision == Decision.REVIEWED)
            return sourceCall(context) { _, request -> page.readAgain(request) }
        } finally {
            result?.confirmation?.close()
        }
    }
}

internal class ManualReadDismissed(val reviewed: Boolean) : Exception()

internal fun isCloudflareChallengeResource(raw: String): Boolean = runCatching {
    val uri = URI(raw)
    uri.scheme.equals("https", true) &&
        uri.host.equals("challenges.cloudflare.com", true) &&
        uri.rawUserInfo == null &&
        uri.port in listOf(-1, 443)
}.getOrDefault(false)

private val loginCaptchaDomains = listOf(
    "challenges.cloudflare.com",
    "google.com",
    "recaptcha.net",
    "hcaptcha.com",
    "newassets.hcaptcha.com",
    "gstatic.com",
)

internal fun isLoginCaptchaResource(raw: String): Boolean = runCatching {
    val uri = URI(raw)
    val host = uri.host?.lowercase(java.util.Locale.ROOT) ?: return@runCatching false
    uri.scheme.equals("https", true) &&
        uri.rawUserInfo == null &&
        uri.port in listOf(-1, 443) &&
        loginCaptchaDomains.any { host == it || host.endsWith(".$it") }
}.getOrDefault(false)

@Composable
internal fun rememberSiteReader(prefs: ReaderPreferences): ManualSiteReader {
    val reader = remember { ManualSiteReader() }
    reader.prompt?.let { ask ->
        key(ask) {
            var visiting by remember { mutableStateOf(false) }
            if (visiting) {
                val mayRead = remember { ask.page.canReadAgain() }
                ManualSitePage(ask.page.url(), prefs, if (mayRead) "重新读取原内容" else "完成",
                    cancel = { ask.answer.complete(ManualSiteReader.Decision.DISMISS) },
                    finish = { ask.answer.complete(if (mayRead) ManualSiteReader.Decision.READ_AGAIN else ManualSiteReader.Decision.REVIEWED) },
                    confirmation = ask.page.takeIf { mayRead })
            } else AlertDialog(
                onDismissRequest = { ask.answer.complete(ManualSiteReader.Decision.DISMISS) },
                title = { Text(prefs.tr("去确认")) },
                text = { Text(URI(ask.page.url()).host) },
                confirmButton = { TextButton(onClick = { visiting = true }) { Text(prefs.tr("打开原站")) } },
                dismissButton = { TextButton(onClick = { ask.answer.complete(ManualSiteReader.Decision.DISMISS) }) { Text(prefs.tr("取消")) } },
            )
        }
    }
    return reader
}

internal fun streamFailure(route: PlaybackSession?): SourceFailure? = try {
    route?.checkStream()
    null
} catch (problem: SourceFailure) { problem }

/** Offer the same isolated site window to a foreground reader or player. */
@Composable
internal fun SourceRetry(source: String, prefs: ReaderPreferences, problem: SourceFailure?,
                         message: String, original: PlaybackConfirmation? = null, retry: () -> Unit) {
    if (problem !is SourceFailure.ConfirmationRequired) {
        Failure(problem?.let(::sourceMessage) ?: message, prefs::tr, retry)
        return
    }
    val context = LocalContext.current
    var visiting by remember(source, problem) { mutableStateOf(false) }
    var failure by remember(source, problem) { mutableStateOf<String?>(null) }
    var page by remember(source, problem) { mutableStateOf<PlaybackConfirmation?>(null) }
    Column {
        Text(prefs.tr(failure ?: sourceMessage(problem)))
        TextButton(enabled = !visiting, onClick = { visiting = true }) { Text(prefs.tr("去确认")) }
        TextButton(enabled = !visiting, onClick = retry) { Text(prefs.tr("重试")) }
    }
    LaunchedEffect(source, problem, visiting, original) {
        if (!visiting || original != null) return@LaunchedEffect
        var grant: PlaybackConfirmation? = null
        try {
            sourceCall(context) { service, request ->
                grant = service.playbackConfirmation(source, request)
            }
            page = grant
            awaitCancellation()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failure = sourceMessage(e); visiting = false }
        finally {
            page = null
            grant?.session?.close()
        }
    }
    if (visiting) (original ?: page)?.let { ticket ->
        ManualSitePage(ticket.url, prefs, "重新读取原内容",
            cancel = { visiting = false },
            finish = { visiting = false; retry() }, playback = ticket)
    }
}

@Composable
internal fun ManualSitePage(
    address: String,
    prefs: ReaderPreferences,
    action: String,
    cancel: () -> Unit,
    finish: () -> Unit,
    confirmation: ManualRead? = null,
    playback: PlaybackConfirmation? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val host = remember(address) { URI(address).host }
    val supported = remember {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
            ((confirmation == null && playback == null) || WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO))
    }
    var failure by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    var profile by remember { mutableStateOf<String?>(null) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var session by remember { mutableStateOf<SiteDocumentSession?>(null) }
    var committing by remember { mutableStateOf(false) }
    var generation by remember { mutableLongStateOf(0L) }
    var pending by remember { mutableStateOf(false) }

    fun allowed(raw: String): Boolean {
        if (session?.allows(raw) == true) return true
        return try {
            val uri = URI(raw)
            uri.scheme.equals("https", true) && uri.host.equals(host, true) &&
                uri.rawUserInfo == null && uri.port in listOf(-1, 443)
        } catch (_: Exception) {
            false
        }
    }

    LaunchedEffect(web, confirmation, playback, retry) {
        val view = web ?: return@LaunchedEffect
        failure = false
        if (confirmation == null && playback == null) {
            view.loadUrl(address)
            return@LaunchedEffect
        }
        var window: SiteDocumentSession? = null
        try {
            if (confirmation != null) {
                sourceCall(context) { _, request -> window = confirmation.session(request) }
            }
            val grant = checkNotNull(playback?.session ?: window)
            grant.userAgent()?.let { view.settings.userAgentString = it }
            val cookies = WebViewCompat.getProfile(view).cookieManager
            val rows = withContext(Dispatchers.IO) { grant.forWebview() }
            for ((url, header) in rows) {
                if (!grant.allows(url) && !allowed(url)) continue
                check(suspendCancellableCoroutine { done ->
                    cookies.setCookie(url, header) { if (done.isActive) done.resume(it) }
                })
            }
            if (!grant.active()) {
                failure = true
                return@LaunchedEffect
            }
            session = grant
            view.loadUrl(address, grant.requestHeaders())
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure = true
        } finally {
            session = null
            window?.close()
        }
    }

    fun confirm() {
        if (confirmation == null && playback == null) {
            finish()
            return
        }
        val view = web ?: return
        val grant = session ?: return
        val sameSite = view.url?.takeIf(::allowed) ?: return
        if (!loaded || failure || committing || confirmation?.canReadAgain() == false || !grant.active()) return
        val document = generation
        fun current() = web === view && session === grant && generation == document && loaded && !failure &&
            view.url == sameSite && grant.active()
        committing = true
        pending = false
        scope.launch {
            try {
                val script = grant.verificationReadyScript()
                val deadline = android.os.SystemClock.elapsedRealtime() + 4000
                var stable = false
                var cookieInfo: List<String>
                while (true) {
                    if (stable) delay(500)
                    if (!current()) return@launch
                    val ready = withTimeoutOrNull(3000) {
                        suspendCancellableCoroutine<Boolean> { result ->
                            view.evaluateJavascript(script) { if (result.isActive) result.resume(it == "true") }
                        }
                    }
                    if (ready != true || !current()) {
                        pending = current()
                        return@launch
                    }
                    cookieInfo = view.siteSessionCookies(sameSite)
                    val available = grant.verificationCookiesReady(sameSite, cookieInfo)
                    if (!current()) return@launch
                    if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                        pending = true
                        return@launch
                    }
                    if (available && stable) break
                    stable = available
                    if (!stable) delay(200)
                }
                val userAgent = view.settings.userAgentString
                if (current()) {
                    withContext(Dispatchers.IO) { grant.finishVerification(sameSite, cookieInfo, userAgent) }
                    if (current()) finish()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                pending = current()
            } finally {
                committing = false
            }
        }
    }

    fun navigateBack() {
        if (committing) return
        val view = web
        if (view != null && view.canGoBack()) view.goBack() else cancel()
    }

    Dialog(onDismissRequest = ::navigateBack, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .padding(horizontal = ParkGap.xs),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    ParkBackButton(prefs, onClick = ::navigateBack)
                    Column(Modifier.weight(1f).padding(horizontal = ParkGap.xs)) {
                        Text(
                            prefs.tr("去确认"),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                        Text(
                            host,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        enabled = !committing && supported,
                        onClick = { if (failure) { failure = false; retry++ } else web?.reload() },
                    ) {
                        Icon(androidx.compose.ui.res.painterResource(R.drawable.refresh_action), prefs.tr("刷新"))
                    }
                    ParkButton(
                        enabled = loaded && !failure && !committing,
                        onClick = ::confirm,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        if (committing) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(prefs.tr(action))
                    }
                }

                if (progress in 1..99 && !failure) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                    )
                } else {
                    Spacer(Modifier.height(3.dp))
                }

                // Verification guidance / pending banner
                Surface(color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = prefs.tr(if (pending) "站点验证暂未完成" else "请在站点页面中完成确认后继续"),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = ParkGap.page, vertical = 10.dp),
                    )
                }

                if (!supported || failure) {
                    Box(Modifier.weight(1f).fillMaxWidth().padding(ParkGap.page), contentAlignment = androidx.compose.ui.Alignment.Center) {
                        if (!supported) {
                            Text(prefs.tr("当前设备无法隔离此站点的浏览器会话"))
                        } else {
                            Failure("站点加载失败，请重试", prefs::tr) {
                                failure = false
                                retry++
                            }
                        }
                    }
                } else key(retry) {
                    AndroidView(
                        factory = {
                            WebView(it).apply {
                                try {
                                    profile = PlayerProfiles.open(this, siteConfirmation = true)
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    settings.allowFileAccess = false
                                    settings.allowContentAccess = false
                                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                    settings.setSupportMultipleWindows(true)
                                    WebViewCompat.getProfile(this).cookieManager.setAcceptThirdPartyCookies(this, false)
                                    setDownloadListener { _, _, _, _, _ -> }
                                    webChromeClient = object : WebChromeClient() {
                                        override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                            progress = newProgress.coerceIn(0, 100)
                                        }
                                    }
                                    webViewClient = object : WebViewClient() {
                                        // 主文档错误可能先于首次 onPageStarted 到达。只在新的主文档请求发出时清除该地址的结果。
                                        private val failedDocuments = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                                        private fun document(url: String) = url.substringBefore('#')
                                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                            val url = request.url.toString()
                                            if (!request.isForMainFrame && url == "about:blank") return false
                                            return !(allowed(url) || (!request.isForMainFrame && isLoginCaptchaResource(url)))
                                        }
                                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                            val url = request.url.toString()
                                            if (request.isForMainFrame) {
                                                failedDocuments.remove(document(url))
                                                return if (allowed(url)) null
                                                else WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                                            }
                                            if (url == "about:blank" || allowed(url) || isLoginCaptchaResource(url)) return null
                                            val dest = request.requestHeaders.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", true) }?.value
                                            val isSubframe = dest in setOf("iframe", "frame", "embed", "object")
                                            if (!isSubframe && (url.startsWith("https://", true) || url.startsWith("data:", true) || url.startsWith("blob:", true))) {
                                                return null
                                            }
                                            return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                                        }
                                        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                            generation++
                                            pending = false
                                            loaded = false
                                            progress = 0
                                            if (!allowed(url)) {
                                                view.stopLoading()
                                                failure = true
                                            }
                                        }
                                        override fun onPageFinished(view: WebView, url: String) {
                                            val documentUrl = document(url)
                                            progress = 100
                                            loaded = allowed(url) && !failure && documentUrl == view.url?.let(::document) && documentUrl !in failedDocuments
                                        }
                                        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                            if (request.isForMainFrame) failure = true
                                        }
                                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                            if (request.isForMainFrame) {
                                                failedDocuments.add(document(request.url.toString()))
                                                loaded = false
                                            }
                                        }
                                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                            failure = true
                                            return true
                                        }
                                    }
                                    web = this
                                } catch (_: RuntimeException) {
                                    failure = true
                                }
                            }
                        },
                        onRelease = { view ->
                            if (web === view) web = null
                            view.webViewClient = WebViewClient()
                            view.webChromeClient = null
                            view.stopLoading()
                            view.destroy()
                            profile?.let { PlayerProfiles.release(it, context.applicationContext) }
                        },
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
            }
        }
    }
}
