package com.hentaipark.hentai_park

import android.content.Context
import android.util.AtomicFile
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import uniffi.park_ffi.SystemProxyResolver

internal object AndroidSystemProxy : SystemProxyResolver {
    @Volatile var address = ""
        private set

    fun parse(value: String): URI? {
        val uri = runCatching { URI(if ("://" in value) value else "http://$value") }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null ||
            uri.port !in 1..65535 || uri.rawUserInfo != null || '%' in uri.host ||
            uri.rawPath !in setOf("", "/") || uri.rawQuery != null || uri.rawFragment != null) return null
        return URI(uri.scheme.lowercase(), null, uri.host, uri.port, null, null, null)
    }

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "site-proxy"))
    val browserOverridesSupported by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)
    }

    // Each isolated browser process must configure WebView after its directory suffix.
    private fun configure(value: String, force: Boolean = false): CompletableFuture<Unit> {
        if ((!force && value == address) || !browserOverridesSupported) return CompletableFuture.completedFuture(Unit)
        val done = CompletableFuture<Unit>()
        val controller = ProxyController.getInstance()
        val executor = java.util.concurrent.Executor { it.run() }
        if (value.isEmpty()) {
            controller.clearProxyOverride(executor) { done.complete(Unit) }
        } else {
            val config = ProxyConfig.Builder().addProxyRule(requireNotNull(parse(value)).toString())
                .addBypassRule("localhost").addBypassRule("127.0.0.1").addBypassRule("[::1]").build()
            controller.setProxyOverride(config, executor) { done.complete(Unit) }
        }
        return done
    }

    @Volatile private var ready = CompletableFuture.completedFuture(Unit)

    fun initialize(context: Context) {
        val value = runCatching { file(context).readFully().decodeToString() }.getOrNull() ?: return
        if (parse(value) == null) return
        address = value
        ready = runCatching { configure(value, force = true) }.getOrElse { e ->
            CompletableFuture<Unit>().apply { completeExceptionally(e) }
        }
    }

    fun awaitBrowser() = runCatching { ready.get(5, TimeUnit.SECONDS) }.isSuccess

    fun applyInChild(value: String): CompletableFuture<Unit> {
        return configure(value).thenApply { address = value }
    }

    @Synchronized fun update(context: Context, value: String) {
        require(value.isEmpty() || parse(value) != null)
        if (value == address) return
        val store = file(context)
        val stream = store.startWrite()
        try {
            stream.write(value.encodeToByteArray())
            ready = configure(value)
            ready.get(5, TimeUnit.SECONDS)
            store.finishWrite(stream)
            address = value
        } catch (failure: Exception) {
            store.failWrite(stream)
            ready = configure(address, force = true)
            throw failure
        }
    }

    override fun resolve(origin: String): String? = try {
        val target = URI(origin)
        val custom = address
        if (target.host?.lowercase() in setOf("localhost", "127.0.0.1", "::1", "[::1]")) ""
        else if (custom.isNotEmpty()) parse(custom)?.toString()
        else systemRoute(target)
    } catch (_: Exception) {
        null
    }

    private fun systemRoute(target: URI): String? {
        val route = ProxySelector.getDefault()?.select(target)?.firstOrNull()
        return when (route?.type()) {
            Proxy.Type.DIRECT -> ""
            Proxy.Type.HTTP -> {
                val address = route.address() as InetSocketAddress
                URI("http", null, address.hostString, address.port, "/", null, null).toASCIIString()
            }
            else -> null
        }
    }
}
