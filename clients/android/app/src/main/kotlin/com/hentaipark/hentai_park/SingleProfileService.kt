package com.hentaipark.hentai_park

import android.app.ActivityManager
import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.webkit.ProcessGlobalConfig
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import org.json.JSONObject

// 只在独立数据目录初始化完成后创建。主进程的默认 CookieManager 不能用于站点请求。
internal class SingleProfileWebView(context: Context) : WebView(context)

internal fun WebView.sourceCookieManager(): CookieManager =
    if (this is SingleProfileWebView) CookieManager.getInstance() else WebViewCompat.getProfile(this).cookieManager

private const val READ = 1
private const val VISIBLE = 2
private const val STAGE = 3
private const val NETWORK = "{\"error\":\"NETWORK\"}"
private const val CANCELLED = "{\"error\":\"CANCELLED\"}"
private const val UNSUPPORTED = "{\"error\":\"UNSUPPORTED\"}"
private const val PREFIX = "park_single_"

internal fun Context.isSiteBrowserProcess() = inBrowserProcess("site_browser")

internal fun Context.inBrowserProcess(process: String): Boolean {
    val name = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
        else getSystemService(ActivityManager::class.java).runningAppProcesses
            ?.firstOrNull { it.pid == android.os.Process.myPid() }?.processName
    return name == "$packageName:$process"
}

internal fun Context.profileDirs(suffix: String) = listOf(
    File(dataDir, "app_webview_$suffix"), File(cacheDir, "webview_$suffix"),
)

// HTML、图片和请求体可能超过 Binder 事务上限。只传套接字描述符，正文不落盘。
private fun ParcelFileDescriptor.writeTextFrame(text: String) {
    val bytes = text.toByteArray()
    DataOutputStream(FileOutputStream(fileDescriptor)).apply {
        writeInt(bytes.size)
        write(bytes)
        flush()
    }
}

private fun ParcelFileDescriptor.readTextFrame(): String {
    val input = DataInputStream(FileInputStream(fileDescriptor))
    val size = input.readInt()
    require(size in 0..(32 * 1024 * 1024))
    return ByteArray(size).also(input::readFully).decodeToString()
}

/** 缺少 MULTI_PROFILE 时，每个子进程独占一个临时默认配置，复用正常的请求和验证逻辑。 */
class SingleProfileService : Service() {
    private val io = Executors.newSingleThreadExecutor()
    private var browser: AndroidSourceBrowser? = null
    private val root by lazy { FrameLayout(this) }

    override fun onBind(intent: Intent): IBinder? {
        if (!isSiteBrowserProcess()) return null
        val id = intent.getStringExtra("directory")?.let(UUID::fromString) ?: return null
        if (browser != null) return null
        try {
            if (!WebViewFeature.isStartupFeatureSupported(this, WebViewFeature.STARTUP_FEATURE_SET_DATA_DIRECTORY_SUFFIX)) {
                return endpoint.binder
            }
            ProcessGlobalConfig.apply(ProcessGlobalConfig().setDataDirectorySuffix(this, PREFIX + id))
            browser = AndroidSourceBrowser(applicationContext, root)
        } catch (_: RuntimeException) {
            // 宿主提前初始化了 WebView 时不能退回与主进程共享的目录。
        }
        return endpoint.binder
    }

    // 与主进程的隐藏 WebView 一样挂到当前应用窗口背后。无需悬浮窗权限，不接收用户输入。
    private fun visibility(visible: Boolean, token: IBinder?) {
        val manager = getSystemService(WindowManager::class.java)
        if (root.isAttachedToWindow && (!visible || root.applicationWindowToken != token)) {
            manager.removeViewImmediate(root)
        }
        if (!visible) {
            browser?.detach()
            return
        }
        if (token != null && !root.isAttachedToWindow) {
            val params = WindowManager.LayoutParams().apply {
                this.token = token
                type = WindowManager.LayoutParams.TYPE_APPLICATION_MEDIA
                flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_SECURE
                format = android.graphics.PixelFormat.TRANSLUCENT
            }
            // 切换窗口时旧令牌可能已失效，等下一次 attach。
            try { manager.addView(root, params) }
            catch (_: WindowManager.BadTokenException) { }
            catch (_: WindowManager.InvalidDisplayException) { }
            catch (_: SecurityException) { }
        }
        browser?.attach(null)
    }

    private val endpoint = Messenger(Handler(Looper.getMainLooper()) { message ->
        when (message.what) {
            VISIBLE -> visibility(message.arg1 != 0, message.data.getBinder("window"))
            READ -> {
                val receiver = message.replyTo
                val socket = message.obj as ParcelFileDescriptor
                val source = message.data.getString("source").orEmpty()
                val proxy = message.data.getString("proxy").orEmpty()
                io.execute {
                    runCatching {
                        socket.use {
                            val payload = it.readTextFrame()
                            AndroidSystemProxy.applyInChild(proxy).get(5, java.util.concurrent.TimeUnit.SECONDS)
                            AndroidSources.observer = { _, stage ->
                                runCatching { receiver?.send(Message.obtain(null, STAGE, stage.ordinal, 0)) }
                            }
                            try { it.writeTextFrame(browser?.request(source, payload) ?: UNSUPPORTED) }
                            finally { AndroidSources.observer = null }
                        }
                    }
                }
            }
        }
        true
    })

    override fun onUnbind(intent: Intent): Boolean {
        // WebView 数据目录只能在进程首次初始化时指定。此服务独占 :site_browser 进程。
        if (isSiteBrowserProcess()) kotlin.system.exitProcess(0)
        return false
    }
}

/** 主线程串行调度。上下文切换、清会话、取消和闲置都会释放专用进程。 */
internal class SingleProfileClient(
    private val context: Context,
    private val main: Handler,
) {
    private var foreground = true
    private var window: IBinder? = null
    private data class Read(
        val source: String, val key: String, val session: String?, val input: JSONObject,
        val result: CompletableFuture<String>,
    )

    private val queue = ArrayDeque<Read>()
    private val io = Executors.newSingleThreadExecutor()
    private var worker: Worker? = null
    private var current: Read? = null
    private val idle = Runnable { worker?.release() }

    init {
        // 主进程异常退出时可能没有收到死亡通知。只清理之前创建的随机目录。
        val stale = context.profileDirs(PREFIX).flatMap { prefix ->
            prefix.parentFile?.listFiles().orEmpty().filter { dir ->
                dir.name.startsWith(prefix.name) && runCatching {
                    UUID.fromString(dir.name.removePrefix(prefix.name))
                }.isSuccess
            }
        }
        io.execute { stale.forEach { it.deleteRecursively() } }
    }

    fun submit(source: String, key: String, session: String?, input: JSONObject, result: CompletableFuture<String>) {
        val read = Read(source, key, session, input, result)
        queue.addLast(read)
        result.whenComplete { _, _ -> main.post {
            val waiting = queue.remove(read)
            if (current === read || waiting && current == null && queue.isEmpty()) worker?.release()
        } }
        advance()
    }

    fun visible(value: Boolean, token: IBinder? = null) {
        foreground = value
        window = token
        worker?.visibility()
    }

    fun clear(source: String, session: String? = null) {
        queue.filter { it.source == source && (session == null || it.session == session) }
            .forEach { it.result.complete(CANCELLED) }
        worker?.takeIf { it.source == source && (session == null || it.session == session) }?.release()
    }

    fun close() {
        queue.forEach { it.result.complete(CANCELLED) }
        queue.clear()
        worker?.release()
        io.shutdown()
    }

    private fun advance() {
        if (current != null || worker?.releasing == true) return
        main.removeCallbacks(idle)
        while (queue.firstOrNull()?.result?.isDone == true) queue.removeFirst()
        val next = queue.firstOrNull()
        if (next == null) {
            main.postDelayed(idle, 30_000L)
            return
        }
        val bound = worker
        if (bound == null) {
            val created = Worker(next.source, next.key, next.session)
            worker = created
            val intent = Intent(context, SingleProfileService::class.java).putExtra("directory", created.directory.toString())
            if (!runCatching { context.bindService(intent, created, Context.BIND_AUTO_CREATE) }.getOrDefault(false)) {
                worker = null
                queue.removeFirst().result.complete(UNSUPPORTED)
                main.post(::advance)
            }
            return
        }
        val endpoint = bound.endpoint ?: return
        if (bound.key != next.key || next.input.optBoolean("resetContext") && bound.used) {
            bound.release()
            return
        }
        bound.used = true
        current = queue.removeFirst()
        io.execute {
            val response = runCatching {
                val (local, remote) = ParcelFileDescriptor.createSocketPair()
                local.use {
                    remote.use {
                        endpoint.send(Message.obtain(null, READ, it).apply {
                            data.putString("source", next.source)
                            data.putString("proxy", AndroidSystemProxy.address)
                            replyTo = Messenger(Handler(main.looper) { message ->
                                if (message.what == STAGE && current === next) {
                                    AndroidSources.Event.entries.getOrNull(message.arg1)?.let { stage ->
                                        BrowserProgress.update(next.result, next.source, stage)
                                    }
                                }
                                true
                            })
                        })
                    }
                    local.writeTextFrame(next.input.toString())
                    local.readTextFrame()
                }
            }.getOrNull()
            main.post {
                if (current !== next) return@post
                current = null
                next.result.complete(response ?: NETWORK)
                if (response == null) bound.release() else advance()
            }
        }
    }

    private inner class Worker(val source: String, val key: String, val session: String?) : ServiceConnection {
        val directory: UUID = UUID.randomUUID()
        var endpoint: Messenger? = null
        var used = false
        var releasing = false

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (worker !== this || releasing) return
            try {
                binder.linkToDeath({
                    main.post { disconnected() }
                    CompletableFuture.runAsync {
                        context.profileDirs(PREFIX + directory).forEach { it.deleteRecursively() }
                    }
                }, 0)
                endpoint = Messenger(binder)
                visibility()
                advance()
            } catch (_: android.os.RemoteException) {
                disconnected()
            }
        }

        fun visibility() {
            try { endpoint?.send(Message.obtain(null, VISIBLE, if (foreground) 1 else 0, 0).apply {
                data.putBinder("window", window)
            }) }
            catch (_: android.os.RemoteException) { disconnected() }
        }

        fun release() {
            if (releasing || worker !== this) return
            releasing = true
            current?.result?.complete(CANCELLED)
            current = null
            context.unbindService(this)
            // 收到死亡通知后才允许下一次绑定，避免复用仍在退出的进程。
            if (endpoint == null) disconnected()
        }

        override fun onServiceDisconnected(name: ComponentName) = disconnected()
        override fun onBindingDied(name: ComponentName) = disconnected()
        override fun onNullBinding(name: ComponentName) = disconnected()

        private fun disconnected() {
            if (worker !== this) return
            if (!releasing) {
                context.unbindService(this)
                current?.result?.complete(NETWORK)
                if (endpoint == null) queue.firstOrNull()?.result?.complete(UNSUPPORTED)
            }
            worker = null
            current = null
            advance()
        }
    }
}
