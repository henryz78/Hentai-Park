# 修复前的交互复现记录

[回到交互审计](../INTERACTION_AUDIT.md) · [站点与音声](SITES.md) · [任务覆盖](CHECKLIST.md) · [实施与回归](IMPLEMENTATION.md)

0.18.2（100）。首轮 `628656bf`，审计期间主分支更新，补查至 `85eeaea0`。文中“当前”“本轮”均指修复前，链接指向当前文件，链接提示内的行号对应增量复核版本。跨版本运行范围见[增量复核](#增量复核)。建议的改动和验收条件以[主报告](../INTERACTION_AUDIT.md)为准。示例均为本地演示数据，复测时可用等价样本。

## 证据边界

| 形态 | 本轮环境与操作 | 不能据此认定的结论 |
| --- | --- | --- |
| Android 手机 | API 35 x86_64 模拟器，393 × 852 dp、字号 1.0、深色及 360 × 800 dp、字号 1.8、浅色。用触摸事件、界面树和截图复现，另测后台回收再从最近任务恢复 | 大字档复测收藏，未在每档重复全部流程。未覆盖实体机系统手势、TalkBack 语音或厂商后台策略 |
| Android 平板 | 同 API，800 × 1280 dp 转 1280 × 800 dp，字号 1.0、深色。转屏、站内搜索、详情、下载与文件选择。另测 960 × 640 dp、字号 1.4、浅色阿拉伯语的收藏 | 转屏留存不能证明进程重建后恢复正确。未测全部折叠姿态 |
| iPhone、iPad、macOS | 逐段检查共享 SwiftUI、条件编译、窗口状态与 ParkCore 调用 | 当前环境没有 Xcode。三种形态均未编译运行，未测系统弹层、VoiceOver、键盘和分屏实际位置 |
| Windows | x64 Release，隔离桌面中的 WinUI 视图。窗口外框 1440 × 900 和 800 × 720，浅色 100% 应用缩放，深色另测 100% 与 125%。由测试副本调页面入口、自动化调用按钮和设置复选状态，读取可视树与渲染结果 | 未用物理鼠标或 Narrator 测试。未组合验证 150% 系统缩放和 1.5 倍文本 |
| Linux | Ubuntu 26.04，GTK 4.22.4，Xvfb、Openbox、Cairo，1440 × 900、920 × 740 和 750 × 580。另测深色 Sans 16、680 × 530。独立显示内用指针和按键复现 | 不外推到 Wayland、触控、Orca、真实媒体输出和系统文件门户 |
| 手机 Web、桌面 Web | Chromium 159.0.8154.6，320 / 390 × 800 触控模拟、840 / 1366 × 890 桌面。生产前端、本地 API 和临时 SQLite，读取 DOM、焦点、请求与写入结果 | 触控模拟不代表 Safari、软键盘或 PWA。无真实网络延迟与第三方登录。榜单另用 1280 × 860 和 390 × 844 |

运行样本使用当前源码的隔离构建或副本，演示插件代替真实站点。Android、Windows、Linux 使用同一组本地演示源，Web 为演示源提供合成响应。真实插件另做[离线声明核对](SITES.md#102-个插件的分组)。端上结果可以说明宿主如何处理输入和状态，不能证明某个线上站点当前能加载、登录或播放。

## 选择和批量操作

### Android 的收藏与下载

1. 收藏准备 36 部作品。手机在网格长按第一部，再点第二部，标题变为“已选 2”，两侧只有退出和更多。点击更多才看到分类、标为已读、迁移到其他站点、取消收藏。改为列表再试，大字号窄屏同样需要展开。平板选择两部后旋转，数量保留，宽屏直接出现四个动作。**差异来自宽度策略**。[紧凑判断](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LibraryFilters.kt "85eeaea0 · L127")把分类文字与内边距合计至少按 48 dp 算，再加 156 dp 与可用宽度的一半比较。可用宽度小于 408 dp 时必然全部折叠，长翻译还会扩大范围。[普通收藏菜单](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L996")与[下载菜单](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L1027")的显式多选入口也不一致。
2. 仍选两部，打开“全部分类”，新建一个空分类并保存。标题变成“已选 0”，更多里仍能打开“取消收藏 0 部作品？”确认框。取消并切回全部，原两部重新入选。未执行删除。[筛选修改](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LibraryFilters.kt "85eeaea0 · L201")改变显示范围，[收藏取当前结果交集，下载取整个标签页交集](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L455")。[传给标题栏](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L990")的条件只判断是否正在批量处理，[确认框](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L535")直接读取当前数量。后台回收后还会丢失勾选，见[选择语义和恢复](#android-的选择语义和恢复)。
3. 平板空下载页从更多进入“批量选择”。已选 0 时删除不可用，暂停和继续仍展示为可用。返回退出选择。从系统文件选择器导入单个有效演示 CBZ，选中已导入的本地书，点暂停、继续，均停在“已选 1”，书的状态不变。全队列操作也留在选择页。[选中项命令](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L1038")到点击后才按状态过滤，[全队列命令](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L778")事先检查资格，目标还包括游戏任务。不能据此推断按“暂停”已误停其他任务。
4. 保护现有行为。[逐项执行](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L508")会移出成功项，发生异常时可能还有未执行项。重试文案需区分两者。可参考[历史页](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HistoryPage.kt "85eeaea0 · L73")处理退出和空选择。

### Android 的选择语义和恢复

- 在同一手机模拟器先用网格再用列表，分别勾前两部，第三部不选。两种布局都显示“已选 2”。UI Automator 导出的[网格卡片](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L912")有点击和长按，选中与未选中的子树中都未看到 `checkable`、`checked` 或 `selected` 为真。视觉勾号无独立回调，父项状态描述提供阅读信息。[列表](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L1153")能读出前两个 CheckBox 已勾、第三个未勾。这里能证明导出节点差异，仍需 TalkBack 确认实际播报。优先让选择模式中的整张卡片表达可切换、标题和勾选状态，避免内外两个动作反复播读。对照[下载列表](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L1122")。
- 网格勾两部后按 Home，应用进入后台。在专用模拟器用系统活动管理器回收测试包进程，核实进程已退出，再从系统最近任务点回原卡片。缩略图仍是“已选 2”，新进程中书库恢复后为“已选 0”，卡片未勾，更多中四项仍展示。[模式可保存，标识只存在内存](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L130")。通过启动入口另开任务时曾回到发现页。后者不能当成恢复原任务的结果。平板旋转的差异还要考虑[自行处理配置变化](../../../clients/android/app/src/main/AndroidManifest.xml "85eeaea0 · L38")。
- 后续验收将后台短暂切换、原任务重建、新任务、旋转、锁定和恢复时作品已被删除分开。可以重新核实后恢复有效选择，也可以整体退回浏览。绝不能自动重放上一次确认或删除命令。

### Apple 的两种工具区

[卡片](../../../clients/apple/App/FavoriteShelf.swift "85eeaea0 · L297")在选择模式切换勾选，[菜单与辅助操作](../../../clients/apple/App/FavoriteShelf.swift "85eeaea0 · L462")也能进入选择。[ShelfControls](../../../clients/apple/App/FavoriteShelf.swift "85eeaea0 · L620")只操作可见交集，空集禁用动作，保留移除确认与保存失败反馈。但它在 [List 的普通行内](../../../clients/apple/App/ParkApp.swift "85eeaea0 · L934")，内部动作横向滚动且隐藏滚动指示，没有常显已选数量。下载控制区在 List 外。存在从长列表尾部进入选择后找不到动作的风险。复验 iPhone 大字、iPad 分栏收窄、Mac 改窗和键盘进入选择时，分别记录数量、焦点与动作位置。[窗口选择](../../../clients/apple/App/WindowLibrary.swift "85eeaea0 · L170")要按窗口隔离，不能把另一窗口的选择带过来。

以下三组是待执行的用例。用相同的长列表、两个同名作品和一个空分类，分别记录确认前后所选作品的来源和标识。

| 形态 | 从哪个状态开始 | 如何判断 |
| --- | --- | --- |
| iPhone | [紧凑导航](../../../clients/apple/App/ParkApp.swift "85eeaea0 · L603")中从末卡长按和 VoiceOver 操作分别选两项。打开分类再取消。另从详情开始侧滑返回，先中断手势，再完整返回 | 不回列表顶部也能继续操作。取消面板不清选择。中断手势保留详情，完成才返回原项。大字下能知道总数和每个命令的对象 |
| iPad | 在[分栏切换点](../../../clients/apple/App/ParkApp.swift "85eeaea0 · L493")两侧缩放窗口，先选两部收藏，再单独测下载选择。分别手动切分区、从系统订阅通知重入，并在锁定时重复 | [手动切换](../../../clients/apple/App/ParkApp.swift "85eeaea0 · L586")会退出两种选择，[通知路径](../../../clients/apple/App/ParkApp.swift "85eeaea0 · L484")直接指定目的地。验证改宽不误退出，切任务和解锁不带入旧命令。[下载类型和状态](../../../clients/apple/App/DownloadQueue.swift "85eeaea0 · L400")改变要重新核实作用对象 |
| macOS | 双窗口分别展示收藏和另一分区。前窗发起[取消收藏确认](../../../clients/apple/App/FavoriteShelf.swift "85eeaea0 · L813")，后窗修改其中一部的归属或移除它。切换焦点，用[书库菜单与快捷键](../../../clients/apple/App/ParkApp.swift "85eeaea0 · L360")切分区 | [局部刷新](../../../clients/apple/App/WindowLibrary.swift "85eeaea0 · L126")可剔除失效勾选，[执行时](../../../clients/apple/App/FavoriteShelf.swift "85eeaea0 · L895")又读取当前目标。核对提示与实际命令是否一致。目标变化时重新确认，另一窗口不执行该命令，锁定时快捷键不可用 |

### Windows 与 Linux 的具体差异

- Windows 收藏进入批量选择后，原卡片被整列标题复选框替换。选两部也看不到计数。“批量选择”此时又用作动作下拉的占位文字，选动作后还需点“应用”。空选或未选动作时“应用”可点，[处理器直接返回](../../../clients/windows/src/Park.App/Views/FavoriteShelfView.cs "85eeaea0 · L449")。[渲染与勾选](../../../clients/windows/src/Park.App/Views/FavoriteShelfView.cs "85eeaea0 · L227")已按当前目标取交集。对照[历史页删除](../../../clients/windows/src/Park.App/Views/FavoriteShelfView.cs "85eeaea0 · L152")有动态可用性，[局部 Esc 处理](../../../clients/windows/src/Park.App/Views/FavoriteShelfView.cs "85eeaea0 · L56")只接历史，收藏还需检查窗口级按键路由。
- Linux 收藏 36 部，卡片上可改分类，右键有详情、取消收藏、屏蔽、复制标题。[书库网格使用 NoSelection](../../../clients/linux/src/ui/library.rs "85eeaea0 · L110")，[行内操作](../../../clients/linux/src/ui/library.rs "85eeaea0 · L440")按单项设计。这里是批量能力差异。分类页不填名称也可按“新建”，没有可见反馈，[空白直接返回](../../../clients/linux/src/ui/categories.rs "85eeaea0 · L14")。
- Linux 站点管理打开批量操作，六项全选后取消首项，五个子项勾选，“全选”仍打勾。[维护页](../../../clients/linux/src/ui/sites/maintenance.rs "85eeaea0 · L120")将父项变化写到各子项，未反向计算半选，空集点击分类或启停也直接返回。验收需覆盖 0 / 6、1 / 6、5 / 6、6 / 6 以及含禁止卸载项的情况。没有执行卸载。
- Windows 的[批量管理](../../../clients/windows/src/Park.App/Views/RepositoryActions.cs "85eeaea0 · L276")实测从 6 项全选改为 5 项，父项取消打勾，数量为 5 / 6。清零后“确定”仍可用，点后关闭，没有动作。源码中卸载先排除内置项，再展示名单确认。须和[仓库导入](../../../clients/windows/src/Park.App/Views/RepositoryActions.cs "85eeaea0 · L245")分开验收。
- 同一弹窗选“选择分类”，读取下拉候选。17 个具体分区，默认选中第一项，无法选“使用站点默认”。未实际更改分组。[候选](../../../clients/windows/src/Park.App/Views/RepositoryActions.cs "85eeaea0 · L286")取[分区顺序](../../../clients/windows/src/Park.Core/Configuration/AppSettings.cs "85eeaea0 · L693")，[保存](../../../clients/windows/src/Park.Engine/Sources/SourceRepositories.cs "85eeaea0 · L238")给当前站点设置具体覆盖。手选恰好同名的分类也不能表达跟随来源。主页面[重置顺序](../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L953")是另一操作。

### Web 的长列表

临时库内 18 部收藏与 18 条历史。收藏滚到第 17、18 项并勾选，历史滚到第 15 项并勾选。用 `getBoundingClientRect().bottom` 测量[选择工具栏](../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L367")相对视口顶部的位置，单位为 CSS px。负数表示整栏已在视口上方。数值用于复现，不作为回归时的精确坐标要求。

| 视口 | 收藏工具栏下边 | 历史工具栏下边 | 按 Esc |
| --- | ---: | ---: | --- |
| 320 × 800 | -2701 | -1923 | 收藏保留，历史退出 |
| 390 × 800 | -3101 | -1195 | 收藏保留，历史退出 |
| 840 × 890 | -2060 | -1239 | 收藏保留，历史退出 |
| 1366 × 890 | -1295 | -1239 | 收藏保留，历史退出 |

四档计算样式均为 `position: static`。事件监听受 [historySelectionActive](../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L298") 限制。不能只给栏加 `position: sticky` 就结束验收，还要检查首个勾选时的插入位移、页面的实际滚动容器、手机底栏与末行、读屏数量播报以及焦点是否能进入和离开。保留[移除失败后只选失败项](../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L268")的做法。

## 无痕与手动已读

针对**用户主动执行收藏批量标记**，分别检查提示、入口、发出的命令和最终数据。没有发现可据以断言普通阅读自动记录历史的证据。即使将主动标记定义为例外，也需让用户在写入前知道并统一各端承诺。

| 宿主 | 复现或代码路径 | 观察 |
| --- | --- | --- |
| Android | [两种宽度下的可用条件](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LibraryFilters.kt "85eeaea0 · L136") | 源码中都禁用“标为已读”。分类和取消收藏不随之禁用 |
| Apple | [标为已读](../../../clients/apple/App/FavoriteShelf.swift "85eeaea0 · L653") → [apply](../../../clients/apple/App/FavoriteShelf.swift "85eeaea0 · L893") → [ProgressSession](../../../clients/apple/Sources/ParkCore/ProgressSession.swift "85eeaea0 · L749") → [共享事务](../../../native/park-ffi/src/categories.rs "85eeaea0 · L87") | 走读该路径未见无痕判断，迁移另有判断。属于待实机验证的写入风险 |
| Windows | 18 部演示收藏，各有一章未读。应用配置 `Incognito=true`，进批量选择勾两部，在[下拉框](../../../clients/windows/src/Park.App/Views/FavoriteShelfView.cs "85eeaea0 · L235")选择“标为已读”并调用“应用” | [命令](../../../clients/windows/src/Park.App/Views/FavoriteShelfView.cs "85eeaea0 · L489")经[书库](../../../clients/windows/src/Park.Library/LibraryStore.cs "85eeaea0 · L228")到[已读更新](../../../native/park-ffi/src/categories.rs "85eeaea0 · L387")。退出后读取隔离库，16 条未读、2 条已读，无痕仍开 |
| Linux | [单部章节标记](../../../clients/linux/src/ui/read_marks.rs "85eeaea0 · L204") | 处理器检查无痕。没有把这一条当成支持收藏批量标记 |
| Web | 在[隐私与安全](../../../clients/web/apps/web/src/settings-page.tsx "85eeaea0 · L456")打开无痕，确认已持久化。390 和 1366 两个视口各标记一部不同作品，每部两章 | 提示“暂停记录历史、阅读进度与已读状态”，[批量命令](../../../clients/web/apps/web/src/library-batch.tsx "85eeaea0 · L24")仍可用。两次都发出 `chapters/read-state` 写请求，[API](../../../clients/web/apps/api/src/index.ts "85eeaea0 · L384")实际更新。临时库已读条数从 0 到 2 再到 4 |

回归时分别做“先开无痕再进入”“选完再开无痕”“提交后在响应前切换”“双窗一方切换”。核对提示、可用状态、实际写请求、已读位、时间戳、历史与重启结果。加一组正常模式对照，防止修复后正常写入也失效。不要用真实收藏做写入试验。

## 频道、搜索与布局

1. **Android。** 打开演示漫画站，初始为网格。提交 `Demo`，手机与横屏平板均变列表，刷新、布局、更多消失，顶栏留下站点设置和内容翻译。平板进入作品再返回，查询和列表仍在。手机点输入框清空，旧结果仍在，页面缺乏生效词提示，点“精选”后回到网格。[是否在浏览频道](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt "85eeaea0 · L587")同时控制[工具栏分支](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt "85eeaea0 · L898")、[工具组件](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteBrowserHeader.kt "85eeaea0 · L16")和[结果渲染](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt "85eeaea0 · L1065")。只改按钮可见性，结果仍不会切换。另查[输入清空](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SearchField.kt "85eeaea0 · L242")、[提交和换频道](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt "85eeaea0 · L909")对草稿与已提交词的处理。
2. **Apple。** [allowsGrid](../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L1016")排除资料、声明列表、小说与文章，未单独排除搜索。[视图按钮](../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L1122")与[实际分支](../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L1301")使用同一条件。搜索时[隐藏频道](../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L1222")，应实测从筛选或标签进入无关键词结果时如何返回原频道。
3. **Windows。** 在普通站传入起始词进入搜索，宽窄窗均能找到网格与列表命令。[初始布局](../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs "85eeaea0 · L406")和[切换逻辑](../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs "85eeaea0 · L1304")可作为对照。资料模式不挂此工具组。此样本未覆盖软键盘提交或所有站点。
4. **Linux。** 在“最新”提交 `Demo`，能从网格切为列表。再换“精选”，搜索框仍显示 `Demo`，但[频道回调清空了内部查询](../../../clients/linux/src/ui/browse.rs "85eeaea0 · L55")，搜索框只在提交时回写。用户再按 Enter 就改变任务。音声列表进详情再按 Alt+左，布局和已选“纯音频”保留。
5. **Web 搜索。** 从单站音声搜索进入，带原词 `Demo`、站点条件 `season=summer`、网格布局。选“纯音频”，记录初次调用完毕后再切列表。四档均多出一次同站、同词、同条件的 `search` 调用。后退回网格没有新增调用，两个条件仍在。[切布局改路由](../../../clients/web/apps/web/src/pages/search-page.tsx "85eeaea0 · L942")，[查询 effect 依赖 initialView](../../../clients/web/apps/web/src/pages/search-page.tsx "85eeaea0 · L772")。应区分纯排版变化与“站点分组”可能涉及的查询策略变化。
6. **Web 站点。** 普通站默认网格，点列表后打开第 11 项，再用浏览器后退。四档均由 `list-view` 回到网格，`aria-pressed` 同步反转。840 和 1366 宽时原项上边分别约 1514 和 1216 px，均低于 890 px 高的视口。[布局从 URL 初始化](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L1069")，[切换只改组件状态并就地对齐](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L1099")。复测要同时看按钮、真实列数和作品位置。
7. **Web 单站分组。** 390 和 1366 宽从单站音声搜索选择纯音频，改“站点分组”。两档都产生一组，显示“查看此站全部 (5+)”，点入同站网格仍保留纯音频。改分组和再进入网格各调用一次搜索。[聚合请求条件](../../../clients/web/apps/web/src/pages/search-page.tsx "85eeaea0 · L586")排除单站和带游标的查询，[分组呈现](../../../clients/web/apps/web/src/pages/search-page.tsx "85eeaea0 · L1124")可以单独工作。建议单站直接保留网格和列表，若保留横向预览则明确其含义。

### 站内搜索的两个入口

增量版 Web，390 和 1366 CSS px。用三个演示站各返回 18 部作品。先看站内按钮的 `aria-pressed` 和实际列数，再点工具栏“站内搜索”，输入 `Demo` 并按 Enter。音声站另从原页面展开“站内搜索与筛选”，填同一个词，点“搜索此站”。

| 条件 | 提交前 | 工具栏快捷搜索 | 对照 |
| --- | --- | --- | --- |
| 小说，未声明布局 | 手机 3 列、桌面 5 列，按钮均为卡片。与[小说默认文字列表的约定](../../SOURCE_API.md#manifest-字段)不一致 | 站点分组，仅一站 | 切列表后两档均为 1 列 |
| 普通漫画，手动选列表 | 从网格切成 1 列，没有重新取目录 | 站点分组，仅一站 | 再选列表多一次同站搜索 |
| 音声，演示声明 `browseLayout=list` | 两档均为 1 列 | 站点分组，仅一站 | 展开表单提交则选中网格，同时带表单的默认筛选值 |

三个站的快捷搜索均显示“查看此站全部 (18+)”。[快捷入口](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L1261")只传来源，[默认视图](../../../clients/web/apps/web/src/main.tsx "85eeaea0 · L1276")是分组。[展开表单](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L546")明确指定网格。这里只比较进入方式和视图，两个表单的查询参数并非逐字相同。回归要先核对默认布局，再核对手动选择能否延续，最后核对同一有效查询改变排版的请求数。

### 分类页签和动态候选

增量版 Web，390 和 1366 CSS px。给两个演示站各加一个“分类”页签，分别声明动态单选和多选，候选接口模拟返回 10 个地名或景物名称。原站作品响应固定为 18 部，按界面、请求顺序与实际传参判断，不按内容相似度或服务端是否接受旧值判断。

1. 从“最新”点[分类页签](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L1307")。两站都直接加载该频道的作品，选项为空，未请求候选。再点[目录筛选与排序](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L1253")，才请求分类候选。选择“海洋”时不重载，点“应用目录条件”才发一次带所选值的请求。收起后标题仍只有“分类”，看不到“海洋”。
2. 多选站先选“海洋”，在候选内搜“雪”，再选“雪山”。清空查找后两项均选中。应用时只发一次请求，重开仍见两项。Esc 关闭不重复提交。后退回到原来的无条件频道。这是新目录应保留的[候选内查找行为](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L213")。
3. **模拟完整候选变化。** 先只应用“海洋” `d0`。再让下一次候选响应成功返回其余 9 项。单选面板重开显示“不限制”，只改起始日期再应用，实际目录请求仍含 `category: "d0"`。多选面板重开无勾选，点“陆地” `d1` 后只见它选中，实际传出 `["d0","d1"]`。两档相同。这里模拟的是候选响应更新，未测线上缓存过期时间。

[旧值读取](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L405")、[新候选载入](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L289")、[单选显示](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L311")、[多选追加](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L229")和[表单提交](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L487")未共用一次有效值检查。建议保留已确认的合法值，标出无法确认的值，允许移除或重选。只因在候选内查找而暂时不可见的勾选仍有效。参见[各端对旧值的处理](SITES.md#候选变化后如何处理旧值)。

### 聚合搜索的实际参与范围

六个演示站点均已启用，查询使用演示词，站点的启停在全过程保持不变。

- Android 手机从“站点”只勾小说站，应用后得到一个结果组。再去掉最后一勾并应用，显示“还没有启用的站点”。重开仍是六个未勾选项，重新勾选后出现多站结果。[保存的是参与范围](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AggregateSearch.kt "85eeaea0 · L504")，[空态只看目标列表](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AggregateSearch.kt "85eeaea0 · L376")。结果组点“全部”进入漫画站，仍落到强制列表。返回后点输入框清空，聚合结果仍在，和直接站内搜索有同类问题。
- Web 用聚合排除偏好分别保留 1 个、0 个、6 个站点。在 390 和 1366 宽的分组和列表中，保留 1 个时仅该站收到查询，保留 0 个时无插件搜索调用。[范围摘要](../../../clients/web/apps/web/src/pages/search-page.tsx "85eeaea0 · L1002")两种都显示“全部已启用站点”，0 个时还提示修改关键词。对照组不排除时分组有六个调用，混合列表首批只请求四站，不能把首批数直接当作搜索范围。[前端分组](../../../clients/web/apps/web/src/pages/search-page.tsx "85eeaea0 · L663")与[服务端聚合](../../../clients/web/apps/api/src/catalog.ts "85eeaea0 · L516")均考虑排除，明确指定单站另有语义。本例没有观察到向被排除站点发出聚合查询。
- [Apple](../../../clients/apple/App/AggregateSearchPage.swift "85eeaea0 · L243")区分没有可搜索站点、内容隐藏和没有结果。[Linux](../../../clients/linux/src/ui/collections.rs "85eeaea0 · L110")过滤后无可用站点写“暂无内容”。[Windows](../../../clients/windows/src/Park.App/Views/SearchSuggestions.cs "85eeaea0 · L19")区分查询目标与可重新勾选的所有站点，[查询前还会复核](../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs "85eeaea0 · L1420")。后续验证修改偏好时已显示组、待发查询、建议和历史记录的变化。

通过条件是先显示实际生效范围，例如“本次搜索 1 站，已排除 5 站”。没有启用站点给管理入口，没有选中站点给范围入口，能力不匹配给修改类型，确实请求且无匹配时才提示换词。请求失败、需验证或本地隐藏分别提供对应恢复操作。不得为修正提示而自动扩大检索对象。

## 筛选后仍能操作不可见收藏

Android 在切到空分类后仍可打开“取消收藏 0 部作品？”确认框，见[收藏与下载](#android-的收藏与下载)。以下是 Web 的另一种表现。

**分别在 390 × 800 和 1366 × 890 的独立演示库复现。** 每次初始 18 部收藏、没有已下载项。选择前两部，进入“筛选与管理 → 筛选与显示”，打开“仅已下载”。结果计数为 0，可见作品复选框为 0，工具栏仍写着“已选 2”。点击“移除收藏”只询问“取消收藏选中的作品？”，没有作品、数量或已隐藏提示。仅在演示库确认，收藏记录中标记为收藏的条数从 18 降为 16。

**只挡住零项提交仍不够。** 两个宽度再各建一个 18 部的演示库。正常模式先把第 1 部的两章标为已读，确认一次写请求、两章更新。选第 1 和第 2 部后打开“仅未读”。结果有 17 部，其中可见勾选 1 部，工具栏仍报 2 部。取消移除后仍有 18 部收藏，再确认后只剩 16 部。核对标识，消失的是第 1 和第 2 部，已读记录仍在。修复后应只允许移除第 2 部，最终 17 部，第 1 部保留。

- [显示结果](../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L161")受类型、来源、下载和未读偏好影响。[清空勾选的监听](../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L293")只覆盖一部分范围变化。这里的“仅已下载”走[偏好保存](../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L509")。
- [取消收藏](../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L253")和[分类、已读、迁移](../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L372")按已选键从全库取对象。后面三项属于同源风险，隐藏目标的样本只确认移除。修复时还要检查从其他标签页改偏好、已选作品被同步移除和切页。
- [Web 下载页](../../../clients/web/apps/web/src/pages/downloads-page.tsx "85eeaea0 · L193")从可见集合中过滤已选任务并排除损坏记录，[命令](../../../clients/web/apps/web/src/pages/downloads-page.tsx "85eeaea0 · L382")再看暂停或继续资格。该做法适合借鉴。仍需验证超长队列的动作栏和全队列与所选操作并存。

**清空历史另有范围。** Web 历史输入 `Demo 18` 收窄列表，点“清空历史”，提示“清空全部访问历史？此操作不删除收藏或下载。”本轮取消。[请求范围](../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L310")只取站点和域。Android [清空](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HistoryPage.kt "85eeaea0 · L118")取 `visibleScope`，与[关键词过滤后的 visible](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HistoryPage.kt "85eeaea0 · L67")不同，已有[范围提示](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HistoryPage.kt "85eeaea0 · L224")。建议直接显示实际数量与范围，明确文字查询是否参与。清空范围与删除选中项应能分别验收。

## 音声和空结果

| 环境 | 在同一演示音声站操作 | 可见结果 |
| --- | --- | --- |
| Android 手机 | 先选“纯音频”，再从漏斗选原站“摄影”并应用。清除漏斗，再加“中文配音” | 漏斗只计 1，清除后仍有纯音频。组合无匹配时显示“已经到底了 · 共 0 部（已隐藏 36 部）”，缺少就地清除与原因区分 |
| Windows | 查看普通及紧凑音声工具行 | [两个组合框](../../../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs "85eeaea0 · L19")并排显示“全部”“全部”。自动化名称已设置，可见用途仍难辨。[重绘](../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs "85eeaea0 · L650")按过滤后数据展示空态 |
| Linux | 750 × 580 下组合“纯音频”和“中文配音” | [原地过滤](../../../clients/linux/src/ui/browse.rs "85eeaea0 · L385")后仅“暂无内容”。把语言恢复默认，作品重新出现。改列表不丢类型 |
| Web | 18 部演示作品。选纯音频，再选与其不相交的中文配音，随后移除语言条件并切列表 | [通用空态](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L1433")提示调整条件，没有直接重置。切列表后类型值保留 |
| Apple | [按来源类型决定本地选择器](../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L1276")，与原站面板分开，按可见集合渲染 | 源码可见有后续页、加载、等待输入和异常分支。仍需实测“本批全被筛掉但还有下一页”时的恢复入口 |

**Web 的级联、慢响应和重置。** 在增量版的 390 和 1366 两档各打开 18 部作品的演示音声站。目录里“地点”依赖“季节”，“分类”独立。候选响应在本地模拟。

1. 选“纯音频”后可见 5 部，未新增作品请求。打开目录条件，不选季节就没有地点请求。选“摄影”，再选“夏季”，约 55 ms 后选“冬季”。夏季候选延时 560 ms，冬季 25 ms。等两次处理结束，地点仅有冬季的“山顶”和“不限制”。
2. 选“山顶”后换回夏季。地点回到“不限制”，可以选“海滩”，“摄影”保留。选海滩并应用后只发一次目录请求，包含摄影、夏季、海滩和默认排序，未带本地的纯音频条件。再改“城市”后按 Esc，未触发作品请求，仍是先前的条件。
3. 重开时让地点候选返回 503。页面给出加载失败和重试，选择器显示“不限制”，“应用目录条件”仍可点。本轮点重试恢复“海滩”。“重置筛选”后再应用，目录请求只带默认值，仍选着“纯音频”，5 部可见。应保留[依赖清除](../../../clients/web/apps/web/src/shared/filter-dependencies.ts "85eeaea0 · L4")、[中止旧候选](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L297")和重试行为，明确[当前重置](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L760")只影响目录表单。

后续分别构造“原站 0 部”“本批无匹配，下一批有”“仅剩未标注”“被全局规则屏蔽”“只有预览”“需登录”“网络失败”。用户必须能从文字和下一步操作区分原因。清筛选不能自动解除屏蔽、恢复预览或发起登录。

## 弹窗与焦点

- Web 四档视口以键盘聚焦“移除收藏”再按 Enter。弹窗打开时焦点在“取消”，按 Esc 后勾选仍在，但 `document.activeElement` 变成 `BODY`。对“目录筛选与排序”重复，打开时焦点在“关闭”，Esc 后同样落到 `BODY`。检查[确认提供器的条件挂载](../../../clients/web/packages/design-system/src/index.tsx "85eeaea0 · L446")及[筛选抽屉的卸载时机](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L1333")。
- 对照[阅读器章节目录](../../../clients/web/apps/web/src/content-controls.tsx "85eeaea0 · L298")，390 和 1366 下按 Esc 都回到“章节目录”按钮。可在打开时保留触发器，关闭后复位。若行已删除则找相邻行或列表标题。上层模态仍在时不可聚焦背景。
- Linux 站内[筛选窗](../../../clients/linux/src/ui/browse/filters.rs "85eeaea0 · L87")只有确定和系统窗控。本次在组合框未展开时按两次 Esc 仍打开，Alt+F4 关闭。应提供明确取消路径，先让展开的候选消费 Esc。独立的下载管理窗口不能一律当成临时弹层处理。
- Windows、Mac、iPad 外接键盘后续要区分关闭浮层、撤销选择、返回上一级与关闭窗口。不要让全局快捷键抢走输入法、正文选区、游戏按键或播放器滑块的事件。
- Web 840、1366 宽[发现筛选](../../../clients/web/apps/web/src/pages/discover-page.tsx "85eeaea0 · L438")初始八个按钮的 `tabIndex` 都为 0。在第一个“全部”上按右、左均停在原位，Tab 按顺序经过“二次元”“三次元”和下一组的“全部”。新版 [站点工具](../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L1252")在 390 与 1366 宽，筛选按钮按向右方向键仍留原位，Tab 到“站内搜索”。这些控件可用 Tab，问题是声明的工具栏模式与实际按键不一致，不能定性为完全不能用键盘。

## 语言和可访问性

### 宽度扫描的范围

每种语言各跑 320、390、840、1366 四档宽度，每一档采集 34 个状态，共 **1,088 组**。19 个入口为发现、收藏、历史、音声站、普通单站搜索、音声单站搜索、详情、阅读、全部站点、站点管理、图片反搜、排行榜、下载、订阅、订阅更新、酒馆、设置首页、日志、许可。另扫设置的 14 个分区，以及收藏勾选两项后的状态。语言为简中、繁中、英、日、韩、阿拉伯语、俄语和西班牙语。

在页面出现并等待界面更新后读取文档方向、语言、可见控件、横向边界和未捕获脚本异常。最终记录中语言和方向匹配，无未捕获脚本异常和限流响应，9 组文档宽度超过视口 2 CSS px 以上。模拟站点未提供的配置、未安装的演示标签包等可选请求返回过 404，未计作宿主交互缺陷。此处统计布局样本，不能换算为完成的用户任务或通过率。

### 长译文与左右方向

演示库有 18 条继续阅读记录。待语言和作品加载稳定后，读取[发现页标题行](../../../clients/web/apps/web/src/pages/discover-page.tsx "85eeaea0 · L535")内的标题、前后翻页和“全部”的边界，并比较文档和视口宽度。这里测量的是整个页面，轨道本身可左右滚动属于预期。

| 语言 | 320 宽下的文档宽 | 390 宽下的文档宽 | 观察 |
| --- | ---: | ---: | --- |
| 简中、繁中、日、韩 | 320 | 390 | 未产生整页溢出。320 下日韩标题被压窄，还要复核大字断行 |
| 阿拉伯语 | 369 | 390 | 320 下右到左布局超宽。四档把焦点给继续看轨道后按向左键，轨道均能向后移动 |
| 英语 | 397 | 397 | 390 下“全部”右边超出 7 px |
| 西班牙语 | 470 | 470 | 390 下“全部”从 438 px 开始，已完全离开首屏横向范围 |
| 俄语 | 598 | 598 | 390 下下一页从 378 px 开始，“全部”从 575 px 开始 |

[操作组不收缩](../../../clients/web/apps/web/src/styles.css "85eeaea0 · L243")，[桌面改用轨道侧键](../../../clients/web/apps/web/src/desktop.css "85eeaea0 · L91")。建议在紧凑空间保留标题和“全部”，翻页改有本地化名称的方向按钮或独立一行。第一页和末页同步可用状态。不能简单裁切文档溢出。Android 平板另测 960 × 640 dp、1.4 倍字体、浅色阿拉伯语，侧栏在右侧，长按与点选两部后滚动，数量与四个动作仍在。

### 音声搜索与紧凑布局试验

320 宽时，英语的单站音声搜索文档宽 327，俄语 334。直接打开同一音声站，筛选区域能收在内容列内。复用的是[同一组件](../../../clients/web/apps/web/src/result-filters.tsx "85eeaea0 · L12")，差异来自[搜索页](../../../clients/web/apps/web/src/pages/search-page.tsx "85eeaea0 · L986")的[网格容器](../../../clients/web/apps/web/src/styles.css "85eeaea0 · L842")。只收窄选择器和标签未解决，允许直接的网格子项 `.search-page > .action-row[role=group]` 收缩，即 `min-inline-size: 0`，样本恢复正常。

在隔离浏览器内给发现页翻页按钮单独一行、均分宽度、允许换行且高度至少 44 CSS px，保留原有“全部”。音声搜索采用上述子项收缩。两个页面、320 和 390 两档、八语言共 32 组，临时调整后文档宽均回到视口宽。未修改仓库样式。落地仍需检查实际可读文字、命中面积、触摸滚动、键盘焦点和 Safari 原生选择器。

### 自动检查的人工复核

用 axe-core 4.11.0 的 WCAG A / AA 相关规则在简中 390 与 1366 下各扫 34 个页面状态。未扫到的问题仍可能存在，尤其是操作被滚走、焦点丢失和读屏顺序。

- **需修。** 手机深色备份页[分组计数](../../../clients/web/apps/web/src/settings-backup.tsx "85eeaea0 · L196")五处提示对比不足。正文 16 CSS px，[计数颜色](../../../clients/web/apps/web/src/controls.css "85eeaea0 · L302")为 `#a39e94`，叠加后的背景约 `#323a46`，对比约 4.3∶1。建议在该表面复用通过正常文本对比要求的颜色角色。
- **未认定为缺陷。** 两档收藏普通与选择状态均提示 18 个 20 × 20 的复选框偏小。实际[外层 label](../../../clients/web/apps/web/src/shared/work-card.tsx "85eeaea0 · L126")有 [44 × 44 的命中区域](../../../clients/web/apps/web/src/styles.css "85eeaea0 · L378")。四档点击标签内相对坐标 (6, 6)，落在小方框外，均勾选成功且未进入详情。不能据内部图形尺寸直接报 72 个缺陷。

## 文本输入和保存范围

Web 在 390 和 1366 宽分别复现。对照界面、实际写入和重新加载后的值。全部使用临时设置，未改用户的屏蔽规则。

| 步骤 | 观察 | 后续对照 |
| --- | --- | --- |
| 内容过滤 → 屏蔽词，键入 `island`，回车，再输入 `harbor` | 末尾换行立即丢失，结果为 `islandharbor`。单词之间手打空格也丢失。一次性填入带换行的完整文本，能保留两行 | [屏蔽词](../../../clients/web/apps/web/src/settings-page.tsx "85eeaea0 · L565")在每次输入时分行、去首尾空白、删空项，再拼回文本。编辑期间保留草稿、选区和输入法状态，提交时再校验 |
| 在[屏蔽作者和屏蔽作品](../../../clients/web/apps/web/src/runtime-settings.tsx "85eeaea0 · L5")、[屏蔽词别名和作者关联作品](../../../clients/web/apps/web/src/block-preferences.tsx "85eeaea0 · L121")分别输入 `oak`、回车、`demo`，只检查输入过程 | 四框都得到 `oakdemo`。未提交所输入的示例规则 | 分别测试手打、插入空行、粘贴、撤销、中文组词、RTL、删空和有意包含空格的词。作品字段另测合法格式与具体错误行 |
| 填入两行新屏蔽词，不按保存。切换“隐藏仅预览内容” | 文本仍在，页面显示“设置已保存”。临时库只有开关变化，刷新后词表恢复旧值。明确点“保存设置”后两行才真正写入 | [即时保存](../../../clients/web/apps/web/src/settings-page.tsx "85eeaea0 · L156")只提交一个键，[反馈](../../../clients/web/apps/web/src/settings-page.tsx "85eeaea0 · L646")却面向整页。提示要点名已保存的选项，保留未保存标记 |
| 通过设置目录进入内容过滤，修改屏蔽词，未按保存。窄屏后退至目录，宽屏用侧栏，均进入“网络”，再点“保存设置” | 点击前库中是原词，点击后新词生效。用户在网络设置中一并提交了已离开的内容过滤草稿 | [保存](../../../clients/web/apps/web/src/settings-page.tsx "85eeaea0 · L79")校验当前分区却提交整个设置对象。建议只提交当前分区改动，其他分区保留草稿。如果统一提交，明确标为保存全部，并列出修改的分区 |

**Android 手机另测 AI 服务设置。** 在系统提示词框输入一段演示文字，系统返回先收键盘，再按一次回设置目录，重进为空。没有保存、填入凭据或请求任何模型。[该独立表单](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernCreation.kt "85eeaea0 · L42")的返回键与标题栏直接离开。[Apple 表单](../../../clients/apple/App/TavernServicePage.swift "85eeaea0 · L46")也有直接离开、取消任务及清密钥路径，待实机核实。长文本有丢失成本，建议检测到修改时给“继续编辑”和“放弃更改”。密钥留空、明确清除和更换服务地址三种意图分别处理。

## 其余已运行样本

- Android 手机聚合搜索限定一个小说站，进入第二部并打开第一章。滑动进度至 51% 添加书签，回到 6%，从“更多 → 书签与标注”点书签，回到 51% 且原文高亮。返回详情显示继续阅读 51%，再次返回仍为原查询和单站结果。[书签取当前位置及原文片段](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt "85eeaea0 · L652")。未播放语音或请求翻译。

- Android 平板导入 12 页演示 CBZ，打开“阅读模式（仅本作）”，选择从左到右。横滑两次到 3 / 12，系统返回下载页后重开仍在 3 / 12。没有据此推断所有阅读方向、双页、跨重启或跨端恢复都正确。
- Linux 深色、GTK 字体 Sans 16、主窗 680 × 530。站点筛选唯一结果后进批量页只显示这一项。在设置窗口将预览列数 6 改为 7 并打开保持常亮，取消后偏好未改变，再改并保存，确认两项写入。参见[设置提交](../../../clients/linux/src/settings.rs "85eeaea0 · L535")。
- Web 在 390 与 1366 下用有效演示图再换损坏图片，得到图片处理失败提示，原图操作仍在。未配置真实上传服务。无效 CBZ 能显示导入失败。新建角色卡填写一个字段后点“返回资源列表”，出现草稿保留说明和取消路径，没有调用模型。
- Web 用合成榜单核对市场榜默认选择、内联周期变更、临时显示屏蔽项、作品与人物、店铺、类型的差异、三个配置分组和分区搜索站点。让来源列表暂时失败，未出现错误的搜索目标，重试后恢复已选来源。参见[榜单](../../../clients/web/apps/web/src/rankings.tsx)和[搜索目标](../../../clients/web/apps/web/src/ranking-search.tsx)。390 宽另检查作品榜画面，功能断言集中在 1280 宽。

## 增量复核

主分支从 `628656bf` 更新到 `85eeaea0` 后，按变更文件核对影响，并用隔离副本重新构建 Android、Windows 和 Web。未将其他人同期合入的产品改动算入本轮成果。前述样本未标明重跑的部分沿用首轮，Apple 与 Linux 界面目录在两次基线间没有变更。

| 增量范围 | 复核方式和结果 | 证据边界 |
| --- | --- | --- |
| Android 手机 | 更新安装后从“全部站点 → 在此站点搜索”进入，[空白页主动聚焦](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt "85eeaea0 · L496")。正常站点入口首次仍为网格。两者提交后列表切换问题仍在，专用搜索清空后旧结果仍在。收藏两项从最近任务重建也再次变为 0 项 | 393 × 852 dp，未重跑平板。新版普通视频和短视频拖动预览、取消与倍速恢复只核对源码 |
| Android 标签 | 详情长按普通演示标签，出现复制、翻译、屏蔽以及取消。取消后点标签进入同名查询，连续两次返回依次恢复原详情和先前的 `Demo` 查询。未声明相应能力的站点未显示[标签订阅](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailMetadata.kt "85eeaea0 · L277") | 102 个插件均重新核对声明。三个图文源更新，`feedmrds` 的订阅声明有变化，分类分组统计不变。未向原站发起订阅 |
| Windows | 在隔离副本向[窗口通知入口](../../../clients/windows/src/Park.App/Shell/MainWindow.cs "85eeaea0 · L449")传入组件缺失、一般启动失败、恢复三种状态。缺失时有下载入口，一般失败无该入口，恢复后提示关闭。[锁定](../../../clients/windows/src/Park.App/Shell/MainWindow.cs "85eeaea0 · L1307")时提示不可见。站点管理复测见 I14、I23，紧凑窗另看深色 125% 收藏、选择、音声站和设置 | 测的是通知和窗口响应。未卸载 WebView2、打开外部下载链接、执行系统安装或调用 Windows Hello |
| Web 全页和书库 | 重跑同样的 1,088 组宽度样本和其中 68 组自动检查，9 组横向溢出在两版中一致。32 组临时样式复验有效。四档复测收藏末项、切布局重复搜索、音声清除、弹窗焦点和详情返回，现象与首轮一致。390 和 1366 下重新确认隐藏收藏仍能从 18 部减到 16 部，无痕手动已读仍写入 | 相同场景跨版本重跑，覆盖数不翻倍。未运行真实用户或生产实例 |
| Web 账号 | 演示站模拟支持账号。触发[账号面板](../../../clients/web/apps/web/src/shared/source-account-sheet.tsx "85eeaea0 · L95")时焦点到关闭，模拟刷新从未登录到已登录。输入演示名称，Esc 后重开字段为空。再次打开，用浏览器后退只关面板，仍在原站。Esc 与后退后的焦点均落在 `BODY` | 390 与 1366，模拟状态响应，未提交站点凭据，未使用剪贴板或真实账号。草稿清理和触发器焦点分别判定 |
| Web 文章阅读 | 给[离线按钮](../../../clients/web/apps/web/src/shared/media-download-button.tsx "85eeaea0 · L35")提供含同作品另一章节已完成项的合成响应。当前章已完成、暂停、可恢复失败、进行中 3/10、损坏和无记录时分别显示已离线、继续下载、重试下载、下载中 30%、查看下载任务、下载全部内容。已完成面板中离线和导出链接均指向当前章，Esc 后焦点回到 `BODY` | 390 与 1366，核对请求包含来源、作品、章节和版本类型。只检查按钮、面板与地址，未验证转码、落盘、离线回放或导出文件内容 |

### 点播和直播的控件边界

增量版 Web，390 与 1366 CSS px。用本地 30 秒无音轨测试图案，演示阅读响应指定起播位置 4 秒。两种宽度下均检查了 [播放器快捷键](../../../clients/web/apps/web/src/media-surface.tsx "85eeaea0 · L294")、[拖动预览](../../../clients/web/apps/web/src/media-surface.tsx "85eeaea0 · L450")、[倍速](../../../clients/web/apps/web/src/pages/reader-page.tsx "85eeaea0 · L569")和[起播位置](../../../clients/web/apps/web/src/pages/reader-page.tsx "85eeaea0 · L1154")。

| 操作 | 点播 | 同一样本改为直播类型 |
| --- | --- | --- |
| 载入后保持暂停，聚焦播放器按右键 | 4 秒到 14 秒 | 从 0 开始，仍为 0，没有进度尺 |
| 打开设置，点播选 1.5 倍，再按 Esc | 媒体实际速率为 1.5，焦点回播放设置 | 没有倍速项，实际速率为 1，焦点回播放设置 |
| 用指针横拖播放器宽度的 22%，先注入取消事件，再重复并松手 | 预览显示 20 秒，媒体仍在 14 秒。取消后显示 14 秒。再次松手后为 20.6 秒，仍暂停 | 预览、取消与松手均未改变位置 |

该样本只验证页面与媒体元素的交互。使用合成授权响应和本地文件，未提供匹配的书库进度记录及真实线路，界面可见保存或线路失败。未验证进度持久化、手指在真机上的触控冲突、真实直播流、后台控制或录制。

### 视频选集、线路和重试

Web 390、1366 CSS px。演示视频站有两集，下载队列和线路由本地响应模拟，未向站点请求视频文件。

1. 从详情进入[选集操作区](../../../clients/web/apps/web/src/collection-controls.tsx "85eeaea0 · L125")，点“全选已加载章节”，再点“下载所选章节”。[提交入口](../../../clients/web/apps/web/src/collection-controls.tsx "85eeaea0 · L98")直接发两次创建请求，均为原版，含来源、作品、章节、版本类型和请求标识。提交前没有查询或选择线路。模拟第二次失败，显示 1 项已接收、1 项未提交。点“重试失败章节”，只重发第二集，此后显示 2 项已接收、0 项未提交。
2. 在下载页依次提供一个运行中、暂停、失败、完成的普通视频任务。仅暂停与失败两种状态出现[线路与清晰度](../../../clients/web/apps/web/src/pages/downloads-page.tsx "85eeaea0 · L603")。点开各请求一次[已有任务的线路](../../../clients/web/apps/api/src/index.ts "85eeaea0 · L584")，看到两种演示清晰度。关闭未提交更改。与[播放设置中的切线](../../../clients/web/apps/web/src/media-choices.tsx "85eeaea0 · L99")也分开。
3. [Android](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkDownload.kt "85eeaea0 · L59")、[Apple](../../../clients/apple/App/SiteDownload.swift "85eeaea0 · L60")、[Windows](../../../clients/windows/src/Park.App/Views/ChapterDirectory.cs "85eeaea0 · L41")和 [Linux](../../../clients/linux/src/media/player.rs "85eeaea0 · L29")均可定位到入队前选线的路径。Linux 从所选分集另开子窗。此处只比较操作时机，未逐端验证多集共用线路或实际落盘。

建议在提交流量前说明自动选择策略。支持预览候选时先给出选择，任一集缺少所选线路时单列该集，不静默换线。Web 目前按任务取候选，需先评估入队前获取候选的接口，不能靠改按钮名模拟。保留按失败集重试的现有行为。

### Web 导入游戏存档

Web 390、1366 CSS px。演示详情提供在线游玩入口。用静态演示图代替串流帧，游戏页是另一个隔离浏览器上下文的空白测试页。模拟启动和输入响应，存档请求接入本版 [GameSessions.importSaves](../../../clients/web/apps/api/src/game-sessions.ts "85eeaea0 · L235")。每轮从两条演示记录开始，直接核对该临时页面的存储。未启动真实游戏或使用既有浏览资料。

1. 点“开始游玩 → 游戏存档 → 导入存档”，给同一选择器依次指定三份 JSON。每次选完即[解析并调用导入](../../../clients/web/apps/web/src/extended-pages.tsx "85eeaea0 · L1081")，请求要求[重新加载](../../../clients/web/apps/web/src/api.ts "85eeaea0 · L1090")。在写入前没有观察到确认框或二次动作。
2. 作品不匹配时原两条仍在。作品、站点、游戏及来源均匹配的现行格式只含第一条的新值时，**第二条消失，只留下更新后的第一条**。再导入符合兼容条件、仅含第三条的旧版格式，两条并存。[实际写入分支](../../../clients/web/apps/api/src/game-sessions.ts "85eeaea0 · L251")区分替换与合并，写入异常也有尝试回滚的路径。此处没有模拟写满或异常回滚。
3. 同一页面聚焦画面、按住向右方向键、把焦点移到存档标题再松开，输入请求依次是一次按下和一次松开。保留[失焦释放](../../../clients/web/apps/web/src/extended-pages.tsx "85eeaea0 · L1013")。未验证远端游戏收到按键或跨框架输入。

[Android](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineGame.kt "85eeaea0 · L734")、[Apple](../../../clients/apple/App/GameSaveMenu.swift "85eeaea0 · L144")、[Windows](../../../clients/windows/src/Park.App/Views/GamePlayerView.cs "85eeaea0 · L140")、[Linux](../../../clients/linux/src/browser/game.rs "85eeaea0 · L314")有导入确认入口。Web 应先说明当前作品、覆盖或合并、条数与存储类型，再让用户提交。选择文件后取消不得写入或刷新游戏。不要仅凭扩展名、文件名或前端预览代替服务端的来源检查。

### 酒馆分支、放弃提示与编辑冲突

Web 390、1366 CSS px。临时库放一个演示角色和一份五条消息的会话，第三条预置一个候选。使用本地应用的会话读写接口，对照页面、请求、版本和数据库。未调用模型或发送用户内容。

| 操作 | 实际结果 | 后续保护或改动 |
| --- | --- | --- |
| 编辑第三条，只输入空格，然后取消。再切换候选 | 空白不能保存。候选替换当前文，原会话从版本 1 到 2，五条均保留 | [编辑和候选](../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L583")要继续分开。核对撤销、切回候选与失效选择 |
| 从第三条 [创建分支](../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L438")，遇提示时确认 | 新记录三条，父标识指向原会话。原记录仍五条 | 预览点、子会话、父会话各有身份。重命名、筛选列表和返回不要切错会话 |
| 在新会话第二条选回滚，先 Esc，再确认。随后删除第二条 | 取消没有写请求。回滚后剩两条，删除后剩一条。原会话内容、版本均未变 | 保留[回滚和删除的不同边界](../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L636")，确认时显示涉及消息数 |
| 另开干净样本，载入已保存会话，未编辑便点分支 | 按[服务端字段顺序](../../../clients/web/apps/api/src/tavern-prompt.ts "85eeaea0 · L5")保存的七个设置字段触发“切换会话将丢弃未保存的内容”。同字段同值，改成客户端默认对象展开顺序后，两档均不再提示 | [未保存判定](../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L404")直接比较序列化字符串，[载入](../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L876")先展开默认值。规范化默认值后按内容比较，保留有意义的数组顺序。真实改动和保存失败仍要保护 |
| 编辑第三条，在提交前将演示库版本推进一次，模拟另窗先保存 | [服务端](../../../clients/web/apps/api/src/special-content.ts "85eeaea0 · L136")拒绝过期版本并返回 409。页面显示保存失败，编辑器已关。再点编辑只看到旧文，新输入不再可取 | [提交时先退出编辑](../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L588")，[保存失败仅提示](../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L412")。应保留本次输入，提供查看最新版本、复制或继续修改。不能自动重试覆盖其他窗口 |

### 备份范围、预览和确认

Web 390、1366 CSS px。只使用本地演示实例与临时文件。最初为列表显示生成的记录使用了简写标识，也没有填完章节引用，预览时被[引用校验](../../../clients/web/apps/api/src/backup.ts "85eeaea0 · L257")拒绝。补齐规范标识和每部两章后重测，以下为有效样本结果。原始拒绝不计产品缺陷。

- [范围](../../../clients/web/apps/web/src/settings-backup.tsx "85eeaea0 · L69")初始五组计数分别为 6/7、5/5、3/3、5/5、0/3。空密码导出被阻止。取消加密后勾敏感项，最后一组变成 1/3，加密强制勾选且不可改。撤销敏感项后恢复 0/3 和手动设置。此时已无密码框，旧的“请输入相同的非空备份密码”仍在，取消明文导出后也没清，建议随字段失效清理。取消确认未发导出请求。
- 在未选敏感项的演示库确认导出 JSON。格式损坏的文件在本地被拒绝。对有效文件[预览](../../../clients/web/apps/web/src/settings-backup.tsx "85eeaea0 · L102")显示 19 个分区，点取消无导入请求，预览消失。随后从临时库去掉一条收藏及其历史，留下 17 份收藏、17 份历史、36 章。再预览时两行均显示输入 18、新增 1、保留 17，库中仍为 17。点[确认合并](../../../clients/web/apps/web/src/settings-backup.tsx "85eeaea0 · L135")后各回到 18，刷新仍为 18，章节仍为 36。
- 同结构的新临时库分别重测 I01 与 I02。两档均可将筛选后隐藏的收藏从 18 部移除到 16 部。无痕已开启、36 章全未读，手动标记一部后 2 章变为已读，34 章未读。避免将两个场景串在同一库中。
- 未做跨平台备份往返、自动备份轮转、真实凭据、密钥及异常中断恢复。以上数字只验证此演示样本的前端和本地服务交互。

## 同条件复测

以上保留修复前的观察。改动后的结果汇总在[实施记录](IMPLEMENTATION.md)，可按编号交叉查看[收藏与写入](IMPLEMENTATION.md#收藏历史和下载)、[搜索与目录](IMPLEMENTATION.md#搜索分类和筛选)及[表单与无障碍](IMPLEMENTATION.md#表单反馈和无障碍)。复测使用独立的演示库。比较计数时需从同样的初始状态开始。
