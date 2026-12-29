package com.hentaipark.hentai_park

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.pm.PackageManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import uniffi.park_ffi.DownloadTarget
import uniffi.park_ffi.LibraryWork
import androidx.core.app.NotificationCompat
import android.text.format.Formatter
import org.json.JSONArray

internal data class DownloadKey(val source: String, val work: String, val edition: String? = null, val channel: String? = null) {
    fun parts() = listOf(source, work, checkNotNull(edition), checkNotNull(channel))
}
internal data class QueuePlan(
    val keys: Set<DownloadKey>, val wifiOnly: Boolean,
    val sites: UInt, val works: UInt, val pages: UInt, val title: String, val notice: String
)

private fun ConnectivityManager.allowed(wifiOnly: Boolean): Boolean {
    val network = getNetworkCapabilities(activeNetwork) ?: return false
    return network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        (!wifiOnly || network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
}

private fun ConnectivityManager.connectivity(wifiOnly: Boolean) = callbackFlow {
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(allowed(wifiOnly)) }
        override fun onLost(network: Network) { trySend(allowed(wifiOnly)) }
    }
    registerDefaultNetworkCallback(callback)
    trySend(allowed(wifiOnly))
    awaitClose { unregisterNetworkCallback(callback) }
}.distinctUntilChanged().flowOn(Dispatchers.IO)

@Composable
internal fun DownloadQueue(prefs: ReaderPreferences, catalog: List<LibraryWork>?, games: List<org.json.JSONObject>): Boolean {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val stage by lifecycle.currentStateFlow.collectAsState()
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    var notificationPermissionAsked by rememberSaveable { mutableStateOf(false) }
    val manager = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    val wifiOnly = prefs.downloadWifiOnly
    // 由网络回调发布初始值和变化，避免在每次重组时通过 Binder 重查网络。
    val online by remember(manager, wifiOnly) { manager.connectivity(wifiOnly) }.collectAsState(false)
    val workKeys = remember(catalog) {
        catalog?.asSequence()?.filter {
            (it.downloadStatus == 0 || it.downloadStatus == 1) && it.pendingDeletion == null && !it.invalidDownload
        }?.mapTo(linkedSetOf()) { DownloadKey(it.source, it.workId) }
    } ?: return online
    val keys = remember(workKeys, games) {
        if (games.isEmpty()) workKeys else workKeys + games.asSequence().filter { it.isActiveDownload() }.map { it.gameKey() }
    }
    val plan = remember(keys, wifiOnly, prefs, prefs.downloadSites, prefs.downloadWorks, prefs.downloadPages) {
        QueuePlan(keys, wifiOnly, prefs.downloadSites, prefs.downloadWorks, prefs.downloadPages,
            prefs.tr("下载、录制与翻译"), prefs.tr("任务进行中，切到后台后继续"))
    }
    LaunchedEffect(plan, online, stage) {
        if (!notificationPermissionAsked && plan.keys.isNotEmpty() && stage.isAtLeast(Lifecycle.State.STARTED) && Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermissionAsked = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (!DownloadService.update(context, plan, online && stage.isAtLeast(Lifecycle.State.STARTED))) {
            Toast.makeText(context, prefs.tr("无法启动后台下载，请返回应用后重试"), Toast.LENGTH_SHORT).show()
        }
    }
    return online
}

/** 页面提交队列快照，前台服务持有请求与数据库句柄，Activity 销毁后仍能完成已领取的章节。 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = mutableMapOf<DownloadKey, Job>()
    private val finished = mutableSetOf<DownloadKey>()
    private var wake: PowerManager.WakeLock? = null
    private var monitor: Job? = null
    private var notificationRefresh: Job? = null
    private var idleTimeout: Job? = null
    private var plan: QueuePlan? = null
    private lateinit var manager: ConnectivityManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val next = requested
        try {
            val title = next?.title ?: "HentaiPark"
            if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
            val note = notification(title, next?.notice)
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, note)
            if (next == null || next.keys.isEmpty()) { stopSelf(startId); return START_NOT_STICKY }
            manager = getSystemService(ConnectivityManager::class.java)
            if (wake == null) wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HentaiPark:downloads").apply { setReferenceCounted(false); acquire() }
            owner = this
            accept(next)
        } catch (_: RuntimeException) { stopSelf(startId) }
        return START_NOT_STICKY
    }

    private fun accept(next: QueuePlan) {
        val previous = plan
        plan = next
        finished.retainAll(next.keys)
        if (previous?.wifiOnly != next.wifiOnly) {
            monitor?.cancel()
            monitor = scope.launch { manager.connectivity(next.wifiOnly).collect { reconcile() } }
        }
        if (notificationRefresh == null) {
            notificationRefresh = scope.launch {
                while (isActive) {
                    try {
                        withContext(Dispatchers.IO) {
                            openLibrary(this@DownloadService).use { store ->
                                var previousGames: String? = null
                                var games: List<org.json.JSONObject>? = null
                                while (isActive) {
                                    delay(1000)
                                    val (keys, revision) = withContext(Dispatchers.Main) {
                                        jobs.keys.toList() to DownloadChanges.revision
                                    }
                                    if (keys.isEmpty()) continue
                                    val tasks = store.transferSummaries(keys.filter { it.edition == null }
                                        .map { DownloadTarget(it.source, it.work) }).associateBy { it.taskKey() }
                                    val hasGames = keys.any { it.edition != null }
                                    if (hasGames) {
                                        val raw = store.gameDownloads()
                                        if (raw != previousGames) {
                                            games = JSONArray(raw).objects()
                                            previousGames = raw
                                        }
                                    } else {
                                        games = null
                                        previousGames = null
                                    }
                                    val batch = QueueBatch(revision, tasks, games)
                                    val stats = transferStats(batch, keys)
                                    withContext(Dispatchers.Main) {
                                        if (keys == jobs.keys.toList() && revision == DownloadChanges.revision) {
                                            DownloadChanges.updates.value = batch
                                            refreshNotification(stats)
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { delay(3000) }
                }
            }
        }
        reconcile()
    }

    private fun notification(title: String, text: String?, percent: Int? = null): Notification {
        val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL).setContentTitle(title).setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download).setContentIntent(open).setOnlyAlertOnce(true)
            .setOngoing(true).setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setProgress(100, percent ?: 0, percent == null).build()
    }

    // 计量单位可能是页、章、分片或字节，多个并发任务按各自完成比例等权汇总。
    private data class Transfer(val fraction: Double?, val bytes: Long)

    private fun transferStats(batch: QueueBatch, keys: List<DownloadKey>): List<Transfer> {
        val games = batch.games.orEmpty().associateBy { it.gameKey() }
        return keys.mapNotNull { key ->
            if (key.edition != null) {
                val game = games[key] ?: return@mapNotNull null
                val bytes = game.optLong("bytes")
                Transfer(game.optLong("total").takeIf { it > 0 }?.let { bytes.toDouble() / it }, bytes)
            } else {
                val row = batch.jobs[key] ?: return@mapNotNull null
                val ratio = if (row.total > 0uL) (row.done.toDouble() / row.total.toDouble()).coerceIn(0.0, 1.0) else null
                Transfer(ratio, row.bytes.toLong())
            }
        }
    }

    private fun refreshNotification(stats: List<Transfer>) {
        val current = plan ?: return
        val percent = if (stats.isEmpty() || stats.any { it.fraction == null }) null
            else (stats.map { it.fraction!! }.average() * 100).toInt().coerceIn(0, 100)
        val size = stats.sumOf { it.bytes }.takeIf { it > 0 }?.let { Formatter.formatShortFileSize(this, it) }
        val text = listOfNotNull(percent?.let { "$it%" }, size, current.notice).joinToString(" · ")
        getSystemService(NotificationManager::class.java).notify(ID, notification(current.title, text, percent))
    }

    private fun reconcile() {
        val next = plan ?: return
        val wanted = if (manager.allowed(next.wifiOnly)) next.keys else emptySet()
        jobs.filterKeys { it !in wanted }.values.forEach { it.cancel() }
        // 取消中的任务仍占用名额，直到 invokeOnCompletion 释放。按原队列次序填充空位。
        val active = jobs.keys.groupingBy { it.source }.eachCount().toMutableMap()
        val works = next.works.toInt().coerceAtLeast(1)
        val sites = next.sites.toInt().coerceAtLeast(1)
        for (key in wanted) {
            if (key in finished || key in jobs) continue
            val count = active[key.source] ?: 0
            if (count >= works || count == 0 && active.size >= sites) continue
            val worker = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val grant = if (key.edition != null) GameQueueGrants.take(key) else null
                    grant.use {
                        withContext(Dispatchers.IO) {
                            openLibrary(this@DownloadService).use { store ->
                                if (key.edition != null) sourceCall(this@DownloadService) { service, request ->
                                    service.runGameDownload(store, key.parts(), grant, request)
                                } else while (!sourceCall(this@DownloadService) { service, request ->
                                    service.runDownload(store, key.source, key.work, next.sites, next.works, next.pages, request)
                                }) delay(700)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The store owns the failure and its retry state. Never replay a stale
                    // Activity plan here, even if there is no longer a UI to refresh it.
                }
                // Both terminal outcomes leave this generation. A later queue snapshot
                // removes the key before an explicit resume can enqueue it again.
                finished.add(key)
            }
            jobs[key] = worker
            active[key.source] = count + 1
            worker.invokeOnCompletion {
                scope.launch {
                    jobs.remove(key)
                    DownloadChanges.notifyQueued()
                    reconcile()
                }
            }
            worker.start()
        }
        if (jobs.isNotEmpty()) {
            idleTimeout?.cancel()
            idleTimeout = null
        } else if (next.keys.any { it !in finished }) {
            // 短时断网时保留网络监听；长时间离线则释放前台服务和唤醒锁。
            if (idleTimeout == null) idleTimeout = scope.launch {
                delay(60_000)
                owner = null
                stopSelf()
            }
        } else {
            idleTimeout?.cancel()
            owner = null
            stopSelf()
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) { scope.cancel(); stopSelf(startId) }
    override fun onDestroy() {
        if (owner === this) owner = null
        scope.cancel()
        notificationRefresh = null
        wake?.let { if (it.isHeld) it.release() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val ID = 3001
        private var owner: DownloadService? = null
        private var requested: QueuePlan? = null
        internal fun update(context: Context, plan: QueuePlan, mayStart: Boolean): Boolean {
            requested = plan
            owner?.let { it.accept(plan); return true }
            if (!mayStart || plan.keys.isEmpty()) return true
            return try {
                ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
                true
            } catch (_: RuntimeException) { false }
        }
    }
}
