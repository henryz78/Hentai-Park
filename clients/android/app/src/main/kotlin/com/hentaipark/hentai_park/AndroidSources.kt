package com.hentaipark.hentai_park

import android.content.Context
import java.security.KeyStore
import java.io.File
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import uniffi.park_ffi.*

// 只迁移受容量和设置页清理控制的缓存，临时媒体仍使用 cacheDir。
internal object SiteCache {
    private var selected: File? = null

    @Synchronized
    fun directory(context: Context): File {
        selected?.let { return it }
        val old = context.cacheDir
        val root = runCatching {
            val durable = context.noBackupFilesDir
            val from = File(old, "park_cache")
            val to = File(durable, "park_cache")
            when {
                !durable.isDirectory -> old
                to.exists() || !from.exists() -> durable
                android.system.OsConstants.S_ISDIR(android.system.Os.lstat(from.path).st_mode) && from.renameTo(to) -> durable
                else -> old
            }
        }.getOrDefault(old)
        selected = root
        return root
    }
}

internal object AndroidSources {
    enum class Event { WEBVIEW, CHALLENGE, CONFIRM, READY, RETRY }
    @Volatile internal var observer: ((String, Event) -> Unit)? = null
    // Disk and certificate I/O must never serialize Activity lifecycle callbacks.
    private val initialization = Any()
    @Volatile private var service: SourceService? = null
    private var browser: AndroidSourceBrowser? = null
    private var activity: java.lang.ref.WeakReference<android.app.Activity>? = null

    fun dnsSettings(context: Context) =
        context.applicationContext.getSharedPreferences("site_network", Context.MODE_PRIVATE)

    fun doh(context: Context) = dnsSettings(context).getString("doh", "").orEmpty()
    fun updateDoh(context: Context, endpoint: String) = synchronized(initialization) {
        require(validSiteDoh(endpoint))
        check(dnsSettings(context).edit().putString("doh", endpoint).commit())
        check(configureSiteDoh(endpoint))
    }

    fun siteDnsFallback(context: Context) = dnsSettings(context).getBoolean("fallback", true)

    fun updateSiteDns(context: Context, enabled: Boolean) = synchronized(initialization) {
        check(dnsSettings(context).edit().putBoolean("fallback", enabled).commit())
        service?.setSiteDnsFallback(enabled)
    }

    @Synchronized fun attach(activity: android.app.Activity) {
        this.activity = java.lang.ref.WeakReference(activity)
        if (service != null) setSourceAppForeground(true)
        browser?.attach(activity)
    }
    @Synchronized fun detach(activity: android.app.Activity) {
        if (this.activity?.get() === activity) {
            if (service != null) setSourceAppForeground(false)
            browser?.detach()
            this.activity = null
        }
    }

    fun get(context: Context): SourceService = service ?: synchronized(initialization) {
        service ?: initialize(context.applicationContext)
    }

    private fun initialize(context: Context): SourceService {
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(null as KeyStore?)
        val certs = trust.trustManagers.filterIsInstance<X509TrustManager>()
            .flatMap { manager -> manager.acceptedIssuers.map { it.encoded } }
        val script = context.assets.open("park_polyfills.js").bufferedReader().use { it.readText() }
        configureSiteDoh(doh(context))
        val nextBrowser = AndroidSourceBrowser(context.applicationContext)
        val replacement = SourceService.newWithBrowser(
            context.filesDir.path, context.cacheDir.path, script, AndroidSystemProxy, certs, nextBrowser
        )
        try {
            replacement.setPersistentCacheDirectory(SiteCache.directory(context).path)
            replacement.setAppVersion(context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty())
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
        synchronized(this) {
            val owner = activity?.get()
            setSourceAppForeground(owner != null)
            if (owner != null) nextBrowser.attach(owner) else nextBrowser.detach()
            browser = nextBrowser
            service = replacement
        }
        return replacement
    }

    @Synchronized
    fun clearSource(source: String) {
        browser?.clearSource(source)
    }
}
