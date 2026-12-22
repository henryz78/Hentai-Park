# 跨平台功能缺口验收与修复

后续结果见[第二轮功能复核](FEATURE_PARITY_R2.md)。以下保留首轮判定和当时的验证范围。

2026-12-21 · 本地工作区（HEAD `25b6ab2` 及未提交改动） · [逐项修复](#fixes) ｜ [验证结果](#tested) ｜ [首轮矩阵](#matrix) ｜ [复验条件](#gaps) ｜ [待验证项](#pending)

首轮以 Android 手机为基准，核对 88 个动作、9 种形态。**40 个动作涉及 85 个缺口格，本次均有对应代码改动。** Windows 与 Linux 各 28 格，iPhone、iPad、macOS 各 5 格，手机和桌面 Web 各 7 格。共用实现按形态重复计数。首轮另外 22 格证据不足，仍单列待核实。

**尚未完成全平台实机验收。** Web 的 7 项改动均在两种视口做了本地演示。Windows 验证了部分核心任务，Linux 通过编译检查，Apple 完成机械核对。下方首轮矩阵保留原判定，便于对照复验，不能据此推断当前缺口数或实机通过率。

<a id="fixes"></a>

## 逐项修复

每个链接指向相应平台的主要实现。Apple 包括 iPhone、iPad 与 macOS，Web 包括手机和桌面。未列出的端在首轮未判定该项有缺口。

| 编号 | 修复内容与使用条件 | 涉及端与源码 | 原缺口格 |
| --- | --- | --- | ---: |
| A02 | 发现页同时选择内容范围与媒体类型 | [Linux](../clients/linux/src/ui/sites/home.rs) | 1 |
| A03 | 音声独立成类，从“其他”排除 | [Windows](../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs)、[Linux](../clients/linux/src/ui/sites/home.rs) | 2 |
| A04 | 一次重置两个发现条件，恢复默认结果 | [Apple](../clients/apple/App/ParkApp.swift)、[Windows](../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs)、[Linux](../clients/linux/src/ui/sites/home.rs)、[Web](../clients/web/apps/web/src/pages/discover-page.tsx) | 7 |
| A09 | 反搜图片历史回填与清除，无痕不新增 | [Windows](../clients/windows/src/Park.App/Views/ReverseImageSearchView.cs) | 1 |
| B03 | 按站点请求列表并展示耗时，区分失败与不支持 | [Linux](../clients/linux/src/ui/sites/tools.rs) | 1 |
| B08 | 在作品详情按作者屏蔽或撤销 | [Linux](../clients/linux/src/ui/browse.rs) | 1 |
| B09 | 编辑普通和扩大范围预设及别名，接入共享匹配规则 | [Windows](../clients/windows/src/Park.App/Views/PresetRules.cs)、[Linux](../clients/linux/src/settings.rs) | 2 |
| B10 | 允许临时查看列表内的屏蔽项，保留全局规则 | [Windows](../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs)、[Linux](../clients/linux/src/ui/browse.rs) | 2 |
| B11 | 当前站点切换公开预览的显示状态，保留其他屏蔽原因 | [Apple](../clients/apple/App/SourceDirectory.swift)、[Windows](../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs)、[Linux](../clients/linux/src/ui/browse.rs)、[Web](../clients/web/apps/web/src/result-filters.tsx) | 7 |
| C03 | 从目标详情选择原收藏并匹配进度，保留未匹配项 | [Linux](../clients/linux/src/ui/browse.rs) | 1 |
| C05 | 可在设置中开启追更新章节自动下载 | [Windows](../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs)、[Linux](../clients/linux/src/settings.rs) | 2 |
| C07 | 应用运行期间定期检查订阅是否到期，跳过锁定和无痕状态 | [Linux](../clients/linux/src/ui/mod.rs) | 1 |
| C08 | 保存作者视频列表，重开、续播和移除，依赖站点作者链接 | [Linux](../clients/linux/src/ui/author_lists.rs) | 1 |
| D02 | 漫画阅读器增加自动裁切白边 | [Linux](../clients/linux/src/ui/reader.rs) | 1 |
| D05 | 分段朗读长章节，保留完整字符边界并支持停止 | [Windows](../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs) | 1 |
| D06 | 小说阅读器调整朗读速度 | [Windows](../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs)、[Linux](../clients/linux/src/ui/reader/text.rs) | 2 |
| D07 | 启停自动滚动并调整速度 | [Windows](../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs)、[Linux](../clients/linux/src/ui/reader/text.rs) | 2 |
| D08 | 翻译授权后切换原文与双语对照 | [Windows](../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs) | 1 |
| D09 | 按站点和语言管理标签词包，支持离线查词 | [Linux](../clients/linux/src/ui/sites/tools.rs) | 1 |
| E02 | 视频播放倍速控制 | [Linux](../clients/linux/src/media/player.rs) | 1 |
| E03 | 按纯音频、带视频、混合或未标注筛作品 | [Windows](../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs)、[Linux](../clients/linux/src/ui/browse.rs)、[Web](../clients/web/apps/web/src/result-filters.tsx) | 4 |
| E04 | 按配音、字幕、原版或未标注筛作品 | [Windows](../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs)、[Linux](../clients/linux/src/ui/browse.rs)、[Web](../clients/web/apps/web/src/result-filters.tsx) | 4 |
| E06 | 作品内另设目录类型与语言筛选 | [Windows](../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs)、[Linux](../clients/linux/src/media/voice.rs)、[Web](../clients/web/apps/web/src/pages/work-page.tsx) | 4 |
| E07 | 音声播放时选择外置字幕并显示当前字幕 | [Windows](../clients/windows/src/Park.App/Views/VoiceTimeline.cs) | 1 |
| E08 | 合并多曲时间轴，按曲目时长偏移字幕并跨曲定位 | [Windows](../clients/windows/src/Park.App/Views/VoiceTimeline.cs)、[Linux](../clients/linux/src/media/player.rs)、[Web](../clients/web/apps/web/src/voice-timeline.tsx) | 4 |
| E10 | 开关直播弹幕，退出时停止接收 | [Windows](../clients/windows/src/Park.App/Views/VoiceTimeline.cs) | 1 |
| E11 | 直播录制、停止和分卷回看 | [Linux](../clients/linux/src/media/live.rs) | 1 |
| F04 | 从章节目录下载小说，由下载页打开本地正文 | [Windows](../clients/windows/src/Park.App/Views/ChapterDirectory.cs) | 1 |
| F05 | 下载音声目录包，从本地目录选择曲目与字幕 | [Windows](../clients/windows/src/Park.App/Views/BundleView.cs) | 1 |
| F06 | 保存文章与帖子附件，离线按原顺序展示并保留预览标记 | [Windows](../clients/windows/src/Park.App/Views/BundleView.cs) | 1 |
| F11 | 只读引用父目录，按子目录成书，按文件名恢复原页 | [Apple](../clients/apple/App/DownloadQueue.swift)、[Windows](../clients/windows/src/Park.App/Views/FolderShelf.cs)、[Web](../clients/web/apps/web/src/folder-books.tsx) | 6 |
| F13 | 选视频分集，多线路时在同一对话框选择后入队 | [Windows](../clients/windows/src/Park.App/Views/ChapterDirectory.cs) | 1 |
| G01 | 从详情打开隔离的 HTML 游戏 | [Windows](../clients/windows/src/Park.App/Views/GamePlayerView.cs) | 1 |
| G02 | 加载站点声明的同源 Ruffle 播放器和 SWF | [Apple](../clients/apple/App/IsolatedSitePage.swift)、[Windows](../clients/windows/src/Park.App/Views/WebVideoView.cs) | 4 |
| G03 | 为当前游戏提供按下和松开虚拟按键的操作 | [Windows](../clients/windows/src/Park.App/Views/GamePlayerView.cs)、[Linux](../clients/linux/src/browser/game.rs) | 2 |
| G04 | 导入导出 localStorage，校验站点、作品标识和来源，确认后写入 | [Windows](../clients/windows/src/Park.App/Views/GamePlayerView.cs)、[Linux](../clients/linux/src/browser/game.rs) | 2 |
| G08 | 重新生成当前回复 | [Linux](../clients/linux/src/ui/tavern.rs) | 1 |
| G09 | 预览并确认会话摘要，检测会话变动 | [Windows](../clients/windows/src/Park.App/Views/TavernSessionView.cs)、[Linux](../clients/linux/src/ui/tavern.rs) | 2 |
| G10 | 查看角色卡与世界书文本旧版本，预览不覆盖原文 | [Windows](../clients/windows/src/Park.App/Views/TavernCatalogView.cs)、[Linux](../clients/linux/src/ui/tavern.rs) | 2 |
| H07 | 在客户端设置备用 DNS，继续校验 TLS | [Apple](../clients/apple/App/ParkApp.swift)、[Linux](../clients/linux/src/settings.rs) | 4 |

<a id="tested"></a>

## 验证结果与边界

使用本地演示数据、独立浏览器上下文及临时数据库。未访问真实站点，未导入用户账号、书库、存档或备份，未调用付费模型。构建、机械核对和运行样本分开记录。

| 环境 | 本次复验及结果 | 尚未验证 |
| --- | --- | --- |
| Web 手机 390 × 844、桌面 1366 × 850 | 无头 Chromium 模拟 API。A04 重置后回到无条件的发现页。B11、E03、E04 对 24 项样本进行组合筛选，分别得到 12、0、11 项。临时显示屏蔽项再恢复为 23 → 24 → 23，切换布局保持 23 | 真实站点分页和服务端返回的所有屏蔽组合。API 另做类型检查 |
| Web 音声 | E06 过滤后仅保留匹配曲目。E08 用两条各 10 秒的合成 WAV 与 VTT，经本地 206 分段响应，拖至总轴 14 秒进入第二曲约 4 秒处。第二曲字幕偏移至 0:10，点击第一曲字幕能回跳，解除合并后总轴消失 | 直接访问播放链接没有作品目录上下文。需从作品目录启动，曲目时长全部可知后才有总轴，字幕取自已加载曲目 |
| Web 文件夹 | F11 分别测试浏览器私有演示目录句柄、禁用句柄接口后重选临时磁盘目录。两本书，原第 2 页前插入图片，重载后仍是同一文件，位置变为 3 / 3。移除引用后原文件仍可读 | 实际手机浏览器、系统权限弹窗和目录授权过期。需支持目录选择和 IndexedDB。无持久句柄时，从对应引用点击刷新并重新选择同名父目录。无痕不写入 |
| Windows x64 | Release 构建 0 错误、0 警告。用演示插件、实际 [下载队列](../clients/windows/src/Park.Library/NativeDownloads.cs) 和临时数据库验证 F04 入队、执行、重载与删除。另测暂停恢复、重开后读取小说末段、F06 两段正文顺序。A09 反搜图片写入、回读、清空，B09 别名与扩大匹配通过 | 未运行 WinUI 全流程。带附件媒体、音声包、真实多线路视频、长章系统语音与滚动、直播、系统目录选择器仍需实机验证 |
| Windows 游戏和酒馆 | G01、G02 核心接收 HTML 和 Flash 演示声明，校验作品分区不同、拒绝未授权文档域。G09、G10 用本地角色卡和会话验证版本记录、提示词输入、中途保存、重新生成、摘要保存和旧版本冲突拒绝 | WebView2 实际渲染、键盘事件、存档往返、真实模型生成与取消 |
| Linux | Ubuntu WSL 环境的 `cargo check --locked --profile desktop -p hentai-park` 通过，仍有 81 条弃用或未使用代码等警告 | 未实测 GTK 与 WebKitGTK 窗口、GStreamer 倍速和录制、朗读引擎、订阅通知、网络词包、收藏迁移与跨重启播放 |
| Apple | 对 37 个 App Swift 文件比较语法树，4 处原有解析提示未增加。另对照 SourceLibrary 的语法树，并检查重置、预览、目录权限释放、同源播放器规则与 DNS 设置传递 | 当前环境没有 Xcode。未完成 Swift 类型检查、签名、模拟器或设备运行。游戏依赖 iOS／iPadOS 17、macOS 14 或更新系统 |
| 共同检查 | 主应用 2,284 个文案键、Web 2,160 个键，八语言与 Windows 本地化检查通过。Web 构建及 Web、API 类型检查通过，构建仍提示部分包大于 650 kB | 未逐语言实测排版。Android 手机和平板沿用首轮基准，未做全应用回归 |

### 运行条件

- Windows [原生插件调用](../clients/windows/src/Park.Engine/Sources/NativeOperations.cs)按已启用的脚本摘要分区并校验脚本。浏览器登录状态不会自动复制到这个分区。需登录或验证的下载与在线游戏可能受限。追更新章节按[共享任务类型](../native/park-ffi/src/source_service/library_updates.rs)分流。
- Apple、Windows 和 Web 的文件夹引用与进度保存在本机或当前浏览器中。只读模式不上传原图，不把目录授权加入跨端备份。无持久句柄时，浏览器只能检查重新选择的目录名称，不能辨别同名目录。
- Linux 在应用运行时每 60 秒询问共享核心是否到期，实际联网频率由订阅计划决定。进程退出后停止检查。游戏手动存档仅覆盖当前来源的 localStorage，无法带走 IndexedDB 或服务器存档。
- 首轮 [22 格待核实项](#pending) 仍需各自独立的运行证据。离线 HLS 封装、备份往返、锁屏播放等均未从本次构建结果推断通过。

---

## 首轮范围与判读

- 按动作核对触发入口、条件、处理路径和可见结果。重点追踪跨层调用与相邻功能，区分站点是否提供内容、客户端能否操作、系统是否允许。单个插件私有筛选不抵扣客户端通用能力。
- 9 种形态共 792 格。安卓手机「基」给出基准动作，安卓平板「同」指共用实现，二者共 176 格，不列入差距统计。其余 616 格中 **85 格为缺口**（57 缺、13 部、15 口），**22 格待核实**。共用代码只检查一次，分别列出形态便于后续安排实机复验。
- 「实」表示在演示环境操作过该行所述动作，边界见下文。「有」表示在源码中找到对应实现，未做端到端签收。**不能把两者相加当作实测通过率**。Apple 按共享 Swift、系统分支和调用链机械核对，未在 Apple 设备运行。
- 「缺」表示在指定平台的通用实现里未找到等价路径。「部」表示相邻或部分流程可用，仍缺关键步骤。「口」表示配置、执行能力或分步替代已存在，缺少等价操作入口。三者都计入缺口，属于本轮静态判断或局部运行观察，复验清单给出可推翻判断的场景。
- 「限」表示系统、浏览器或当前版本条件限制。「异」表示设备输入、维护或部署方式不同。「待」表示证据不足或有冲突。这三类均不计缺口。未检查每个插件、权限组合、账号、媒体编码、系统版本和异常恢复分支。
- 每个状态都链接到相应的源码位置。缺口格链接的是应出现该能力的页面或处理逻辑，跨文件的关键证据另列。首轮证据描述修复前的代码。源码链接打开当前文件，修复后行号已变化。背景见[平台说明](PLATFORMS.md)、[数据语义](DEVELOPMENT.md#数据语义)和[上轮加载作品后的 UI 对照](design/UI_LOADED.md)。

<a id="runs"></a>

## 首轮运行样本

首轮使用修复前的 Web 构建产物和独立无头 Chromium，手机触控视口 390 × 844、桌面视口 1366 × 850。所有接口由本地演示数据响应，站点、作品和章节均为合成数据。未访问真实站点，未读写用户书库或账号。

| 动作 | 输入和检查 | 两种视口的结果 | 证据边界 |
| --- | --- | --- | --- |
| A02、A04 | 打开发现页，依次选择二次元和音声，检查选中状态和地址 | 两项均选中，地址包含 `dimension=twoD&media=voice`。先点内容范围的“全部”保留音声，再点媒体的“全部”清空条件，工具栏未见同时重置 | 只核对选择和路由，未验证服务端持久化或全部分区的结果集 |
| B10、B11、E03、E04 | 音声站点声明可搜索、提供预览。推荐 24 项，其中 1 项命中屏蔽，交替提供两种媒体形态和语言。展开站内筛选，临时显示，再恢复、切换视图 | 可见数量 23 → 24 → 23，切换视图后仍为 23。展开后可见关键词、日期、记住筛选等，未见音声双筛或仅预览开关 | 未测试站点自定义筛选、服务端屏蔽规则匹配和下一页 |
| D05、D06 | 小说六段各 1,000 字加 4 字末段，从开头将速度调高一档并朗读。以模拟语音接口记录每次提交并回调结束 | 均提交 7 段、共 6,004 字，全部为 1.1 倍，最后一段为“末段标记” | 仅验证控件、分段、速度传递和续读。未评价实际出声、语音包、锁屏续读 |

<a id="gaps"></a>

## 缺口复验清单

下表保留修复前证据，复验条件仍用于后续实机测试。P1 先验证任务能否完成和结果是否完整，P2 补齐常用操作，P3 处理效率与特定设备场景。下表的 Apple 指 iPhone、iPad 和 macOS，Web 指手机和桌面。带多个编号的行可共用一次复现场景。

### P1 · 用户任务无法完成或结果不完整

| 编号 | 影响端 | 首轮证据 | 复验通过条件 |
| --- | --- | --- | --- |
| F04、F13 | Windows | [详情下载入口](../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs)按章节或文本章节能力显示。[选章](../clients/windows/src/Park.App/Views/ChapterDirectory.cs)统一入队，[普通任务](../clients/windows/src/Park.Library/DownloadCoordinator.cs)使用[漫画适配器](../clients/windows/src/Park.App/Services/AppHost.cs)，后者[请求图片页](../clients/windows/src/Park.App/Services/AppHost.cs)。[下载列表](../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs)只给完成的漫画提供阅读入口。已有视频可从另一条[本地播放路径](../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs)打开 | 用仅有正文的章节、仅有视频线路的分集各建一条新任务。确认分别请求正文和媒体，完成后断网重启，能从下载页阅读、播放及续读。另测双能力站点，避免错误落到漫画路径 |
| F05、F06 | Windows | 音声目录只处理目录和音视频播放，下载页缺少与 Android 本地包对应的打开流程。文章、帖子附件也未找到从保存到重开的完整路径 | 分别保存含字幕的音声和带两种附件的帖子。断网后按目录和原顺序重开，缺失文件显示失败，公开预览保持标记 |
| D05 | Windows | [朗读按钮](../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs)最多取 `FullText[..4000]`，只合成一次。[Android 分段循环](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelSpeech.kt)会等待完成再继续 | 用上述 6,004 字样章检查末段，再从中间位置起读。边界放置表情，确认没有截断、重复或跳段，停止后不再续读 |
| G01–G04 | Windows | [站点能力](../clients/windows/src/Park.Core/Models/SourceModels.cs)识别 onlineGame，[详情](../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs)提供资源下载。未找到 HTML 或 Flash 运行入口，按键和存档因而不可达。四格按同一启动问题优先处理 | 用两个隔离的演示作品启动 HTML，验证虚拟按键按下和松开、关闭重开、存档导出和恢复、作品间隔离。另用允许的同源播放器验证 Flash |
| C07 | Linux | [订阅管理](../clients/linux/src/ui/collections.rs)有“自动检查”选项，当前找到的是[手动强制检查](../clients/linux/src/ui/collections.rs)，未找到周期触发。关闭应用后的限制另见 [Linux 说明](linux/DEVELOPMENT.md) | 应用保持运行并退到后台，演示源在下一个周期新增一项，不点检查也出现一次更新。关闭自动检查后停止调度 |

### P2 · 日常浏览、阅读与管理

| 编号 | 影响端 | 首轮证据 | 复验通过条件 |
| --- | --- | --- | --- |
| A02、A03 | Linux、Windows | Linux 发现页读取已保存的两个维度，未找到对应选择器。Windows 有分段控件，但[分类逻辑](../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs)仅区分图片、视频和其他，音声归入其他 | 用音声、漫画、视频三个站点，选择音声只剩音声，组合内容范围后刷新仍正确。“其他”不重复包含音声 |
| B08、B09 | Linux、Windows | Linux 能屏蔽作品和标签，未见作者入口。两端未找到普通规则、扩大范围、多语言别名的完整编辑器。Windows 已有[屏蔽作者](../clients/windows/src/Park.App/Controls/WorkCardBuilder.cs) | 同作者两作、同名不同作者各一作，屏蔽、撤销后核对命中。分别编辑普通和扩大范围规则，切换开关后别名仍归属原规则 |
| B10 | Windows、Linux | Windows 详情能[临时查看单作](../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs)，两端列表均直接排除屏蔽项 | 复用 24 项列表，当前页可切换 23 → 24 → 23，下一页沿用选择，离开后不改变全局规则 |
| B11 | Apple、Windows、Linux、Web | Apple 在[聚合搜索](../clients/apple/App/AggregateSearchPage.swift)和[订阅](../clients/apple/App/SubscriptionPage.swift)已有切换，未见普通站点等价入口。Web 有全局偏好及单帖恢复。Windows、Linux 未见同等列表操作 | 站点声明支持预览，完整作品与公开预览各一项，当前结果可隐藏或恢复预览，不影响另一站或全局设置 |
| C03、C08 | Linux | 收藏更新与媒体连播可用，未找到带进度匹配的换源或可重新打开的作者播放列表 | 在两演示站迁移含已读、未匹配章节的收藏，检查未匹配进度仍保留。另建作者列表，重启后从保存位置继续 |
| C05 | Windows、Linux | [共享更新逻辑](../native/park-ffi/src/source_service/library_updates.rs)读取 `autoDownloadNew`，Windows 已处理返回的下载标记。两端未见用户可直接修改的等价开关 | 在设置中开启、关闭各检查一次新增章节，只在开启时入队，重复检查不重复下载 |
| D02、D07、D08 | Linux、Windows | Linux 双页可用，未见自动切白边。两端未见小说自动滚动调速。Windows 有标题、词包翻译，小说正文未见双语对照 | 验证四周白边和无白边样张。切换长章自动滚动并调速，切后台停止。全章双语切回原文仍落在原段 |
| D06、D09 | Windows、Linux | 两端朗读入口可用，未见应用内语速调节。Linux 可调用文本翻译，未找到标签翻译包管理 | 调速后重新发起朗读并检查实际引擎参数。按站点和语言安装、更新、移除一个演示词包，离线检查命中 |
| E02、E10、E11 | Linux、Windows | Linux 播放器有拖动进度、直播弹幕，未见倍速和直播录制。Windows 有录制按钮，未找到直播弹幕接收与显示路径 | Linux 切换 0.75、1.5 倍，录制后从列表回看。Windows 用演示弹幕流检查开关、断线重连和关闭时停止接收 |
| E03、E04、E06 | Windows、Linux、Web | 作品列表与作品内音声目录是两层筛选。[Web 作品字段](../clients/web/apps/web/src/content-controls.tsx)可展示信息，三端未见两层的类型和语言组合筛选 | 演示作品覆盖各类型、语言和未标注，组合过滤后分页。再进入多曲目录，单独筛选目录，不污染作品列表 |
| E07、E08 | Windows、Linux、Web | Windows [目录节点](../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs)排除独立字幕。Linux 和 Web 已支持单曲字幕，三端未见合并多曲时间轴 | 两曲各配字幕，切轨后能显示。合并后拖到第二曲，检查字幕偏移、回跳和解除合并 |
| F11 | Apple、Windows、Web | 本地归档导入已有，未找到保留父目录引用、按子目录成书、刷新后按文件恢复的完整能力。[Linux 对照](../clients/linux/src/ui/folders.rs) | 引用含两本书的目录，新增一页再刷新，重启保留原页，移除引用不改变源文件。Web 需明确浏览器目录授权或实例目录的边界 |
| G04、G08–G10 | Linux、Windows | Linux 有按作品隔离的游戏存储，未见手动导入导出，也未见酒馆重新生成。两端未见会话摘要和资源文本版本回看，已有草稿不覆盖此需求 | 存档往返后核对进度。对同一演示会话重新生成、生成摘要，编辑同一资源两次，能预览旧版且不自动覆盖当前内容 |

### P3 · 快捷操作与兼容范围

| 编号 | 影响端 | 首轮证据与复验要求 |
| --- | --- | --- |
| A04 | 全部非 Android 形态 | 两个维度分别选“全部”或缺少筛选入口。选中非默认组合后应可一次恢复两个维度，同时清除相关路由和偏好 |
| A09、B03 | Windows、Linux | Windows 有反搜，未见独立反搜历史。普通模式验证回看和清除，无痕不留记录。Linux 有站点维护，未见测速入口，使用两个不同延迟的演示站检查可见结果 |
| G02、G03 | Apple、Linux | Apple [明确拒绝带播放器的游戏](../clients/apple/Sources/ParkCore/SourceLibrary.swift)，Flash 属当前实现范围，是否扩展可单独决策。Linux 能运行 HTML 和兼容的 Ruffle 样例，未见触屏虚拟按键。分别复验同源兼容样例与触屏设备 |
| H07 | Apple、Linux | [共享网络层](../native/park-ffi/src/source_service.rs)提供备用 DNS 设置，未见客户端同等开关。用演示域名核对开启、关闭及失败回退，保持 TLS 和站点隔离 |

<a id="pending"></a>

## 待验证项与平台边界

| 编号 | 形态和格数 | 还要确认什么 |
| --- | --- | --- |
| D10 | Linux 1 | 详情翻译和小说翻译已有。在首页加载多站混合语言标题，确认是否能批量翻译、恢复原文以及继续加载新一页 |
| E09 | Windows、两种 Web 3 | 已有系统媒体或浏览器控制代码。实际切后台、锁屏、按系统暂停与恢复，验证音声能否连续播放以及退出后是否释放控制 |
| F08 | 全部非 Android 7 | [平台说明](PLATFORMS.md#ios)写明 iOS 保留 HLS 分段。当前 [Apple 下载调用](../clients/apple/Sources/ParkCore/Downloads.swift)进入共享任务，[普通视频路径](../native/park-ffi/src/source_service/downloads.rs)传入 false，[媒体实现](../native/park-media/src/download.rs)有 TS 转封装逻辑，另有[播放清单回退](../native/park-media/src/download.rs)。因此撤回此前对 iOS 必然缺失的判断。分别用单路 TS、独立音轨和不兼容样例验收最终文件、断网拖动与导出，不能仅凭扩展名判定 |
| G11 | 两种 Web 2 | 已有会话保存和整体备份。还要验证能否只导出单个会话及其角色、世界书引用，并在空实例重新导入 |
| H05 | macOS、Linux 2 | 分别检查普通截图、窗口共享及系统录屏是否遮盖内容，任务切换器遮罩单独记录 |
| H10 | 全部非 Android 7 | 用两个隔离的演示档案双向往返，核对同名分类、进度偏移、标注、订阅目标与酒馆引用，错误密码及中途取消后保留原档案。[Linux 说明](linux/DEVELOPMENT.md)仍写备份未加密，但[设置已提供密码选项](../clients/linux/src/settings.rs)并[把密码传给备份流程](../clients/linux/src/settings.rs)。H08 只记入口，实际文件保护和跨端恢复留在本项复验 |

**系统与部署边界**

- iPhone 和 iPad 用系统安排的后台任务，手动退掉应用后的行为不承诺与 Android 相同。macOS 有独立的[后台活动调度器](../clients/apple/App/SubscriptionScheduler.swift)。Windows 在进程运行时使用定时器，可配置[关闭到托盘](../clients/windows/src/Park.App/Shell/MainWindow.cs)。Web 的订阅调度依赖运行中的实例。C07 不要求用户强制停止进程后继续运行。
- [Apple 游戏页](../clients/apple/App/SiteGame.swift)要求 iOS／iPadOS 17、macOS 14 或更高版本。G03、G04 的“有”以能启动受支持的游戏为前提。G02 首轮被客户端拒绝，本次已加入同源播放器路径，仍需在支持的设备上验证。
- D03、H05、H12 分开看设备按键、系统截屏权限和更新渠道。手机浏览器网页无法普遍接收音量键或阻止系统截图，桌面端使用自己的按键与更新机制。H07 的 Web 网络请求由实例管理，详见 [Web 部署](../clients/web/DEPLOYMENT.md)。Windows 的窗口保护接口也需要在目标系统实际验证效果。
- [Windows 的窗口与托盘](../clients/windows/src/Park.App/Services/WindowsTray.cs)、[Linux 的 MPRIS](../clients/linux/src/media/mpris.rs)、[Apple 的后台活动](../clients/apple/App/SubscriptionScheduler.swift)和 Web 的远程实例访问属于各自平台的扩展能力，未纳入 Android 基准分母。

<a id="matrix"></a>

## 逐项矩阵（首轮快照）

### 形态统计

| 形态 | 实 | 有 | 部 | 口 | 缺 | 限 | 异 | 待 | 合计 | 缺口格 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| iPhone | 0 | 76 | 1 | 2 | 2 | 5 | 0 | 2 | 88 | 5 |
| iPad | 0 | 76 | 1 | 2 | 2 | 5 | 0 | 2 | 88 | 5 |
| macOS | 0 | 77 | 1 | 2 | 2 | 1 | 2 | 3 | 88 | 5 |
| Windows | 0 | 55 | 6 | 2 | 20 | 0 | 2 | 3 | 88 | 28 |
| Linux | 0 | 54 | 2 | 5 | 21 | 0 | 2 | 4 | 88 | 28 |
| 手机 Web | 4 | 69 | 1 | 1 | 5 | 2 | 2 | 4 | 88 | 7 |
| 桌面 Web | 4 | 69 | 1 | 1 | 5 | 1 | 3 | 4 | 88 | 7 |
| 合计 | 8 | 476 | 13 | 15 | 57 | 14 | 11 | 22 | 616 | 85 |

### 发现与搜索

| 编号 | 检查动作 | 安卓手机 | 安卓平板 | iPhone | iPad | macOS | Windows | Linux | 手机 Web | 桌面 Web |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| A01 | 分站展示推荐作品并进入站点 | [基][A01a] | [同][A01a] | [有][A01i] | [有][A01i] | [有][A01i] | [有][A01m] | [有][A01l] | [有][A01w] | [有][A01w] |
| A02 | 同时选中发现页内容范围和媒体条件 | [基][A02a] | [同][A02a] | [有][A02i] | [有][A02i] | [有][A02i] | [有][A02m] | [口][A02l] | [实][A02w] | [实][A02w] |
| A03 | 在发现页只看音声分区 | [基][A03a] | [同][A03a] | [有][A03i] | [有][A03i] | [有][A03i] | [部][A03m] | [口][A03l] | [有][A03w] | [有][A03w] |
| A04 | 一次清空两个发现页条件 | [基][A04a] | [同][A04a] | [口][A04i] | [口][A04i] | [口][A04i] | [口][A04m] | [口][A04l] | [口][A04w] | [口][A04w] |
| A05 | 选择多个站点并聚合检索 | [基][A05a] | [同][A05a] | [有][A05i] | [有][A05i] | [有][A05i] | [有][A05m] | [有][A05l] | [有][A05w] | [有][A05w] |
| A06 | 站内搜索并应用站点提供的筛选 | [基][A06a] | [同][A06a] | [有][A06i] | [有][A06i] | [有][A06i] | [有][A06m] | [有][A06l] | [有][A06w] | [有][A06w] |
| A07 | 查看站点排行榜并打开条目 | [基][A07a] | [同][A07a] | [有][A07i] | [有][A07i] | [有][A07i] | [有][A07m] | [有][A07l] | [有][A07w] | [有][A07w] |
| A08 | 选择图片、裁剪后发起反搜 | [基][A08a] | [同][A08a] | [有][A08i] | [有][A08i] | [有][A08i] | [有][A08m] | [有][A08l] | [有][A08w] | [有][A08w] |
| A09 | 回看历史反搜图片 | [基][A09a] | [同][A09a] | [有][A09i] | [有][A09i] | [有][A09i] | [缺][A09m] | [有][A09l] | [有][A09w] | [有][A09w] |
| A10 | 查看作品详情和标签 | [基][A10a] | [同][A10a] | [有][A10i] | [有][A10i] | [有][A10i] | [有][A10m] | [有][A10l] | [有][A10w] | [有][A10w] |
| A11 | 阅读评论与展开回复 | [基][A11a] | [同][A11a] | [有][A11i] | [有][A11i] | [有][A11i] | [有][A11m] | [有][A11l] | [有][A11w] | [有][A11w] |
| A12 | 进入站点相册并浏览附件 | [基][A12a] | [同][A12a] | [有][A12i] | [有][A12i] | [有][A12i] | [有][A12m] | [有][A12l] | [有][A12w] | [有][A12w] |

### 站点、账号与内容管理

| 编号 | 检查动作 | 安卓手机 | 安卓平板 | iPhone | iPad | macOS | Windows | Linux | 手机 Web | 桌面 Web |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| B01 | 安装或更新第三方站点 | [基][B01a] | [同][B01a] | [有][B01i] | [有][B01i] | [有][B01i] | [有][B01m] | [有][B01l] | [有][B01w] | [有][B01w] |
| B02 | 启用或停用站点 | [基][B02a] | [同][B02a] | [有][B02i] | [有][B02i] | [有][B02i] | [有][B02m] | [有][B02l] | [有][B02w] | [有][B02w] |
| B03 | 站点测速并查看结果 | [基][B03a] | [同][B03a] | [有][B03i] | [有][B03i] | [有][B03i] | [有][B03m] | [缺][B03l] | [有][B03w] | [有][B03w] |
| B04 | 设置站点账号与登录状态 | [基][B04a] | [同][B04a] | [有][B04i] | [有][B04i] | [有][B04i] | [有][B04m] | [有][B04l] | [有][B04w] | [有][B04w] |
| B05 | 站点要求验证时打开验证页面 | [基][B05a] | [同][B05a] | [有][B05i] | [有][B05i] | [有][B05i] | [有][B05m] | [有][B05l] | [有][B05w] | [有][B05w] |
| B06 | 查看插件声明的原站互动操作 | [基][B06a] | [同][B06a] | [有][B06i] | [有][B06i] | [有][B06i] | [有][B06m] | [有][B06l] | [有][B06w] | [有][B06w] |
| B07 | 按标签添加屏蔽规则 | [基][B07a] | [同][B07a] | [有][B07i] | [有][B07i] | [有][B07i] | [有][B07m] | [有][B07l] | [有][B07w] | [有][B07w] |
| B08 | 按作者屏蔽作品 | [基][B08a] | [同][B08a] | [有][B08i] | [有][B08i] | [有][B08i] | [有][B08m] | [缺][B08l] | [有][B08w] | [有][B08w] |
| B09 | 编辑普通和扩大范围的预设规则及别名 | [基][B09a] | [同][B09a] | [有][B09i] | [有][B09i] | [有][B09i] | [部][B09m] | [部][B09l] | [有][B09w] | [有][B09w] |
| B10 | 在站点列表临时查看被屏蔽作品 | [基][B10a] | [同][B10a] | [有][B10i] | [有][B10i] | [有][B10i] | [部][B10m] | [缺][B10l] | [实][B10w] | [实][B10w] |
| B11 | 仅对当前站点结果隐藏公开预览卡片 | [基][B11a] | [同][B11a] | [部][B11i] | [部][B11i] | [部][B11i] | [缺][B11m] | [缺][B11l] | [部][B11w] | [部][B11w] |

### 书库、历史与订阅

| 编号 | 检查动作 | 安卓手机 | 安卓平板 | iPhone | iPad | macOS | Windows | Linux | 手机 Web | 桌面 Web |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| C01 | 收藏作品并管理分类 | [基][C01a] | [同][C01a] | [有][C01i] | [有][C01i] | [有][C01i] | [有][C01m] | [有][C01l] | [有][C01w] | [有][C01w] |
| C02 | 查看历史和清空历史 | [基][C02a] | [同][C02a] | [有][C02i] | [有][C02i] | [有][C02i] | [有][C02m] | [有][C02l] | [有][C02w] | [有][C02w] |
| C03 | 换源迁移收藏并处理进度匹配 | [基][C03a] | [同][C03a] | [有][C03i] | [有][C03i] | [有][C03i] | [有][C03m] | [缺][C03l] | [有][C03w] | [有][C03w] |
| C04 | 手动检查收藏新章节 | [基][C04a] | [同][C04a] | [有][C04i] | [有][C04i] | [有][C04i] | [有][C04m] | [有][C04l] | [有][C04w] | [有][C04w] |
| C05 | 在应用内配置追更新章节自动下载 | [基][C05a] | [同][C05a] | [有][C05i] | [有][C05i] | [有][C05i] | [口][C05m] | [口][C05l] | [有][C05w] | [有][C05w] |
| C06 | 创建订阅目标并检查更新 | [基][C06a] | [同][C06a] | [有][C06i] | [有][C06i] | [有][C06i] | [有][C06m] | [有][C06l] | [有][C06w] | [有][C06w] |
| C07 | 应用不在前台时仍能按计划检查订阅 | [基][C07a] | [同][C07a] | [限][C07i] | [限][C07i] | [有][C07i] | [有][C07m] | [部][C07l] | [有][C07w] | [有][C07w] |
| C08 | 保存作者视频播放列表并再次打开 | [基][C08a] | [同][C08a] | [有][C08i] | [有][C08i] | [有][C08i] | [有][C08m] | [缺][C08l] | [有][C08w] | [有][C08w] |

### 漫画、小说与翻译

| 编号 | 检查动作 | 安卓手机 | 安卓平板 | iPhone | iPad | macOS | Windows | Linux | 手机 Web | 桌面 Web |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| D01 | 切换漫画单页和双页阅读 | [基][D01a] | [同][D01a] | [有][D01i] | [有][D01i] | [有][D01i] | [有][D01m] | [有][D01l] | [有][D01w] | [有][D01w] |
| D02 | 自动裁切漫画页面白边 | [基][D02a] | [同][D02a] | [有][D02i] | [有][D02i] | [有][D02i] | [有][D02m] | [缺][D02l] | [有][D02w] | [有][D02w] |
| D03 | 用手机音量键翻页 | [基][D03a] | [同][D03a] | [限][D03i] | [限][D03i] | [异][D03i] | [异][D03m] | [异][D03l] | [限][D03w] | [异][D03w] |
| D04 | 添加和回看小说书签及标注 | [基][D04a] | [同][D04a] | [有][D04i] | [有][D04i] | [有][D04i] | [有][D04m] | [有][D04l] | [有][D04w] | [有][D04w] |
| D05 | 朗读本章并能读到长章节末尾 | [基][D05a] | [同][D05a] | [有][D05i] | [有][D05i] | [有][D05i] | [部][D05m] | [有][D05l] | [实][D05w] | [实][D05w] |
| D06 | 在小说阅读器调节朗读速度 | [基][D06a] | [同][D06a] | [有][D06i] | [有][D06i] | [有][D06i] | [缺][D06m] | [缺][D06l] | [实][D06w] | [实][D06w] |
| D07 | 启停小说自动滚动并调速 | [基][D07a] | [同][D07a] | [有][D07i] | [有][D07i] | [有][D07i] | [缺][D07m] | [缺][D07l] | [有][D07w] | [有][D07w] |
| D08 | 阅读小说时切换原文和双语对照 | [基][D08a] | [同][D08a] | [有][D08i] | [有][D08i] | [有][D08i] | [缺][D08m] | [有][D08l] | [有][D08w] | [有][D08w] |
| D09 | 按语言管理标签翻译包 | [基][D09a] | [同][D09a] | [有][D09i] | [有][D09i] | [有][D09i] | [有][D09m] | [缺][D09l] | [有][D09w] | [有][D09w] |
| D10 | 翻译当前发现页标题 | [基][D10a] | [同][D10a] | [有][D10i] | [有][D10i] | [有][D10i] | [有][D10m] | [待][D10l] | [有][D10w] | [有][D10w] |

### 视频、音声与直播

| 编号 | 检查动作 | 安卓手机 | 安卓平板 | iPhone | iPad | macOS | Windows | Linux | 手机 Web | 桌面 Web |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| E01 | 播放视频并恢复播放位置 | [基][E01a] | [同][E01a] | [有][E01i] | [有][E01i] | [有][E01i] | [有][E01m] | [有][E01l] | [有][E01w] | [有][E01w] |
| E02 | 调整视频播放倍速 | [基][E02a] | [同][E02a] | [有][E02i] | [有][E02i] | [有][E02i] | [有][E02m] | [缺][E02l] | [有][E02w] | [有][E02w] |
| E03 | 按纯音频、带视频、混合或未标注筛作品 | [基][E03a] | [同][E03a] | [有][E03i] | [有][E03i] | [有][E03i] | [缺][E03m] | [缺][E03l] | [缺][E03w] | [缺][E03w] |
| E04 | 按配音、字幕、原版或未标注筛作品 | [基][E04a] | [同][E04a] | [有][E04i] | [有][E04i] | [有][E04i] | [缺][E04m] | [缺][E04l] | [缺][E04w] | [缺][E04w] |
| E05 | 打开音声目录并播放曲目 | [基][E05a] | [同][E05a] | [有][E05i] | [有][E05i] | [有][E05i] | [有][E05m] | [有][E05l] | [有][E05w] | [有][E05w] |
| E06 | 在作品内部按媒体类型和语言筛目录 | [基][E06a] | [同][E06a] | [有][E06i] | [有][E06i] | [有][E06i] | [缺][E06m] | [缺][E06l] | [缺][E06w] | [缺][E06w] |
| E07 | 选择外置音声字幕并按时间显示 | [基][E07a] | [同][E07a] | [有][E07i] | [有][E07i] | [有][E07i] | [缺][E07m] | [有][E07l] | [有][E07w] | [有][E07w] |
| E08 | 合并多曲时间轴与字幕并跨曲定位 | [基][E08a] | [同][E08a] | [有][E08i] | [有][E08i] | [有][E08i] | [缺][E08m] | [缺][E08l] | [缺][E08w] | [缺][E08w] |
| E09 | 通过系统媒体控件控制后台音声 | [基][E09a] | [同][E09a] | [有][E09i] | [有][E09i] | [有][E09i] | [待][E09m] | [有][E09l] | [待][E09w] | [待][E09w] |
| E10 | 连接并显示直播弹幕 | [基][E10a] | [同][E10a] | [有][E10i] | [有][E10i] | [有][E10i] | [缺][E10m] | [有][E10l] | [有][E10w] | [有][E10w] |
| E11 | 启停直播录制并从列表回看 | [基][E11a] | [同][E11a] | [有][E11i] | [有][E11i] | [有][E11i] | [有][E11m] | [缺][E11l] | [有][E11w] | [有][E11w] |

### 下载、离线与存储

| 编号 | 检查动作 | 安卓手机 | 安卓平板 | iPhone | iPad | macOS | Windows | Linux | 手机 Web | 桌面 Web |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| F01 | 暂停并继续下载队列 | [基][F01a] | [同][F01a] | [有][F01i] | [有][F01i] | [有][F01i] | [有][F01m] | [有][F01l] | [有][F01w] | [有][F01w] |
| F02 | 设置下载并发数量 | [基][F02a] | [同][F02a] | [有][F02i] | [有][F02i] | [有][F02i] | [有][F02m] | [有][F02l] | [有][F02w] | [有][F02w] |
| F03 | 打开已下载漫画章节 | [基][F03a] | [同][F03a] | [有][F03i] | [有][F03i] | [有][F03i] | [有][F03m] | [有][F03l] | [有][F03w] | [有][F03w] |
| F04 | 下载小说章节并在断网后打开 | [基][F04a] | [同][F04a] | [有][F04i] | [有][F04i] | [有][F04i] | [部][F04m] | [有][F04l] | [有][F04w] | [有][F04w] |
| F05 | 下载音声目录包并从本地播放 | [基][F05a] | [同][F05a] | [有][F05i] | [有][F05i] | [有][F05i] | [缺][F05m] | [有][F05l] | [有][F05w] | [有][F05w] |
| F06 | 保存图文或帖子附件包并离线打开 | [基][F06a] | [同][F06a] | [有][F06i] | [有][F06i] | [有][F06i] | [缺][F06m] | [有][F06l] | [有][F06w] | [有][F06w] |
| F07 | 从下载列表播放离线视频 | [基][F07a] | [同][F07a] | [有][F07i] | [有][F07i] | [有][F07i] | [有][F07m] | [有][F07l] | [有][F07w] | [有][F07w] |
| F08 | 满足条件的离线 HLS 自动封装为 MP4 | [基][F08a] | [同][F08a] | [待][F08i] | [待][F08i] | [待][F08i] | [待][F08m] | [待][F08l] | [待][F08w] | [待][F08w] |
| F09 | 将本地漫画归档导入书库 | [基][F09a] | [同][F09a] | [有][F09i] | [有][F09i] | [有][F09i] | [有][F09m] | [有][F09l] | [有][F09w] | [有][F09w] |
| F10 | 导出漫画 CBZ 或章节 PDF | [基][F10a] | [同][F10a] | [有][F10i] | [有][F10i] | [有][F10i] | [有][F10m] | [有][F10l] | [有][F10w] | [有][F10w] |
| F11 | 引用只读父文件夹、刷新子书并保留进度 | [基][F11a] | [同][F11a] | [缺][F11i] | [缺][F11i] | [缺][F11i] | [缺][F11m] | [有][F11l] | [缺][F11w] | [缺][F11w] |
| F12 | 清理已读漫画章节的下载 | [基][F12a] | [同][F12a] | [有][F12i] | [有][F12i] | [有][F12i] | [有][F12m] | [有][F12l] | [有][F12w] | [有][F12w] |
| F13 | 从详情选择视频分集并新建离线任务 | [基][F13a] | [同][F13a] | [有][F13i] | [有][F13i] | [有][F13i] | [部][F13m] | [有][F13l] | [有][F13w] | [有][F13w] |

### 游戏与酒馆

| 编号 | 检查动作 | 安卓手机 | 安卓平板 | iPhone | iPad | macOS | Windows | Linux | 手机 Web | 桌面 Web |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| G01 | 在应用内启动 HTML 游戏 | [基][G01a] | [同][G01a] | [限][G01i] | [限][G01i] | [限][G01i] | [缺][G01m] | [有][G01l] | [有][G01w] | [有][G01w] |
| G02 | 运行站点提供兼容播放器的 Flash 游戏 | [基][G02a] | [同][G02a] | [缺][G02i] | [缺][G02i] | [缺][G02i] | [缺][G02m] | [有][G02l] | [有][G02w] | [有][G02w] |
| G03 | 游戏中显示并使用虚拟按键 | [基][G03a] | [同][G03a] | [有][G03i] | [有][G03i] | [有][G03i] | [缺][G03m] | [缺][G03l] | [有][G03w] | [有][G03w] |
| G04 | 手动导出并导入作品的游戏存档 | [基][G04a] | [同][G04a] | [有][G04i] | [有][G04i] | [有][G04i] | [缺][G04m] | [缺][G04l] | [有][G04w] | [有][G04w] |
| G05 | 浏览独立游戏资源和下载项 | [基][G05a] | [同][G05a] | [有][G05i] | [有][G05i] | [有][G05i] | [有][G05m] | [有][G05l] | [有][G05w] | [有][G05w] |
| G06 | 管理角色卡和世界书 | [基][G06a] | [同][G06a] | [有][G06i] | [有][G06i] | [有][G06i] | [有][G06m] | [有][G06l] | [有][G06w] | [有][G06w] |
| G07 | 调用模型并从消息创建会话分支 | [基][G07a] | [同][G07a] | [有][G07i] | [有][G07i] | [有][G07i] | [有][G07m] | [有][G07l] | [有][G07w] | [有][G07w] |
| G08 | 重新生成当前回复 | [基][G08a] | [同][G08a] | [有][G08i] | [有][G08i] | [有][G08i] | [有][G08m] | [缺][G08l] | [有][G08w] | [有][G08w] |
| G09 | 生成会话摘要 | [基][G09a] | [同][G09a] | [有][G09i] | [有][G09i] | [有][G09i] | [缺][G09m] | [缺][G09l] | [有][G09w] | [有][G09w] |
| G10 | 回看角色卡或世界书的文本版本历史 | [基][G10a] | [同][G10a] | [有][G10i] | [有][G10i] | [有][G10i] | [缺][G10m] | [缺][G10l] | [有][G10w] | [有][G10w] |
| G11 | 单独导出会话及引用资源 | [基][G11a] | [同][G11a] | [有][G11i] | [有][G11i] | [有][G11i] | [有][G11m] | [有][G11l] | [待][G11w] | [待][G11w] |

### 隐私、备份与维护

| 编号 | 检查动作 | 安卓手机 | 安卓平板 | iPhone | iPad | macOS | Windows | Linux | 手机 Web | 桌面 Web |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| H01 | 首次启动完成引导 | [基][H01a] | [同][H01a] | [有][H01i] | [有][H01i] | [有][H01i] | [有][H01m] | [有][H01l] | [有][H01w] | [有][H01w] |
| H02 | 设置应用锁并进入锁屏 | [基][H02a] | [同][H02a] | [有][H02i] | [有][H02i] | [有][H02i] | [有][H02m] | [有][H02l] | [有][H02w] | [有][H02w] |
| H03 | 开启无痕浏览 | [基][H03a] | [同][H03a] | [有][H03i] | [有][H03i] | [有][H03i] | [有][H03m] | [有][H03l] | [有][H03w] | [有][H03w] |
| H04 | 模糊作品列表封面 | [基][H04a] | [同][H04a] | [有][H04i] | [有][H04i] | [有][H04i] | [有][H04m] | [有][H04l] | [有][H04w] | [有][H04w] |
| H05 | 阻止普通系统截屏捕获阅读内容 | [基][H05a] | [同][H05a] | [限][H05i] | [限][H05i] | [待][H05i] | [有][H05m] | [待][H05l] | [限][H05w] | [限][H05w] |
| H06 | 设置省流量策略 | [基][H06a] | [同][H06a] | [有][H06i] | [有][H06i] | [有][H06i] | [有][H06m] | [有][H06l] | [有][H06w] | [有][H06w] |
| H07 | 在客户端开启备用 DNS | [基][H07a] | [同][H07a] | [口][H07i] | [口][H07i] | [口][H07i] | [有][H07m] | [口][H07l] | [异][H07w] | [异][H07w] |
| H08 | 设置备份密码并选择恢复文件 | [基][H08a] | [同][H08a] | [有][H08i] | [有][H08i] | [有][H08i] | [有][H08m] | [有][H08l] | [有][H08w] | [有][H08w] |
| H09 | 配置自动备份 | [基][H09a] | [同][H09a] | [有][H09i] | [有][H09i] | [有][H09i] | [有][H09m] | [有][H09l] | [有][H09w] | [有][H09w] |
| H10 | 备份往返保留进度、标注、订阅和酒馆 | [基][H10a] | [同][H10a] | [待][H10i] | [待][H10i] | [待][H10i] | [待][H10m] | [待][H10l] | [待][H10w] | [待][H10w] |
| H11 | 查看或导出运行日志 | [基][H11a] | [同][H11a] | [有][H11i] | [有][H11i] | [有][H11i] | [有][H11m] | [有][H11l] | [有][H11w] | [有][H11w] |
| H12 | 在应用内下载客户端更新并交给系统安装 | [基][H12a] | [同][H12a] | [限][H12i] | [限][H12i] | [异][H12i] | [异][H12m] | [异][H12l] | [异][H12w] | [异][H12w] |

[A01a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HomeShelves.kt
[A01i]: ../clients/apple/App/ParkApp.swift#L2127
[A01m]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs#L131
[A01l]: ../clients/linux/src/ui/sites/home.rs#L50
[A01w]: ../clients/web/apps/web/src/pages/discover-page.tsx
[A02a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DomainNavigation.kt#L35
[A02i]: ../clients/apple/App/ParkApp.swift#L2107
[A02m]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs#L110
[A02l]: ../clients/linux/src/ui/sites/home.rs#L53
[A02w]: ../clients/web/apps/web/src/pages/discover-page.tsx#L439
[A03a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DomainNavigation.kt#L35
[A03i]: ../clients/apple/App/ParkApp.swift#L2118
[A03m]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs#L113
[A03l]: ../clients/linux/src/ui/sites/home.rs#L54
[A03w]: ../clients/web/apps/web/src/pages/discover-page.tsx#L457
[A04a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DomainNavigation.kt#L425
[A04i]: ../clients/apple/App/ParkApp.swift#L2107
[A04m]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs#L110
[A04l]: ../clients/linux/src/ui/sites/home.rs#L53
[A04w]: ../clients/web/apps/web/src/pages/discover-page.tsx#L89
[A05a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AggregateSearch.kt
[A05i]: ../clients/apple/App/AggregateSearchPage.swift
[A05m]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs#L1299
[A05l]: ../clients/linux/src/ui/collections.rs#L10
[A05w]: ../clients/web/apps/web/src/pages/search-page.tsx
[A06a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DiscoveryFilters.kt
[A06i]: ../clients/apple/App/SourceDirectory.swift
[A06m]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs#L471
[A06l]: ../clients/linux/src/ui/browse/filters.rs
[A06w]: ../clients/web/apps/web/src/pages/source-page.tsx#L511
[A07a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Rankings.kt
[A07i]: ../clients/apple/App/ChartPage.swift
[A07m]: ../clients/windows/src/Park.App/Views/RankingsView.cs
[A07l]: ../clients/linux/src/ui/sites/rankings.rs
[A07w]: ../clients/web/apps/web/src/rankings.tsx
[A08a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ReverseImage.kt
[A08i]: ../clients/apple/App/ReverseImagePage.swift
[A08m]: ../clients/windows/src/Park.App/Views/ReverseImageSearchView.cs
[A08l]: ../clients/linux/src/ui/sites/reverse.rs#L29
[A08w]: ../clients/web/apps/web/src/pages/search-page.tsx
[A09a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ReverseSearch.kt#L406
[A09i]: ../clients/apple/App/ReverseImagePage.swift#L171
[A09m]: ../clients/windows/src/Park.App/Views/ReverseImageSearchView.cs
[A09l]: ../clients/linux/src/ui/sites/reverse.rs#L142
[A09w]: ../clients/web/apps/web/src/reverse-history.tsx#L12
[A10a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineDetail.kt
[A10i]: ../clients/apple/App/SourceDirectory.swift
[A10m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L300
[A10l]: ../clients/linux/src/ui/browse.rs
[A10w]: ../clients/web/apps/web/src/pages/work-page.tsx
[A11a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailComments.kt#L199
[A11i]: ../clients/apple/App/SourceDirectory.swift#L2677
[A11m]: ../clients/windows/src/Park.App/Views/WorkDetailSection.cs#L39
[A11l]: ../clients/linux/src/ui/browse/comments.rs
[A11w]: ../clients/web/apps/web/src/content-controls.tsx#L257
[A12a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MediaAlbum.kt
[A12i]: ../clients/apple/App/SiteAlbumPage.swift
[A12m]: ../clients/windows/src/Park.App/Views/AlbumViews.cs
[A12l]: ../clients/linux/src/ui/browse/community.rs#L156
[A12w]: ../clients/web/apps/web/src/pages/album-page.tsx
[B01a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteInstallDialogs.kt
[B01i]: ../clients/apple/App/SourceDirectory.swift#L523
[B01m]: ../clients/windows/src/Park.App/Views/RepositoryActions.cs#L155
[B01l]: ../clients/linux/src/ui/sites/maintenance.rs#L223
[B01w]: ../clients/web/apps/web/src/source-packages-controls.tsx
[B02a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BatchSites.kt
[B02i]: ../clients/apple/App/SourceDirectory.swift
[B02m]: ../clients/windows/src/Park.App/Views/RepositoryActions.cs#L180
[B02l]: ../clients/linux/src/ui/sites/maintenance.rs#L26
[B02w]: ../clients/web/apps/web/src/pages/source-page.tsx#L1444
[B03a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteOrderPage.kt#L156
[B03i]: ../clients/apple/App/SourceDirectory.swift#L484
[B03m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L847
[B03l]: ../clients/linux/src/ui/sites/maintenance.rs
[B03w]: ../clients/web/apps/web/src/home-preferences.tsx#L83
[B04a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SourceOptions.kt#L151
[B04i]: ../clients/apple/App/SiteSettingsPage.swift#L86
[B04m]: ../clients/windows/src/Park.App/Views/SiteAccountDialog.cs
[B04l]: ../clients/linux/src/ui/site_settings.rs#L267
[B04w]: ../clients/web/apps/web/src/source-login-controls.tsx
[B05a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BrowserConfirmation.kt
[B05i]: ../clients/apple/App/SiteConfirmation.swift#L278
[B05m]: ../clients/windows/src/Park.App/Views/SiteReview.cs
[B05l]: ../clients/linux/src/browser/site.rs
[B05w]: ../clients/web/apps/web/src/main.tsx
[B06a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteInteractions.kt
[B06i]: ../clients/apple/App/HistoryShelf.swift#L133
[B06m]: ../clients/windows/src/Park.App/Views/SiteInteractionDialog.cs#L37
[B06l]: ../clients/linux/src/ui/extras.rs#L221
[B06w]: ../clients/web/apps/web/src/content-controls.tsx#L272
[B07a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BlockSettings.kt
[B07i]: ../clients/apple/App/ContentRulePage.swift
[B07m]: ../clients/windows/src/Park.App/Views/DetailTagMenu.cs#L90
[B07l]: ../clients/linux/src/settings.rs#L328
[B07w]: ../clients/web/apps/web/src/block-preferences.tsx
[B08a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BlockSettings.kt#L55
[B08i]: ../clients/apple/App/ContentRulePage.swift#L96
[B08m]: ../clients/windows/src/Park.App/Controls/WorkCardBuilder.cs#L587
[B08l]: ../clients/linux/src/ui/mod.rs#L678
[B08w]: ../clients/web/apps/web/src/block-preferences.tsx#L132
[B09a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BlockSettings.kt#L154
[B09i]: ../clients/apple/App/ContentRulePage.swift#L61
[B09m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L1225
[B09l]: ../clients/linux/src/settings.rs#L328
[B09w]: ../clients/web/apps/web/src/block-preferences.tsx#L170
[B10a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt#L955
[B10i]: ../clients/apple/App/SourceDirectory.swift#L957
[B10m]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs#L649
[B10l]: ../clients/linux/src/ui/browse.rs#L447
[B10w]: ../clients/web/apps/web/src/shared/work-card.tsx#L314
[B11a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt#L583
[B11i]: ../clients/apple/App/AggregateSearchPage.swift#L129
[B11m]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs#L649
[B11l]: ../clients/linux/src/ui/browse.rs#L447
[B11w]: ../clients/web/apps/web/src/settings-page.tsx#L739
[C01a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/CategoryManager.kt
[C01i]: ../clients/apple/App/FavoriteShelf.swift
[C01m]: ../clients/windows/src/Park.App/Views/CategoryManagerDialog.cs
[C01l]: ../clients/linux/src/ui/categories.rs
[C01w]: ../clients/web/apps/web/src/collection-controls.tsx
[C02a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HistoryPage.kt#L118
[C02i]: ../clients/apple/App/HistoryShelf.swift#L484
[C02m]: ../clients/windows/src/Park.App/Views/FavoriteShelfView.cs#L175
[C02l]: ../clients/linux/src/ui/mod.rs#L1617
[C02w]: ../clients/web/apps/web/src/pages/library-page.tsx#L317
[C03a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FavoriteMigration.kt#L116
[C03i]: ../clients/apple/App/FavoriteShelf.swift#L140
[C03m]: ../clients/windows/src/Park.App/Views/FavoriteShelfView.cs#L265
[C03l]: ../clients/linux/src/ui/collections.rs
[C03w]: ../clients/web/apps/web/src/library-migration.tsx#L150
[C04a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LibraryUpdates.kt#L89
[C04i]: ../clients/apple/App/FavoriteUpdatesPage.swift#L73
[C04m]: ../clients/windows/src/Park.App/Views/FavoriteShelfView.cs#L100
[C04l]: ../clients/linux/src/ui/collections.rs#L460
[C04w]: ../clients/web/apps/web/src/pages/library-page.tsx#L430
[C05a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt#L236
[C05i]: ../clients/apple/App/FavoriteUpdatesPage.swift#L114
[C05m]: ../clients/windows/src/Park.App/Views/FavoriteShelfView.cs#L107
[C05l]: ../clients/linux/src/ui/collections.rs#L485
[C05w]: ../clients/web/apps/web/src/settings-page.tsx#L590
[C06a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SubscriptionEditor.kt
[C06i]: ../clients/apple/App/SubscriptionPage.swift
[C06m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L222
[C06l]: ../clients/linux/src/ui/collections.rs#L255
[C06w]: ../clients/web/apps/web/src/subscriptions-page.tsx
[C07a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/UpdateWork.kt#L52
[C07i]: ../clients/apple/App/SubscriptionScheduler.swift
[C07m]: ../clients/windows/src/Park.App/Services/SubscriptionChecks.cs#L95
[C07l]: ../clients/linux/src/ui/collections.rs#L351
[C07w]: ../clients/web/apps/web/src/settings-page.tsx#L723
[C08a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AuthorPlaylistPages.kt#L199
[C08i]: ../clients/apple/App/FavoriteShelf.swift#L818
[C08m]: ../clients/windows/src/Park.App/Views/AuthorPlaylistViews.cs#L54
[C08l]: ../clients/linux/src/ui/collections.rs
[C08w]: ../clients/web/apps/web/src/author-playlists.tsx
[D01a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicOptions.kt#L150
[D01i]: ../clients/apple/App/ReaderAppearance.swift#L260
[D01m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L682
[D01l]: ../clients/linux/src/ui/reader.rs#L290
[D01w]: ../clients/web/apps/web/src/image-reader-layout.tsx#L389
[D02a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicOptions.kt#L155
[D02i]: ../clients/apple/App/ReaderAppearance.swift#L269
[D02m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L931
[D02l]: ../clients/linux/src/ui/reader.rs#L290
[D02w]: ../clients/web/apps/web/src/image-reader-layout.tsx#L416
[D03a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ChapterReader.kt#L309
[D03i]: ../clients/apple/App/ReaderAppearance.swift
[D03m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs
[D03l]: ../clients/linux/src/ui/reader.rs
[D03w]: ../clients/web/apps/web/src/image-reader-layout.tsx
[D04a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt#L307
[D04i]: ../clients/apple/App/NovelReader.swift#L458
[D04m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L1621
[D04l]: ../clients/linux/src/ui/reader/text/tools.rs#L59
[D04w]: ../clients/web/apps/web/src/novel-reader.tsx#L731
[D05a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelSpeech.kt#L46
[D05i]: ../clients/apple/App/NovelReader.swift#L157
[D05m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L1693
[D05l]: ../clients/linux/src/ui/reader/text.rs#L161
[D05w]: ../clients/web/apps/web/src/novel-reader.tsx#L583
[D06a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt#L743
[D06i]: ../clients/apple/App/NovelReader.swift#L470
[D06m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L1692
[D06l]: ../clients/linux/src/ui/reader/text.rs#L161
[D06w]: ../clients/web/apps/web/src/novel-reader.tsx#L695
[D07a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt#L351
[D07i]: ../clients/apple/App/NovelReader.swift#L474
[D07m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L1496
[D07l]: ../clients/linux/src/ui/reader/text.rs
[D07w]: ../clients/web/apps/web/src/novel-reader.tsx#L727
[D08a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ChapterTranslation.kt#L18
[D08i]: ../clients/apple/App/NovelReader.swift#L290
[D08m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L1720
[D08l]: ../clients/linux/src/ui/reader/text/tools.rs#L90
[D08w]: ../clients/web/apps/web/src/novel-reader.tsx#L687
[D09a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DictionaryManager.kt
[D09i]: ../clients/apple/App/AppleTagPacks.swift
[D09m]: ../clients/windows/src/Park.App/Views/DictionarySettings.cs
[D09l]: ../clients/linux/src/settings.rs
[D09w]: ../clients/web/apps/web/src/tag-repository-controls.tsx
[D10a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Translation.kt#L158
[D10i]: ../clients/apple/App/ContentTranslation.swift#L30
[D10m]: ../clients/windows/src/Park.App/Views/DiscoveryTitles.cs#L40
[D10l]: ../clients/linux/src/ui/sites/home.rs
[D10w]: ../clients/web/apps/web/src/pages/discover-page.tsx#L407
[E01a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoReader.kt
[E01i]: ../clients/apple/App/MovieReader.swift
[E01m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L1759
[E01l]: ../clients/linux/src/media/player.rs#L403
[E01w]: ../clients/web/apps/web/src/pages/reader-page.tsx
[E02a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoControls.kt#L84
[E02i]: ../clients/apple/App/MovieReader.swift
[E02m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L1859
[E02l]: ../clients/linux/src/media/player.rs#L515
[E02w]: ../clients/web/apps/web/src/pages/reader-page.tsx#L560
[E03a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt#L948
[E03i]: ../clients/apple/App/SourceDirectory.swift#L1098
[E03m]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs#L649
[E03l]: ../clients/linux/src/ui/browse.rs#L447
[E03w]: ../clients/web/apps/web/src/pages/source-page.tsx#L511
[E04a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt#L949
[E04i]: ../clients/apple/App/SourceDirectory.swift#L1104
[E04m]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs#L649
[E04l]: ../clients/linux/src/ui/browse.rs#L447
[E04w]: ../clients/web/apps/web/src/pages/source-page.tsx#L511
[E05a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoiceDirectory.kt
[E05i]: ../clients/apple/App/VoiceDirectoryPage.swift
[E05m]: ../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs#L69
[E05l]: ../clients/linux/src/media/voice.rs#L147
[E05w]: ../clients/web/apps/web/src/pages/work-page.tsx#L535
[E06a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoiceDirectory.kt#L142
[E06i]: ../clients/apple/App/VoiceDirectoryPage.swift#L220
[E06m]: ../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs#L69
[E06l]: ../clients/linux/src/media/voice.rs#L424
[E06w]: ../clients/web/apps/web/src/pages/work-page.tsx#L535
[E07a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoicePlayer.kt
[E07i]: ../clients/apple/App/VoiceDirectoryPage.swift#L92
[E07m]: ../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs#L75
[E07l]: ../clients/linux/src/media/voice.rs#L40
[E07w]: ../clients/web/apps/web/src/pages/reader-page.tsx#L857
[E08a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoicePlayer.kt#L263
[E08i]: ../clients/apple/App/VoiceDirectoryPage.swift#L75
[E08m]: ../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs#L69
[E08l]: ../clients/linux/src/media/voice.rs#L226
[E08w]: ../clients/web/apps/web/src/pages/reader-page.tsx#L879
[E09a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoicePlaybackService.kt
[E09i]: ../clients/apple/App/MovieReader.swift#L1132
[E09m]: ../clients/windows/src/Park.App/Services/DesktopAudio.cs
[E09l]: ../clients/linux/src/media/mpris.rs
[E09w]: ../clients/web/apps/web/src/media-session.ts
[E10a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LiveChat.kt
[E10i]: ../clients/apple/App/MovieReader.swift#L733
[E10m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L1941
[E10l]: ../clients/linux/src/media/live.rs#L64
[E10w]: ../clients/web/apps/web/src/live-chat.tsx
[E11a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LivePlayer.kt#L38
[E11i]: ../clients/apple/App/BroadcastRecordings.swift
[E11m]: ../clients/windows/src/Park.App/Views/RecordingShelf.cs
[E11l]: ../clients/linux/src/media/player.rs
[E11w]: ../clients/web/apps/web/src/recording-controls.tsx
[F01a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt#L769
[F01i]: ../clients/apple/App/DownloadQueue.swift#L441
[F01m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L68
[F01l]: ../clients/linux/src/media/downloads/actions.rs#L20
[F01w]: ../clients/web/apps/web/src/pages/downloads-page.tsx#L296
[F02a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt#L459
[F02i]: ../clients/apple/App/DownloadQueue.swift#L343
[F02m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L90
[F02l]: ../clients/linux/src/media/downloads/actions.rs#L31
[F02w]: ../clients/web/apps/web/src/runtime-settings.tsx
[F03a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ChapterReader.kt
[F03i]: ../clients/apple/App/DownloadQueue.swift
[F03m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L604
[F03l]: ../clients/linux/src/media/downloads.rs#L517
[F03w]: ../clients/web/apps/web/src/data-controls.tsx#L94
[F04a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt#L546
[F04i]: ../clients/apple/App/ParkApp.swift#L1167
[F04m]: ../clients/windows/src/Park.App/Views/ChapterDirectory.cs#L71
[F04l]: ../clients/linux/src/media/downloads.rs#L515
[F04w]: ../clients/web/apps/web/src/data-controls.tsx#L435
[F05a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoiceDirectory.kt#L137
[F05i]: ../clients/apple/App/BundleReaderPage.swift
[F05m]: ../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs#L69
[F05l]: ../clients/linux/src/media/voice.rs#L300
[F05w]: ../clients/web/apps/web/src/data-controls.tsx#L201
[F06a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BundleReader.kt
[F06i]: ../clients/apple/App/BundleReaderPage.swift
[F06m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L235
[F06l]: ../clients/linux/src/media/voice.rs#L702
[F06w]: ../clients/web/apps/web/src/data-controls.tsx#L415
[F07a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DownloadTaskMenu.kt
[F07i]: ../clients/apple/App/DownloadQueue.swift
[F07m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L276
[F07l]: ../clients/linux/src/media/downloads.rs#L494
[F07w]: ../clients/web/apps/web/src/data-controls.tsx#L210
[F08a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DownloadTaskMenu.kt#L252
[F08i]: ../clients/apple/Sources/ParkCore/Downloads.swift#L303
[F08m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L276
[F08l]: ../clients/linux/src/media/downloads.rs
[F08w]: ../clients/web/apps/web/src/pages/downloads-page.tsx
[F09a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicImport.kt
[F09i]: ../clients/apple/App/DownloadQueue.swift#L339
[F09m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L117
[F09l]: ../clients/linux/src/ui/collections/files.rs
[F09w]: ../clients/web/apps/web/src/data-controls.tsx#L860
[F10a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicExports.kt
[F10i]: ../clients/apple/App/DownloadQueue.swift#L907
[F10m]: ../clients/windows/src/Park.App/Views/ComicExportControls.cs
[F10l]: ../clients/linux/src/media/downloads/actions.rs#L328
[F10w]: ../clients/web/apps/web/src/data-controls.tsx#L827
[F11a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FolderLibrary.kt#L143
[F11i]: ../clients/apple/App/DownloadQueue.swift#L339
[F11m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L117
[F11l]: ../clients/linux/src/ui/folders.rs#L68
[F11w]: ../clients/web/apps/web/src/pages/downloads-page.tsx#L289
[F12a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/StoragePage.kt#L103
[F12i]: ../clients/apple/App/DownloadQueue.swift#L114
[F12m]: ../clients/windows/src/Park.App/Views/StorageSettings.cs#L39
[F12l]: ../clients/linux/src/media/downloads/actions.rs#L38
[F12w]: ../clients/web/apps/web/src/storage-controls.tsx#L56
[F13a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkDownload.kt#L121
[F13i]: ../clients/apple/App/SiteDownload.swift#L60
[F13m]: ../clients/windows/src/Park.App/Views/ChapterDirectory.cs#L71
[F13l]: ../clients/linux/src/ui/browse.rs#L1059
[F13w]: ../clients/web/apps/web/src/pages/work-page.tsx#L168
[G01a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineGame.kt
[G01i]: ../clients/apple/App/SiteGame.swift#L57
[G01m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L138
[G01l]: ../clients/linux/src/ui/extras.rs#L30
[G01w]: ../clients/web/apps/web/src/extended-pages.tsx#L775
[G02a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineGame.kt#L147
[G02i]: ../clients/apple/Sources/ParkCore/SourceLibrary.swift#L516
[G02m]: ../clients/windows/src/Park.Engine/Sources/SourceManager.cs#L1319
[G02l]: ../clients/linux/src/browser/game.rs#L105
[G02w]: ../clients/web/apps/api/src/game-sessions.ts#L133
[G03a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineGame.kt#L244
[G03i]: ../clients/apple/App/SiteGame.swift#L30
[G03m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L138
[G03l]: ../clients/linux/src/browser/game.rs#L75
[G03w]: ../clients/web/apps/web/src/extended-pages.tsx#L775
[G04a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineGame.kt#L246
[G04i]: ../clients/apple/App/GameSaveMenu.swift
[G04m]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs#L138
[G04l]: ../clients/linux/src/browser/game.rs#L75
[G04w]: ../clients/web/apps/web/src/extended-pages.tsx#L1142
[G05a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/GameResources.kt
[G05i]: ../clients/apple/App/GameResources.swift
[G05m]: ../clients/windows/src/Park.App/Views/GameResourceView.cs
[G05l]: ../clients/linux/src/ui/extras.rs#L137
[G05w]: ../clients/web/apps/web/src/pages/game-download-list.tsx
[G06a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernBooks.kt
[G06i]: ../clients/apple/App/TavernLibraryPage.swift
[G06m]: ../clients/windows/src/Park.App/Views/TavernCatalogView.cs
[G06l]: ../clients/linux/src/ui/tavern.rs#L10
[G06w]: ../clients/web/apps/web/src/tavern-editor.tsx
[G07a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt#L276
[G07i]: ../clients/apple/App/TavernSessionsPage.swift#L190
[G07m]: ../clients/windows/src/Park.App/Views/TavernSessionView.cs#L107
[G07l]: ../clients/linux/src/ui/tavern.rs#L438
[G07w]: ../clients/web/apps/web/src/tavern-chat.tsx#L564
[G08a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt#L329
[G08i]: ../clients/apple/App/TavernSessionsPage.swift#L21
[G08m]: ../clients/windows/src/Park.App/Views/TavernSessionView.cs#L91
[G08l]: ../clients/linux/src/ui/tavern.rs#L456
[G08w]: ../clients/web/apps/web/src/tavern-chat.tsx#L281
[G09a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt#L270
[G09i]: ../clients/apple/App/TavernSessionsPage.swift#L85
[G09m]: ../clients/windows/src/Park.App/Views/TavernSessionView.cs
[G09l]: ../clients/linux/src/ui/tavern.rs
[G09w]: ../clients/web/apps/web/src/tavern-chat.tsx#L758
[G10a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernLibrary.kt#L353
[G10i]: ../clients/apple/App/TavernLibraryPage.swift#L280
[G10m]: ../clients/windows/src/Park.App/Views/TavernLoreEditorView.cs
[G10l]: ../clients/linux/src/ui/tavern.rs#L316
[G10w]: ../clients/web/apps/web/src/tavern-editor.tsx#L393
[G11a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt#L269
[G11i]: ../clients/apple/App/TavernSessionsPage.swift#L347
[G11m]: ../clients/windows/src/Park.App/Views/TavernSessionView.cs#L80
[G11l]: ../clients/linux/src/ui/tavern.rs#L379
[G11w]: ../clients/web/apps/web/src/tavern-chat.tsx#L679
[H01a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnboardingSetup.kt
[H01i]: ../clients/apple/App/ParkApp.swift#L231
[H01m]: ../clients/windows/src/Park.App/Views/OnboardingView.cs
[H01l]: ../clients/linux/src/app/onboarding.rs
[H01w]: ../clients/web/apps/web/src/main.tsx#L176
[H02a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MainActivity.kt
[H02i]: ../clients/apple/App/ParkApp.swift#L129
[H02m]: ../clients/windows/src/Park.App/Shell/MainWindow.cs#L111
[H02l]: ../clients/linux/src/settings.rs#L277
[H02w]: ../clients/web/apps/web/src/app-lock.tsx
[H03a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MainActivity.kt
[H03i]: ../clients/apple/App/ParkApp.swift
[H03m]: ../clients/windows/src/Park.App/Shell/MainWindow.cs#L88
[H03l]: ../clients/linux/src/settings.rs#L265
[H03w]: ../clients/web/apps/web/src/main.tsx
[H04a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailOverview.kt#L65
[H04i]: ../clients/apple/App/ParkDesignSystem.swift#L396
[H04m]: ../clients/windows/src/Park.App/Controls/WorkCardBuilder.cs#L95
[H04l]: ../clients/linux/src/settings.rs#L269
[H04w]: ../clients/web/apps/web/src/cover-image.tsx#L67
[H05a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MainActivity.kt#L696
[H05i]: ../clients/apple/App/ParkApp.swift
[H05m]: ../clients/windows/src/Park.App/Interop/NativeWindowHelper.cs#L18
[H05l]: ../clients/linux/src/settings.rs
[H05w]: ../clients/web/apps/web/src/settings-page.tsx
[H06a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HomeShelves.kt#L100
[H06i]: ../clients/apple/App/ParkApp.swift#L2096
[H06m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L1186
[H06l]: ../clients/linux/src/settings.rs#L144
[H06w]: ../clients/web/apps/web/src/preference-fields.tsx
[H07a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt#L567
[H07i]: ../clients/apple/App/ParkApp.swift
[H07m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L1161
[H07l]: ../clients/linux/src/settings.rs
[H07w]: ../clients/web/apps/web/src/settings-page.tsx
[H08a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Backups.kt#L232
[H08i]: ../clients/apple/App/ParkApp.swift#L2903
[H08m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L1328
[H08l]: ../clients/linux/src/settings.rs#L473
[H08w]: ../clients/web/apps/web/src/settings-page.tsx#L842
[H09a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Backups.kt#L165
[H09i]: ../clients/apple/Sources/ParkCore/ProgressSession.swift#L332
[H09m]: ../clients/windows/src/Park.App/Views/LocalBackupCatalog.cs#L60
[H09l]: ../clients/linux/src/app.rs#L368
[H09w]: ../clients/web/apps/web/src/settings-page.tsx#L784
[H10a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Backups.kt
[H10i]: ../clients/apple/Sources/ParkCore/BackupImport.swift
[H10m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L1332
[H10l]: ../clients/linux/src/settings.rs#L572
[H10w]: ../clients/web/apps/web/src/settings-page.tsx#L842
[H11a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RuntimeLogPage.kt
[H11i]: ../clients/apple/App/RuntimeLogPage.swift
[H11m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs#L1468
[H11l]: ../clients/linux/src/diagnostics.rs#L393
[H11w]: ../clients/web/apps/web/src/pages/logs-and-licenses.tsx
[H12a]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ClientUpdates.kt
[H12i]: ../clients/apple/App/ParkApp.swift
[H12m]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs
[H12l]: ../clients/linux/src/settings.rs
[H12w]: ../clients/web/apps/web/src/settings-page.tsx
