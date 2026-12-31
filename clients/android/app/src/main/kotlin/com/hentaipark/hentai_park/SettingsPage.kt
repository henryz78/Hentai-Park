package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

internal val settingsGroups = listOf(
    "使用" to listOf("外观", "阅读", "播放设置", "短视频", "书架与下载", "搜索与翻译", "AI 服务设置"),
    "连接与隐私" to listOf("网络", "隐私与安全", "订阅与通知","内容过滤"),
    "数据" to listOf("站点", "存储", "备份", "关于"),
)
// Only static labels from nested pages belong in the index. Opening those
// pages just to search would also load site data and sensitive editor drafts.
private val settingsLabels = mapOf(
    "外观" to listOf("主题", "强调色", "界面语言", "发现页的分类", "每行封面数", "每行预览数", "优先最新",
        "只用在主要操作、进度、未读和选中状态上",
        "显示已收藏标记", "相册列数", "收起同一作品的媒体", "高级", "屏幕刷新率", "自动（跟随屏幕最高刷新率）"),
    "阅读" to listOf("漫画", "小说", "字号", "预加载页数", "默认阅读模式", "双页显示", "首页单独显示",
        "拆分宽页", "翻页动画", "页间距", "裁剪白边", "点击翻页", "点击区域", "左右反转点击区域",
        "上下反转点击区域", "音量键翻页", "背景颜色", "屏幕方向", "显示页码", "保持屏幕常亮",
        "滤镜", "调暗", "护眼（暖色）", "灰度", "反色", "重置滤镜", "朗读速度", "自动滚动速度",
        "阅读模式", "阅读主题", "行距", "字体", "字距", "段间距", "页边距", "粗体", "两端对齐", "首行缩进",
        "亮度跟随系统", "亮度", "底部状态栏"),
    "播放设置" to listOf("音声", "后台播放", "直播弹幕", "弹幕显示区域", "双击快进/快退秒数", "长按倍速"),
    "短视频" to listOf("预加载视频数", "保留已看视频数"),
    "书架与下载" to listOf("更新策略", "收藏时选择分类", "管理分类", "读完后删除", "已读章节", "仅在 Wi-Fi 下下载",
        "使用移动数据时暂停，连上 Wi-Fi 后自动继续", "自动下载新章节", "书库更新发现新章节后自动加入下载队列",
        "显示", "收藏", "浏览历史", "未读数徽标", "已下载徽标", "站点图标", "下载并发", "同时下载站点数",
        "每站同时下载作品数", "每个下载任务的并发页数", "导出 PDF", "每个文件最多页数", "备份与恢复"),
    "搜索与翻译" to listOf("自动翻译搜索关键词", "按站点语言补充译词，无痕模式下暂停", "自动翻译可见内容",
        "标题、简介等远端文字按界面语言显示，原文保留", "翻译服务", "自定义 API", "参与搜索的站点", "多语言搜索",
        "官方标签翻译包", "翻译包管理", "按站点和语言下载、更新或删除翻译包", "提醒下载标签词库", translationNotice),
    "AI 服务设置" to listOf("接口地址", "模型名称", "获取模型", "API 密钥", "系统 Prompt", "温度", "最大输出 Token 数",
        "上下文 Token 数", "清除已保存的密钥", "留空保留已保存的密钥；更换服务地址时需重新填写。"),
    "网络" to listOf("HTTP 代理", "每个站点的图片并发数", "省流量模式", "自定义 DoH", "备用 DNS",
        "原生请求解析失败时，通过 HTTPS 将站点或媒体域名发送给 Google。"),
    "隐私与安全" to listOf("无痕模式", "暂停记录历史、阅读进度与已读状态", "在线搜索联想",
        "开启后，输入中的关键词可能发送给多个站点。无痕模式下暂停。", "模糊封面", "在列表与预览中模糊所有封面",
        "应用锁", "离开多久后重新锁定", "防截屏与多任务预览", "最近任务中隐藏内容，并禁止截屏（Android）",
        "回复解锁并获取链接", "这个站点不再询问"),
    "订阅与通知" to listOf("自动检查订阅更新", "管理订阅站点与提醒", "订阅数量"),
    "内容过滤" to listOf("规则语法", "已屏蔽作品", "已屏蔽作者", "预设屏蔽", "同时匹配标题", "扩大匹配范围",
        "普通规则", "扩大范围规则", "屏蔽词", "编辑屏蔽规则", "测试屏蔽规则"),
    "站点" to listOf("站点管理", "检测可用性", "测速并自动排序", "添加站点"),
    "存储" to listOf("存储空间", "主页数据缓存", "媒体缓存", "书库数据库", "备份文件", "下载占用空间", "下载位置",
        "删除已读章节的下载", "只删除标记为已读的漫画章节，本地导入不受影响", "清除某个站点的 Cookie"),
    "备份" to listOf("备份与恢复", "创建备份", "选择备份文件", "备份密码", "保留份数", "密码加密",
        "自动备份", "备份目录", "备份内容", "应用设置", "站点列表与站点设置", "站点登录与确认状态",
        "新自动备份使用本机密钥加密，仅可在本机恢复。"),
    "关于" to listOf("HentaiPark", "启动时检查软件更新", "启动时检查插件更新", "检查软件更新", "不再提示版本降级",
        "每次启动检查软件版本，有更新时提示，确认后在应用内下载并由系统确认安装。",
        "每次启动检查官方插件，有更新时提示，确认后才安装。",
        "当前版本高于正式版时，不再提示安装较低的正式版本。", "诊断", "运行日志", "查看应用错误、崩溃堆栈与系统退出信息", "开源许可证", "AGPL-3.0-only"),
)

@Composable
internal fun SettingsDirectory(
    prefs: ReaderPreferences, list: LazyListState, siteCount: Int?, query: String, change: (String) -> Unit,
    selected: String?, modifier: Modifier, open: (String) -> Unit,
) {
    val manager = LocalFocusManager.current
    val labels = remember(prefs) { settingsLabels.mapValues { (_, keys) -> keys.map(prefs::tr) } }
    val term = query.trim()
    fun String.matchesQuery() = contains(term, ignoreCase = true)
    val groups = settingsGroups.mapNotNull { (group, sections) ->
        val title = prefs.tr(group)
        val rows = sections.mapNotNull { section ->
            val summary = if (section == "站点") siteCount?.let {
                prefs.tr("{count} 个站点已启用", mapOf("count" to it.toString()))
            }.orEmpty() else prefs.sectionSummary(section)
            when {
                title.matchesQuery() || prefs.tr(section).matchesQuery() || summary.matchesQuery() -> section to summary
                else -> labels[section]?.firstOrNull { it.matchesQuery() }?.let { section to it }
            }
        }
        if (rows.isEmpty()) null else title to rows
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = 760.dp).fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = ParkGap.page),
            verticalAlignment = Alignment.CenterVertically) {
            ParkBarTitle(prefs.tr(rootLabels[3]))
            Text("HentaiPark", style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Serif)
        }
        ParkSearchInput(query, {
            change(it)
            list.requestScrollToItem(0)
        }, prefs.tr("搜索设置"), Modifier.widthIn(max = 760.dp).padding(horizontal = ParkGap.page))
        LazyColumn(state = list, modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
            contentPadding = PaddingValues(horizontal = ParkGap.page, vertical = ParkGap.l),
            verticalArrangement = Arrangement.spacedBy(ParkGap.l)) {
            if (groups.isEmpty()) item { Text(prefs.tr("没有结果"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            for ((title, rows) in groups) item(key = title) {
                SettingsGroup(title) {
                    rows.forEachIndexed { index, (section, subtitle) ->
                        if (index > 0) SettingsDivider()
                        SettingAction(prefs.tr(section), subtitle.takeIf(String::isNotBlank),
                            icon = settingsIcon(section), selected = selected == section) {
                            manager.clearFocus()
                            open(section)
                        }
                    }
                }
            }
        }
    }
}

internal fun settingsIcon(section: String) = when (section) {
    "外观" -> R.drawable.settings_palette
    "阅读" -> R.drawable.settings_read
    "播放设置" -> R.drawable.play_action
    "短视频" -> R.drawable.settings_video
    "书架与下载" -> R.drawable.nav_favorites
    "AI 服务设置" -> R.drawable.comment_action
    "搜索与翻译" -> R.drawable.translate_action
    "网络" -> R.drawable.settings_network
    "隐私与安全" -> R.drawable.settings_privacy
    "订阅与通知" -> R.drawable.settings_notice
    "内容过滤" -> R.drawable.visibility_off
    "站点" -> R.drawable.tune
    "存储" -> R.drawable.settings_storage
    "备份" -> R.drawable.settings_backup
    else -> R.drawable.settings_info
}
internal val languages = mapOf("" to "跟随系统", "zh-Hans" to "简体中文", "zh-Hant" to "繁體中文",
    "en" to "English", "ja" to "日本語", "ko" to "한국어", "es" to "Español", "ru" to "Русский", "ar" to "العربية")
internal fun translationCode(locale: String) = when (locale) { "zh-Hans" -> "zh-CN"; "zh-Hant" -> "zh-TW"; else -> locale }
internal val translationLanguages = languages.filterKeys(String::isNotEmpty).mapKeys { translationCode(it.key) }
private val accents = mapOf(0xFFC96442L to "陶土", 0xFFB8862FL to "琥珀", 0xFF5F8A62L to "青苔",
    0xFF4F6FB8L to "靛蓝", 0xFF8A5C9EL to "梅紫", 0xFFC25878L to "樱粉")

internal fun ReaderPreferences.sectionSummary(section: String): String = when(section) {
    "外观" -> tr(listOf("跟随系统","浅色","深色").getOrElse(mode){"跟随系统"}) + " · " +
        (languages[language]?.takeIf { language.isNotEmpty() } ?: tr("跟随系统"))
    "阅读" -> tr(listOf("上下滚动（条漫）","左右翻页（从左到右）","左右翻页（日漫，从右到左）")[readerMode])
    "播放设置" -> tr("长按 {speed} 倍速，双击跳转 {seconds} 秒", mapOf("speed" to videoLongPressSpeed.toString(), "seconds" to videoDoubleTapSeekSeconds.toString()))
    "短视频" -> tr("预加载 {preload} 条，保留已看 {retained} 条",mapOf("preload" to shortPreload.toString(),"retained" to shortRetain.toString()))
    "书架与下载" -> if(libraryHours==0) tr("不自动检查更新") else tr("每 {hours} 小时检查更新",mapOf("hours" to libraryHours.toString()))
    "搜索与翻译" -> tr("多语言搜索、内容翻译")
    "内容过滤" -> if (hasBlockRules) tr("已启用") else tr("未屏蔽标签")
    "AI 服务设置" -> tr("酒馆")
    "网络" -> tr("省流量模式") + " · " + tr(when (dataSavingMode) { "standard" -> "普通省流"; "super" -> "超级省流"; else -> "关" })
    "隐私与安全" -> listOfNotNull("无痕模式".takeIf {incognito}, "应用锁".takeIf {locked}, "模糊封面".takeIf {blurCovers}, "防截屏".takeIf {secure}).joinToString(" · ", transform=::tr)
    "订阅与通知" -> tr(if(subscriptionHours>0) "自动检查" else "已关闭")
    "存储" -> tr("缓存、下载、数据库占用与清理")
    "备份" -> tr(if(backupHours>0) "自动备份已开启" else "自动备份已关闭")
    else -> ""
}

internal val LocalEmbeddedSettingsPane = compositionLocalOf { false }

// The right pane can defer a navigation until the current editor accepts it.
internal class SettingsNavigation {
    var beforeLeave: ((() -> Unit) -> Unit)? = null

    fun navigate(action: () -> Unit) {
        val guard = beforeLeave
        if (guard == null) action() else guard(action)
    }
}

internal val LocalSettingsNavigation = compositionLocalOf<SettingsNavigation?> { null }

@Composable
internal fun SettingsLayout(
    prefs: ReaderPreferences,
    title: String,
    back: () -> Unit,
    backEnabled: Boolean = true,
    notices: SnackbarHostState? = null,
    showHeader: Boolean = true,
    nested: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val embedded = LocalEmbeddedSettingsPane.current
    Box(
        Modifier.fillMaxSize().then(if (embedded) Modifier else Modifier.systemBarsPadding()),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
            if (showHeader) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .padding(start = if (embedded) ParkGap.page else ParkGap.iconEdge, end = ParkGap.iconEdge),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!embedded || nested) ParkBackButton(prefs, backEnabled, back)
                    ParkBarTitle(title)
                    actions()
                }
                if (embedded) {
                    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            content()
        }
        if (notices != null) SnackbarHost(notices, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
internal fun SettingsScrollPage(
    prefs: ReaderPreferences, title: String, back: () -> Unit, notices: SnackbarHostState? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    SettingsLayout(prefs, title, back, notices = notices) {
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = ParkGap.page).padding(top = ParkGap.s, bottom = ParkGap.xl),
            verticalArrangement = Arrangement.spacedBy(ParkGap.l), content = content)
    }
}

@Composable
internal fun SettingChevron() {
    Icon(painterResource(R.drawable.settings_next), null, Modifier.size(20.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun SettingsPage(prefs: ReaderPreferences, section: String, appUpdateCheck: AppUpdateCheck, back: () -> Unit,
    backups: () -> Unit, updates: () -> Unit, subscriptions: () -> Unit, categories: () -> Unit) {
    val scope = rememberCoroutineScope()
    val activity = LocalActivity.current
    val context = LocalContext.current
    val notices = remember { SnackbarHostState() }
    val writes = rememberPreferenceWrites()
    fun leave() = writes.leave(back)
    fun save(action: suspend () -> Unit) = writes.save(action)
    if (section == "AI 服务设置") {
        TavernSettings(prefs, back)
        return
    }
    var showLicenses by rememberSaveable(section) { mutableStateOf(false) }
    var showLogs by rememberSaveable(section) { mutableStateOf(false) }
    if (showLogs) {
        RuntimeLogPage(prefs) { showLogs = false }
        return
    }
    if (showLicenses) {
        AppLicenses(prefs) { showLicenses = false }
        return
    }
    val embedded = LocalEmbeddedSettingsPane.current
    val navigation = LocalSettingsNavigation.current
    DisposableEffect(navigation, writes) {
        navigation?.beforeLeave = writes::leave
        onDispose { navigation?.beforeLeave = null }
    }
    BackHandler(enabled = !embedded, onBack = ::leave)
    SettingsScrollPage(prefs, prefs.tr(section), ::leave, notices) {
        when (section) {
            "内容过滤" -> {
                val snapshot = prefs.filterJson
                BlockSettings(prefs, !writes.busy) { patch, done ->
                    if (!writes.busy) save { prefs.changeBlockRules(patch, snapshot); done() }
                }
            }
            "外观" -> {
                SettingsGroup {
                    SettingsInset {
                        Text(prefs.tr("主题"), style = MaterialTheme.typography.bodyLarge)
                        ThemeChoices(prefs) { mode -> save { prefs.theme(mode) } }
                    }
                    SettingsDivider()
                    SettingsInset {
                        AccentChoices(prefs) { seed -> save { prefs.changeAccent(seed) } }
                    }
                    SettingsDivider()
                    SettingChoice(prefs.tr("界面语言"), prefs.language, languages + ("" to prefs.tr("跟随系统"))) {
                        save { prefs.saveLanguage(it); activity?.recreate() }
                    }
                }
                SettingsGroup {
                    InterestSetting(prefs, writes)
                    SettingsDivider()
                    SettingChoice(prefs.tr("每行封面数"), prefs.gridColumns, mapOf(0 to prefs.tr("自动"), 2 to "2", 3 to "3", 4 to "4")) {
                        save { prefs.columns(it) }
                    }
                    SettingsDivider()
                    SettingChoice(prefs.tr("每行预览数"), prefs.previewColumns, mapOf(0 to prefs.tr("自动")) + (2..8).associateWith { it.toString() }) {
                        save { prefs.changePreviewColumns(it) }
                    }
                    SettingsDivider()
                    SettingsSwitch(prefs.tr("优先最新"), prefs.homePreferLatest) {
                        save { prefs.setPreferLatest(it) }
                    }
                    SettingsDivider()
                    SettingsSwitch(prefs.tr("显示已收藏标记"), prefs.favoriteOptions["badgeFavorite"] == true) {
                        save { prefs.favoriteOption("badgeFavorite", it) }
                    }
                }
                SettingsGroup(title = prefs.tr("相册")) {
                    SettingChoice(prefs.tr("相册列数"), prefs.albumColumns, (1..6).associateWith(Int::toString)) {
                        save { prefs.changeAlbumColumns(it) }
                    }
                    SettingsDivider()
                    SettingsSwitch(prefs.tr("收起同一作品的媒体"), prefs.albumCollapsed) {
                        save { prefs.changeAlbumCollapsed(it) }
                    }
                }
                SettingsGroup(title = prefs.tr("高级")) {
                    val rates = activity?.currentSizeModes().orEmpty().map { Math.round(it.refreshRate) }.distinct().sorted()
                    SettingChoice(prefs.tr("屏幕刷新率"), prefs.refreshRate,
                        mapOf(0 to prefs.tr("自动（最高刷新率）")) + rates.associateWith { "$it Hz" },
                        summary = if (prefs.refreshRate == 0) prefs.tr("自动（跟随屏幕最高刷新率）") else "${prefs.refreshRate} Hz"
                    ) { hz -> save { prefs.changeRefreshRate(hz) } }
                }
            }
            "阅读" -> {
                var comic by rememberSaveable { mutableStateOf(false) }
                var novel by rememberSaveable { mutableStateOf(false) }
                if (comic) ComicSettings(prefs, prefs.readerMode, false, { mode ->
                    if (mode != null) prefs.readingDirection(mode)
                }, editingDefault = true) { comic = false }
                if (novel) NovelSettingsSheet(prefs, { novel = false }) {
                    scope.launch { notices.showSnackbar(prefs.tr("保存失败，请重试")) }
                }
                SettingsGroup {
                    SettingAction(prefs.tr("漫画"), prefs.sectionSummary("阅读")) { comic = true }
                    SettingsDivider()
                    SettingAction(prefs.tr("小说"), prefs.tr("字号") + " · " + prefs.fontSize.toInt()) { novel = true }
                    SettingsDivider()
                    SettingChoice(prefs.tr("预加载页数"), prefs.preloadPages, (0..10).associateWith(Int::toString)) {
                        save { prefs.setComicPreload(it) }
                    }
                }
            }
            "播放设置" -> {
                SettingsGroup(prefs.tr("音声")) {
                    SettingsSwitch(prefs.tr("后台播放"), prefs.voiceBackground) {
                        save { prefs.setVoiceBackgroundPlayback(it) }
                    }
                }
                SettingsGroup(prefs.tr("直播弹幕")) {
                    SettingChoice(prefs.tr("弹幕显示区域"), prefs.danmakuArea,
                        danmakuAreaNames.mapValues { prefs.tr(it.value) }) { save { prefs.saveDanmakuArea(it) } }
                }
                SettingsGroup(prefs.tr("视频")) {
                    SettingChoice(prefs.tr("双击快进/快退秒数"), prefs.videoDoubleTapSeekSeconds,
                        videoDoubleTapSeekOptions.associateWith { prefs.tr("{seconds}秒", mapOf("seconds" to it.toString())) },
                    ) { save { prefs.setVideoDoubleTapSeekSeconds(it) } }
                    SettingsDivider()
                    SettingChoice(prefs.tr("长按倍速"), prefs.videoLongPressSpeed,
                        videoLongPressSpeedOptions.associateWith { prefs.tr("{speed} 倍速", mapOf("speed" to it.toString())) },
                    ) { save { prefs.setVideoLongPressSpeed(it) } }
                }
            }
            "短视频" -> SettingsGroup {
                SettingChoice(prefs.tr("预加载视频数"), prefs.shortPreload, (0..20).associateWith(Int::toString)) { save { prefs.shortVideoCount(true, it) } }
                SettingsDivider()
                SettingChoice(prefs.tr("保留已看视频数"), prefs.shortRetain, (0..5).associateWith(Int::toString)) { save { prefs.shortVideoCount(false, it) } }
            }
            "书架与下载" -> {
                SettingsGroup {
                    SettingAction(prefs.tr("更新策略")) { writes.leave(updates) }
                    SettingsDivider()
                    SettingsSwitch(prefs.tr("收藏时选择分类"), prefs.askCategory) {
                        save { prefs.askFavoriteCategory(it) }
                    }
                    SettingsDivider()
                    SettingAction(prefs.tr("管理分类")) { writes.leave(categories) }
                }
                SettingsGroup {
                    PrivacyChoice(prefs.tr("读完后删除"), prefs.tr("已读章节"), prefs.deleteAfterRead) { save { prefs.changeDeleteAfterRead(it) } }
                    SettingsDivider()
                    PrivacyChoice(prefs.tr("仅在 Wi-Fi 下下载"), prefs.tr("使用移动数据时暂停，连上 Wi-Fi 后自动继续"),
                        prefs.downloadWifiOnly) { save { prefs.wifiDownloads(it) } }
                    SettingsDivider()
                    PrivacyChoice(prefs.tr("自动下载新章节"), prefs.tr("书库更新发现新章节后自动加入下载队列"),
                        prefs.libraryOptions.getValue("autoDownloadNew")) { save { prefs.libraryOption("autoDownloadNew", it) } }
                }
                SettingsGroup(prefs.tr("显示")) {
                    val layouts = mapOf(true to prefs.tr("网格"), false to prefs.tr("列表"))
                    SettingChoice(prefs.tr("收藏"), prefs.favoritesGrid, layouts) { save { prefs.setLibraryGrid(false, it) } }
                    SettingsDivider()
                    SettingChoice(prefs.tr("下载"), prefs.downloadsGrid, layouts) { save { prefs.setLibraryGrid(true, it) } }
                    SettingsDivider()
                    SettingChoice(prefs.tr("浏览历史"), prefs.historyGrid, layouts) { save { prefs.setHistoryGridDisplay(it) } }
                    for ((key, title) in listOf("badgeUnread" to "未读数徽标", "badgeDownloaded" to "已下载徽标", "badgeSource" to "站点图标")) {
                        SettingsDivider()
                        SettingsSwitch(prefs.tr(title), prefs.favoriteOptions.getValue(key)) {
                            save { prefs.favoriteOption(key, it) }
                        }
                    }
                }
                SettingsGroup(prefs.tr("导出 PDF")) {
                    SettingChoice(prefs.tr("每个文件最多页数"), prefs.pdfPages,
                        pdfPageOptions.associateWith { if (it == 0) prefs.tr("不限") else it.toString() }) {
                        save { prefs.pdfLimit(it) }
                    }
                }
                DownloadLimits(prefs, writes)
                SettingsGroup {
                    SettingAction(prefs.tr("备份与恢复")) { writes.leave(backups) }
                }
            }
            "搜索与翻译" -> {
                SettingsGroup(footer = prefs.tr(translationNotice)) {
                    PrivacyChoice(prefs.tr("自动翻译搜索关键词"), prefs.tr("按站点语言补充译词，无痕模式下暂停"),
                        prefs.autoTranslateSearch) { save { prefs.autoSearchTranslation(it) } }
                    SettingsDivider()
                    PrivacyChoice(prefs.tr("自动翻译可见内容"), prefs.tr("标题、简介等远端文字按界面语言显示，原文保留"),
                        prefs.autoTranslate) { save { prefs.autoTranslation(it) } }
                    SettingsDivider()
                    SettingChoice(
                        prefs.tr("翻译服务"),
                        prefs.translateEngine,
                        mapOf("google" to prefs.tr("Google 翻译（微软备用）"), "custom" to prefs.tr("自定义 API")),
                    ) { engine ->
                        save {
                            prefs.changeTranslateEngine(engine)
                            val cfg = TranslationService.config(context)
                            val existingBase = cfg.optString("baseUrl")
                            val existingModel = cfg.optString("model")
                            if (engine == "google" || (existingBase.isNotBlank() && existingModel.isNotBlank())) {
                                TranslationService.save(
                                    context,
                                    engine == "custom",
                                    existingBase,
                                    existingModel,
                                    "",
                                    false,
                                )
                            }
                        }
                    }
                    if (prefs.translateEngine == "custom") {
                        SettingsDivider()
                        CustomTranslationFields(prefs, writes)
                    }
                }
                var choosingSites by remember { mutableStateOf(false) }
                val searchHome = remember { HomeShelves() }
                LoadHomeSites(searchHome, prefs, choosingSites)
                SettingsGroup {
                    SettingAction(prefs.tr("参与搜索的站点"), enabled = !choosingSites) { choosingSites = true }
                }
                if (choosingSites) {
                    val sites = searchHome.catalog
                    when {
                        searchHome.failed -> AlertDialog(onDismissRequest = { choosingSites = false },
                            title = { Text(prefs.tr("加载失败")) },
                            confirmButton = { TextButton(onClick = { searchHome.revision++ }) { Text(prefs.tr("重试")) } },
                            dismissButton = { TextButton(onClick = { choosingSites = false }) { Text(prefs.tr("取消")) } })
                        sites == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        else -> SearchSiteDialog(prefs, sites.filter {
                            it.optBoolean("search") && !it.optBoolean("rankingOnly") && it.optBoolean("enabled", true)
                        }, { choosingSites = false }, { choosingSites = false })
                    }
                }
                SettingsGroup(title = prefs.tr("多语言搜索")) {
                    SettingsInset {
                        TranslationTargets(prefs, prefs.translateTargets, true) { next ->
                            val previous = prefs.translateTargets
                            val added = next - previous
                            val removed = previous - next
                            save { prefs.translationTargets(prefs.translateTargets - removed + added) }
                        }
                    }
                }
                var dictionaries by rememberSaveable { mutableStateOf(false) }
                SettingsGroup(title = prefs.tr("官方标签翻译包")) {
                    SettingAction(prefs.tr("翻译包管理"), prefs.tr("按站点和语言下载、更新或删除翻译包")) { dictionaries = true }
                    SettingsDivider()
                    SettingsSwitch(prefs.tr("提醒下载标签词库"), prefs.dictionaryReminders) {
                        save { prefs.setDictionaryReminders(it) }
                    }
                }
                if (dictionaries) DictionaryManager(prefs) { dictionaries = false }
            }
            "网络" -> SettingsGroup {
                NetworkSettingsFields(prefs, writes)
            }
            "隐私与安全" -> {
                SettingsGroup {
                    SettingsSwitch(prefs.tr("无痕模式"), prefs.incognito,
                        detail = prefs.tr("暂停记录历史、阅读进度与已读状态"), icon = R.drawable.visibility_off) {
                        save { prefs.setPrivateMode(it) }
                    }
                    SettingsDivider()
                    PrivacyChoice(prefs.tr("在线搜索联想"), prefs.tr("开启后，输入中的关键词可能发送给多个站点。无痕模式下暂停。"),
                        prefs.onlineSearchSuggestions) { save { prefs.updateSearchSuggestions(it) } }
                    SettingsDivider()
                    PrivacyChoice(prefs.tr("模糊封面"), prefs.tr("在列表与预览中模糊所有封面"), prefs.blurCovers) { save { prefs.setBlurCovers(it) } }
                }
                SettingsGroup {
                    AppLockChoice(prefs) { save { prefs.setAppLock(it) } }
                    if (prefs.locked) {
                        SettingsDivider()
                        SettingChoice(prefs.tr("离开多久后重新锁定"), prefs.relockSeconds,
                            mapOf(0 to prefs.tr("立即"), 60 to prefs.tr("1 分钟"), 300 to prefs.tr("5 分钟"),
                                900 to prefs.tr("15 分钟"))) { save { prefs.setRelockDelay(it) } }
                    }
                    SettingsDivider()
                    PrivacyChoice(prefs.tr("防截屏与多任务预览"), prefs.tr("最近任务中隐藏内容，并禁止截屏（Android）"), prefs.secure) { save { prefs.setSecureScreen(it) } }
                }
                if (prefs.replyWithoutAsking.isNotEmpty()) {
                    SettingsGroup(prefs.tr("回复解锁并获取链接")) {
                        prefs.replyWithoutAsking.sorted().forEachIndexed { index, source ->
                            if (index > 0) SettingsDivider()
                            ListItem(headlineContent = { Text(source) },
                                supportingContent = { Text(prefs.tr("这个站点不再询问")) },
                                trailingContent = {
                                    TextButton(onClick = {
                                        save { prefs.setReplyPermissions(prefs.replyWithoutAsking - source) }
                                    }) { Text(prefs.tr("撤销")) }
                                })
                        }
                    }
                }
            }
            "订阅与通知" -> SettingsGroup {
                SettingsSwitch(prefs.tr("自动检查订阅更新"), prefs.subscriptionHours > 0) {
                    save { prefs.updateInterval(true, if (it) 6 else 0) }
                }
                SettingsDivider()
                val count by produceState<Int?>(null, prefs.store) {
                    value = try {
                        withContext(Dispatchers.IO) { org.json.JSONArray(prefs.store.subscriptionTargets()).length() }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                SettingAction(
                    prefs.tr("管理订阅站点与提醒"),
                    subtitle = count?.let { prefs.tr("订阅数量") + " · " + it },
                    open = { writes.leave(subscriptions) },
                )
            }
            "关于" -> {
                SettingsGroup {
                    SettingsInset {
                        Text("HentaiPark", style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Serif)
                        Text(
                            prefs.tr("可插拔的多站点漫画、图集、视频、小说与游戏客户端。内容来自第三方站点，仅限成年人在合法地区使用。"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                SettingsGroup(title = prefs.tr("更新")) {
                    for (isApp in listOf(true, false)) {
                        val enabled = if (isApp) prefs.autoAppUpdates else prefs.autoSourceUpdates
                        val title = if (isApp) "启动时检查软件更新" else "启动时检查插件更新"
                        val summary = if (isApp) "每次启动检查软件版本，有更新时提示，确认后在应用内下载并由系统确认安装。" else "每次启动检查官方插件，有更新时提示，确认后才安装。"
                        SettingsSwitch(prefs.tr(title), enabled, detail = prefs.tr(summary)) {
                            save { prefs.updateChecks(isApp, it) }
                        }
                        SettingsDivider()
                    }
                    SettingsSwitch(prefs.tr("不再提示版本降级"), prefs.ignoreAppDowngrade,
                        detail = prefs.tr("当前版本高于正式版时，不再提示安装较低的正式版本。")) {
                        save { prefs.updateIgnoreAppDowngrade(it) }
                    }
                    SettingsDivider()
                    SettingsInset {
                        appUpdateCheck.checkedVersion?.let { Text("HentaiPark v$it", style = MaterialTheme.typography.bodyMedium) }
                        val checking = appUpdateCheck.loading
                        ParkSecondaryButton(enabled = appUpdateCheck.canCheck, onClick = appUpdateCheck::check) {
                            if (checking) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Icon(painterResource(R.drawable.refresh_action), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(ParkGap.s))
                            Text(prefs.tr(if (checking) "正在检查软件更新…" else "检查软件更新"))
                        }
                    }
                }
                val feedback = appUpdateCheck.notice
                LaunchedEffect(appUpdateCheck.requests, feedback) {
                    if (appUpdateCheck.requests > 0 && feedback != null) {
                        notices.showSnackbar(prefs.tr(feedback))
                        if (appUpdateCheck.notice == feedback) appUpdateCheck.notice = null
                    }
                }
                SettingsGroup(title = prefs.tr("诊断")) {
                    SettingAction(prefs.tr("运行日志"), prefs.tr("查看应用错误、崩溃堆栈与系统退出信息")) { writes.leave { showLogs = true } }
                    SettingsDivider()
                    SettingAction(prefs.tr("开源许可证"), "AGPL-3.0-only") { writes.leave { showLicenses = true } }
                }
            }
        }
        if (section != "内容过滤" && writes.failed) Failure("保存失败，请重试", prefs::tr) { writes.retry() }
    }
    // The filter editor must revalidate its current draft, never replay an old patch.
    if (section == "内容过滤") writes.failure?.let { error ->
        val message = if (error is BlockRulesChanged) "屏蔽规则已更改，请核对后再保存。" else "保存失败，请重试"
        AlertDialog(onDismissRequest = { writes.dismissFailure() },
            title = { Text(prefs.tr(message)) },
            confirmButton = { TextButton(onClick = { writes.dismissFailure() }) { Text(prefs.tr("确定")) } })
    }
}

@Composable
private fun AppLicenses(prefs: ReaderPreferences, dismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val assets = context.assets
    val files by produceState<List<String>?>(null, assets) {
        value = withContext(Dispatchers.IO) { assets.list("licenses")?.filter { it.endsWith(".txt") }?.sorted() ?: emptyList() }
    }
    val name = selected
    val paragraphs by produceState<Result<List<String>>?>(null, name, files) {
        value = null
        if (name != null && name in files.orEmpty()) value = withContext(Dispatchers.IO) {
            runCatching { assets.open("licenses/$name").bufferedReader().use { it.readText() }.split(Regex("\\n\\s*\\n")) }
        }
    }
    fun leave() { if (selected == null) dismiss() else selected = null }
    BackHandler(onBack = ::leave)
    SettingsLayout(prefs, name?.removeSuffix(".txt") ?: prefs.tr("开源许可证"), ::leave, nested = true) {
        if (name == null) {
            androidx.compose.foundation.lazy.LazyColumn(state = listState,
                contentPadding = PaddingValues(horizontal = ParkGap.page, vertical = ParkGap.s)) {
                val entries = files.orEmpty()
                items(entries.size, key = { entries[it] }) { index ->
                    val top = if (index == 0) ParkRadii.medium else 0.dp
                    val bottom = if (index == entries.lastIndex) ParkRadii.medium else 0.dp
                    Surface(shape = RoundedCornerShape(top, top, bottom, bottom),
                        color = settingsGroupColor(), contentColor = MaterialTheme.colorScheme.onSurface) {
                        Column {
                            SettingAction(entries[index].removeSuffix(".txt")) { selected = entries[index] }
                            if (index < entries.lastIndex) SettingsDivider()
                        }
                    }
                }
            }
        } else if (paragraphs?.isFailure == true) {
            Text(prefs.tr("加载失败"), Modifier.padding(16.dp))
        } else {
            androidx.compose.foundation.text.selection.SelectionContainer {
                androidx.compose.foundation.lazy.LazyColumn(contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val lines = paragraphs?.getOrNull().orEmpty()
                    items(lines.size) { index -> Text(lines[index],style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadLimitSheet(prefs: ReaderPreferences, dismiss: () -> Unit) {
    val writes = rememberPreferenceWrites()
    val height = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp
    ModalBottomSheet(onDismissRequest={ writes.leave(dismiss) },sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().heightIn(max=height*.85f).verticalScroll(rememberScrollState())
            .padding(horizontal=16.dp,vertical=12.dp)) {
            DownloadLimits(prefs, writes)
            if (writes.failed) Failure("保存失败，请重试", prefs::tr) { writes.retry() }
        }
    }
}

@Composable
private fun DownloadLimits(prefs: ReaderPreferences, writes: PreferenceWrites) {
    val labels = mapOf("downloadSiteConcurrency" to "同时下载站点数", "downloadTaskConcurrency" to "每站同时下载作品数",
        "downloadConcurrency" to "每个下载任务的并发页数")
    SettingsGroup(title = prefs.tr("下载并发"),
        footer = prefs.tr("站点与作品并发适用于漫画、视频、小说和游戏直链。并发页数仅用于漫画图片。调低上限不会中断正在下载的任务。")) {
        labels.entries.forEachIndexed { index, (key, name) ->
            if (index > 0) SettingsDivider()
            SettingsInset {
                DownloadLimitStepper(prefs.tr(name), prefs.downloadLimits.getValue(key)) { delta ->
                    writes.save {
                        // Apply each tap to the last committed value, even before the next frame.
                        val next = prefs.downloadLimits.getValue(key) + delta
                        if (next in 1..8) prefs.downloadLimit(key, next)
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemeChoices(prefs: ReaderPreferences, choose: (Int) -> Unit) {
    val options = listOf("跟随", "浅色", "深色").map { prefs.tr(it) }
    ParkSegments(options, prefs.mode, true, choose)
}

@Composable
private fun AccentChoices(prefs: ReaderPreferences, choose: (Long) -> Unit) {
    val context = LocalContext.current
    val dynamicSupported = supportsDynamicAccent()
    val baseColors = buildMap {
        if (dynamicSupported) put(DYNAMIC_ACCENT_SEED, "跟随系统")
        putAll(accents)
    }
    val colors = if (prefs.accentSeed in baseColors) baseColors else baseColors + (prefs.accentSeed to "当前")
    val dark = prefs.mode == 2 || prefs.mode == 0 && isSystemInDarkTheme()
    Text(prefs.tr("强调色"), style = MaterialTheme.typography.bodyLarge)
    Text(prefs.tr("只用在主要操作、进度、未读和选中状态上"), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    BoxWithConstraints(Modifier.widthIn(max = 420.dp).fillMaxWidth().selectableGroup()) {
        val capacity = (maxWidth / 48.dp).toInt().coerceAtLeast(1)
        val rows = (colors.size + capacity - 1) / capacity
        val columns = (colors.size + rows - 1) / rows
        val gap = ((maxWidth - 48.dp * columns) / (columns - 1).coerceAtLeast(1)).coerceIn(0.dp, 12.dp)
        Column {
            for (line in colors.entries.chunked(columns)) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for ((seed, name) in line) {
                        val active = seed == prefs.accentSeed
                        val scheme = remember(seed, dark) { parkColors(context, dark, seed) }
                        val label = prefs.tr(name)
                        Box(Modifier.size(48.dp).selectable(active, role = Role.RadioButton) { choose(seed) }
                            .semantics { contentDescription = label }.padding(6.dp).background(scheme.primary, CircleShape)
                            .then(if (active) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier),
                            contentAlignment = Alignment.Center) {
                            if (active) {
                                Icon(painterResource(R.drawable.check_action), null, Modifier.size(20.dp), tint = scheme.onPrimary)
                            } else if (seed == DYNAMIC_ACCENT_SEED) {
                                Icon(painterResource(R.drawable.settings_palette), null, Modifier.size(18.dp), tint = scheme.onPrimary)
                            }
                        }
                    }
                }
            }
        }
    }
    val preview = prefs.tr("预览") + " · " + prefs.tr(colors.getValue(prefs.accentSeed))
    Text(preview, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InterestSetting(prefs: ReaderPreferences, writes: PreferenceWrites) {
    val domains = remember(prefs.domainOrder) { uniffi.park_ffi.discoveryDomains(prefs.domainOrder, "all", "all") }
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val summary = if (prefs.homeCategories.isEmpty()) prefs.tr("全部分类") else
        domains.filter { it in prefs.homeCategories }.joinToString(" · ") { prefs.tr(domainNames.getValue(it)) }
    SettingAction(prefs.tr("发现页的分类"), summary) { open = true }
    if (open) ModalBottomSheet(onDismissRequest = { open = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(prefs.tr("发现页的分类"), style = MaterialTheme.typography.titleLarge)
            Text(prefs.tr("发现页会为这些分类放上书架。所有分类仍可在发现页顶部切换。"))
            val current = prefs.homeCategories.ifEmpty { domains.toSet() }
            InterestChoices(prefs, domains, current, true) { id ->
                writes.save {
                    val latest = prefs.homeCategories.ifEmpty { domains.toSet() }
                    val next = if (id in latest) latest - id else latest + id
                    if (next.isNotEmpty()) prefs.setOnboardingCategories(if (next.size == domains.size) emptySet() else domains.filter { it in next }.toSet())
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun <T> SettingChoice(title: String, value: T, options: Map<T,String>, enabled: Boolean = true, summary: String? = null, change: (T) -> Unit) {
    var expanded by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    SettingAction(title, summary ?: options[value] ?: value.toString(), enabled) { expanded = true }
    if (expanded) ModalBottomSheet(onDismissRequest = { expanded = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val height = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp
        Column(Modifier.fillMaxWidth().heightIn(max = height * .7f).verticalScroll(rememberScrollState()).selectableGroup()) {
            Text(title, Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.s).semantics { heading() },
                style = MaterialTheme.typography.titleMedium)
            options.forEach { (id, label) ->
                ListItem(headlineContent = { Text(label) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    trailingContent = {
                        if (id == value) Icon(painterResource(R.drawable.check_action), null,
                            Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    }, modifier = Modifier.selectable(selected = value == id, enabled = enabled, role = Role.RadioButton) {
                    expanded = false
                    change(id)
                })
            }
        }
    }
}

@Composable
internal fun NetworkSettingsFields(prefs: ReaderPreferences, writes: PreferenceWrites) {
    val enabled = !writes.busy
    val context = LocalContext.current.applicationContext
    var proxy by remember { mutableStateOf(AndroidSystemProxy.address) }
    var editProxy by remember { mutableStateOf(false) }
    SettingAction(prefs.tr("HTTP 代理"), proxy.ifEmpty { prefs.tr("跟随系统") }) { editProxy = true }
    if (editProxy) {
        var draft by remember { mutableStateOf(proxy) }
        val value = draft.trim()
        val invalid = value.isNotEmpty() && AndroidSystemProxy.parse(value) == null
        AlertDialog(onDismissRequest = { if (enabled) editProxy = false },
            title = { Text(prefs.tr("HTTP 代理")) },
            text = {
                OutlinedTextField(draft, { draft = it }, singleLine = true, enabled = enabled,
                    isError = invalid, placeholder = { Text("192.168.1.1:8080") },
                    supportingText = {
                        Column {
                            Text(prefs.tr(if (invalid) "代理地址格式无效，请填写主机:端口" else "填写主机:端口，留空跟随系统。"))
                            if (!AndroidSystemProxy.browserOverridesSupported)
                                Text(prefs.tr("此系统版本的内置浏览器仍跟随系统代理。"))
                        }
                    })
            },
            dismissButton = { TextButton(enabled = enabled, onClick = { editProxy = false }) { Text(prefs.tr("取消")) } },
            confirmButton = { TextButton(enabled = enabled && !invalid, onClick = {
                writes.save {
                    withContext(Dispatchers.IO) { AndroidSystemProxy.update(context, value) }
                    proxy = value
                    editProxy = false
                }
            }) { Text(prefs.tr("保存")) } })
    }
    SettingsDivider()
    SettingChoice(prefs.tr("每个站点的图片并发数"),prefs.imageConcurrency,(2..12).associateWith(Int::toString)) {
        writes.save { prefs.changeImageConcurrency(it) }
    }
    SettingsDivider()
    SettingChoice(prefs.tr("省流量模式"),prefs.dataSavingMode,
        mapOf("off" to prefs.tr("关"),"standard" to prefs.tr("普通省流"),"super" to prefs.tr("超级省流"))) {
        writes.save { prefs.setDataSavingMode(it) }
    }
    SettingsDivider()
    var doh by remember { mutableStateOf(AndroidSources.doh(context)) }
    var editDoh by remember { mutableStateOf(false) }
    SettingAction(prefs.tr("自定义 DoH"), doh.ifEmpty { prefs.tr("跟随系统") }) { editDoh = true }
    if (editDoh) SiteDohDialog(prefs, doh, enabled, onDismiss = { editDoh = false }) { value ->
        writes.save {
            withContext(Dispatchers.IO) { AndroidSources.updateDoh(context, value) }
            doh = value
            editDoh = false
        }
    }
    SettingsDivider()
    SettingsSwitch(prefs.tr("备用 DNS"), prefs.siteDnsFallback, doh.isEmpty(),
        prefs.tr("原生请求解析失败时，通过 HTTPS 将站点或媒体域名发送给 Google。")) {
        writes.save { prefs.updateSiteDns(it) }
    }
}

@Composable
private fun SiteDohDialog(
    prefs: ReaderPreferences, initial: String, enabled: Boolean, retry: Boolean = false,
    failed: Boolean = false, onDismiss: () -> Unit, onSave: (String) -> Unit,
) {
    var draft by remember { mutableStateOf(initial) }
    val value = draft.trim()
    val valid = remember(value) { uniffi.park_ffi.validSiteDoh(value) }
    AlertDialog(onDismissRequest = { if (enabled) onDismiss() }, title = { Text(prefs.tr("自定义 DoH")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                if (retry) Text(prefs.tr("系统 DNS 返回了内网或保留地址。可尝试用公网 IP 连接 DoH 服务。"))
                OutlinedTextField(draft, { draft = it }, singleLine = true, enabled = enabled,
                    isError = !valid, placeholder = { Text("https://dns.google/dns-query") },
                    supportingText = { Text(prefs.tr(if (valid) "优先通过此服务解析站点和媒体域名，失败时不回退。留空恢复默认。"
                        else "请输入有效的公网 HTTPS DoH 地址")) })
                TextButton(enabled = enabled, onClick = { draft = "https://1.1.1.1/dns-query" }) {
                    Text(prefs.tr("填入 Cloudflare 地址（1.1.1.1）"))
                }
                if (failed) Text(prefs.tr("保存失败，请重试"), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(enabled = enabled, onClick = onDismiss) { Text(prefs.tr("取消")) } },
        confirmButton = {
            TextButton(enabled = enabled && valid, onClick = { onSave(value) }) {
                Text(if (retry) prefs.tr("保存并重试") else prefs.tr("保存"))
            }
        })
}

@Composable
internal fun AddressRejectedFailure(prefs: ReaderPreferences, count: Int = 1, retry: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        val suffix = if (count > 1) " · " + prefs.tr("站点") + " " + count else ""
        Text(prefs.tr(ADDRESS_REJECTED_MESSAGE) + suffix, style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
            TextButton(onClick = { failed = false; editing = true }) { Text(prefs.tr("自定义 DoH")) }
            TextButton(onClick = retry) { Text(prefs.tr("重试")) }
        }
    }
    if (editing) SiteDohDialog(prefs, AndroidSources.doh(context), !saving, retry = true,
        failed = failed, onDismiss = { editing = false }) { value ->
        if (!saving) scope.launch {
            saving = true
            failed = false
            try {
                withContext(Dispatchers.IO) { AndroidSources.updateDoh(context, value) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true; return@launch }
            finally { saving = false }
            editing = false
            retry()
        }
    }
}

@Composable
private fun CustomTranslationFields(prefs: ReaderPreferences, writes: PreferenceWrites) {
    val context = LocalContext.current
    var base by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var clearKey by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        val cfg = TranslationService.config(context)
        base = cfg.optString("baseUrl")
        model = cfg.optString("model")
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(prefs.tr("HTTP 仅限本机或可信内网，会明文传输内容，不能使用 API 密钥。"), style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(base, { if (base != it) key = ""; base = it; message = null }, label = { Text(prefs.tr("接口地址")) },
            singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(model, { model = it; message = null }, label = { Text(prefs.tr("模型名称")) },
            singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(key, { key = it; if (it.isNotEmpty()) clearKey = false; message = null },
            label = { Text(prefs.tr("API 密钥")) },
            supportingText = { Text(prefs.tr("留空保留已保存的密钥；更换服务地址时需重新填写。")) },
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(clearKey, { clearKey = it; if (it) key = "" }, enabled = !busy)
            Text(prefs.tr("清除已保存的密钥"), style = MaterialTheme.typography.bodySmall)
        }
        ParkButton(enabled = !busy, onClick = {
            if (writes.busy) return@ParkButton
            busy = true; message = null
            writes.save {
                try {
                    TranslationService.save(context, true, base, model, key, clearKey)
                    key = ""; clearKey = false
                    message = prefs.tr("已保存")
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    message = prefs.tr(if (base.trim().startsWith("http:") && key.isNotBlank()) "HTTP 服务不能发送 API 密钥" else "保存失败，请重试")
                } finally {
                    busy = false
                }
            }
        }) { Text(prefs.tr("保存")) }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
