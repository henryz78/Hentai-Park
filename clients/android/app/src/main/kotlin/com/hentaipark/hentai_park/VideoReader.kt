package com.hentaipark.hentai_park

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.SeekParameters
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import androidx.webkit.WebViewFeature
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.*
import uniffi.park_ffi.*

internal fun restoredVideoLine(available: List<VideoLine>, previous: VideoLine?, index: Int): Int {
    if (available.isEmpty()) return -1
    if (previous != null) {
        if (available.getOrNull(index)?.label == previous.label) return index
        val moved = available.indexOfFirst { it.label == previous.label }
        if (moved >= 0) return moved
    }
    return available.indexOfFirst { it.preferred }.coerceAtLeast(0)
}

internal object AndroidSources {
    enum class Event { WEBVIEW, CHALLENGE, CONFIRM, READY, RETRY }
    @Volatile internal var observer: ((String, Event) -> Unit)? = null
    private var service: SourceService? = null
    private var browser: AndroidSourceBrowser? = null
    private var activity: java.lang.ref.WeakReference<android.app.Activity>? = null

    fun dnsSettings(context: Context) =
        context.applicationContext.getSharedPreferences("site_network", Context.MODE_PRIVATE)

    fun siteDnsFallback(context: Context) = dnsSettings(context).getBoolean("fallback", true)

    @Synchronized
    fun updateSiteDns(context: Context, enabled: Boolean) {
        check(dnsSettings(context).edit().putBoolean("fallback", enabled).commit())
        service?.setSiteDnsFallback(enabled)
    }

    @Synchronized fun attach(activity: android.app.Activity) {
        this.activity = java.lang.ref.WeakReference(activity)
        browser?.attach(activity)
    }
    @Synchronized fun detach(activity: android.app.Activity) {
        if (this.activity?.get() === activity) {
            browser?.detach()
            this.activity = null
        }
    }

    @Synchronized
    fun get(context: Context): SourceService {
        service?.let { return it }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(null as KeyStore?)
        val certs = trust.trustManagers.filterIsInstance<X509TrustManager>()
            .flatMap { manager -> manager.acceptedIssuers.map { it.encoded } }
        val script = context.assets.open("park_polyfills.js").bufferedReader().use { it.readText() }
        val nextBrowser = AndroidSourceBrowser(context.applicationContext)
        val replacement = SourceService.newWithBrowser(
            context.filesDir.path, context.cacheDir.path, script, AndroidSystemProxy, certs, nextBrowser
        )
        replacement.setAppVersion(context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty())
        try {
            replacement.setSiteDnsFallback(siteDnsFallback(context))
            TranslationService.sync(context, replacement)
            val index = context.assets.open("sources/index.json").bufferedReader().use { it.readText() }
            Request().use { request ->
                replacement.loadBundledPlugins(index, object : BundledScripts {
                    override fun asset(name: String): ByteArray? =
                        try { context.assets.open("sources/$name").use { it.readBytes() } }
                        catch (_: java.io.IOException) { null }
                }, request)
            }
        } catch (error: Exception) { replacement.close(); throw error }
        service = replacement
        browser = nextBrowser
        activity?.get()?.let { nextBrowser.attach(it) }
        return replacement
    }

    @Synchronized
    fun clearSource(source: String) {
        browser?.clearSource(source)
    }
}

/** Android 浏览器模式的共享请求执行器，Cookie 保存在每个源独立的 WebView Profile。 */
internal class AndroidSourceBrowser(private val context: Context, private val singleRoot: android.widget.FrameLayout? = null) : SourceBrowser {
    private var compat: SingleProfileClient? = null
    private var singleKey: String? = null
    private val maxEntries = 3
    private val idleEvictMs = 30_000L
    private val handler = Handler(Looper.getMainLooper())
    // Admission is per WebView in execute(). Same-site readers share one page and queue.
    @Volatile private var backgroundSince = 0L
    @Volatile private var hiddenMillis = 0L
    @Volatile private var foregroundEpoch = 0L
    private fun visibleTime() = (backgroundSince.takeIf { it != 0L } ?: SystemClock.elapsedRealtime()) - hiddenMillis
    private val entries = LinkedHashMap<String, Entry>(8, 0.75f, true)
    private val pending = ConcurrentHashMap<String, CompletableFuture<String>>()
    private val pendingTasks = ConcurrentHashMap<String, (String) -> Unit>()
    private val activeRequests = ConcurrentHashMap<String, CompletableFuture<String>>()
    private val earlyCancellations = ConcurrentHashMap.newKeySet<String>()
    private val closedMediaSessions = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var closed = false
    private var activity: java.lang.ref.WeakReference<android.app.Activity>? = null
    private val reapRunnable = Runnable { reapIdle() }
    // Requests that need a new WebView wait here instead of posting a retry
    // callback every 50 ms while all profiles are busy.
    private data class Admission(
        val source: String,
        val input: JSONObject,
        val result: CompletableFuture<String>,
        val deadline: java.util.concurrent.atomic.AtomicLong,
    )
    private val admission = ArrayDeque<Admission>()
    private var drainingAdmission = false

    fun attach(owner: android.app.Activity?) = handler.post {
        compat?.visible(true, owner?.window?.decorView?.windowToken)
        if (backgroundSince != 0L) {
            hiddenMillis += SystemClock.elapsedRealtime() - backgroundSince
            backgroundSince = 0L
            foregroundEpoch++
        }
        activity = owner?.let { java.lang.ref.WeakReference(it) }
        entries.values.toList().forEach { entry ->
            mount(entry.view)
            entry.view.url?.let { observeEntryChallenge(entry, it) }
        }
    }
    fun detach() = handler.post {
        compat?.visible(false)
        if (backgroundSince == 0L) backgroundSince = SystemClock.elapsedRealtime()
        entries.values.forEach { (it.view.parent as? android.view.ViewGroup)?.removeView(it.view) }
        activity = null
    }
    private fun mount(view: WebView) {
        val root = singleRoot ?: activity?.get()?.findViewById<android.view.ViewGroup>(android.R.id.content) ?: return
        if (view.parent === root) return
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        root.addView(view, 0, android.view.ViewGroup.LayoutParams(-1, -1))
    }

    private fun observeEntryChallenge(entry: Entry, url: String) {
        val generation = entry.generation
        if (entry.inFlight <= 0) return
        if (entry.challengeGeneration == generation) return
        entry.challengeGeneration = generation
        observeChallengeInput(entry.view, url) {
            !closed && entries[entry.key] === entry && entry.generation == generation && entry.inFlight > 0
        }
    }

    private data class PageTask(
        val domains: org.json.JSONArray,
        val result: CompletableFuture<String>,
        val run: () -> Unit,
        val fail: (String) -> Unit,
    )

    private data class Entry(
        val key: String,
        val source: String,
        val mediaSession: String?,
        val view: WebView,
        val profile: String?,
        var origin: String? = null,
        var userAgent: String? = null,
        var lastSeedSignature: String? = null,
        var seeding: Boolean = false,
        var mediaReadyGeneration: Long = -1,
        val reads: LinkedHashMap<CompletableFuture<String>, () -> Unit> = linkedMapOf(),
        var ready: Boolean = false,
        var loading: Boolean = false,
        var refreshing: Boolean = false,
        var generation: Long = 0,
        var documentRequest: String? = null,
        var navigationUrl: String? = null,
        var documentStatus: Int = 200,
        val documentStatuses: ConcurrentHashMap<String, Int> = ConcurrentHashMap(),
        var documentConsumed: Boolean = false,
        var documentDomains: org.json.JSONArray? = null,
        var challengeGeneration: Long = -1,
        var inFlight: Int = 0,
        var lastUsedAt: Long = SystemClock.elapsedRealtime(),
        val waiting: MutableList<PageTask> = mutableListOf(),
        val requests: MutableSet<CompletableFuture<String>> = mutableSetOf(),
    )

    fun clearSource(source: String) {
        handler.post {
            compat?.clear(source)
            val queued = admission.filter { it.source == source }
            admission.removeAll { it.source == source }
            queued.forEach { it.result.complete("{\"error\":\"CANCELLED\"}") }
            val victims = entries.entries.filter { it.value.source == source }.map { it.key }
            victims.forEach { key -> entries.remove(key)?.let(::destroyEntry) }
            drainAdmission()
        }
    }

    override fun request(source: String, payload: String): String {
        val input = runCatching { JSONObject(payload) }.getOrNull() ?: return "{\"error\":\"CONFIG\"}"
        val closeSession = input.optString("closeSession")
        if (closeSession.isNotEmpty()) {
            val sessionKey = "$source\u0000$closeSession"
            closedMediaSessions.add(sessionKey)
            handler.post {
                compat?.clear(source, closeSession)
                entries.entries.filter { it.value.source == source && it.value.mediaSession == closeSession }
                    .map { it.key }.forEach { key -> entries.remove(key)?.let(::destroyEntry) }
                handler.postDelayed({ closedMediaSessions.remove(sessionKey) }, 60_000L)
            }
            return "{}"
        }
        val cancelId = input.optString("cancelRequest")
        if (cancelId.isNotEmpty()) {
            if (activeRequests[cancelId]?.complete("{\"error\":\"CANCELLED\"}") != true) {
                earlyCancellations.add(cancelId)
                handler.postDelayed({ earlyCancellations.remove(cancelId) }, 60_000L)
            }
            return "{\"error\":\"CANCELLED\"}"
        }
        if (closed) return "{\"error\":\"CANCELLED\"}"
        val id = input.optString("requestId")
        val result = CompletableFuture<String>()
        if (id.isNotEmpty()) {
            activeRequests[id] = result
            if (earlyCancellations.remove(id)) result.complete("{\"error\":\"CANCELLED\"}")
        }
        try {
            if (result.isDone) return result.get()
            if (closed) return "{\"error\":\"CANCELLED\"}"
            // Wait for an actual WebView slot before spending the visible read
            // budget. Lifecycle recovery shares it; the outer hard limit still applies.
            val deadline = java.util.concurrent.atomic.AtomicLong(0L)
            val epoch = foregroundEpoch
            // 子进程只负责一次读取，跨前后台的恢复由主进程统一调度。
            val mayRecover = singleRoot == null && input.optBoolean("foregroundRecovery") && !input.has("mediaSession")
            fun submit(retry: Boolean) {
                if (result.isDone || closed) {
                    result.complete("{\"error\":\"CANCELLED\"}")
                    return
                }
                if (retry && backgroundSince != 0L) {
                    handler.postDelayed({ submit(true) }, 100)
                    return
                }
                val attempt = CompletableFuture<String>()
                result.thenAccept { attempt.complete(it) }
                attempt.thenAccept { raw ->
                    val interrupted = mayRecover && !retry && (epoch != foregroundEpoch || backgroundSince != 0L)
                    val code = if (interrupted) runCatching {
                        JSONObject(raw).takeUnless { it.optBoolean("recoveryAttempted") }?.optString("error")
                    }.getOrNull() else null
                    if (!result.isDone && code in setOf("NETWORK", "CONNECTION", "RECEIVE_TIMEOUT", "TIMEOUT")) {
                        handler.post { submit(true) }
                    } else result.complete(raw)
                }
                execute(source, input, attempt, deadline)
            }
            if (!handler.post { submit(false) }) return "{\"error\":\"NETWORK\"}"
            val hasAutoConfirmation = input.optJSONObject("confirmation")?.optJSONObject("auto") != null
            val hardLimit = SystemClock.elapsedRealtime() + if (hasAutoConfirmation) 55_000L else 45_000L
            while (!result.isDone) {
                val until = deadline.get()
                val remaining = minOf(
                    if (until == 0L) 250L else until - visibleTime(),
                    hardLimit - SystemClock.elapsedRealtime()
                )
                if (remaining <= 0L) {
                    result.complete("{\"error\":\"TIMEOUT\"}")
                    break
                }
                try { return result.get(remaining, TimeUnit.MILLISECONDS) }
                catch (_: java.util.concurrent.TimeoutException) { /* Recheck foreground time. */ }
                catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    result.complete("{\"error\":\"CANCELLED\"}")
                }
            }
            return result.get()
        } finally { if (id.isNotEmpty()) activeRequests.remove(id, result) }
    }

    private fun execute(source: String, input: JSONObject, result: CompletableFuture<String>,
                        deadline: java.util.concurrent.atomic.AtomicLong) {
        if (result.isDone) return
        if (closed) {
            result.complete("{\"error\":\"CANCELLED\"}")
            return
        }
        try {
            val origin = input.getString("origin")
            val domains = input.optJSONArray("documentDomains") ?: input.optJSONArray("domains") ?: org.json.JSONArray()
            val host = Uri.parse(origin).host
            if (host.isNullOrBlank() || !allowedHost(host, domains)) {
                result.complete("{\"error\":\"BLOCKED\"}")
                return
            }
            val mediaSession = input.optString("mediaSession").takeIf { it.isNotEmpty() }
            if (mediaSession != null && closedMediaSessions.contains("$source\u0000$mediaSession")) {
                result.complete("{\"error\":\"CANCELLED\"}")
                return
            }
            val blankDocument = !input.optBoolean("allowDocument", true) ||
                (mediaSession == null && input.optString("redirect") == "error")
            val baseKey = "$source\u0000${origin.lowercase()}" + when {
                mediaSession != null -> "\u0000media:$mediaSession"
                blankDocument -> "\u0000blank"
                input.has("documentDomains") -> "\u0000image"
                else -> ""
            }
            if (singleRoot != null) {
                // 单配置子进程在整个生命周期内只允许一个隔离键，包含媒体会话和文档类型。
                if (singleKey != null && singleKey != baseKey) {
                    result.complete("{\"error\":\"BLOCKED\"}")
                    return
                }
                singleKey = baseKey
            } else if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                val client = compat ?: SingleProfileClient(context, handler).also {
                    compat = it
                    it.visible(backgroundSince == 0L, activity?.get()?.window?.decorView?.windowToken)
                }
                client.submit(source, baseKey, mediaSession, input, result)
                return
            }
            val old = entries[baseKey]
            if (input.optBoolean("resetContext") && old != null) {
                if (old.inFlight > 0 || old.seeding) {
                    if (admission.none { it.result === result }) {
                        admission.addLast(Admission(source, input, result, deadline))
                    }
                    return
                }
                entries.remove(baseKey)
                destroyEntry(old)
            }
            val entryKey = baseKey
            val entry = entries[entryKey] ?: run {
                evictExcess()
                if (entries.size >= maxEntries) {
                    if (admission.none { it.result === result }) {
                        admission.addLast(Admission(source, input, result, deadline))
                    }
                    return
                }
                create(entryKey, source, mediaSession).also { entries[entryKey] = it }
            }
            entry.inFlight++
            entry.requests.add(result)
            entry.lastUsedAt = SystemClock.elapsedRealtime()
            result.whenComplete { response, _ -> handler.post {
                entry.requests.remove(result)
                val wasFirst = entry.reads.keys.firstOrNull() === result
                entry.reads.remove(result)
                entry.waiting.removeAll { it.result === result }
                finishEntry(entry)
                if (!wasFirst || entries[entryKey] !== entry) {
                    drainAdmission()
                    return@post
                }
                if (response == null || response.contains("\"error\":")) entry.lastSeedSignature = null
                if (entry.loading || entry.refreshing) {
                    entry.loading = false
                    entry.refreshing = false
                    entry.ready = false
                    entry.view.stopLoading()
                }
                startNext(entry)
                // finishEntry runs before the loading flag is cleared. Retry
                // admission once the WebView is actually idle.
                drainAdmission()
            } }
            val hasAutoConfirmation = input.optJSONObject("confirmation")?.optJSONObject("auto") != null
            entry.reads[result] = {
                deadline.compareAndSet(0L, visibleTime() + if (hasAutoConfirmation) 45_000L else 35_000L)
                startRead(entry, input, domains, blankDocument, result, deadline.get())
            }
            if (entry.reads.size == 1) startNext(entry)
        } catch (_: Exception) { result.complete("{\"error\":\"CONFIG\"}") }
    }

    private fun startNext(entry: Entry) {
        if (closed || entry.seeding || entries[entry.key] !== entry) return
        val next = entry.reads.entries.firstOrNull() ?: return
        if (!next.key.isDone) next.value()
    }

    private fun startRead(
        entry: Entry, input: JSONObject, domains: org.json.JSONArray, blankDocument: Boolean,
        result: CompletableFuture<String>, deadline: Long,
    ) {
        try {
            entry.documentDomains = domains
            val mediaSession = entry.mediaSession
            val origin = input.getString("origin")
            val credentials = input.optString("credentials", "include").let {
                if (it in setOf("omit", "same-origin", "include")) it else "include"
            }
            val customUa = input.optString("userAgent").takeIf { it.isNotBlank() }
            AndroidSources.observer?.invoke(entry.source, AndroidSources.Event.WEBVIEW)
            if (customUa != entry.userAgent) {
                entry.view.settings.userAgentString = customUa ?: WebSettings.getDefaultUserAgent(context)
                entry.userAgent = customUa
                entry.ready = false
            }
            val cookies = if (credentials == "omit") null else input.optJSONArray("cookies")
            injectCookies(entry, cookies, domains, credentials, result) {
                if (closed || result.isDone) return@injectCookies
                val task = PageTask(
                    domains,
                    result,
                    {
                        when {
                            mediaSession == null -> readDocumentOrFetch(entry, input, domains, result,
                                minOf(visibleTime() + 25_000L, deadline - 2_000L), deadline)
                            entry.ready && entry.mediaReadyGeneration == entry.generation ->
                                fetch(entry, input, domains, result, allowConfirmation = false, allowChallenge = false, requestDeadline = deadline)
                            else -> waitForMediaDocument(entry, input, domains, result, deadline)
                        }
                    },
                    { err -> result.complete("{\"error\":\"$err\"}") },
                )
                val originUri = Uri.parse(origin)
                val sameOrigin = entry.ready && entry.view.url?.let { current ->
                    val cur = Uri.parse(current)
                    cur.scheme.equals("https", true) && cur.port in listOf(-1, 443) &&
                        (cur.host.equals(originUri.host, true) ||
                            (mediaSession != null && allowedHost(cur.host.orEmpty(), domains)))
                } == true
                val loadingSameOrigin = entry.loading && entry.origin?.let { loadingUrl ->
                    Uri.parse(loadingUrl).host.equals(originUri.host, true)
                } == true
                when {
                    sameOrigin && mediaSession == null && input.optBoolean("document") && canReadDocument(input) ->
                        navigateForTask(entry, input.getString("url"), task)
                    sameOrigin -> task.run()
                    loadingSameOrigin -> entry.waiting += task
                    else -> navigateForTask(entry, when {
                        mediaSession != null -> origin.trimEnd('/') + "/robots.txt"
                        canReadDocument(input) -> input.optString("url")
                        else -> origin
                    }, task,
                        blankDocument = blankDocument)
                }
            }
        } catch (_: Exception) { result.complete("{\"error\":\"CONFIG\"}") }
    }

    private fun injectCookies(
        entry: Entry,
        cookies: org.json.JSONArray?,
        domains: org.json.JSONArray,
        credentials: String,
        result: CompletableFuture<String>,
        onDone: () -> Unit,
    ) {
        if (credentials == "omit") {
            onDone()
            return
        }
        val signature = cookies?.toString().orEmpty()
        if (signature == entry.lastSeedSignature) {
            onDone()
            return
        }
        val manager = entry.view.sourceCookieManager()
        fun seeded(success: Boolean) {
            if (closed || entries[entry.key] !== entry) return
            entry.seeding = false
            entry.lastSeedSignature = if (success && !result.isDone) signature else null
            when {
                entry.reads.keys.firstOrNull() !== result -> {
                    startNext(entry)
                    drainAdmission()
                }
                result.isDone -> return
                !success -> result.complete("{\"error\":\"NETWORK\"}")
                else -> onDone()
            }
        }
        if (cookies == null || cookies.length() == 0) {
            entry.seeding = true
            try {
                manager.removeAllCookies { seeded(true) }
            } catch (_: RuntimeException) {
                seeded(false)
            }
            return
        }
        val items = buildList {
            for (i in 0 until cookies.length()) {
                val row = cookies.optJSONObject(i) ?: continue
                val url = row.optString("url")
                val header = row.optString("header")
                val uri = runCatching { Uri.parse(url) }.getOrNull() ?: continue
                if (verificationHost(url) != null && allowedHost(uri.host.orEmpty(), domains) && header.isNotEmpty()) {
                    add(url to header)
                }
            }
        }
        if (items.isEmpty()) {
            onDone()
            return
        }
        var remaining = items.size
        var allApplied = true
        entry.seeding = true
        fun applied(success: Boolean) {
            if (!success) allApplied = false
            remaining--
            if (remaining == 0) seeded(allApplied)
        }
        for ((url, header) in items) {
            try {
                manager.setCookie(url, header) { applied(it) }
            } catch (_: RuntimeException) {
                applied(false)
            }
        }
    }

    private fun documentKey(url: String): String = url.substringBefore('#')

    private fun navigateForTask(entry: Entry, targetUrl: String, task: PageTask, blankDocument: Boolean = false) {
        val switching = entry.origin != null
        entry.mediaReadyGeneration = -1
        entry.origin = targetUrl
        entry.documentRequest = targetUrl
        entry.navigationUrl = targetUrl
        entry.documentStatus = 200
        entry.documentStatuses.remove(documentKey(targetUrl))
        entry.documentConsumed = false
        entry.refreshing = false
        entry.ready = false
        entry.loading = true
        entry.waiting += task
        if (switching) entry.view.stopLoading()
        if (blankDocument) entry.view.loadDataWithBaseURL(targetUrl, "<html><body></body></html>", "text/html", "UTF-8", targetUrl)
        else entry.view.loadUrl(targetUrl)
    }

    private fun drainWaiting(entry: Entry, failCode: String? = null) {
        if (entry.waiting.isEmpty()) return
        val tasks = entry.waiting.toList()
        entry.waiting.clear()
        for (task in tasks) {
            if (task.result.isDone) continue
            if (failCode == null) task.run() else task.fail(failCode)
        }
    }

    private fun finishEntry(entry: Entry) {
        entry.inFlight = (entry.inFlight - 1).coerceAtLeast(0)
        entry.lastUsedAt = SystemClock.elapsedRealtime()
        scheduleReap()
        drainAdmission()
    }

    private fun drainAdmission() {
        if (closed || drainingAdmission) return
        drainingAdmission = true
        try {
            // A reset can requeue itself while its own profile is busy, even
            // with free slots. Give each waiter one turn per completion.
            repeat(admission.size) {
                val next = admission.removeFirst()
                if (!next.result.isDone) execute(next.source, next.input, next.result, next.deadline)
            }
        } finally {
            drainingAdmission = false
        }
    }

    private fun evictExcess() {
        if (entries.size < maxEntries) return
        val candidate = entries.values.firstOrNull { it.inFlight == 0 && !it.loading }
        if (candidate != null) {
            entries.remove(candidate.key)
            destroyEntry(candidate)
        }
    }

    private fun reapIdle() {
        val now = SystemClock.elapsedRealtime()
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val candidate = it.next().value
            if (candidate.inFlight == 0 && !candidate.loading && now - candidate.lastUsedAt >= idleEvictMs) {
                it.remove()
                destroyEntry(candidate)
            }
        }
        drainAdmission()
        scheduleReap()
    }

    private fun scheduleReap() {
        handler.removeCallbacks(reapRunnable)
        if (closed) return
        val oldest = entries.values.filter { it.inFlight == 0 && !it.loading }.minOfOrNull { it.lastUsedAt } ?: return
        handler.postDelayed(reapRunnable, (oldest + idleEvictMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
    }

    private fun destroyEntry(entry: Entry) {
        drainWaiting(entry, failCode = "CANCELLED")
        entry.requests.toList().forEach { it.complete("{\"error\":\"CANCELLED\"}") }
        entry.requests.clear()
        entry.reads.clear()
        entry.loading = false
        entry.ready = false
        entry.view.stopLoading()
        (entry.view.parent as? android.view.ViewGroup)?.removeView(entry.view)
        entry.view.destroy()
        entry.profile?.let { PlayerProfiles.release(it, context) }
    }

    private fun create(entryKey: String, source: String, mediaSession: String?): Entry {
        val view = if (singleRoot != null) SingleProfileWebView(context) else WebView(context)
        val profile = if (singleRoot != null) null else PlayerProfiles.open(view)
        installChallengeInput(view)
        lateinit var entry: Entry
        view.visibility = View.VISIBLE
        view.alpha = 0.01f
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowContentAccess = false
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        view.sourceCookieManager().setAcceptThirdPartyCookies(view, false)
        view.addJavascriptInterface(object {
            @JavascriptInterface
            fun finish(token: String, payload: String) {
                handler.post {
                    pendingTasks.remove(token)?.invoke(payload) ?: pending.remove(token)?.complete(payload)
                }
            }
        }, "__parkFetchBridge")
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
                if (request.isForMainFrame) {
                    entry.documentStatuses.remove(documentKey(request.url.toString()))
                }
                return null
            }
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                entry.generation++
                entry.navigationUrl = url
                // 主文档 HTTP 错误可能早于 onPageStarted 到达；保留同文档已记录状态，避免把 403/503 覆盖成 200。
                entry.documentStatus = entry.documentStatuses[documentKey(url)] ?: 200
                if (!entry.loading && entry.ready) {
                    entry.refreshing = true
                    entry.ready = false
                    if (entry.documentRequest == null || entry.documentConsumed) {
                        entry.documentConsumed = true
                    }
                }
            }
            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse) {
                if (request.isForMainFrame) {
                    val key = documentKey(request.url.toString())
                    entry.documentStatuses[key] = response.statusCode
                    if (entry.navigationUrl?.let(::documentKey) == key) {
                        entry.documentStatus = response.statusCode
                    }
                }
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (url != view.url || entries[entry.key] !== entry) return
                refreshChallengeInput(view)
                entry.documentStatuses[documentKey(url)]?.let { entry.documentStatus = it }
                if (entry.refreshing && !entry.loading) {
                    if (view.url != url) return
                    val current = Uri.parse(url)
                    entry.refreshing = false
                    entry.ready = current.scheme == "https" && current.port in listOf(-1, 443) &&
                        current.userInfo == null && allowedHost(current.host.orEmpty(), entry.documentDomains)
                    if (!entry.ready) {
                        view.stopLoading()
                        entry.requests.toList().forEach { it.complete("{\"error\":\"BLOCKED\"}") }
                    } else observeEntryChallenge(entry, url)
                    return
                }
                if (!entry.loading) return
                val domains = entry.waiting.firstOrNull()?.domains ?: entry.documentDomains
                val current = Uri.parse(url)
                if (current.scheme == "https" && current.port in listOf(-1, 443) &&
                    current.userInfo == null && allowedHost(current.host.orEmpty(), domains)) {
                    observeEntryChallenge(entry, url)
                    entry.loading = false
                    entry.ready = true
                    drainWaiting(entry)
                } else {
                    entry.loading = false
                    entry.ready = false
                    view.stopLoading()
                    drainWaiting(entry, failCode = "BLOCKED")
                }
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame || (!entry.loading && !entry.refreshing)) return
                if (entries[entry.key] !== entry || request.url.toString() != entry.navigationUrl) return
                val refreshFailed = entry.refreshing
                entry.refreshing = false
                entry.loading = false
                entry.ready = false
                view.stopLoading()
                val code = when (error.errorCode) {
                    ERROR_HOST_LOOKUP -> "DNS"
                    ERROR_CONNECT, ERROR_IO -> "CONNECTION"
                    ERROR_TIMEOUT -> "RECEIVE_TIMEOUT"
                    ERROR_FAILED_SSL_HANDSHAKE -> "BLOCKED"
                    else -> "NETWORK"
                }
                drainWaiting(entry, failCode = code)
                if (refreshFailed) entry.requests.toList().forEach { it.complete("{\"error\":\"$code\"}") }
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (!request.isForMainFrame && (url == "about:blank" || url == "about:srcdoc")) return false
                if (!request.isForMainFrame && isCloudflareChallengeResource(url)) return false
                val host = request.url.host.orEmpty()
                val domains = entry.waiting.firstOrNull()?.domains ?: entry.documentDomains
                return request.url.scheme != "https" || request.url.userInfo != null || request.url.port.let { it != -1 && it != 443 } ||
                    !allowedHost(host, domains)
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (entries[entryKey] === entry) entries.remove(entryKey)
                destroyEntry(entry)
                return true
            }
        }
        entry = Entry(entryKey, source, mediaSession, view, profile)
        mount(view)
        return entry
    }

    private fun allowedHost(host: String, domains: org.json.JSONArray?): Boolean {
        if (host.isBlank() || domains == null) return false
        return (0 until domains.length()).any {
            val domain = domains.optString(it).trim('.').lowercase()
            host.equals(domain, true) || host.endsWith(".$domain", true)
        }
    }

    private fun canReadDocument(input: JSONObject): Boolean {
        if (input.optString("redirect") == "error") return false
        if (!input.optBoolean("allowDocument", true) || input.optBoolean("hasSiteHeaders") || input.optString("method", "GET") != "GET" || !input.isNull("body") ||
            input.optString("responseType") == "base64" || input.optString("credentials", "include") == "omit") return false
        val headers = input.optJSONObject("headers") ?: return true
        val keys = headers.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = headers.optString(key)
            if (!key.equals("accept", true) || !value.contains("text/html", true)) return false
        }
        return true
    }

    private val firewallCheck = """
        function firewallBlocked(status, html) {
            return status === 403 && /cf-error-details/i.test(html) &&
                /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(html.replace(/<[^>]+>/g, ' '));
        }
        function verificationTitle(title, html) {
            if (/cf-error-details/i.test(html) &&
                /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(html.replace(/<[^>]+>/g, ' '))) {
                return false;
            }
            return /^(?:Just a moment(?:\.{3}|…)?\s*$|Attention Required!?\s*\|\s*Cloudflare\b)/i.test(title.trim()) ||
                (/cloudflare/i.test(html) && /^(?:请稍候|請稍候|请稍等|請稍等|しばらくお待ちください|잠시만 기다리세요|Un momento|Einen Moment|Один момент|لحظة واحدة)[\s.…!！]*$/i.test(title.trim()));
        }
        function activeGate(doc, selector, readySelector) {
            const gates = [...doc.querySelectorAll(selector)];
            if (gates.length === 0) return false;
            if (!readySelector || !doc.querySelector(readySelector)) return true;
            const view = doc.defaultView;
            return gates.some(gate => {
                if (gate.closest('[hidden]') || gate.style.display === 'none') return false;
                if (view && typeof view.getComputedStyle === 'function') {
                    const style = view.getComputedStyle(gate);
                    if (style && (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0)) return false;
                }
                if (view && typeof gate.getClientRects === 'function') {
                    const rects = gate.getClientRects();
                    if (rects && rects.length === 0) return false;
                }
                return true;
            });
        }
        function embeddedTurnstile(doc, html, readySelector) {
            if (!doc) return false;
            const selector = 'iframe[src^="https://challenges.cloudflare.com/"], .cf-turnstile, input[name="cf-turnstile-response"]';
            const hasMarker = /challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(html) ||
                !!doc.querySelector(selector);
            if (!hasMarker) return false;
            if (readySelector) {
                try { if (doc.querySelector(readySelector)) return false; } catch (_) {}
            }
            const widgets = [...doc.querySelectorAll(selector)];
            const view = doc.defaultView;
            const anyVisible = widgets.length === 0 || widgets.some(el => {
                if (el.tagName === 'INPUT' && el.type === 'hidden') return true;
                if (el.closest('[hidden]') || el.style?.display === 'none') return false;
                if (view && typeof view.getComputedStyle === 'function') {
                    const style = view.getComputedStyle(el);
                    if (style && (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0)) return false;
                }
                return true;
            });
            if (!anyVisible) return false;
            const bodyText = (doc.body && (doc.body.innerText || doc.body.textContent) || '').replace(/\s+/g, ' ').trim();
            const richMedia = doc.querySelectorAll('article, video, audio').length;
            const links = doc.querySelectorAll('a[href]').length;
            return bodyText.length < 1500 && richMedia === 0 && links < 25;
        }
    """.trimIndent()

    private fun completeBlocked(input: JSONObject, result: CompletableFuture<String>) {
        result.complete(JSONObject().put("status", 403).put("url", input.getString("url"))
            .put("headers", JSONObject()).put("bodyBase64", "").put("firewallBlocked", true).toString())
    }

    private fun requireConfirmation(input: JSONObject, result: CompletableFuture<String>, status: Int) {
        result.complete(JSONObject().put("status", status).put("url", input.getString("url"))
            .put("headers", JSONObject()).put("bodyBase64", "").put("confirmationRequired", true).toString())
    }

    private fun waitForMediaDocument(
        entry: Entry, input: JSONObject, domains: org.json.JSONArray, result: CompletableFuture<String>,
        requestDeadline: Long,
    ) {
        val started = SystemClock.elapsedRealtime()
        val deadline = minOf(visibleTime() + 25_000L, requestDeadline - 2_000L)
        var awaitingConfirmation = false
        var stableSince = 0L
        var stableGeneration = -1L
        fun poll() {
            if (closed || result.isDone) return
            if (visibleTime() >= deadline) {
                if (awaitingConfirmation) {
                    entry.ready = false
                    requireConfirmation(input, result, entry.documentStatus)
                    return
                }
                RuntimeJournal.mediaDocument(false, SystemClock.elapsedRealtime() - started, entry.documentStatus)
                entry.ready = false
                result.complete("{\"error\":\"TIMEOUT\"}")
                return
            }
            val generation = entry.generation
            entry.view.evaluateJavascript("""(() => {
              $firewallCheck
              const html = document.documentElement?.outerHTML || '';
              if (firewallBlocked(${entry.documentStatus}, html)) return 403;
              if (document.readyState !== 'complete' || !html.length) return false;
              if (verificationTitle(document.title, html) || document.querySelector('#challenge-form,#cf-challenge-running') ||
                  /(?:window\.)?_cf_chl_opt\s*=/i.test(html) || embeddedTurnstile(document, html, '')) return 'confirm';
              return true;
            })()""") { raw ->
                if (closed || result.isDone) return@evaluateJavascript
                if (raw == "403" && generation == entry.generation) {
                    RuntimeJournal.mediaDocument(false, SystemClock.elapsedRealtime() - started, 403)
                    entry.ready = false
                    completeBlocked(input, result)
                    return@evaluateJavascript
                }
                val missingBootstrap = entry.documentStatus == 404 && entry.view.url == entry.documentRequest &&
                    entry.documentRequest == input.getString("origin").trimEnd('/') + "/robots.txt"
                awaitingConfirmation = generation == entry.generation && entry.ready && raw == "\"confirm\""
                if (generation == entry.generation && entry.ready && !awaitingConfirmation &&
                    entry.documentStatus >= 400 && !missingBootstrap) {
                    RuntimeJournal.mediaDocument(false, SystemClock.elapsedRealtime() - started, entry.documentStatus)
                    entry.ready = false
                    result.complete(JSONObject().put("status", entry.documentStatus)
                        .put("url", input.getString("url")).put("bodyBase64", "").toString())
                    return@evaluateJavascript
                }
                if (raw == "true" && generation == entry.generation && entry.ready) {
                    if (stableGeneration != generation) { stableGeneration = generation; stableSince = 0 }
                    if (stableSince == 0L) stableSince = SystemClock.elapsedRealtime()
                    if (SystemClock.elapsedRealtime() - stableSince >= 500) {
                        entry.mediaReadyGeneration = generation
                        RuntimeJournal.mediaDocument(true, SystemClock.elapsedRealtime() - started, entry.documentStatus)
                        fetch(entry, input, domains, result, allowConfirmation = false, allowChallenge = false, requestDeadline = requestDeadline)
                        return@evaluateJavascript
                    }
                } else stableSince = 0
                handler.postDelayed(::poll, 250)
            }
        }
        poll()
    }

    private fun readDocumentOrFetch(
        entry: Entry, input: JSONObject, domains: org.json.JSONArray, result: CompletableFuture<String>,
        until: Long, requestDeadline: Long, stableGeneration: Long = -1L, challengeSince: Long = 0L,
    ) {
        if (closed || result.isDone || entries[entry.key] !== entry) return
        fun pending(stable: Long = -1L, challengeAt: Long = challengeSince) {
            if (challengeAt > 0 && stable < 0 && visibleTime() >= until) {
                entry.ready = false
                entry.documentConsumed = true
                requireConfirmation(input, result, entry.documentStatus)
                return
            }
            if (visibleTime() >= until) {
                result.complete(JSONObject().put("error", "RECEIVE_TIMEOUT").toString())
                return
            }
            handler.postDelayed({ readDocumentOrFetch(entry, input, domains, result, until, requestDeadline, stable, challengeAt) },
                if (stable < 0) 250L else 500L)
        }
        if (entry.refreshing || backgroundSince != 0L) { pending(); return }
        fun fallback() = fetch(entry, input, domains, result, input.optBoolean("allowConfirmation", true),
            input.optBoolean("allowChallenge", true), requestDeadline = requestDeadline)
        if (!canReadDocument(input) || entry.documentConsumed || entry.documentRequest != input.optString("url") || !entry.ready) {
            fallback(); return
        }
        val generation = entry.generation
        val currentUrl = entry.view.url ?: run { fallback(); return }
        val status = entry.documentStatuses[documentKey(currentUrl)] ?: entry.documentStatus
        val conf = input.optJSONObject("confirmation")
        val gate = conf?.optString("selector").orEmpty()
        val readySelector = conf?.optString("readySelector").orEmpty()
        val script = """(() => {
            if (document.readyState !== 'complete') return 'LOADING';
            if (document.contentType !== 'text/html') return null;
            $firewallCheck
            const html = document.documentElement?.outerHTML || '';
            if (firewallBlocked($status, html)) return 403;
            if (/(?:window\.)?_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(html) ||
                verificationTitle(document.title, html)) return 'CONFIRM';
            const gate = ${JSONObject.quote(gate)};
            try {
                const ready = ${JSONObject.quote(readySelector)};
                const hasReady = !!(ready && document.querySelector(ready));
                if (!hasReady && embeddedTurnstile(document, html, '')) return 'TURNSTILE';
                if (gate && activeGate(document, gate, ready)) return 'GATE';
                // A selector for the gate's landing page need not exist on a login, detail or empty results page.
                if ($status >= 200 && $status < 300 && ready && !hasReady && !document.body?.innerText?.trim()) return 'LOADING';
            } catch { return 'CONFIG'; }
            const bytes = new TextEncoder().encode(html);
            if (bytes.length > 16777216) return 'LIMIT';
            let raw = ''; for (let i=0; i<bytes.length; i+=32768) raw += String.fromCharCode(...bytes.subarray(i,i+32768));
            return JSON.stringify({status:$status,url:location.href,headers:{'content-type':'text/html; charset=utf-8'},
                _hiddenGate:!!(gate && document.querySelector(gate)),bodyBase64:btoa(raw)});
        })()""".trimIndent()
        entry.view.evaluateJavascript(script) { raw ->
            if (result.isDone) return@evaluateJavascript
            if (raw == "403" && entry.generation == generation && entry.view.url == currentUrl) {
                entry.ready = false
                entry.documentConsumed = true
                completeBlocked(input, result)
                return@evaluateJavascript
            }
            val payload = runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull()
            if (generation != entry.generation || entry.view.url != currentUrl || entry.refreshing) {
                pending()
                return@evaluateJavascript
            }
            if (payload == "CONFIRM" || payload == "TURNSTILE") {
                // 文档自行刷新时沿用本次读取的截止时间，不单独缩短或重置。
                val now = visibleTime()
                if (challengeSince == 0L) AndroidSources.observer?.invoke(entry.source, AndroidSources.Event.CHALLENGE)
                val firstSeen = challengeSince.takeIf { it > 0L } ?: now
                if (now < until) {
                    pending(challengeAt = firstSeen)
                    return@evaluateJavascript
                }
                entry.ready = false
                entry.documentConsumed = true
                requireConfirmation(input, result, status)
                return@evaluateJavascript
            }
            if (payload == "GATE") {
                val allowConfirmation = input.optBoolean("allowConfirmation", true)
                val remaining = requestDeadline - visibleTime() - 2_000L
                if (allowConfirmation && conf != null && remaining >= 4_000L) {
                    AndroidSources.observer?.invoke(entry.source, AndroidSources.Event.CONFIRM)
                    val isMultiStage = conf.optJSONObject("auto")?.optJSONObject("questionnaire") != null
                    val budget = remaining.coerceAtMost(if (isMultiStage) 24_000L else 18_000L)
                    runDeclarativeConfirmation(
                        entry.view,
                        currentUrl,
                        conf,
                        handler,
                        { closed || result.isDone || entries[entry.key] !== entry },
                        timeoutMs = budget,
                        documentGeneration = {
                            entry.generation.takeIf { entry.ready && !entry.refreshing && entry.documentStatus in 200..299 }
                        },
                        clock = ::visibleTime,
                    ) { confirmed ->
                        if (!closed && !result.isDone) {
                            if (confirmed) {
                                AndroidSources.observer?.invoke(entry.source, AndroidSources.Event.READY)
                                entry.documentConsumed = true
                                fetch(entry, input, domains, result, allowConfirmation = false,
                                    allowChallenge = input.optBoolean("allowChallenge", true),
                                    requestDeadline = requestDeadline)
                            } else {
                                entry.ready = false
                                entry.documentConsumed = true
                                requireConfirmation(input, result, status)
                            }
                        }
                    }
                } else {
                    entry.ready = false
                    entry.documentConsumed = true
                    requireConfirmation(input, result, status)
                }
                return@evaluateJavascript
            }
            if (payload == "LOADING") { pending(); return@evaluateJavascript }
            if (entry.generation == generation && entry.view.url == currentUrl && (payload == "CONFIG" || payload == "LIMIT")) {
                result.complete(JSONObject().put("error", payload).toString())
                return@evaluateJavascript
            }
            val value = payload?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (entry.generation != generation || entry.view.url != currentUrl || value?.optString("url") != currentUrl) {
                fallback(); return@evaluateJavascript
            }
            if (value.remove("_hiddenGate") == true && conf != null && !confirmationStateReady(entry.view, currentUrl, conf)) {
                entry.ready = false
                entry.documentConsumed = true
                requireConfirmation(input, result, status)
                return@evaluateJavascript
            }
            if (status == 403 || status == 503) {
                // 首次顶层导航可能遇到瞬态 403/503 或仅靠响应头标记的挑战；复用同源文档执行一次 fetch 以读取响应头并尝试合法恢复。
                entry.documentConsumed = true
                fetch(entry, input, domains, result, input.optBoolean("allowConfirmation", true),
                    input.optBoolean("allowChallenge", true), initialRecovery = true, requestDeadline = requestDeadline)
                return@evaluateJavascript
            }
            if (status in 200..299 && stableGeneration != generation) {
                pending(generation)
                return@evaluateJavascript
            }
            entry.documentConsumed = true
            if (WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) runCatching {
                value.put("cookies", org.json.JSONArray(entry.view.siteSessionCookies(currentUrl)))
                value.put("userAgent", entry.view.settings.userAgentString)
            }
            result.complete(value.toString())
        }
    }

    private fun fetch(
        entry: Entry,
        input: JSONObject,
        domains: org.json.JSONArray,
        result: CompletableFuture<String>,
        allowConfirmation: Boolean,
        allowChallenge: Boolean = true,
        initialRecovery: Boolean = false,
        requestDeadline: Long = visibleTime() + 35_000L,
    ) {
        val token = UUID.randomUUID().toString()
        val credentials = input.optString("credentials", "include").let {
            if (it in setOf("omit", "same-origin", "include")) it else "include"
        }
        // Fetch's "error" mode conflates redirects and connection failures.
        val redirect = if (input.optString("redirect") == "error") "manual" else "follow"
        val maxBytes = input.optInt("maxBytes", 16 * 1024 * 1024).coerceIn(1, 32 * 1024 * 1024)
        val timeoutMs = input.optLong("timeoutMs", 30_000L).coerceIn(1_000L, 45_000L)
        val confirmation = if (input.optString("method", "GET") == "GET") {
            input.optJSONObject("confirmation")
        } else null

        pending[token] = result
        val recovered = initialRecovery ||
            (!allowChallenge && input.optBoolean("allowChallenge", true)) ||
            (!allowConfirmation && input.optBoolean("allowConfirmation", true))
        if (entry.mediaSession == null && recovered) {
            AndroidSources.observer?.invoke(entry.source, AndroidSources.Event.RETRY)
        }
        val requestGeneration = entry.generation
        pendingTasks[token] = handleResponse@{ payload ->
            if (!closed && !result.isDone) {
                if (entry.generation != requestGeneration || entries[entry.key] !== entry) {
                    result.complete(JSONObject().put("error", "CONNECTION").put("recoveryAttempted", recovered).toString())
                    return@handleResponse
                }
                val obj = runCatching { JSONObject(payload) }.getOrNull()
                if (obj != null && obj.optBoolean("_needsChallenge") && allowChallenge) {
                    AndroidSources.observer?.invoke(entry.source, AndroidSources.Event.CHALLENGE)
                    val target = input.optString("url")
                    val targetUri = runCatching { Uri.parse(target) }.getOrNull()
                    val readyCheck = uniffi.park_ffi.documentReadyScript()
                    val host = verificationHost(target)
                    val isEmbedded = obj.optBoolean("_embeddedTurnstile")
                    val remaining = requestDeadline - visibleTime() - 2_500L
                    if (targetUri != null && host != null && allowedHost(targetUri.host.orEmpty(), domains)) {
                        if (remaining < 3_000L) {
                            entry.ready = false
                            entry.documentConsumed = true
                            requireConfirmation(input, result, obj.optInt("status", 403))
                            return@handleResponse
                        }
                        val task = PageTask(domains, result, {
                            val cap = if (isEmbedded) 10_000L else 22_000L
                            val challengeDeadline = minOf(visibleTime() + cap, requestDeadline - 2_500L)
                            var stableSince = 0L
                            var stableGeneration = -1L
                            var stableUrl: String? = null
                            fun poll() {
                                if (closed || result.isDone) return
                                if (visibleTime() >= challengeDeadline) {
                                    entry.ready = false
                                    entry.documentConsumed = true
                                    requireConfirmation(input, result, entry.documentStatus)
                                    return
                                }
                                val generation = entry.generation
                                val address = entry.view.url
                                if (backgroundSince != 0L || !entry.ready || entry.refreshing || address == null) {
                                    stableSince = 0L
                                    handler.postDelayed(::poll, 250)
                                    return
                                }
                                if (verificationHost(address) != host) {
                                    result.complete("{\"error\":\"BLOCKED\"}")
                                    return
                                }
                                entry.view.evaluateJavascript("""(() => {
                                  $firewallCheck
                                  const html = document.documentElement?.outerHTML || '';
                                  if (firewallBlocked(${entry.documentStatus}, html)) return 403;
                                  return ($readyCheck)(null);
                                })()""") { value ->
                                    if (closed || result.isDone || entries[entry.key] !== entry) return@evaluateJavascript
                                    if (value == "403" && generation == entry.generation) {
                                        completeBlocked(input, result)
                                        return@evaluateJavascript
                                    }
                                    if (value == "true" && visibleTime() < challengeDeadline && generation == entry.generation && entry.ready &&
                                        !entry.refreshing && entry.documentStatus in 200..299 && entry.view.url == address && backgroundSince == 0L) {
                                        if (stableGeneration != generation || stableUrl != address || stableSince == 0L) {
                                            stableSince = visibleTime()
                                            stableGeneration = generation
                                            stableUrl = address
                                        }
                                        if (visibleTime() - stableSince >= 500) {
                                            fetch(entry, input, domains, result, allowConfirmation, allowChallenge = false, requestDeadline = requestDeadline)
                                            return@evaluateJavascript
                                        }
                                    } else stableSince = 0L
                                    handler.postDelayed(::poll, 250)
                                }
                            }
                            poll()
                        }, { err -> result.complete("{\"error\":\"$err\"}") })
                        navigateForTask(entry, target, task)
                    } else result.complete("{\"error\":\"BLOCKED\"}")
                } else if (obj != null && obj.optBoolean("_needsConfirmation") && confirmation != null && !allowConfirmation) {
                    result.complete(JSONObject().put("status", obj.optInt("status", 200))
                        .put("url", obj.optString("url"))
                        .put("headers", JSONObject().put("content-type", "text/html"))
                        .put("bodyBase64", "").put("confirmationRequired", true).toString())
                } else if (obj != null && obj.optBoolean("_needsConfirmation") && confirmation != null) {
                    val gateUrl = obj.optString("url")
                    val gateUri = runCatching { Uri.parse(gateUrl) }.getOrNull()
                    val remaining = requestDeadline - visibleTime() - 2_000L
                    if (remaining < 4_000L) {
                        entry.ready = false
                        entry.documentConsumed = true
                        result.complete(JSONObject().put("status", obj.optInt("status", 200))
                            .put("url", gateUrl).put("headers", JSONObject().put("content-type", "text/html"))
                            .put("bodyBase64", "").put("confirmationRequired", true).toString())
                        return@handleResponse
                    }
                    if (gateUri != null && verificationHost(gateUrl) != null &&
                        verificationHost(gateUrl) == verificationHost(input.getString("url")) && allowedHost(gateUri.host.orEmpty(), domains)) {
                        val confirmTask = PageTask(
                            domains,
                            result,
                            {
                                val left = requestDeadline - visibleTime() - 2_000L
                                if (left < 4_000L) {
                                    entry.ready = false
                                    entry.documentConsumed = true
                                    result.complete(JSONObject().put("status", obj.optInt("status", 200))
                                        .put("url", gateUrl).put("headers", JSONObject().put("content-type", "text/html"))
                                        .put("bodyBase64", "").put("confirmationRequired", true).toString())
                                    return@PageTask
                                }
                                AndroidSources.observer?.invoke(entry.source, AndroidSources.Event.CONFIRM)
                                val isMultiStage = confirmation.optJSONObject("auto")?.optJSONObject("questionnaire") != null
                                val budget = left.coerceAtMost(if (isMultiStage) 24_000L else 18_000L)
                                runDeclarativeConfirmation(
                                    entry.view,
                                    gateUrl,
                                    confirmation,
                                    handler,
                                    { closed || result.isDone || entries[entry.key] !== entry },
                                    timeoutMs = budget,
                                    documentGeneration = {
                                        entry.generation.takeIf { entry.ready && !entry.refreshing && entry.documentStatus in 200..299 }
                                    },
                                    clock = ::visibleTime,
                                ) { confirmed ->
                                    if (!closed && !result.isDone) {
                                        if (confirmed) {
                                            AndroidSources.observer?.invoke(entry.source, AndroidSources.Event.READY)
                                            fetch(entry, input, domains, result, allowConfirmation = false,
                                                allowChallenge = allowChallenge, requestDeadline = requestDeadline)
                                        } else {
                                            entry.ready = false
                                            entry.documentConsumed = true
                                            result.complete(JSONObject().put("status", obj.optInt("status", 200))
                                                .put("url", gateUrl).put("headers", JSONObject().put("content-type", "text/html"))
                                                .put("bodyBase64", "").put("confirmationRequired", true).toString())
                                        }
                                    }
                                }
                            },
                            { err -> result.complete(JSONObject().put("error", err).put("recoveryAttempted", true).toString()) },
                        )
                        val currentUrl = entry.view.url.orEmpty()
                        if (entry.ready && currentUrl == gateUrl) {
                            confirmTask.run()
                        } else {
                            navigateForTask(entry, gateUrl, confirmTask)
                        }
                    } else {
                        result.complete("{\"error\":\"BLOCKED\"}")
                    }
                } else if (obj != null && obj.has("status")) {
                    if ((!allowChallenge && input.optBoolean("allowChallenge", true)) ||
                        (!allowConfirmation && input.optBoolean("allowConfirmation", true)) ||
                        (initialRecovery && obj.optInt("status") in 200..299)) {
                        obj.put("recoveryAttempted", true)
                    }
                    if (obj.remove("_hiddenGate") == true && confirmation != null &&
                        !confirmationStateReady(entry.view, obj.optString("url"), confirmation)) {
                        requireConfirmation(input, result, obj.optInt("status"))
                        return@handleResponse
                    }
                    if (credentials != "omit" && WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
                        val finalUrl = obj.optString("url")
                        if (finalUrl.startsWith("https://")) {
                            runCatching {
                                obj.put("cookies", org.json.JSONArray(entry.view.siteSessionCookies(finalUrl)))
                                obj.put("userAgent", entry.view.settings.userAgentString)
                            }
                        }
                    }
                    result.complete(obj.toString())
                } else if (recovered && obj?.has("error") == true) {
                    // 已经恢复过的读取即使没有收到 HTTP 响应，也不能从头重复确认。
                    result.complete(obj.put("recoveryAttempted", true).toString())
                } else result.complete(payload)
            }
        }
        result.whenComplete { value, _ ->
            pending.remove(token)
            pendingTasks.remove(token)
            if (value in setOf("{\"error\":\"TIMEOUT\"}", "{\"error\":\"CANCELLED\"}")) handler.post {
                if (entries[entry.key] === entry) runCatching {
                    entry.view.evaluateJavascript("globalThis.__parkBrowserRequests?.get(${JSONObject.quote(token)})?.abort()", null)
                }
            }
        }

        val gateSelector = confirmation?.optString("selector").orEmpty()
        val payloadJson = JSONObject()
            .put("readySelector", confirmation?.optString("readySelector"))
            .put("url", input.optString("url"))
            .put("method", input.optString("method", "GET"))
            .put("headers", input.optJSONObject("headers") ?: JSONObject())
            .put("body", if (input.isNull("body")) JSONObject.NULL else input.opt("body"))
            .toString()
        val script = """
            (() => {
              const bridge = window.__parkFetchBridge;
              const token = ${JSONObject.quote(token)};
              try {
                const p = JSON.parse(${JSONObject.quote(payloadJson)});
                const gateSelector = ${JSONObject.quote(gateSelector)};
                $firewallCheck
                const ac = new AbortController();
                const requests = globalThis.__parkBrowserRequests ||= new Map();
                requests.set(token, ac);
                const timer = setTimeout(() => ac.abort(), $timeoutMs);
                const init = {method:p.method, headers:p.headers || {}, credentials:${JSONObject.quote(credentials)}, redirect:${JSONObject.quote(redirect)}, referrerPolicy:'strict-origin-when-cross-origin', signal:ac.signal};
                if (p.body !== null && p.body !== undefined) init.body = p.body;
                fetch(p.url, init).then(async r => {
                  if (init.redirect === 'manual' &&
                      (r.type === 'opaqueredirect' || [301,302,303,307,308].includes(r.status))) {
                    bridge.finish(token, JSON.stringify({error:'BLOCKED'}));
                    return;
                  }
                  const reader = r.body?.getReader();
                  const chunks = [];
                  let length = 0;
                  if (reader) {
                    for (;;) {
                      const part = await reader.read();
                      if (part.done) break;
                      length += part.value.length;
                      if (length > $maxBytes) { await reader.cancel(); throw new Error('LIMIT'); }
                      chunks.push(part.value);
                    }
                  }
                  const bytes = new Uint8Array(length);
                  let offset = 0;
                  for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.length; }
                  const ctype = (r.headers.get('content-type') || '').toLowerCase();
                  const charset = /(?:^|;)\s*charset\s*=\s*["']?([^;"'\s]+)/i.exec(ctype)?.[1];
                  let decoder;
                  try { decoder = new TextDecoder(charset); } catch { decoder = new TextDecoder(); }
                  const html = r.status === 403 || ctype.includes('text/html') ?
                    decoder.decode(bytes.subarray(0, 65536)) : '';
                  if (firewallBlocked(r.status, html)) {
                    bridge.finish(token, JSON.stringify({status:403,url:r.url,headers:{},bodyBase64:'',firewallBlocked:true}));
                    return;
                  }
                  const isHtml = ctype.includes('text/html');
                  const title = isHtml && /<title[^>]*>([^<]*)<\/title>/i.exec(html)?.[1];
                  let parsedDoc = null;
                  const maybeTurnstile = isHtml && /challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(html);
                  if (isHtml && bytes.length <= 2097152 && (gateSelector || maybeTurnstile)) {
                    parsedDoc = new DOMParser().parseFromString(decoder.decode(bytes), 'text/html');
                  }
                  const turnstile = !!(maybeTurnstile && embeddedTurnstile(parsedDoc, html, p.readySelector));
                  const marked = (title && verificationTitle(title, html)) || r.headers.get('cf-mitigated') === 'challenge' ||
                    (isHtml && /_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(html)) ||
                    turnstile;
                  if (${if (allowChallenge && input.optString("method", "GET") == "GET") "true" else "false"} &&
                      marked) {
                    bridge.finish(token, JSON.stringify({_needsChallenge:true, _embeddedTurnstile:turnstile, status:r.status}));
                    return;
                  }
                  if (marked) {
                    bridge.finish(token, JSON.stringify({status:r.status,url:r.url,headers:{},bodyBase64:'',confirmationRequired:true}));
                    return;
                  }
                  let hiddenGate = false;
                  if (gateSelector && parsedDoc) {
                    try {
                      if (activeGate(parsedDoc, gateSelector, p.readySelector)) {
                        bridge.finish(token, JSON.stringify({_needsConfirmation:true, url:r.url, status:r.status}));
                        return;
                      }
                      hiddenGate = !!parsedDoc.querySelector(gateSelector);
                    } catch {
                      bridge.finish(token, JSON.stringify({error:'CONFIG'}));
                      return;
                    }
                  }
                  let raw = '';
                  for (let i = 0; i < bytes.length; i += 32768) raw += String.fromCharCode(...bytes.subarray(i, i + 32768));
                  bridge.finish(token, JSON.stringify({status:r.status,url:r.url,headers:Object.fromEntries(r.headers.entries()),_hiddenGate:hiddenGate,bodyBase64:btoa(raw)}));
                }).catch(e => bridge.finish(token, JSON.stringify({error:e?.name === 'AbortError' ? 'RECEIVE_TIMEOUT' : e?.message === 'LIMIT' ? 'LIMIT' : 'NETWORK'})))
                  .finally(() => { requests.delete(token); clearTimeout(timer); });
                return 'PENDING';
              } catch (_) {
                bridge.finish(token, JSON.stringify({error:'NETWORK'}));
                return 'ERROR';
              }
            })()
        """.trimIndent()
        try {
            entry.view.evaluateJavascript(script) { raw ->
                if (raw == null || raw == "null") {
                    pendingTasks.remove(token)
                    pending.remove(token)?.complete(JSONObject().put("error", "NETWORK").put("recoveryAttempted", recovered).toString())
                }
            }
        } catch (_: Exception) {
            pendingTasks.remove(token)
            pending.remove(token)?.complete(JSONObject().put("error", "NETWORK").put("recoveryAttempted", recovered).toString())
        }
    }

    fun close() {
        closed = true
        handler.post {
            compat?.close()
            handler.removeCallbacks(reapRunnable)
            pendingTasks.clear()
            pending.values.forEach { it.complete("{\"error\":\"CANCELLED\"}") }
            pending.clear()
            admission.forEach { it.result.complete("{\"error\":\"CANCELLED\"}") }
            admission.clear()
            entries.values.toList().forEach(::destroyEntry)
            entries.clear()
        }
    }
}

// 离页后的最后一个写入与下一次读取在同一队列中执行。
private val positionDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
internal class PositionWriter(val context: Context, val key: ChapterKey, val title: String, val privateMode: Boolean, val offlineBundle: ChapterKey? = null) {
    private val scope = CoroutineScope(positionDispatcher + SupervisorJob())
    private var store: ProgressStore? = null
    private var saved: Pair<Long, Long?>? = null
    private var stamp = 0L
    suspend fun resume(): Long = withContext(positionDispatcher) {
        val db = store ?: openLibrary(context)
        store = db
        val row = db.read(key)
        stamp = row?.positionUpdatedMs ?: 0
        saved = row?.let { it.positionSeconds to it.durationSeconds.takeIf { seconds -> seconds > 0 } }
        (row?.positionSeconds ?: 0L) * 1000L
    }
    fun save(seconds: Long, duration: Long?): Deferred<Boolean> = scope.async {
        if (privateMode || saved == (seconds to duration)) return@async true
        val db = store ?: return@async false
        val next = maxOf(System.currentTimeMillis(), stamp + 1)
        try {
            val position = MediaPosition(key, title, seconds, duration, next)
            Request().use { request ->
                try {
                    db.savePosition(position, request)
                } catch (missing: StorageException.MissingWork) {
                    val parent = offlineBundle ?: throw missing
                    db.saveBundlePosition(parent, position, request)
                }
            }
            saved = seconds to duration
            stamp = next
            true
        } catch (_: StorageException) { false }
    }
    fun close() { scope.launch { store?.close(); store = null; scope.cancel() } }
}

internal enum class VideoDisplay { Inline, Portrait, Landscape }

/** 进入全屏前的系统栏可见性：横竖屏全屏互切或全屏中换集时沿用，回到内联时按它恢复。 */
internal class SystemBarMemory {
    var recorded = false
    var status = true
    var navigation = true
}

internal data class VideoQueueActions(
    val label: String,
    val open: () -> Unit,
    val previous: (() -> Unit)?,
    val next: (() -> Unit)?,
    val canSave: () -> Boolean,
    val saveFailed: Boolean,
)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun VideoReader(store: ProgressStore, work: LibraryWork, chapter: OfflineChapter, prefs: ReaderPreferences,
                         select: (String) -> Unit, back: () -> Unit, description: String = "", clipSeed:JSONObject?=null,
                         queue: VideoQueueActions? = null) {
    var display by rememberSaveable(work.source,work.workId) { mutableStateOf(VideoDisplay.Inline) }
    if (display!=VideoDisplay.Inline && work.contentDomain=="aiDrama" && !work.downloaded && work.chapters.size>1) {
        val seed = clipSeed ?: JSONObject().put("id", work.workId).put("title", work.title)
        val clips=remember(work,seed) { work.chapters.map { MovieClip(work.workId,it.id,it.title,seed) } }
        var current by rememberSaveable(work.source,work.workId) { mutableStateOf(chapter.id) }
        VerticalMovies(store,work.source,clips,clips.indexOfFirst { it.episode==chapter.id }.coerceAtLeast(0),true,prefs,{},{
            display=VideoDisplay.Inline
            if(current!=chapter.id) select(current)
        },focused={ current=it.episode }, scopeTitle = work.title, dramaWork = work)
        return
    }
    // 倍速跟随作品保留：换集会重建播放器，选好的倍速不应回到 1 倍。
    var speed by rememberSaveable(work.source,work.workId) { mutableFloatStateOf(1f) }
    val barMemory = remember(work.source,work.workId) { SystemBarMemory() }
    key(work.source,work.workId,chapter.id) {
        ChapterVideo(store,work,chapter,prefs,select,back,description,clipSeed,display,{display=it},queue,speed,{ speed=it },barMemory)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun ChapterVideo(store:ProgressStore,work:LibraryWork,chapter:OfflineChapter,prefs:ReaderPreferences,
                         select:(String)->Unit,back:()->Unit,description:String,detail:JSONObject?,displayMode:VideoDisplay,
                         changeDisplay:(VideoDisplay)->Unit, queue: VideoQueueActions?,
                         speed: Float, changeSpeed: (Float) -> Unit, barMemory: SystemBarMemory) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appLocked = LocalAppLocked.current
    val windowFocusCount = LocalWindowFocusCount.current
    val scope = rememberCoroutineScope()
    val key = remember { ChapterKey(work.source, work.workId, chapter.id) }
    val writer = remember { PositionWriter(context, key, chapter.title, prefs.incognito || queue?.canSave?.invoke() == false) }
    val queueActions by rememberUpdatedState(queue)
    val selectChapter by rememberUpdatedState(select)
    val player = remember { createParkPlayer(context).apply { setSeekParameters(SeekParameters.EXACT) } }
    var resume by remember { mutableLongStateOf(0L) }
    var positionLoaded by remember { mutableStateOf(false) }
    var wantedPlay by remember { mutableStateOf(true) }
    var ready by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(false) }
    var stallRecoveries by remember { mutableIntStateOf(0) }
    var triedLines by remember { mutableStateOf(emptySet<Int>()) }
    var episodeSheetOpen by remember { mutableStateOf(false) }
    var lines by remember { mutableStateOf<VideoLines?>(null) }
    var web by remember { mutableStateOf<WebPlayback?>(null) }
    var fallbackWeb by remember { mutableStateOf<WebPlayback?>(null) }
    var options by remember { mutableStateOf(emptyList<VideoLine>()) }
    var local by remember { mutableStateOf<BundleFile?>(null) }
    var line by remember { mutableIntStateOf(-1) }
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var needsConfirmation by remember { mutableStateOf(false) }
    var requestedPage by remember { mutableStateOf<PlaybackConfirmation?>(null) }
    var playingRoute by remember { mutableStateOf<PlaybackSession?>(null) }
    DisposableEffect(requestedPage) {
        val page = requestedPage
        onDispose { page?.session?.close() }
    }
    var visiting by remember(work.source, chapter.id) { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<PlaybackConfirmation?>(null) }
    LaunchedEffect(visiting, work.source, chapter.id) {
        if (!visiting) return@LaunchedEffect
        if (requestedPage != null) return@LaunchedEffect
        var acquired: PlaybackConfirmation? = null
        try {
            sourceCall(context) { service, request ->
                acquired = service.playbackConfirmation(work.source, request)
            }
            confirmation = acquired
            awaitCancellation()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            visiting = false
            error = sourceMessage(failure)
        } finally {
            confirmation = null
            acquired?.session?.close()
        }
    }
    var saveError by remember { mutableStateOf(false) }
    var menu by rememberSaveable { mutableStateOf<String?>(null) }
    // 横滑拖进度时每 120 毫秒预览跳转一次，期间不逐次写进度，松手后保存最终位置。
    val seeking = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    var webPosition by rememberSaveable { mutableStateOf<Double?>(null) }
    var webPaused by rememberSaveable { mutableStateOf(true) }
    val audio=remember(context) { context.getSystemService(android.media.AudioManager::class.java) }
    val stream=android.media.AudioManager.STREAM_MUSIC
    fun streamVolume()=audio.getStreamVolume(stream).toFloat()/audio.getStreamMaxVolume(stream).coerceAtLeast(1)
    var unmutedVolume by rememberSaveable { mutableFloatStateOf(1f) }
    fun changeVolume(level:Float) {
        val max=audio.getStreamMaxVolume(stream)
        runCatching { audio.setStreamVolume(stream,Math.round(level.coerceIn(0f,1f)*max),0) }
    }
    fun mute() {
        val actual=streamVolume()
        if (actual>0) { unmutedVolume=actual;changeVolume(0f) } else changeVolume(unmutedVolume)
    }
    val fullscreen = displayMode != VideoDisplay.Inline
    val activity = LocalContext.current.activity()
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val multiWindow = remember(activity, configuration) { activity?.isInMultiWindowMode == true }
    // 网页视频全屏期间跟随设备横竖屏更新系统栏形态
    LaunchedEffect(web, fullscreen, configuration.orientation) {
        if (web != null && fullscreen) {
            val desired = if (configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                VideoDisplay.Landscape else VideoDisplay.Portrait
            if (displayMode != desired) changeDisplay(desired)
        }
    }
    DisposableEffect(activity, displayMode, multiWindow, windowFocusCount) {
        if (!fullscreen || activity == null) {
            barMemory.recorded = false
            return@DisposableEffect onDispose {}
        }
        val window = activity.window
        val bars = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        val portrait = displayMode == VideoDisplay.Portrait
        val barTypes = if (portrait) androidx.core.view.WindowInsetsCompat.Type.statusBars()
            else androidx.core.view.WindowInsetsCompat.Type.systemBars()
        val insets = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView)
        val status = androidx.core.view.WindowInsetsCompat.Type.statusBars()
        val nav = androidx.core.view.WindowInsetsCompat.Type.navigationBars()
        // 横竖屏全屏互切时，上一形态刚请求显示的系统栏尚未反映到窗口状态，只能沿用进入全屏前的记录。
        if (!barMemory.recorded) {
            barMemory.status = insets?.isVisible(status) != false
            barMemory.navigation = insets?.isVisible(nav) != false
            barMemory.recorded = true
        }
        val behavior = bars.systemBarsBehavior
        val prevLightNav = bars.isAppearanceLightNavigationBars
        val orientation = activity.requestedOrientation
        val rotate = web == null && !multiWindow
        if (rotate) activity.requestedOrientation = if (portrait) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.isAppearanceLightNavigationBars = false
        bars.hide(barTypes)
        onDispose {
            if (rotate) activity.requestedOrientation = orientation
            bars.systemBarsBehavior = behavior
            bars.isAppearanceLightNavigationBars = prevLightNav
            if (barMemory.status) bars.show(status)
            if (barMemory.navigation) bars.show(nav)
        }
    }
    fun save(): Deferred<Boolean>? {
        if (!ready || seeking.get() || prefs.incognito || queueActions?.canSave?.invoke() == false) return null
        val end = player.duration.takeIf { it > 0 }?.div(1000)
        val result = writer.save(player.currentPosition.coerceAtLeast(0) / 1000, end)
        scope.launch { saveError = !result.await() }
        return result
    }
    fun leave(action: () -> Unit) {
        player.pause()
        val pending = save()
        scope.launch { if (pending?.await() != false) action() }
    }
    fun switchLine(index: Int) {
        if (index == line || index !in options.indices) return
        error = null
        needsConfirmation = false
        requestedPage = null
        if (ready) resume = player.currentPosition
        if (player.currentMediaItem != null) wantedPlay = player.playWhenReady
        save()
        ready = false
        player.stop()
        line = index
    }
    androidx.activity.compose.BackHandler { if (fullscreen) changeDisplay(VideoDisplay.Inline) else leave(back) }
    DisposableEffect(player, lifecycle) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) {
                    ready = true
                    stallRecoveries = 0
                }
                if (state == Player.STATE_ENDED) {
                    val pending = save()
                    if (player.playWhenReady && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        val nextChapter = work.chapters.getOrNull(work.chapters.indexOfFirst { it.id == chapter.id } + 1)
                        if (nextChapter != null || queueActions?.next != null) {
                            scope.launch {
                                if (pending?.await() != false && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                                    if (nextChapter != null) selectChapter(nextChapter.id) else queueActions?.next?.invoke()
                                }
                            }
                        }
                    }
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { if (!isPlaying && !seeking.get()) save() }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK && !seeking.get()) save()
            }
            override fun onPlayerError(failure: PlaybackException) {
                // 优先尝试剩余候选线路，其次尝试回退网页播放（对齐 v0.15.6）
                val nextLine = options.indices.firstOrNull { it != line && it !in triedLines }
                if (!ready && nextLine != null && lines != null) {
                    triedLines = triedLines + line
                    line = nextLine
                    return
                }
                val webFallback = fallbackWeb
                if (!ready && web == null && webFallback != null) {
                    web = webFallback
                    error = null
                    return
                }
                try {
                    playingRoute?.checkStream()
                    error = "媒体播放失败"
                } catch (problem: SourceFailure) {
                    needsConfirmation = problem is SourceFailure.ConfirmationRequired
                    error = sourceMessage(problem)
                }
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    if (player.currentMediaItem != null) wantedPlay = player.playWhenReady
                    player.pause()
                    save()
                }
                Lifecycle.Event.ON_START -> if (player.currentMediaItem != null && !appLocked) player.playWhenReady = wantedPlay
                else -> Unit
            }
        }
        player.addListener(listener)
        lifecycle.addObserver(observer)
        onDispose {
            save()
            player.removeListener(listener)
            lifecycle.removeObserver(observer)
            player.release()
            writer.close()
        }
    }
    LaunchedEffect(appLocked) {
        if (appLocked) {
            if (player.currentMediaItem != null) wantedPlay = player.playWhenReady
            player.pause()
            save()
        } else if (player.currentMediaItem != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            player.playWhenReady = wantedPlay
        }
    }
    // 8 秒持续缓冲自动恢复（最多 2 次，对齐 v0.15.6 video_session.dart）
    LaunchedEffect(buffering, ready, stallRecoveries, appLocked) {
        if (buffering && ready && !appLocked && stallRecoveries < 2 && player.playWhenReady) {
            delay(8000)
            if (buffering && player.playWhenReady && !appLocked) {
                stallRecoveries++
                val pos = player.currentPosition
                player.pause()
                player.seekTo(pos)
                player.play()
            }
        }
    }
    LaunchedEffect(player) {
        while (true) { delay(5000); if (player.isPlaying) save() }
    }
    LaunchedEffect(attempt) {
        val request = Request()
        val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { request.cancel() }
        }
        var acquired: VideoLines? = null
        try {
            error = null
            needsConfirmation = false
            requestedPage = null
            if (!positionLoaded) { resume=writer.resume();positionLoaded=true }
            if (work.downloaded) {
                local = withContext(Dispatchers.IO) { store.videoFile(key) }
            } else {
                withContext(Dispatchers.IO) {
                    acquired = AndroidSources.get(context).videoLines(work.source, work.workId, chapter.id, request)
                }
                val available = acquired!!.options()
                val restored = restoredVideoLine(available, options.getOrNull(line), line)
                val wb = acquired.webPlayback()
                fallbackWeb = wb
                web = if (available.isEmpty()) wb else null
                triedLines = emptySet()
                options = available
                lines = acquired
                line = restored
            }
            awaitCancellation()
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: StorageException) { error = storageMessage(failure) }
        catch (failure: SourceFailure) {
            needsConfirmation = failure is SourceFailure.ConfirmationRequired
            if (needsConfirmation) requestedPage = request.takePlaybackConfirmation()
            error = sourceMessage(failure)
        }
        catch (_: Exception) { error = "媒体播放失败" }
        finally {
            request.cancel()
            withContext(NonCancellable) { cancellation.cancelAndJoin() }
            lines = null
            web = null
            fallbackWeb = null
            local = null
            acquired?.close()
            request.close()
        }
    }
    LaunchedEffect(lines, line, local) {
        val file = local
        val available = lines
        if (file == null && (available == null || line < 0)) return@LaunchedEffect
        val request = Request()
        val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { request.cancel() }
        }
        var route: PlaybackSession? = null
        try {
            if(file!=null) {
                player.awaitVideoSurface()
                player.setMediaSource(offlineMediaSource(context,file),resume)
            } else {
                val uri=withContext(Dispatchers.IO) {
                    route = available!!.play(line, request)
                    Uri.parse(route.localUrl())
                }
                player.awaitVideoSurface()
                playingRoute = route
                player.setMediaItem(MediaItem.fromUri(uri), resume)
            }
            player.prepare()
            player.playWhenReady = wantedPlay && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            awaitCancellation()
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: SourceFailure) {
            val nextLine = options.indices.firstOrNull { it != line && it !in triedLines }
            if (nextLine != null && lines != null && failure !is SourceFailure.ConfirmationRequired) {
                triedLines = triedLines + line
                line = nextLine
            } else if (fallbackWeb != null && failure !is SourceFailure.ConfirmationRequired) {
                web = fallbackWeb
                error = null
            } else {
                needsConfirmation = failure is SourceFailure.ConfirmationRequired
                error = sourceMessage(failure)
            }
        }
        catch (_: Exception) {
            val nextLine = options.indices.firstOrNull { it != line && it !in triedLines }
            if (nextLine != null && lines != null) {
                triedLines = triedLines + line
                line = nextLine
            } else if (fallbackWeb != null) {
                web = fallbackWeb
                error = null
            } else error = "媒体播放失败"
        }
        finally {
            request.cancel()
            withContext(NonCancellable) { cancellation.cancelAndJoin() }
            if (playingRoute === route) playingRoute = null
            route?.revoke()
            route?.close()
            request.close()
        }
    }
    var translation by rememberSaveable { mutableStateOf(PageTranslation.Default) }
    val playerBounds = when (displayMode) {
        VideoDisplay.Inline -> Modifier.fillMaxSize().systemBarsPadding()
        VideoDisplay.Portrait -> Modifier.fillMaxSize().navigationBarsPadding()
        VideoDisplay.Landscape -> Modifier.fillMaxSize()
    }
    Column(playerBounds) {
        val webTarget = web
        if (!fullscreen && webTarget != null) Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            ParkBackButton(prefs) { leave(back) }
            Box(Modifier.weight(1f)) {
                RemoteText(work.title, translation.enabled(prefs), prefs, MaterialTheme.typography.titleLarge.copy(
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Serif,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), maxLines = 1)
            }
            PageTranslationAction(prefs, translation, true) { translation = it }
            queue?.let { ParkTool(it.label, onClick = it.open) }
            IconButton(onClick = {
                webPosition = null
                webPaused = true
                attempt++
            }) { Icon(painterResource(R.drawable.refresh_action), prefs.tr("刷新")) }
        } else if (!fullscreen) Row(Modifier.fillMaxWidth().heightIn(min = 56.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            ParkBackButton(prefs) { leave(back) }
            ParkBarTitle(prefs.tr("播放"))
            PageTranslationAction(prefs, translation, true) { translation = it }
            queue?.let { ParkTool(it.label, onClick = it.open) }
        }
        val activeTranslation = translation.enabled(prefs)
        val detailsBody: @Composable ColumnScope.() -> Unit = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(ParkGap.page),
                verticalArrangement = Arrangement.spacedBy(ParkGap.m),
            ) {
                RemoteText(
                    work.title,
                    activeTranslation,
                    prefs,
                    MaterialTheme.typography.titleLarge.copy(
                        fontFamily = FontFamily.Serif,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    ),
                    selectable = true,
                )
                val authors = remember(detail) {
                    val list = detail?.optJSONArray("authors")?.strings().orEmpty()
                    if (list.isNotEmpty()) list else listOfNotNull(detail?.optString("author")?.takeIf(String::isNotBlank))
                }
                if (authors.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
                        verticalArrangement = Arrangement.spacedBy(ParkGap.xs),
                    ) {
                        for (author in authors) {
                            Surface(
                                shape = androidx.compose.foundation.shape.CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            ) {
                                Text(
                                    author,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
                if (work.chapters.size > 1) {
                    OutlinedButton(onClick = { episodeSheetOpen = true }) {
                        Icon(painterResource(R.drawable.video_episodes), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(ParkGap.xs))
                        Text("${prefs.tr("选集")} · ${chapter.title}", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
                val metaParts = buildList {
                    detail?.optLong("views")?.takeIf { it > 0 }?.let { add(prefs.tr("{count} 次观看", mapOf("count" to it.toString()))) }
                    detail?.optString("uploaded")?.takeIf(String::isNotBlank)?.let { add(it) }
                    if (work.downloaded) add(prefs.tr("离线播放"))
                    options.getOrNull(line)?.label?.takeIf(String::isNotBlank)?.let { add(it) }
                }
                if (metaParts.isNotEmpty()) {
                    Text(
                        metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val descText = description.ifBlank { detail?.optString("description").orEmpty() }
                if (descText.isNotBlank()) {
                    var descExpanded by rememberSaveable(work.workId) { mutableStateOf(false) }
                    var descOverflow by remember { mutableStateOf(false) }
                    Column(verticalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
                        RemoteText(
                            descText,
                            activeTranslation,
                            prefs,
                            MaterialTheme.typography.bodyMedium,
                            maxLines = if (descExpanded) Int.MAX_VALUE else 3,
                            selectable = descExpanded,
                            onOverflow = { if (it) descOverflow = true },
                        )
                        if (descOverflow || descExpanded) {
                            TextButton(
                                onClick = { descExpanded = !descExpanded },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(prefs.tr(if (descExpanded) "收起简介" else "展开简介"))
                            }
                        }
                    }
                }
            }
        }
        if (error == null && webTarget != null) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val stageHeight = minOf(maxWidth * 9 / 16, maxHeight * .68f)
                Column(Modifier.fillMaxSize()) {
                    Box(if (fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(stageHeight)) {
                        key(webTarget) {
                            WebVideo(webTarget, work.source, prefs, webPosition, webPaused, { seconds, paused ->
                                webPosition = seconds
                                webPaused = paused
                            }, onFullscreen = { expanded ->
                                changeDisplay(when {
                                    !expanded -> VideoDisplay.Inline
                                    configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE -> VideoDisplay.Landscape
                                    else -> VideoDisplay.Portrait
                                })
                            }, onFailure = { error = it })
                        }
                    }
                    if (!fullscreen) detailsBody()
                }
            }
        } else if (error == null) {
            val scheme = MaterialTheme.colorScheme
            val menuColors = remember(scheme) {
                VideoMenuColors(
                    surface = scheme.surfaceContainerHigh.toArgb(),
                    textPrimary = scheme.onSurface.toArgb(),
                    textSecondary = scheme.onSurfaceVariant.toArgb(),
                    textHint = scheme.onSurfaceVariant.copy(alpha = .6f).toArgb(),
                    divider = scheme.outlineVariant.toArgb(),
                    accent = scheme.primary.toArgb(),
                    selection = scheme.secondaryContainer.toArgb(),
                    onSelection = scheme.onSecondaryContainer.toArgb(),
                )
            }
            val chapterIndex = work.chapters.indexOfFirst { it.id == chapter.id }
            val chapterTitles = remember(work.chapters) { work.chapters.map { it.title } }
            val qualityLabels = remember(options) { options.map { it.label } }
            val hostActivity = requireNotNull(activity)
            val keyFocus = remember { androidx.compose.ui.focus.FocusRequester() }
            val keyTarget = remember { java.util.concurrent.atomic.AtomicReference<VideoControls?>() }
            LaunchedEffect(Unit) { runCatching { keyFocus.requestFocus() } }
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val stageHeight = minOf(maxWidth * 9 / 16, maxHeight * 0.60f)
                Column(Modifier.fillMaxSize()) {
                    Box(
                        (if (fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(stageHeight))
                            .onKeyEvent { keyTarget.get()?.handleKey(it.nativeKeyEvent) == true }
                            .focusRequester(keyFocus)
                            .focusable()
                    ) {
                        AndroidView(factory = { _ ->
                            VideoControls(
                                hostActivity, player,
                                { prefs.tr(it) },
                                { key, params -> prefs.tr(key, params) },
                                { prefs.videoLongPressSpeed.toFloat() },
                                { prefs.videoDoubleTapSeekSeconds * 1000L },
                                menuColors,
                            ).apply {
                                onFullscreen = { expanded ->
                                    val size = player.videoSize
                                    changeDisplay(when {
                                        !expanded -> VideoDisplay.Inline
                                        size.width > 0 && size.width * size.pixelWidthHeightRatio < size.height -> VideoDisplay.Portrait
                                        else -> VideoDisplay.Landscape
                                    })
                                }
                                onRotate = { changeDisplay(if (hostActivity.resources.configuration.orientation ==
                                    android.content.res.Configuration.ORIENTATION_LANDSCAPE) VideoDisplay.Portrait else VideoDisplay.Landscape) }
                                onEpisode = { index -> work.chapters.getOrNull(index)?.let { target -> leave { select(target.id) } } }
                                onOpenEpisodesSheet = { episodeSheetOpen = true }
                                onQuality = { index -> switchLine(index) }
                                onSpeed = { changeSpeed(it) }
                                onScrub = { active ->
                                    seeking.set(active)
                                    if (!active) save()
                                }
                                this.volume = ::streamVolume
                                this.changeVolume = ::changeVolume
                                this.mute = ::mute
                                setOffline(work.downloaded)
                                keyTarget.set(this)
                            }.view.apply { onTouchDown = { runCatching { keyFocus.requestFocus() } } }
                        }, update = { view ->
                            view.controls?.apply {
                                setColors(menuColors)
                                setTitle(work.title)
                                setEpisodes(chapterTitles, chapterIndex)
                                setQualities(if (lines != null) qualityLabels else emptyList(), line)
                                setQueue(queue?.label, queue?.open)
                                setQueueSteps(
                                    queue?.previous?.let { prev -> { leave(prev) } },
                                    queue?.next?.let { next -> { leave(next) } },
                                )
                                setLoading(!ready && error == null)
                                setSpeed(speed)
                                setFullscreen(fullscreen)
                            }
                        }, onRelease = {
                            keyTarget.set(null)
                            it.onTouchDown = null
                            it.controls?.release()
                        }, modifier = Modifier.fillMaxSize())
                    }
                    if (!fullscreen) detailsBody()
                }
            }
        } else {
            fun retryPlayback() {
                if (ready) {
                    resume = player.currentPosition
                    wantedPlay = player.playWhenReady
                }
                ready = false
                player.stop()
                attempt++
            }
            Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                Box(Modifier.weight(1f)) { Failure(error!!, prefs::tr, ::retryPlayback) }
                if (needsConfirmation) {
                    Button(onClick = { visiting = true }, enabled = !visiting) { Text(prefs.tr("去确认")) }
                }
                queue?.next?.let { TextButton(onClick = it) { Text(prefs.tr("跳过")) } }
            }
            if (visiting) (requestedPage ?: confirmation)?.let { page ->
                ManualSitePage(page.url, prefs, "重新读取原内容",
                    cancel = { visiting = false },
                    finish = {
                        visiting = false
                        retryPlayback()
                    },
                    playback = page)
            }
        }
        if (queue?.saveFailed == true) Text(prefs.tr("保存失败"))
        if (saveError) TextButton(onClick = { save() }) { Text(prefs.tr("保存失败，请重试")) }
        val fallbackControls = webTarget != null || error != null
        if (!fullscreen || error != null) Row(Modifier.displayCutoutPadding().horizontalScroll(rememberScrollState())) {
            queue?.previous?.let { TextButton(onClick = { leave(it) }) { Text(prefs.tr("上一集")) } }
            queue?.next?.let { TextButton(onClick = { leave(it) }) { Text(prefs.tr("下一集")) } }
            // 网页播放和原生播放失败时没有画面控制层，仍允许切集和换线路。
            if (fallbackControls && work.chapters.size > 1) Box {
                TextButton(onClick = { menu = "episodes" }) { Text(prefs.tr("选集")) }
                DropdownMenu(menu == "episodes", { menu = null }) {
                    val index=work.chapters.indexOfFirst { it.id==chapter.id }
                    for ((offset,label) in listOf(-1 to "上一集",1 to "下一集")) {
                        val target=work.chapters.getOrNull(index+offset)
                        DropdownMenuItem(text={Text(prefs.tr(label))},enabled=target!=null,onClick={
                            menu=null
                            target?.let { leave { select(it.id) } }
                        })
                    }
                    work.chapters.forEach { row -> DropdownMenuItem(text = { Text(row.title) }, onClick = {
                        menu = null
                        if (row.id != chapter.id) leave { select(row.id) }
                    }) }
                }
            }
            if (fallbackControls && lines != null && options.size > 1) Box {
                TextButton(onClick = { menu = "quality" }) { Text(options.getOrNull(line)?.label ?: prefs.tr("清晰度")) }
                DropdownMenu(menu == "quality", { menu = null }) {
                    options.forEachIndexed { index, option -> DropdownMenuItem(text = { Text(option.label) }, onClick = {
                        menu = null
                        switchLine(index)
                    }) }
                }
            }
        }
        if (episodeSheetOpen && work.chapters.size > 1) {
            VideoEpisodeSheet(
                store = store,
                work = work,
                currentChapterId = chapter.id,
                prefs = prefs,
                translate = translation.enabled(prefs),
                dismiss = { episodeSheetOpen = false },
                onSelect = { targetId ->
                    episodeSheetOpen = false
                    if (targetId != chapter.id) leave { select(targetId) }
                },
            )
        }
    }
}

/**
 * Direct Compose port of v0.15.6 `VideoEpisodeSheet` (`lib/ui/video/video_episode_sheet.dart`):
 * Adaptive bottom sheet (75% height), active play icon, translated title, `看到 m:ss` resume subtitle,
 * and `已下载` status badge.
 */
@Composable
internal fun VideoEpisodeSheet(
    store: ProgressStore,
    work: LibraryWork,
    currentChapterId: String,
    prefs: ReaderPreferences,
    translate: Boolean,
    dismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val progressMap by produceState(emptyMap<String, Long>(), work.source, work.workId) {
        value = runCatching {
            withContext(Dispatchers.IO) {
                work.chapters.mapNotNull { ch ->
                    val pos = store.read(ChapterKey(work.source, work.workId, ch.id))?.positionSeconds ?: 0L
                    if (pos > 0L) ch.id to pos else null
                }.toMap()
            }
        }.getOrDefault(emptyMap())
    }
    val downloadedIds by produceState(emptySet<String>(), work.source, work.workId) {
        value = runCatching {
            withContext(Dispatchers.IO) {
                if (work.downloaded) work.chapters.map { it.id }.toSet()
                else work.chapters.filter { ch ->
                    runCatching { store.videoFile(ChapterKey(work.source, work.workId, ch.id)) }.isSuccess
                }.map { it.id }.toSet()
            }
        }.getOrDefault(emptySet())
    }
    val initialIdx = remember(work.chapters, currentChapterId) {
        work.chapters.indexOfFirst { it.id == currentChapterId }.coerceAtLeast(0)
    }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = (initialIdx - 2).coerceAtLeast(0))

    AdaptiveSheet(onDismiss = dismiss, prefs = prefs, maxHeightFraction = 0.75f) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = ParkGap.page, end = ParkGap.xs, top = ParkGap.xs),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(
                prefs.tr("选集"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = dismiss) {
                Icon(painterResource(R.drawable.close_action), prefs.tr("关闭"))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        androidx.compose.foundation.lazy.LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = ParkGap.page),
        ) {
            items(work.chapters.size, key = { work.chapters[it].id }) { idx ->
                val ep = work.chapters[idx]
                val active = ep.id == currentChapterId
                val sec = progressMap[ep.id]
                val offline = ep.id in downloadedIds
                val colors = MaterialTheme.colorScheme
                ListItem(
                    colors = ListItemDefaults.colors(
                        containerColor = if (active) colors.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                        headlineColor = if (active) colors.onSecondaryContainer else colors.onSurface,
                        leadingIconColor = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    ),
                    modifier = Modifier.clickable { onSelect(ep.id) },
                    leadingContent = {
                        Icon(
                            painterResource(if (active) R.drawable.play_action else R.drawable.play_circle),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    headlineContent = {
                        if (translate) {
                            RemoteText(
                                ep.title, true, prefs,
                                maxLines = 2, cardTitle = true, silentFailure = true,
                            )
                        } else {
                            Text(ep.title, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    },
                    supportingContent = sec?.let { s ->
                        {
                            val mins = (s / 60L).toString()
                            val secs = (s % 60L).toString().padStart(2, '0')
                            Text(
                                prefs.tr("看到 {value0}:{value1}", mapOf("value0" to mins, "value1" to secs)),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    },
                    trailingContent = if (offline) {
                        {
                            Text(
                                prefs.tr("已下载"),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    } else null,
                )
            }
        }
    }
}
