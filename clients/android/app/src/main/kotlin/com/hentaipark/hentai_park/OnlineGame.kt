package com.hentaipark.hentai_park

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Message
import android.os.SystemClock
import android.view.KeyEvent
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.*
import org.json.JSONObject
import uniffi.park_ffi.OnlineGame
import uniffi.park_ffi.OnlineGameInterface
import java.io.ByteArrayInputStream

private data class GameKeySpec(
    val label: String,
    val code: Int,
    val iconRes: Int? = null,
    val localizedLabel: Boolean = false,
)

private val dpadUp = GameKeySpec("上", KeyEvent.KEYCODE_DPAD_UP, R.drawable.arrow_up, localizedLabel = true)
private val dpadLeft = GameKeySpec("左", KeyEvent.KEYCODE_DPAD_LEFT, R.drawable.reader_rtl, localizedLabel = true)
private val dpadDown = GameKeySpec("下", KeyEvent.KEYCODE_DPAD_DOWN, R.drawable.arrow_down, localizedLabel = true)
private val dpadRight = GameKeySpec("右", KeyEvent.KEYCODE_DPAD_RIGHT, R.drawable.reader_ltr, localizedLabel = true)
private val actionRowTop = listOf(
    GameKeySpec("Z", KeyEvent.KEYCODE_Z),
    GameKeySpec("Enter", KeyEvent.KEYCODE_ENTER),
    GameKeySpec("Space", KeyEvent.KEYCODE_SPACE),
)
private val actionRowBottom = listOf(
    GameKeySpec("X", KeyEvent.KEYCODE_X),
    GameKeySpec("Esc", KeyEvent.KEYCODE_ESCAPE),
    GameKeySpec("Ctrl", KeyEvent.KEYCODE_CTRL_LEFT),
)

/** 游戏大资源使用独立浏览器配置内的 CacheStorage，避免超过 HTTP 缓存单文件限制后每次重新下载。 */
private const val gameResourceCacheScript = """
(() => {
  if (!window.caches || !window.fetch || location.protocol !== 'https:') return;
  const fetchResource = window.fetch.bind(window);
  const cacheName = 'park-game-resources';
  const limit = 512 * 1024 * 1024;
  const pending = new Map();
  const reusable = response => response.status === 200 &&
    !/\b(?:no-store|private)\b/i.test(response.headers.get('cache-control') || '') &&
    !!(response.headers.get('etag') || response.headers.get('last-modified'));
  const size = response => Number(response.headers.get('content-length')) || 0;
  const sameVersion = (a, b) => size(a) === size(b) &&
    (a.headers.get('etag') ? a.headers.get('etag') === b.headers.get('etag') :
      a.headers.get('last-modified') === b.headers.get('last-modified'));
  let writes = Promise.resolve();
  window.fetch = async (input, init) => {
    let request;
    try { request = new Request(input, init); } catch (_) { return fetchResource(input, init); }
    const url = new URL(request.url);
    if (request.method !== 'GET' || url.origin !== location.origin ||
        !/\.(?:zip|wasm|data|pck|rpa|bundle)$/i.test(url.pathname) ||
        request.cache === 'no-store' || request.cache === 'reload' ||
        request.headers.has('authorization') || request.headers.has('range') ||
        ['if-match', 'if-none-match', 'if-modified-since', 'if-unmodified-since', 'if-range']
          .some(name => request.headers.has(name))) {
      return fetchResource(request);
    }
    let cache;
    try {
      cache = await caches.open(cacheName);
      const saved = await cache.match(request);
      if (saved) {
        const check = await fetchResource(new Request(request, {method: 'HEAD', cache: 'no-store'}));
        if (check.url === request.url && reusable(check) && sameVersion(saved, check)) {
          request.signal.throwIfAborted();
          return saved;
        }
        await cache.delete(request);
      }
    } catch (_) {}
    const response = await fetchResource(request);
    const bytes = size(response);
    if (cache && response.url === request.url && reusable(response) &&
        bytes >= 1024 * 1024 && bytes <= limit && !pending.has(request.url)) {
      const copy = response.clone();
      const write = writes = writes.catch(() => {}).then(async () => {
        let used = 0;
        const entries = [];
        for (const key of await cache.keys()) {
          const entry = await cache.match(key);
          const length = entry ? size(entry) : 0;
          used += length; entries.push([key, length]);
        }
        while (entries.length && used + bytes > limit) {
          const [key, length] = entries.shift();
          await cache.delete(key); used -= length;
        }
        await cache.put(request, copy);
      }).catch(() => {}).finally(() => pending.delete(request.url));
      pending.set(request.url, write);
    }
    return response;
  };
})();
"""

private class GameKeys {
    var view: WebView? = null
    var ready: Boolean = false
    private val pressed = mutableMapOf<Int, Long>()

    // Chromium 通过 Linux 键盘扫描码生成 DOM KeyboardEvent.code。
    private val scanCodes = mapOf(
        KeyEvent.KEYCODE_DPAD_LEFT to 105,
        KeyEvent.KEYCODE_DPAD_UP to 103,
        KeyEvent.KEYCODE_DPAD_DOWN to 108,
        KeyEvent.KEYCODE_DPAD_RIGHT to 106,
        KeyEvent.KEYCODE_Z to 44,
        KeyEvent.KEYCODE_X to 45,
        KeyEvent.KEYCODE_CTRL_LEFT to 29,
        KeyEvent.KEYCODE_SPACE to 57,
        KeyEvent.KEYCODE_ENTER to 28,
        KeyEvent.KEYCODE_ESCAPE to 1,
    )

    fun send(code: Int, down: Boolean) {
        val browser = view ?: return
        if (down && !ready) return
        val now = SystemClock.uptimeMillis()
        val start = if (down) {
            if (code in pressed) return
            pressed[code] = now
            now
        } else {
            pressed.remove(code) ?: return
        }
        val modifiers = if (KeyEvent.KEYCODE_CTRL_LEFT in pressed) {
            KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        } else 0
        browser.requestFocus()
        browser.dispatchKeyEvent(
            KeyEvent(
                start, now,
                if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
                code, 0, modifiers,
                android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,
                scanCodes.getValue(code), 0,
                android.view.InputDevice.SOURCE_KEYBOARD,
            )
        )
    }

    fun release() {
        pressed.keys.toList().forEach { send(it, false) }
    }
}

// Overview mode fits width only. A legacy fixed-size stage can still extend
// below a landscape viewport. Leave responsive pages and multi-stage games alone.
internal const val fitLegacyGameStage = """
(() => {
  if (document.querySelector('meta[name="viewport"],style[data-park-stage]')) return;
  const selector = 'object,embed,ruffle-object,ruffle-embed';
  const stages = [...document.querySelectorAll(selector)].filter(el => !el.parentElement?.closest(selector));
  if (stages.length !== 1) return;
  const stage = stages[0];
  // A wrapper with visible controls or other content must keep its own layout.
  for (let el = stage; el && el !== document.body; el = el.parentElement) {
    if ([...el.parentElement.children].some(other =>
      other !== el && other.offsetWidth && other.offsetHeight)) return;
  }
  const width = Number(stage.getAttribute('width')), height = Number(stage.getAttribute('height'));
  if (!(width >= 240 && height >= 160 && width <= 8192 && height <= 8192)) return;
  const css = document.createElement('style');
  css.dataset.parkStage = '';
  css.textContent = selector + '{position:fixed!important;inset:0!important;margin:auto!important;' +
    'width:min(100vw,' + (100 * width / height) + 'vh)!important;' +
    'height:min(100vh,' + (100 * height / width) + 'vw)!important}';
  document.head.appendChild(css);
})();
"""

private fun rufflePage(target: OnlineGameInterface): String {
    fun literal(value: String) = JSONObject.quote(value).replace("<", "\\u003c")
    return """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>html,body{margin:0;width:100%;height:100%;overflow:hidden;background:#000}ruffle-player{display:block;width:100%;height:100%}</style>
        </head><body><script>
        const config={polyfills:false};
        // 部分 GLES 驱动支持 WebGL2，但顶点着色器的 uniform 上限不足以链接 Ruffle 的 wgpu 着色器。
        const gl=document.createElement('canvas').getContext('webgl2');
        if(gl){
            if(gl.getParameter(gl.MAX_VERTEX_UNIFORM_VECTORS)<=256)config.preferredRenderer='webgl';
            gl.getExtension('WEBGL_lose_context')?.loseContext();
        }
        window.RufflePlayer={config};
        const script=document.createElement('script');script.src=${literal(requireNotNull(target.player()))};
        script.onload=()=>{
            const player=window.RufflePlayer.newest().createPlayer();
            const fit=()=>{player.style.height=window.innerHeight+'px';};
            fit();window.addEventListener('resize',fit);
            document.body.appendChild(player);player.load(${literal(target.movie())});
        };
        document.head.appendChild(script);</script></body></html>"""
}

@Composable
internal fun GameScreen(
    source: String,
    work: String,
    prefs: ReaderPreferences,
    title: String = "",
    leave: () -> Unit,
) {
    val context = LocalContext.current
    val multiProfile = remember { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
    var target by remember { mutableStateOf<OnlineGame?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(source, work, attempt) {
        failure = null
        var owned: OnlineGame? = null
        try {
            sourceCall(context) { s, r -> owned = s.onlineGame(source, work, r) }
            target = owned
            awaitCancellation()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = sourceMessage(e)
        } finally {
            target = null
            owned?.close()
        }
    }
    Dialog(
        onDismissRequest = leave,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val game = target
        when {
            failure != null -> Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.xs), verticalAlignment = Alignment.CenterVertically) {
                        ParkBackButton(prefs, onClick = leave)
                        ParkBarTitle(title.ifBlank { prefs.tr("在线游戏") })
                    }
                    Box(Modifier.fillMaxSize().padding(ParkGap.page), contentAlignment = Alignment.Center) {
                        SourceReadFailure(source, failure!!, prefs) { attempt++ }
                    }
                }
            }
            game == null -> Box(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.xs), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = leave) {
                        Icon(painterResource(R.drawable.back_action), prefs.tr("返回"), tint = Color.White)
                    }
                    Text(
                        text = title.ifBlank { prefs.tr("在线游戏") },
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            }
            else -> key(game) {
                if (!multiProfile) {
                    InteractiveBrowser(prefs, source, game = game, title = title, done = leave, failed = { failure = it })
                } else GameBrowser(
                    source = source,
                    game = game,
                    title = title,
                    tr = prefs::tr,
                    leave = leave,
                    failed = { message -> failure = message },
                )
            }
        }
    }
}

@Composable
internal fun GameBrowser(
    source: String,
    game: OnlineGameInterface,
    title: String,
    tr: (String) -> String,
    leave: () -> Unit,
    failed: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keys = remember { GameKeys() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val appLocked = LocalAppLocked.current
    val windowFocusCount = LocalWindowFocusCount.current

    var ready by remember { mutableStateOf(false) }
    var controls by rememberSaveable { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<JSONObject?>(null) }
    var pendingExportBytes by remember { mutableStateOf<ByteArray?>(null) }
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var foreground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val activity = remember(context) { context.activity() }
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val dialogView = LocalView.current
    val window = (dialogView.parent as? DialogWindowProvider)?.window

    SideEffect { keys.ready = ready }

    DisposableEffect(activity) {
        val prior = activity?.requestedOrientation
        onDispose {
            if (prior != null) activity.requestedOrientation = prior
        }
    }

    fun exitFullscreen() {
        fullscreen = false
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    BackHandler {
        when {
            fullscreen -> exitFullscreen()
            else -> leave()
        }
    }

    // System bars: landscape fullscreen hides all; portrait fullscreen hides status & keeps dark nav bar
    DisposableEffect(window, dialogView, fullscreen, landscape, windowFocusCount) {
        val w = window
        val bars = w?.let { WindowCompat.getInsetsController(it, dialogView) }
        val allBars = WindowInsetsCompat.Type.systemBars()
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen && landscape) {
            bars?.hide(allBars)
        } else if (fullscreen) {
            bars?.hide(WindowInsetsCompat.Type.statusBars())
            bars?.show(WindowInsetsCompat.Type.navigationBars())
            bars?.isAppearanceLightNavigationBars = false
            if (w != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                w.isNavigationBarContrastEnforced = false
            }
            if (w != null && Build.VERSION.SDK_INT < 35) {
                @Suppress("DEPRECATION")
                w.navigationBarColor = Color.Black.toArgb()
            }
        } else {
            bars?.show(allBars)
        }
        onDispose {
            bars?.show(allBars)
        }
    }

    // 60s active-foreground loading watchdog (pauses during background / AppLock)
    LaunchedEffect(ready, foreground, appLocked) {
        if (ready) return@LaunchedEffect
        var elapsedSec = 0
        while (!ready && elapsedSec < 60) {
            delay(1000)
            if (foreground && !appLocked) elapsedSec++
        }
        if (!ready) failed("请求超时")
    }

    // Pause WebView & release keys on background or AppLock
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    foreground = false
                    keys.release()
                    keys.view?.onPause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    foreground = true
                    if (!appLocked) keys.view?.onResume()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            keys.release()
        }
    }

    LaunchedEffect(appLocked) {
        if (appLocked) {
            keys.release()
            keys.view?.onPause()
        } else if (foreground) {
            keys.view?.onResume()
        }
    }

    val initial = remember(game) { game.url() }
    val flash = remember(game) { game.player()?.let { rufflePage(game).toByteArray() } }

    fun saveAction(action: suspend (WebView) -> Unit) {
        val view = keys.view ?: return
        if (busy || !ready) return
        busy = true
        scope.launch {
            try {
                action(view)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showParkToast(context, tr("游戏存档操作失败"))
            } finally {
                busy = false
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val bytes = pendingExportBytes
        pendingExportBytes = null
        if (uri == null || bytes == null) {
            busy = false
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                }
                showParkToast(context, tr("已导出游戏存档"))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                showParkToast(context, tr("游戏存档操作失败"))
            } finally {
                busy = false
            }
        }
    }

    fun startExport() {
        val view = keys.view ?: return
        if (busy || !ready) return
        busy = true
        scope.launch {
            try {
                // 先在内存中抓取快照再打开文件选择器，避免失败时留下 0 字节空文件
                val bytes = gameSnapshot(view, source, game).toString().toByteArray()
                require(bytes.size <= gameSaveLimit)
                pendingExportBytes = bytes
                exportLauncher.launch("hentaipark-game-save.json")
            } catch (e: CancellationException) {
                busy = false
                throw e
            } catch (_: Exception) {
                pendingExportBytes = null
                busy = false
                showParkToast(context, tr("游戏存档操作失败"))
            }
        }
    }

    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) saveAction {
            val data = withContext(Dispatchers.IO) {
                requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        require(out.size() + n <= gameSaveLimit)
                        out.write(buf, 0, n)
                    }
                    JSONObject(out.toString("UTF-8"))
                }
            }
            validateGameSave(data, source, game)
            selected = data
        }
    }

    val actionsRow: @Composable (Color) -> Unit = { iconTint ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                IconButton(enabled = ready && !busy, onClick = { menu = true }) {
                    Icon(painterResource(R.drawable.more_action), tr("游戏存档"), tint = iconTint)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(tr("导出游戏存档（仅 localStorage）")) },
                        onClick = { menu = false; startExport() },
                    )
                    DropdownMenuItem(
                        text = { Text(tr("导入游戏存档（仅 localStorage）")) },
                        onClick = { menu = false; importFile.launch(arrayOf("*/*")) },
                    )
                }
            }
            IconButton(onClick = {
                if (controls) keys.release()
                controls = !controls
            }) {
                Icon(
                    painterResource(R.drawable.gamepad_action),
                    tr(if (controls) "隐藏虚拟按键" else "显示虚拟按键"),
                    tint = if (controls) MaterialTheme.colorScheme.primary else iconTint,
                )
            }
            IconButton(
                enabled = activity != null,
                onClick = {
                    keys.release()
                    fullscreen = true
                    activity?.requestedOrientation = if (landscape) {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }
                },
            ) {
                Icon(painterResource(R.drawable.video_rotate), tr(if (landscape) "竖屏" else "横屏"), tint = iconTint)
            }
            IconButton(onClick = {
                if (fullscreen) exitFullscreen() else fullscreen = true
            }) {
                Icon(
                    painterResource(if (fullscreen) R.drawable.video_fullscreen_exit else R.drawable.video_fullscreen),
                    tr(if (fullscreen) "退出全屏" else "全屏"),
                    tint = iconTint,
                )
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        if (!fullscreen) {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .heightIn(min = 56.dp)
                        .padding(horizontal = ParkGap.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = leave) { Icon(painterResource(R.drawable.back_action), tr("返回")) }
                    Text(
                        text = title.ifBlank { tr("在线游戏") },
                        modifier = Modifier.weight(1f).padding(horizontal = ParkGap.xs),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    actionsRow(MaterialTheme.colorScheme.onSurface)
                }
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .then(if (fullscreen && !landscape) Modifier.navigationBarsPadding() else if (!fullscreen) Modifier.navigationBarsPadding() else Modifier),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    gameView(ctx, game).apply {
                        val browser = this
                        setBackgroundColor(android.graphics.Color.BLACK)
                        settings.apply {
                            javaScriptEnabled = true
                            // Fixed-width HTML wrappers need an overview viewport. The
                            // built-in Flash player already sizes itself to the window.
                            useWideViewPort = flash == null
                            loadWithOverviewMode = flash == null
                            domStorageEnabled = true
                            allowContentAccess = false
                            allowFileAccess = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            mediaPlaybackRequiresUserGesture = false
                            setSupportMultipleWindows(true)
                            javaScriptCanOpenWindowsAutomatically = false
                        }
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                            WebViewCompat.addDocumentStartJavaScript(this, gameResourceCacheScript, setOf("*"))
                        }
                        sourceCookieManager().setAcceptThirdPartyCookies(this, false)
                        setDownloadListener { _, _, _, _, _ -> }
                        webChromeClient = object : WebChromeClient() {
                            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                            override fun onCreateWindow(view: WebView?, dialog: Boolean, gesture: Boolean, result: Message?) = false
                        }
                        webViewClient = object : WebViewClient() {
                            private var httpErrorStatus: Int? = null
                            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest) =
                                !(req.url.toString() == "about:blank" && !req.isForMainFrame ||
                                    (!req.isForMainFrame && isCloudflareChallengeResource(req.url.toString())) ||
                                    game.allowsDocument(req.url.toString()))

                            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                                val url = req.url.toString()
                                if (flash != null && req.isForMainFrame && url == initial) {
                                    return WebResourceResponse("text/html", "UTF-8", ByteArrayInputStream(flash))
                                }
                                val frame = req.isForMainFrame || req.requestHeaders.any { (k, v) ->
                                    k.equals("Sec-Fetch-Dest", true) && v in setOf("iframe", "frame", "embed", "object")
                                }
                                val allowed = try {
                                    if (!req.isForMainFrame && isCloudflareChallengeResource(url)) true
                                    else if (frame) game.allowsDocument(url)
                                    else game.allowsResource(url)
                                } catch (_: IllegalStateException) {
                                    false
                                }
                                return if (allowed) null else WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                            }

                            override fun onPageStarted(view: WebView, url: String, icon: Bitmap?) {
                                ready = false
                                httpErrorStatus = null
                                keys.release()
                                if (!game.allowsDocument(url)) {
                                    view.stopLoading()
                                    failed("游戏加载失败")
                                }
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                if (httpErrorStatus != null) {
                                    failed("游戏加载失败")
                                    return
                                }
                                ready = view === keys.view && view.url == url && game.allowsDocument(url)
                                if (ready && flash == null) view.evaluateJavascript(fitLegacyGameStage, null)
                            }

                            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                if (request.isForMainFrame) failed("游戏加载失败")
                            }

                            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                if (request.isForMainFrame && response.statusCode >= 400 &&
                                    !isLoginChallenge(response.statusCode, response.responseHeaders)
                                ) {
                                    httpErrorStatus = response.statusCode
                                }
                            }

                            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                failed("游戏加载失败")
                                return true
                            }
                        }
                        keys.view = browser
                        loadUrl(initial)
                    }
                },
                onRelease = { view ->
                    keys.release()
                    keys.view = null
                    view.webViewClient = WebViewClient()
                    view.webChromeClient = null
                    view.stopLoading()
                    view.onPause()
                    view.removeAllViews()
                    view.destroy()
                },
            )

            // Non-blocking top 3dp loading indicator while page initializes
            if (!ready) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(3.dp),
                )
            }

            // Fullscreen floating dark top-right action bar (exact v0.15.6 spec)
            if (fullscreen) {
                Surface(
                    color = Color.Black.copy(alpha = 0.87f),
                    contentColor = Color.White,
                    shape = RoundedCornerShape(bottomStart = ParkRadii.small),
                    modifier = Modifier.align(Alignment.TopEnd),
                ) {
                    actionsRow(Color.White)
                }
            }

            // Split dual-thumb virtual gamepad overlay (exact v0.15.6 _GameKeyboard)
            if (controls) {
                GameKeyboardOverlay(
                    tr = tr,
                    onKey = { code, down -> keys.send(code, down) },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(8.dp),
                )
            }
        }
    }

    selected?.let { data ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(tr("导入游戏存档")) },
            text = { Text(tr("将替换此游戏的 localStorage；IndexedDB 存档不包含在内。导入前会保留当前数据。")) },
            confirmButton = {
                ParkButton(onClick = {
                    selected = null
                    saveAction { view ->
                        importGameSave(context, view, source, game, data)
                        showParkToast(context, tr("已导入游戏存档"))
                    }
                }) { Text(tr("导入")) }
            },
            dismissButton = {
                TextButton(onClick = { selected = null }) { Text(tr("取消")) }
            },
        )
    }
}

@Composable
private fun GameKeyboardOverlay(
    tr: (String) -> String,
    onKey: (Int, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        // Left thumb: inverted-T D-pad
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row {
                Spacer(Modifier.size(50.dp))
                GameKeyButton(dpadUp, tr, onKey)
                Spacer(Modifier.size(50.dp))
            }
            Row {
                GameKeyButton(dpadLeft, tr, onKey)
                GameKeyButton(dpadDown, tr, onKey)
                GameKeyButton(dpadRight, tr, onKey)
            }
        }
        // Right thumb: 2x3 action grid
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row {
                for (spec in actionRowTop) GameKeyButton(spec, tr, onKey)
            }
            Row {
                for (spec in actionRowBottom) GameKeyButton(spec, tr, onKey)
            }
        }
    }
}

@Composable
private fun GameKeyButton(
    spec: GameKeySpec,
    tr: (String) -> String,
    onKey: (Int, Boolean) -> Unit,
) {
    val onKeyUpdated by rememberUpdatedState(onKey)
    val a11yLabel = if (spec.localizedLabel) tr(spec.label) else spec.label
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .padding(1.dp)
            .size(48.dp)
            .background(Color.Black.copy(alpha = 0.72f), shape)
            .border(1.dp, Color.White.copy(alpha = 0.70f), shape)
            .semantics {
                role = Role.Button
                contentDescription = a11yLabel
                onClick {
                    onKeyUpdated(spec.code, true)
                    onKeyUpdated(spec.code, false)
                    true
                }
            }
            .pointerInput(spec.code) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    onKeyUpdated(spec.code, true)
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null || !change.pressed) break
                            change.consume()
                        }
                    } finally {
                        onKeyUpdated(spec.code, false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (spec.iconRes != null) {
            Icon(
                painterResource(spec.iconRes),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(22.dp),
            )
        } else {
            Text(
                text = spec.label,
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
