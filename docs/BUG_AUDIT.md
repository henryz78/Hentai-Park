# HentaiPark 全平台缺陷审查

2026-12-27 · v0.18.5 · 复核基线 `80728246`

本次覆盖 Android 手机和平板、iPhone、iPad、macOS、Windows、Linux、Web 前后端及共享 Rust 核心。审查发现的 **14 项均已修改代码**。下表列出修复后的结果与验证范围，后文保留修复前的复现条件、证据和验收标准。基线行号用于定位原问题，修改后可能有偏移。

## 修复与复测

| 编号 | 改动与结果 | 验证范围 |
| --- | --- | --- |
| 01、02 | 公共备份以秒传递播放位置和时长，小说正文偏移映射到原生位置，章节保留媒体类型。视频 90 秒、时长 600 秒、小说位置 1250 双向保持一致。无收藏、无历史的小说章节也恢复到 1250。 | Web 编解码、Rust 原生导入导出、临时 SQLite。另测[旧版 Web 归档转换](../native/park-storage/src/backup/import.rs#L23)。 |
| 03、04 | 标题保留数字间的分隔符，带卷号的标题不再仅凭数字回退。Web 优先匹配唯一标题，同一目标不重复使用，进度按时间整组迁移。错误配对均保留原收藏。 | Rust 与 Web 实际数据库写入，覆盖小数、卷号、同名、时间相同、缺失时间、较新未读和较新源进度。 |
| 05 | 双栏按像素速度和每栏高度累计翻页，进入最后一组只保存起点，读到末尾再标已读。 | 提取 C# 分支模拟 5 组双页，速度 10 和 100 分别经过 6000 和 600 次计时回调到达末尾。另测手动翻页和长段溢出。Windows Release 编译通过，未操作 WinUI。 |
| 06、11、14 | 重生成断流保留原答和旧候选，片段作为未完成候选。保存失败保留内存内容，阻止继续生成和直接离开，提供重试。正常续写清除旧超限状态。 | 模拟首段前后断流、正常生成、续写、写入失败及重试。重试提交成功、历史列表刷新失败时不会再发一次保存请求。未实测浏览器返回手势。 |
| 07 | 自动备份轮换排除刚写入的归档。 | 模拟时钟回拨、只保留一份，验证最后留下的文件与成功记录一致。 |
| 08、09、13 | 平板设置切换和返回复用草稿离开确认，更新检查识别分栏关于页，许可证子页支持逐层返回。 | Android x86_64 核心与 Kotlin 编译、源码路径核对，未在平板操作。 |
| 10 | [历史列表](../clients/apple/App/HistoryShelf.swift#L427)区分单条、批量和清空的确认范围。单条只核对该记录，搜索不改变清空范围。 | SwiftUI 源码核对。本机无 Xcode，未编译或实测 Apple 端。 |
| 12 | [原生启动恢复](../native/park-ffi/src/offline.rs#L205)和 [Windows 队列](../clients/windows/src/Park.Library/DownloadCoordinator.cs#L188)按任务创建时间和已提交范围重试，Linux、Windows 失败后可单独重试。 | 用隔离目录模拟卷离线、恢复挂载和重复打开真实 Rust 书库。整项删除完成，部分删除仅移除指定章节，异常范围与无关任务保留。过期任务标识被拒绝。未在四端分别强制终止进程。 |

修复后重新运行 Rust 工作区测试，51 项通过。Windows Release、Android Debug Kotlin、Web 结构和类型检查、八语言及官方源离线校验均通过。复现与验证只用演示数据。

**既有数据边界**　新 Web 归档使用 `webLibraryVersion: 2`。原生端仅对能识别的未标记旧 Web 归档转换毫秒并读取内嵌正文位置。原生旧备份若没有任何作品类型信息，无法可靠区分漫画页码与小说偏移。没有批量改写既有数据库、已导入的错误进度或已经删除的内容。

## 修复前的审查记录

## 结果概览

P1 表示可能误写进度、丢失内容或使最新备份失效。P2 表示主要操作失败、未保存内容丢失或恢复受阻。P3 表示局部导航或状态提示错误。优先级按后果评级，触发条件和证据另列。

| 编号 | 优先级 | 范围 | 问题 | 证据 |
| --- | --- | --- | --- | --- |
| 01 | P1 | Web 与原生端 | 备份转换使视频进度和时长相差 1,000 倍 | 数据库复现 |
| 02 | P1 | Web 与原生端 | 小说正文位置在跨端备份中丢失 | 数据库复现 |
| 03 | P1 | 所有端 | 换源误配小数章节或卷号，还会取消原收藏 | 数据库复现 |
| 04 | P1 | Web | 换源用旧进度覆盖较新的未读状态 | 数据库复现 |
| 05 | P1 | Windows | 双栏自动滚动每次计时都翻页，提前写入已读 | 逻辑复现 |
| 06 | P1 | Web | 重生成中断后，残缺回复取代原回复和候选 | 逻辑复现 |
| 07 | P1 | Web | 时钟回拨后可能清掉刚写的自动备份，仍报告成功 | 逻辑复现 |
| 08 | P2 | Android 平板 | 切换设置项会直接丢弃未保存的 AI 配置 | 源码确认 |
| 09 | P2 | Android 平板 | 关于页手动检查更新可能始终没有结果 | 源码确认 |
| 10 | P2 | Apple 共用列表 | 多条历史时无法滑动删除单条记录 | 源码确认 |
| 11 | P2 | Web | 会话保存失败后仍允许继续生成 | 逻辑复现 |
| 12 | P2 | 原生端 | 删除下载中断后可能长期停在待删除状态 | 待实机验证 |
| 13 | P3 | Android 平板 | 许可证正文缺少返回列表的路径 | 源码确认 |
| 14 | P3 | Web | 正常续写后仍显示达到输出上限 | 逻辑复现 |

数据库复现使用临时 SQLite 和演示数据。逻辑复现执行了提取出的产品代码，替换界面、计时、流式服务或文件系统等依赖。源码确认表示已跟踪入口、条件分支及结果，未在设备上操作。第 12 项还需故障注入确认重启行为。

## P1 数据正确性与内容保留

### 01　播放时间单位在跨端转换时出错

在 Web 备份编码器中写入播放 90 秒、总长 600 秒的视频，用 Rust `Import::read` 和 `merge` 导入空库。原生章节得到 90,000 和 600,000，历史位置也为 90,000。把原生库设回 90 和 600，用 Rust 写出再经 Web 导入空库，得到 0.09 和 0.6。Web 自己回读同一份 Web 归档能保留原值，因为它优先使用内嵌的 `webBackup`。

[Web 转换](../clients/web/apps/api/src/backup.ts#L712)在 712–713、741 行乘 1,000，在 928、946、973–974 行除以 1,000。[原生进度](../native/park-storage/src/progress.rs#L16)以秒计，[归档](../native/park-storage/src/backup/encode.rs#L21)和[合并](../native/park-storage/src/backup/library.rs#L68)直接读写这些值。[Web 历史写入](../native/park-storage/src/web/history.rs#L124)同样使用播放器秒数。

**修复与验收**　统一公共分区的秒数约定，单独定义不足一秒的取整策略。双向测试章节、历史和时长。保留毫秒时间戳的原单位。旧文件按可确认的来源处理，避免对既有库批量猜测换算。

### 02　小说位置没有在正文偏移和原生页字段之间转换

Web 小说的 `text_offset=1250` 导入原生后，`last_page=0`。原生小说的 `last_page=1250`、`page_count=4001` 导入 Web 后，`page_progress=1250`，但 `text_offset=NULL`。Web 阅读器读取后者，重新打开会从头开始。Web 回读自己的归档保留 1250。

[Web 导出与导入](../clients/web/apps/api/src/backup.ts#L699)只从普通页码生成 `lastPage`，第 930、975 行把正文位置设为空。[Web 阅读器](../clients/web/apps/web/src/pages/reader-page.tsx#L1203)保存 `textOffset`，[Android 阅读器](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt#L362)用页索引保存正文位置。

**修复与验收**　按作品类型映射正文位置，核对各端字符单位和段落分隔符。用含表情、换行的小说验证首段、中段和章末，比较恢复后首个可见字符。漫画页码应保持不变。

### 03　换源把不同章节视为同一章

选择复制进度并移除原收藏。每侧各一章，原章停在第 8 页，目标无进度。以下错误配对均写入第 8 页并返回 `removed=true`，原作品被取消收藏，原章节记录仍在。对照组「第1话」迁到「第3话」保留了原收藏。

| 实现 | 原章节 | 目标章节 | 误配原因 |
| --- | --- | --- | --- |
| Rust、Web | 第1.5话 | 第15话 | 去标点时抹掉小数点 |
| Rust | 第1卷 第2话 | 第2卷 第2话 | 回退匹配仅比较话数 |
| Web | 第1卷 第2话 | 第1卷 第8话 | 回退匹配取标题中第一个数字 |

[原生匹配](../native/park-storage/src/library/migration.rs#L82)和[Web 匹配](../clients/web/apps/api/src/index.ts#L76)均存在问题。[原生提交](../native/park-storage/src/library/migration.rs#L238)和[Web 提交](../clients/web/apps/api/src/index.ts#L142)根据未匹配数决定是否取消收藏。四个原生客户端经[共享入口](../native/park-ffi/src/categories.rs#L145)执行迁移。

**修复与验收**　保留小数点，分开解析卷号和章号，明确冲突时拒绝回退匹配。目标章节只能被使用一次。上表三组均应保留原收藏且目标不写进度，另加同名同卷、重复标题和不完整目录用例。

### 04　Web 换源会把旧进度标成最新进度

原站 1 月 1 日已读到第 8 页，目标站 1 月 2 日未读且位置为第 2 页。换源后目标变成已读、第 8 页，时间仍为 1 月 2 日。[合并逻辑](../clients/web/apps/api/src/index.ts#L121)分别取最大页码、最大播放位置、最大正文偏移，任一侧已读就写已读。时间单独取新值。开启[读完后删除](../clients/web/apps/api/src/maintenance.ts#L32)时，这个错误状态还可能使下载进入清理队列，未执行真实删除。

**修复与验收**　进度和已读状态按有效操作时间一起选取。补测目标主动标为未读、回看较早位置、相同时间和缺少时间四种场景，同时断言下载清理队列不受误触发。

### 05　Windows 双栏小说自动滚动会迅速翻至章末

[阅读页](../clients/windows/src/Park.App/Views/NovelReaderView.cs#L189)每 100 毫秒按速度传入滚动像素。[双栏分支](../clients/windows/src/Park.App/Controls/NovelTextView.cs#L302)直接执行 `TurnPage(1)`，进入最后一组双页便保存全文长度。[保存回调](../clients/windows/src/Park.App/Views/NovelReaderView.cs#L244)据此写入已读。

用 C# 执行实际翻页分支，为排版结果提供 5 组双页、正文长度 10,000。速度 10 和 100 都在第 4 次回调写入 10,000，按定时间隔约 0.4 秒。未测真实 WinUI 帧耗时。

**修复与验收**　双栏应按可读时长推进或禁用自动滚动，含超长段落时先处理栏内滚动。进入最后一组时保存可见位置，真正到末尾才写已读。验证两种速度、单组双页及超长末段。

### 06　Web 重生成中断会覆盖原回复

在已有一条候选的回复上点重新生成。模拟收到一段文字后断流，界面状态只剩该片段，标记为 `complete`，原回复和候选均不在当前消息内。未收到文字就断流时原回复能恢复。中断当下没有自动覆盖数据库，之后手动保存或成功发送下一轮可能把错误状态写入历史。

[生成处理](../clients/web/apps/web/src/tavern-chat.tsx#L328)先去掉原回复，收到增量就替换显示，仅成功时追加原候选。第 389 行仅在没有增量时恢复。[手动保存](../clients/web/apps/web/src/tavern-chat.tsx#L740)使用当前消息。

**修复与验收**　生成过程中单独保留原消息和候选。断流、取消或模型错误后恢复原回复，片段另标未完成。分别测试首段前后取消和保存后重开。

### 07　Web 自动备份在时钟回拨后可能立即删除新文件

设置只保留 1 份，已有文件时间戳 1800000000000，模拟时钟回到 1799999000000。执行一次 [Maintenance](../clients/web/apps/api/src/maintenance.ts#L24)，内存文件列表只留下旧文件，维护记录却标记新文件生成成功。测试替换了时钟、文件和加密读写，执行了实际调度与轮换逻辑，没有接触用户备份。

第 28 行允许未来时间戳触发备份，第 50–52 行把刚写入的文件也纳入文件名倒序淘汰。校准系统时间或恢复带未来时间的目录时可能触发。

**修复与验收**　先排除本次成功写入的文件，旧文件只保留剩余名额。可参考[原生轮换](../native/park-storage/src/backup/archive.rs#L436)。模拟时间回拨和连续执行，确认成功记录指向可读取的文件。

## P2 操作与恢复

### 08　Android 平板切换设置项会丢弃 AI 配置草稿

以下 Android 分栏问题均以屏幕宽度至少 840 dp、最小宽度至少 600 dp 为前提。在「AI 服务设置」修改模型名或提示词，不保存，改选左侧其他项再返回。原输入随组合销毁，用户看不到放弃修改的确认框。

[平板设置容器](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt#L865)直接切换 `tabletSettingsSection`，用它作为子树的键。[AI 设置](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernCreation.kt#L63)用局部状态跟踪修改，嵌入时禁用了调用 `goBack` 的返回处理。

**修复与验收**　让左栏切换、系统返回和切换主标签共用离开确认。选择继续编辑后各字段应原样保留。用演示值测试，无需保存真实密钥。

### 09　Android 平板关于页检查更新后没有结果

在平板设置右栏打开「关于」，点击「检查软件更新」。[按钮](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt#L461)会发起请求，但[页面可见性](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt#L253)只检查手机使用的 `settings`。右栏选择只更新 `tabletSettingsSection`。当插件页也未打开时，[结果判断](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ClientUpdates.kt#L63)会丢弃更新弹窗、已是最新和网络失败提示。

**修复与验收**　按当前标签、布局和右栏选择共同计算关于页可见性。用模拟结果覆盖有更新、无更新、请求失败和请求中离开四种情况。

### 10　Apple 历史列表的单条滑动删除会被整组校验拦截

同一筛选范围内有 A、B 两条历史，在列表模式滑动 A，点移除并确认。[单条入口](../clients/apple/App/HistoryShelf.swift#L551)仅在非多选时出现，将 A 交给 `propose`。[确认处理](../clients/apple/App/HistoryShelf.swift#L594)在非多选时始终拿整个 `scoped` 比较，集合不相等就报错退出，未调用删除。即使搜索后只看到 A，[范围](../clients/apple/App/HistoryShelf.swift#L455)仍包含 B。弹窗标题也会写成清空历史。

**修复与验收**　明确区分单条、批量和清空操作。单条只核验目标身份及当前可操作性。验证删除 A 后 B 和章节已读状态不变，批量与清空仍校验快照。适用于共用该列表且允许滑动操作的 Apple 界面。

### 11　Web 酒馆保存失败后仍可继续生成

模拟生成成功、保存请求失败。[异常处理](../clients/web/apps/web/src/tavern-chat.tsx#L384)只设置提示并把 `busy` 恢复为假。原回复仍在内存中。[输入组件](../clients/web/apps/web/src/tavern-chat.tsx#L716)只接收忙碌和编辑状态，连接正常时可再次生成。用户离开后未保存的部分可能丢失。该结果与[会话保存约定](DEVELOPMENT.md#酒馆会话与文件传输)不符。

**修复与验收**　保存失败后保留最新快照，显示重试，阻止继续生成，离开前提示。注入写入失败后重试一次，确认重开后消息无丢失或重复。另测服务端已保存、刷新列表失败的场景。

### 12　原生下载删除中断后可能不再自动完成

**待验证场景**　在演示目录中，让删除意图提交后、文件处理完成前发生进程中断。重启后不点任何按钮，核查是否重试原章节集合。依据[数据语义](DEVELOPMENT.md#数据语义)，重启后应继续未完成的删除。

[核心删除](../native/park-storage/src/downloads.rs#L391)先提交 `deletingChapters`，再处理文件和数据库。[队列](../native/park-storage/src/downloads/queue.rs#L258)会拒绝这类任务的普通状态切换。抽查的启动路径未发现统一按原范围重放的步骤。

- [Android](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DownloadQueue.kt#L82)和 [Apple](../clients/apple/Sources/ParkCore/Downloads.swift#L335)在调度时跳过待删记录，分别提供[手动重试](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DownloadActions.kt#L163)和[重试按钮](../clients/apple/App/DownloadQueue.swift#L524)。
- [Linux](../clients/linux/src/media/downloads.rs#L130)同样跳过待删任务。[卡片](../clients/linux/src/media/downloads/view.rs#L221)仍按旧状态提供暂停或继续，另一入口是[整项删除](../clients/linux/src/media/downloads.rs#L345)。部分删除失败时应能只重试原范围。
- Windows 的普通漫画任务有 [Cancelling 恢复](../clients/windows/src/Park.Library/DownloadCoordinator.cs#L188)。共享格式的视频、小说和附件则走 [StoredMovie](../clients/windows/src/Park.Library/DownloadCoordinator.cs#L129)，待删时清空下一章，原删除范围没有保存在该模型中。

**修复与验收**　对照整项删除和只删一章两组，记录重启后任务、文件及其他章节是否保留。若不能自动完成，启动时按任务身份及原范围幂等重试，失败时单独显示删除失败，禁止扩大删除范围。

## P3 局部体验

### 13　Android 平板许可证正文无法逐层返回

在右栏依次进入「关于」「开源许可证」和某份许可证。[布局](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt#L103)隐藏嵌入页返回按钮，[许可证页面](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt#L503)又禁用处理层级返回的回调，系统返回由[根导航](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt#L242)接收，会切回首页。

**修复与验收**　只隐藏右栏根页面的返回操作。进入正文后连续返回两次，应回到许可证列表、关于页，并保留列表滚动位置。

### 14　Web 续写正常结束后仍提示达到输出上限

让上一轮回复状态为 `length`，续写返回 `stop`。正文正确追加，消息状态仍是 `length`。[续写分支](../clients/web/apps/web/src/tavern-chat.tsx#L338)复制旧消息，完成时只处理再次超限的分支。[界面](../clients/web/apps/web/src/tavern-chat.tsx#L661)继续提示可续写。

**修复与验收**　按本轮结束原因写回状态。分别验证正常完成、再次超限和用户取消，且保留原候选。

## 初次审查的检查记录与边界

审查起点为 `eaaced60` 加已有工作区修改。期间仓库出现新提交，先到 `1037e34f`，后到 `80728246`。核对了版本变化和上述文件，未执行提交、推送或发布。临时脚本和演示数据在本地被忽略的 `test/park-review/` 中。没有使用真实用户库、账号或会话。

| 检查 | 结果与限制 |
| --- | --- |
| Rust 与 Linux | WSL Ubuntu 执行 `cargo test --locked --profile desktop --workspace`，51 项通过，0 失败。Linux 主程序和 park-storage 自身各运行 0 项单测，另做了本文的数据库探针。未操作 GTK 窗口。 |
| Android | 执行 `:app:compileDebugKotlin --rerun -PparkAbis=x86_64 --offline`，成功，11 条编译警告。该轮在版本号更新前完成，未在手机或平板实测。 |
| Apple | 核对共用 SwiftUI、ParkCore 和 Rust 调用路径。本机没有 Xcode，未编译或运行 iPhone、iPad、macOS 目标。 |
| Windows | `dotnet build clients/windows/src/Park.App/Park.App.csproj -c Release --no-restore` 成功，0 警告、0 错误。双栏验证使用提取的 C# 分支，未运行 WinUI。 |
| Web | `pnpm --dir clients/web verify:structure` 与 `typecheck` 通过。对备份、迁移执行本地 SQLite 验证，流式回复与维护任务采用模拟依赖。未跑浏览器端到端、Docker 或线上部署。 |
| 资源与站点 | `tools/check.ps1` 通过，主应用 2,330 个键、Web 2,270 个键。通过 `tools/publish_sources.mjs` 离线检查 85 个资源、8 个反搜、9 个资料插件，共 102 个。未联网逐站验证。 |

[已有 Android 站点抽测](../tests/site-report.md)记录 75 个通过、5 个部分验证、13 个受限、9 个待复查。待复查的 risu_realm、hentaiasmr、feedmrds、pixibb、pornpics、pornhub、google_lens、gamcore、catalog-fc2 均已更新版本，旧记录不能判定当前版本成败，未计入本报告问题数。

**后续设备回归顺序**　先将 01–04 纳入空库与已有库的双向数据测试，再覆盖 05–07 的计时、断流和时钟回拨。随后做平板分栏、Apple 滑动删除、各端下载中断重启。严格区分预期结果和已实测结果，保留未匹配章节、未保存会话和现有备份。
