package com.hentaipark.hentai_park

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.*
import android.view.WindowManager
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.webkit.ProcessGlobalConfig
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import uniffi.park_ffi.CopyCatalog
import uniffi.park_ffi.OnlineGameInterface
import uniffi.park_ffi.WebPlaybackInterface
import java.util.UUID

private const val OPEN = IBinder.FIRST_CALL_TRANSACTION
private const val DOCUMENT = OPEN + 1
private const val FRAME = OPEN + 2
private const val RESOURCE = OPEN + 3
private const val POSITION = OPEN + 4
private const val VIDEO_PREFIX = "park_video_session_"

// 进程间只传显示所需的数据。导航、子框架和资源仍逐次交给主进程的原生对象授权。
private class BrowserSession(
    val context: Context,
    val config: Bundle,
    val game: OnlineGameInterface?,
    val video: WebPlaybackInterface?,
    val position: (Double, Boolean) -> Unit,
) : Binder() {
    private val main = Handler(Looper.getMainLooper())
    private var child: Messenger? = null
    @Volatile private var closed = false

    @Synchronized fun close() {
        closed = true
        runCatching { child?.send(Message.obtain()) }
        child = null
    }

    @Synchronized override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code !in OPEN..POSITION) return super.onTransact(code, data, reply, flags)
        if (closed || getCallingUid() != android.os.Process.myUid() || reply == null) return false
        when (code) {
            OPEN -> {
                if (child != null) return false
                val endpoint = data.readStrongBinder() ?: return false
                config.getString("temporary")?.let { suffix ->
                    endpoint.linkToDeath({
                        Thread { context.profileDirs(suffix).forEach { it.deleteRecursively() } }.start()
                    }, 0)
                }
                child = Messenger(endpoint)
                reply.writeBundle(config)
            }
            POSITION -> {
                val seconds = data.readDouble()
                val paused = data.readInt() != 0
                if (seconds.isFinite() && seconds >= 0) main.post { if (!closed) position(seconds, paused) }
            }
            else -> {
                val url = data.readString() ?: return false
                val allowed = runCatching {
                    when (code) {
                        RESOURCE -> game?.allowsResource(url) ?: video?.allowsResource(url)
                        DOCUMENT -> game?.allowsDocument(url) ?: video?.allowsNavigation(url, false)
                        else -> video?.allowsNavigation(url, true)
                    }
                }.getOrNull()
                reply.writeInt(if (allowed == true) 1 else 0)
            }
        }
        return true
    }
}

@Composable
internal fun InteractiveBrowser(
    prefs: ReaderPreferences, source: String, game: OnlineGameInterface? = null, title: String = "",
    video: WebPlaybackInterface? = null, savedPosition: Double? = null, savedPaused: Boolean = true,
    manifest: suspend () -> JSONObject? = { null }, onPosition: (Double, Boolean) -> Unit = { _, _ -> },
    done: () -> Unit, failed: (String) -> Unit,
) {
    val context = LocalContext.current
    val locked = LocalAppLocked.current
    val unsupported = if (game != null) "请更新 Android System WebView 后重试在线游戏" else "请更新 Android System WebView 后重试网页播放"
    val result = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) done() else failed(it.data?.getStringExtra("failure") ?: unsupported)
    }
    val session = remember(game, video) { BrowserSession(context.applicationContext, Bundle(), game, video, onPosition) }
    DisposableEffect(session) { onDispose { session.close() } }
    var started by remember(session) { mutableStateOf(false) }
    LaunchedEffect(session, locked) {
        if (locked || started) return@LaunchedEffect
        try {
            val config = session.config
            config.putString("proxy", AndroidSystemProxy.address)
            config.putBoolean("secure", prefs.protectWindow)
            config.putBoolean("lock", prefs.locked)
            config.putInt("accent", prefs.accent.toArgb())
            config.putString("locale", prefs.locale)
            config.putBoolean("rtl", prefs.layoutDirection == LayoutDirection.Rtl)
            if (game != null) {
                config.putString("source", source)
                config.putString("title", title)
                config.putString("profile", game.profileName())
                config.putString("storage", game.storageId())
                config.putString("url", game.url())
                config.putString("movie", game.movie())
                config.putString("player", game.player())
            } else {
                config.putString("temporary", VIDEO_PREFIX + UUID.randomUUID())
                config.putString("url", requireNotNull(video).url())
                savedPosition?.let { config.putDouble("position", it) }
                config.putBoolean("paused", savedPaused)
                val site = manifest()
                val confirmation = site?.optJSONObject("network")?.optJSONObject("confirmation")
                if (confirmation != null) {
                    val rules = JSONObject().put("domains", site.optJSONArray("domains"))
                        .put("network", JSONObject().put("confirmation", confirmation))
                    config.putString("rules", rules.toString())
                }
            }
            started = true
            result.launch(Intent(context, InteractiveBrowserActivity::class.java).apply {
                putExtras(Bundle().apply { putBinder("session", session) })
            })
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { failed(unsupported) }
    }
}

private inline fun <T> IBinder.request(code: Int, write: Parcel.() -> Unit, read: Parcel.() -> T): T {
    val input = Parcel.obtain()
    val output = Parcel.obtain()
    return try {
        input.write()
        check(transact(code, input, output, 0))
        output.read()
    } finally {
        input.recycle()
        output.recycle()
    }
}

private fun IBinder.allows(code: Int, url: String) = runCatching {
    request(code, { writeString(url) }, { readInt() == 1 })
}.getOrDefault(false)

private class RemoteGame(val host: IBinder, val data: Bundle) : OnlineGameInterface {
    override fun allowsDocument(address: String) = host.allows(DOCUMENT, address)
    override fun allowsResource(address: String) = host.allows(RESOURCE, address)
    override fun url() = requireNotNull(data.getString("url"))
    override fun movie() = requireNotNull(data.getString("movie"))
    override fun player() = data.getString("player")
    override fun profileName() = requireNotNull(data.getString("profile"))
    override fun storageId() = requireNotNull(data.getString("storage"))
}

private class RemoteVideo(val host: IBinder, val initial: String) : WebPlaybackInterface {
    override fun allowsNavigation(url: String, subframe: Boolean) = host.allows(if (subframe) FRAME else DOCUMENT, url)
    override fun allowsResource(url: String) = host.allows(RESOURCE, url)
    override fun url() = initial
}

internal fun gameView(context: Context, game: OnlineGameInterface) =
    if (game is RemoteGame) SingleProfileWebView(context)
    else WebView(context).also { WebViewCompat.setProfile(it, game.profileName()) }

internal fun videoView(context: Context, target: WebPlaybackInterface) =
    if (target is RemoteVideo) SingleProfileWebView(context) else WebView(context)

/** 每个进程只接收一次启动，必须先设置目录才能创建 WebView。 */
class InteractiveBrowserActivity : ComponentActivity() {
    private var owner = false
    private var lockOnStop = false
    private val endpoint = Messenger(Handler(Looper.getMainLooper()) { finish(); true })
    private var focus by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!inBrowserProcess("interactive_browser")) return finish()
        val host = intent.extras?.getBinder("session") ?: return finish()
        try {
            host.linkToDeath({ runOnUiThread { finish() } }, 0)
            val config = requireNotNull(host.request(OPEN, { writeStrongBinder(endpoint.binder) }, { readBundle() }))
            val profile = config.getString("profile")
            if (profile != null) require(Regex("park_game_[0-9a-f]{64}").matches(profile))
            val suffix = profile ?: requireNotNull(config.getString("temporary")).also {
                require(it == VIDEO_PREFIX + UUID.fromString(it.removePrefix(VIDEO_PREFIX)))
            }
            if (Build.VERSION.SDK_INT >= 28) WebView.setDataDirectorySuffix(suffix)
            else {
                check(WebViewFeature.isStartupFeatureSupported(this, WebViewFeature.STARTUP_FEATURE_SET_DATA_DIRECTORY_SUFFIX))
                ProcessGlobalConfig.apply(ProcessGlobalConfig().setDataDirectorySuffix(this, suffix))
            }
            owner = true
            // 上次主进程也异常退出时没有 Binder 死亡通知。只回收本进程的随机播放目录。
            Thread {
                profileDirs(VIDEO_PREFIX).zip(profileDirs(suffix)).forEach { (prefix, current) ->
                    prefix.parentFile?.listFiles().orEmpty().filter { dir ->
                        dir != current && dir.name.startsWith(prefix.name) && runCatching {
                            dir.name == prefix.name + UUID.fromString(dir.name.removePrefix(prefix.name))
                        }.getOrDefault(false)
                    }.forEach { it.deleteRecursively() }
                }
            }.start()
            lockOnStop = config.getBoolean("lock")
            if (config.getBoolean("secure")) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            WindowCompat.setDecorFitsSystemWindows(window, false)
            AndroidSystemProxy.applyInChild(config.getString("proxy").orEmpty()).thenRun {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        try {
                            setResult(RESULT_OK)
                            if (profile == null) showVideo(host, config) else showGame(host, config)
                        } catch (_: Exception) {
                            setResult(RESULT_CANCELED)
                            finish()
                        }
                    }
                }
            }
        } catch (_: Exception) {
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    private fun fail(reason: String) {
        setResult(RESULT_CANCELED, Intent().putExtra("failure", reason))
        finish()
    }

    private fun showVideo(host: IBinder, config: Bundle) {
        val target = RemoteVideo(host, requireNotNull(config.getString("url")))
        val rules = config.getString("rules")?.let(::JSONObject)
        val position = if (config.containsKey("position")) config.getDouble("position") else null
        setContent {
            var fullscreen by remember { mutableStateOf(false) }
            Surface(Modifier.fillMaxSize(), color = Color.Black) {
                Box(if (fullscreen) Modifier.fillMaxSize() else Modifier.systemBarsPadding()) {
                    VideoBrowser(target, rules != null, { rules }, position, config.getBoolean("paused"),
                        onPosition = { seconds, paused ->
                            runCatching {
                                host.request(POSITION, { writeDouble(seconds); writeInt(if (paused) 1 else 0) }, { Unit })
                            }.onFailure { finish() }
                        }, onFullscreen = { fullscreen = it }, onFailure = ::fail)
                }
            }
        }
    }

    private fun showGame(host: IBinder, config: Bundle) {
        val game = RemoteGame(host, config)
        val copy = CopyCatalog(requireNotNull(config.getString("locale")), null)
        val rtl = if (config.getBoolean("rtl")) LayoutDirection.Rtl else LayoutDirection.Ltr
        setContent {
            DisposableEffect(copy) { onDispose { copy.close() } }
            CompositionLocalProvider(LocalLayoutDirection provides rtl, LocalWindowFocusCount provides focus) {
                MaterialTheme(colorScheme = parkColors(true, Color(config.getInt("accent"))), shapes = parkShapes) {
                    Dialog(onDismissRequest = ::finish, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
                        Surface(Modifier.fillMaxSize()) {
                            GameBrowser(requireNotNull(config.getString("source")), game, config.getString("title").orEmpty(),
                                { copy.text(it, emptyMap()) }, ::finish, ::fail)
                        }
                    }
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) focus++
    }

    override fun onStop() {
        if (lockOnStop && !isChangingConfigurations) finish()
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (owner) kotlin.system.exitProcess(0)
    }
}
