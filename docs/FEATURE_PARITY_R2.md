# 第二轮跨平台功能复核

2026-12-22 · 工作区基线 `8d9452a7` · [首轮快照](FEATURE_PARITY.md) · [Android 文件索引](FEATURE_INVENTORY.md) · [新增动作](#extra) · [原待核实项](#pending) · [原矩阵](#original)

**首轮有遗漏。** 例如，站点能加载下一页，仍可能没有指定页入口。酒馆能建分支，也可能只能以最后一条消息为起点。本轮以 Android 手机源码为基准，复查首轮 88 个动作，另拆出 17 个操作。共列 105 个动作、9 种形态、945 个对照格。手机与平板、手机 Web 与桌面 Web 的共用实现分别计格。

**尚未完成全平台实机验收。** 首轮 85 个改动格均能定位到对应文件，其中 14 格有浏览器交互样本，8 格有 Windows 核心样本，48 格止于构建，15 格止于 Apple 机械检查。原 22 个待核实格中，Web 单会话导出 2 格在同端演示范围内通过，Linux 发现页翻译 1 格已补代码并编译。其余 19 格涉及系统媒体、视频成品、截屏保护和跨端恢复，仍有待验证条件。不能把 945 当成执行用例数，也不能由此给出功能完成率。

## 证据怎么读

| 标记 | 含义 |
| --- | --- |
| 基、同 | Android 手机为源码基准，Android 平板沿用同一代码，未分别运行 |
| 源、静 | 源表示找到本轮扩展动作的相关实现。静表示本轮有语法及关键调用核对，限 Apple |
| 编 | 平台构建或类型检查通过，未实际执行这一步 |
| 核 | 核心逻辑、数据库或从当前源码抽取的纯函数有运行样本。只覆盖下文所列断言 |
| 演 | 运行了对应视口的浏览器交互，站点和服务响应使用演示数据 |
| 改、待 | 前缀标记首轮的缺口或待核实项。后缀为本轮证据层级。单独的待表示仍未得到该形态的运行证据 |
| 沿、限、异 | 沿用[首轮判定](FEATURE_PARITY.md#matrix)或平台限制、替代方案，只校验来源路径，未重新跑完整动作 |

扫描范围为 Android 主应用 134 个 Kotlin 文件、Apple App 37 个 Swift 文件、Windows Park.App 71 个 C# 文件、Linux 43 个 Rust 文件和 Web 前端 76 个 TSX 文件。另按调用追至共享核心、API 和配置。Android 的 87 个文件命中 1,798 处控件或事件标识符，97 个文件命中文案，共 1,297 个不同中文键。Apple、Windows、Linux、Web 直接匹配数分别为 832、648、439、435。308 个键在四端都未直接匹配，包含错误提示、占位符和不同措辞。仅把这些键作为反查线索，未按键逐个认定功能缺失。动态插件菜单、系统交互、具体站点和各权限组合没有穷举。

<a id="extra"></a>

## 新增动作与细分状态

点击格子查看实现。表中涉及多种状态的动作，实际执行到哪一步以下文样本为准。A13、B12–B15、D11–D16、G12–G17 为本轮新编号。直链播放、发现翻译、单会话导出归入原 E08、D10、G11，避免重复计数。

| 编号 | 动作及使用状态 | 安卓手机 | 安卓平板 | iPhone | iPad | macOS | Windows | Linux | 手机 Web | 桌面 Web |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| A13 | 站点普通列表跳到指定页、回跳、重复游标 | [基][s69] | [同][s69] | [静][s12] | [静][s12] | [静][s12] | [编][s3] | [编][s28] | [演][s14] | [演][s14] |
| B12 | 勾选多站启停，跳过未安装项 | [基][s43] | [同][s43] | [源][s12] | [源][s12] | [源][s12] | [源][s40] | [源][s41] | [演][s14] | [演][s14] |
| B13 | 多站置顶或置底，保留组内顺序 | [基][s43] | [同][s43] | [源][s12] | [源][s12] | [源][s12] | [源][s40] | [源][s41] | [演][s14] | [演][s14] |
| B14 | 多站改发现分组或恢复默认 | [基][s43] | [同][s43] | [源][s12] | [源][s12] | [源][s12] | [源][s40] | [编][s41] | [演][s14] | [演][s14] |
| B15 | 批量卸载第三方站点，排除内置项 | [基][s43] | [同][s43] | [源][s12] | [源][s12] | [源][s12] | [源][s40] | [编][s41] | [演][s14] | [演][s14] |
| D11 | 漫画灰度开关 | [基][s97] | [同][s97] | [源][s98] | [源][s98] | [源][s98] | [源][s27] | [核][s99] | [源][s100] | [源][s100] |
| D12 | 漫画反色开关 | [基][s97] | [同][s97] | [源][s98] | [源][s98] | [源][s98] | [源][s27] | [核][s99] | [源][s100] | [源][s100] |
| D13 | 调整暖色强度 | [基][s97] | [同][s97] | [源][s98] | [源][s98] | [源][s98] | [源][s27] | [核][s99] | [源][s100] | [源][s100] |
| D14 | 调整遮光强度 | [基][s97] | [同][s97] | [源][s98] | [源][s98] | [源][s98] | [源][s27] | [核][s99] | [源][s100] | [源][s100] |
| D15 | 单页模式拆分宽图 | [基][s97] | [同][s97] | [源][s98] | [源][s98] | [源][s98] | [源][s27] | [核][s99] | [源][s100] | [源][s100] |
| D16 | 调整点击翻页区域、横纵反向 | [基][s97] | [同][s97] | [源][s98] | [源][s98] | [源][s98] | [源][s27] | [核][s99] | [源][s100] | [源][s100] |
| G12 | 从中间消息创建独立分支 | [基][s183] | [同][s183] | [源][s184] | [源][s184] | [源][s184] | [核][s185] | [编][s181] | [源][s186] | [源][s186] |
| G13 | 回滚保留选中消息，取消或保存失败 | [基][s183] | [同][s183] | [源][s184] | [源][s184] | [源][s184] | [核][s185] | [编][s181] | [演][s186] | [演][s186] |
| G14 | 删除选中消息及后文，二次确认 | [基][s183] | [同][s183] | [源][s184] | [源][s184] | [源][s184] | [核][s185] | [编][s181] | [源][s186] | [源][s186] |
| G15 | 编辑一条消息，拒绝空文本 | [基][s183] | [同][s183] | [源][s184] | [源][s184] | [源][s184] | [核][s185] | [编][s181] | [源][s186] | [源][s186] |
| G16 | 在重新生成后切换候选回复 | [基][s183] | [同][s183] | [源][s184] | [源][s184] | [源][s184] | [核][s185] | [编][s181] | [源][s186] | [源][s186] |
| G17 | 接续最后一条角色回复 | [基][s183] | [同][s183] | [源][s184] | [源][s184] | [源][s184] | [核][s185] | [编][s181] | [源][s186] | [源][s186] |

### 站点、发现和播放

- **A13** 在站点普通列表按正整数指定页码。按站点实际分页顺序追踪，遇到末页提前结束，重复游标停止。Apple 与 Linux 分开保存跳转中和已显示的分页状态，取消时不主动重载首页。Web 两个视口均验证了请求 1 → 2 → 3、回跳、重复游标时保留已有列表。尚未覆盖真实站点中途登录、限流、断线、特殊链接或跨站聚合搜索。见 [Web 分页](../clients/web/apps/web/src/source-feed.ts)。
- **B12–B14** Web 批量选中已安装项，启停仅发送需变化的站点。两站有一项冲突时只重试失败项。置底和改分类验证了设置请求，另验证配置校验器接受合法分类并拒绝无效分类。置顶、重开持久性及恢复默认仅核对实现。覆盖分组只用于[发现页](../clients/web/apps/web/src/pages/discover-page.tsx)，不改插件和作品身份。Linux 接入共享的分类修改接口。
- **B15** Web 仅允许已识别且有安装摘要的第三方插件进入批量卸载，需确认名单。模拟列表含内置、已安装第三方、未安装各一项。取消零请求，确认只发往第三方。另用内存注册表调用实际 [API 操作](../clients/web/apps/api/src/source-operations.ts) 和[插件宿主](../clients/web/packages/source-host/src/index.ts)，内置、摘要不符和排队期间替换均拒绝，匹配才移除。Linux 过滤内置项，确认后逐项[复核安装记录](../native/park-ffi/src/source_service/plugins.rs)，首个失败即停止，已完成项退出选择。未操作真实插件或账号，未验证系统级清理。
- **E08** [Web 时间轴](../clients/web/apps/web/src/voice-timeline.tsx)补齐直链打开时的目录上下文，优先保留作品页筛选队列。两条 10 秒 WAV 和 VTT 经本地 206 响应，从目录或直链进入，总轴 14 秒定位到第二曲约 4 秒，字幕偏移至 0:10，可点第一曲字幕回跳，解除合并后总轴消失。SQLite 导航样本用两个目录的三条音轨，确认返回当前目录的两条及各自时长。仅使用已加载的同目录曲目，时长不全时不构造总轴。

### 漫画与酒馆

- **D11–D16** Linux [设置](../clients/linux/src/settings.rs)新增灰度、反色、暖色、调暗、重置滤镜、拆宽页、点击翻页和区域反转。设置在重新打开阅读页后应用。单页、双页与[条漫](../clients/linux/src/ui/reader/strip.rs)在解码后处理颜色，原图、封面和导出不改。单页模式按阅读方向显示宽页的两半，进度仍使用原图页码。条漫按可视高度的 90% 移动。抽取当前实现，验证 RGB 与 RGBA 的默认、灰度、反色、暖色、调暗和透明度，验证宽度 2–1,001 的分割无遗漏或重复，验证 605 个区域坐标与镜像。未实测 GTK 点击分发、连续翻页、跨重启和实际图像观感。
- **G12–G17** Linux 增加可选消息位置、编辑、分支、保留当前条回滚、从当前条删除、切换候选、续写。Windows 补编辑、候选、回滚和删除，沿用已有选点分支和续写。[Windows 编辑器](../clients/windows/src/Park.Library/TavernSessionEditor.cs)用临时库调用真实核心，验证选点分支、候选往返、续写拼接、编辑、删除、回滚和旧快照删除被拒绝。Web 两视口用三条消息选中第二条，取消无写入，409 冲突仍显示第三条，重试成功只保留前两条。未连接实际模型，未测试所有端在生成途中退出的恢复。
- **G11** [Web 会话导出](../clients/web/apps/api/src/backup.ts)复用本端备份格式。确认保存后导出单个会话及主角色、群聊角色、发言者和世界书所需引用，无痕不提供导出。两视口验证下载文件。用 Fastify 注入请求，确认正常导出返回 200 并禁止缓存，旧版本返回 409，无痕返回 403。独立 SQLite 库验证 1 个会话、4 项资源、预览不写库、导入后关联可读，排除无关会话和连接密钥，拒绝旧版本与缺引用。未验证与 Android 单会话文件直接互导。

<a id="pending"></a>

## 首轮 22 个待核实格

| 编号 | 形态 | 格数 | 新证据 | 仍需验收的状态 |
| --- | --- | ---: | --- | --- |
| D10 | Linux | 1 | [发现页](../clients/linux/src/ui/sites/home.rs)补当前页标题翻译、恢复原文、去重、后续卡片接入和取消，编译通过 | GTK 加载多站、多语言标题，翻译失败、切换页、关闭时在途响应和恢复原文 |
| E09 | Windows、两种 Web | 3 | 有媒体控制接入，尚无真实系统会话样本 | 后台、锁屏、耳机暂停恢复、切曲及退出释放 |
| F08 | 全部非 Android | 7 | 两段合成 TS 在共享媒体核心生成 H.264 与 AAC 的 4.094 秒 MP4，ffprobe 识别，ffmpeg 严格解码无错误，另测取消及无效分段 | 每端分别检查实际成品、独立音轨、回退清单、离线拖动和导出。Web 队列单独验证 |
| G11 | 两种 Web | 2 | 同端导出及空库导入演示通过，见上文 | 大会话、真实浏览器下载权限和跨端格式 |
| H05 | Linux、macOS | 2 | 失焦、任务切换或采集时的遮盖不证明普通系统截图受阻 | 在前台分别截图、录屏、窗口共享，核对最终捕获画面 |
| H10 | 全部非 Android | 7 | Windows、Web 各自完成同端的部分数据往返 | 跨平台双向导入、同名分类、覆盖冲突、进行中取消后原档案、Apple 与 Linux 实际恢复 |

**F08 的证据范围。** [普通下载](../native/park-ffi/src/source_service/downloads.rs)与[媒体实现](../native/park-media/src/download.rs)区分封装和保留清单的路径，初始化信息变化时存在回退。不能从共享代码推断每端的最终文件，也不能单凭[平台说明](PLATFORMS.md#ios)认定所有 iOS 下载都保留分段。

**H10 的证据范围。** Windows 使用实际加密桌面备份和隔离数据库，验证错误密码、开始前取消、播放位置 17 秒、小说标注、订阅目标及酒馆会话与摘要。Web 两个隔离实例验证缺少演示源时拒绝导入，注册对应源后恢复阅读偏移 321、标注、订阅及会话。两项都没有把真实用户档案写入测试环境。

## 首轮改动的复验

| 平台 | 首轮改动格 | 实际运行的样本 | 其余范围 |
| --- | ---: | --- | --- |
| iPhone、iPad、macOS | 15 | 无 | 37 个 Swift 文件与基线相比 4 处既有解析提示无新增。检查重置、预览、目录权限释放、同源播放器、DNS 及分页关键调用。没有 Xcode，未完成 Swift 类型检查、模拟器和设备验收 |
| Windows | 28 | A09 反搜图片写读清，B09 别名和扩大匹配，F04 小说入队、暂停恢复、完成、重开读取及删除，F06 正文顺序，G01、G02 游戏声明、分区和导航限制，G09、G10 会话摘要、旧版本冲突和资源版本记录 | Release x64 构建零错误零警告。上述 8 格仅测部分核心。其余 20 格没有交互证据，WinUI、WebView2、语音、直播、外置字幕、系统目录、附件和存档仍需实机 |
| Linux | 28 | 原 28 格未运行 GTK，新增纯函数样本单列 | Ubuntu WSL 下 cargo check 通过，81 条警告。WebKitGTK、GStreamer、桌面通知、网络词包和跨重启任务尚未实测 |
| 手机与桌面 Web | 14 | 两种视口均重跑 A04、B11、E03、E04、E06、E08、F11 | 无头 Chromium 390 × 844、1366 × 850。模拟业务 API，另跑服务端样本，无真实站点、真实手机或浏览器权限弹窗 |

Web 另测发现页重置、24 项混合列表筛选结果 12、0、11，临时显示屏蔽项再关闭为 23 → 24 → 23，切换布局仍为 23。音声目录仅保留匹配曲目。文件夹测试覆盖浏览器私有目录句柄和重选目录两条路径，在原第 2 页前插入图片后，同一文件恢复到第 3 页，移除引用后源文件仍可读。

构建与检查包括 Web 构建、前端、API 与插件宿主类型检查、10 项结构验证、Windows 本地化以及八语言文案检查。主应用 2,291 个键，Web 2,171 个键。Web 构建仍提示部分代码块压缩后超过 650 kB。演示程序、日志、媒体和逐键结果留在被忽略的测试目录。

<a id="original"></a>

## 首轮 88 个动作按形态追踪

以下保留全部 792 格。重点为 85 个改动格和 22 个待核实格，其余 685 格包含 Android 基准和首轮其他结论。源码链接定位到文件，不沿用旧行号。

| 编号 | 动作及使用状态 | 安卓手机 | 安卓平板 | iPhone | iPad | macOS | Windows | Linux | 手机 Web | 桌面 Web |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| A01 | 分站展示推荐作品并进入站点 | [基][s1] | [同][s1] | [沿][s2] | [沿][s2] | [沿][s2] | [沿][s3] | [沿][s4] | [沿][s5] | [沿][s5] |
| A02 | 发现页同时选择内容范围与媒体类型 | [基][s6] | [同][s6] | [沿][s2] | [沿][s2] | [沿][s2] | [沿][s3] | [改编][s4] | [沿][s5] | [沿][s5] |
| A03 | 音声独立成类，从“其他”排除 | [基][s6] | [同][s6] | [沿][s2] | [沿][s2] | [沿][s2] | [改编][s3] | [改编][s4] | [沿][s5] | [沿][s5] |
| A04 | 一次重置两个发现条件，恢复默认结果 | [基][s6] | [同][s6] | [改静][s2] | [改静][s2] | [改静][s2] | [改编][s3] | [改编][s4] | [改演][s5] | [改演][s5] |
| A05 | 选择多个站点并聚合检索 | [基][s7] | [同][s7] | [沿][s8] | [沿][s8] | [沿][s8] | [沿][s3] | [沿][s9] | [沿][s10] | [沿][s10] |
| A06 | 站内搜索并应用站点提供的筛选 | [基][s11] | [同][s11] | [沿][s12] | [沿][s12] | [沿][s12] | [沿][s3] | [沿][s13] | [沿][s14] | [沿][s14] |
| A07 | 查看站点排行榜并打开条目 | [基][s15] | [同][s15] | [沿][s16] | [沿][s16] | [沿][s16] | [沿][s17] | [沿][s18] | [沿][s19] | [沿][s19] |
| A08 | 选择图片、裁剪后发起反搜 | [基][s20] | [同][s20] | [沿][s21] | [沿][s21] | [沿][s21] | [沿][s22] | [沿][s23] | [沿][s10] | [沿][s10] |
| A09 | 反搜图片历史回填与清除，无痕不新增 | [基][s24] | [同][s24] | [沿][s21] | [沿][s21] | [沿][s21] | [改核][s22] | [沿][s23] | [沿][s25] | [沿][s25] |
| A10 | 查看作品详情和标签 | [基][s26] | [同][s26] | [沿][s12] | [沿][s12] | [沿][s12] | [沿][s27] | [沿][s28] | [沿][s29] | [沿][s29] |
| A11 | 阅读评论与展开回复 | [基][s30] | [同][s30] | [沿][s12] | [沿][s12] | [沿][s12] | [沿][s31] | [沿][s32] | [沿][s33] | [沿][s33] |
| A12 | 进入站点相册并浏览附件 | [基][s34] | [同][s34] | [沿][s35] | [沿][s35] | [沿][s35] | [沿][s36] | [沿][s37] | [沿][s38] | [沿][s38] |
| B01 | 安装或更新第三方站点 | [基][s39] | [同][s39] | [沿][s12] | [沿][s12] | [沿][s12] | [沿][s40] | [沿][s41] | [沿][s42] | [沿][s42] |
| B02 | 启用或停用站点 | [基][s43] | [同][s43] | [沿][s12] | [沿][s12] | [沿][s12] | [沿][s40] | [沿][s41] | [沿][s14] | [沿][s14] |
| B03 | 按站点请求列表并展示耗时，区分失败与不支持 | [基][s44] | [同][s44] | [沿][s12] | [沿][s12] | [沿][s12] | [沿][s45] | [改编][s46] | [沿][s47] | [沿][s47] |
| B04 | 设置站点账号与登录状态 | [基][s48] | [同][s48] | [沿][s49] | [沿][s49] | [沿][s49] | [沿][s50] | [沿][s51] | [沿][s52] | [沿][s52] |
| B05 | 站点要求验证时打开验证页面 | [基][s53] | [同][s53] | [沿][s54] | [沿][s54] | [沿][s54] | [沿][s55] | [沿][s56] | [沿][s57] | [沿][s57] |
| B06 | 查看插件声明的原站互动操作 | [基][s58] | [同][s58] | [沿][s59] | [沿][s59] | [沿][s59] | [沿][s60] | [沿][s61] | [沿][s33] | [沿][s33] |
| B07 | 按标签添加屏蔽规则 | [基][s62] | [同][s62] | [沿][s63] | [沿][s63] | [沿][s63] | [沿][s64] | [沿][s65] | [沿][s66] | [沿][s66] |
| B08 | 在作品详情按作者屏蔽或撤销 | [基][s62] | [同][s62] | [沿][s63] | [沿][s63] | [沿][s63] | [沿][s67] | [改编][s28] | [沿][s66] | [沿][s66] |
| B09 | 编辑普通和扩大范围预设及别名，接入共享匹配规则 | [基][s62] | [同][s62] | [沿][s63] | [沿][s63] | [沿][s63] | [改核][s68] | [改编][s65] | [沿][s66] | [沿][s66] |
| B10 | 允许临时查看列表内的屏蔽项，保留全局规则 | [基][s69] | [同][s69] | [沿][s12] | [沿][s12] | [沿][s12] | [改编][s3] | [改编][s28] | [沿][s70] | [沿][s70] |
| B11 | 当前站点切换公开预览的显示状态，保留其他屏蔽原因 | [基][s69] | [同][s69] | [改静][s12] | [改静][s12] | [改静][s12] | [改编][s3] | [改编][s28] | [改演][s71] | [改演][s71] |
| C01 | 收藏作品并管理分类 | [基][s72] | [同][s72] | [沿][s73] | [沿][s73] | [沿][s73] | [沿][s74] | [沿][s75] | [沿][s76] | [沿][s76] |
| C02 | 查看历史和清空历史 | [基][s77] | [同][s77] | [沿][s59] | [沿][s59] | [沿][s59] | [沿][s78] | [沿][s79] | [沿][s80] | [沿][s80] |
| C03 | 从目标详情选择原收藏并匹配进度，保留未匹配项 | [基][s81] | [同][s81] | [沿][s73] | [沿][s73] | [沿][s73] | [沿][s78] | [改编][s28] | [沿][s82] | [沿][s82] |
| C04 | 手动检查收藏新章节 | [基][s83] | [同][s83] | [沿][s84] | [沿][s84] | [沿][s84] | [沿][s78] | [沿][s9] | [沿][s80] | [沿][s80] |
| C05 | 可在设置中开启追更新章节自动下载 | [基][s85] | [同][s85] | [沿][s84] | [沿][s84] | [沿][s84] | [改编][s45] | [改编][s65] | [沿][s86] | [沿][s86] |
| C06 | 创建订阅目标并检查更新 | [基][s87] | [同][s87] | [沿][s88] | [沿][s88] | [沿][s88] | [沿][s27] | [沿][s9] | [沿][s89] | [沿][s89] |
| C07 | 应用运行期间定期检查订阅是否到期，跳过锁定和无痕状态 | [基][s90] | [同][s90] | [限][s91] | [限][s91] | [沿][s91] | [沿][s92] | [改编][s79] | [沿][s86] | [沿][s86] |
| C08 | 保存作者视频列表，重开、续播和移除，依赖站点作者链接 | [基][s93] | [同][s93] | [沿][s73] | [沿][s73] | [沿][s73] | [沿][s94] | [改编][s95] | [沿][s96] | [沿][s96] |
| D01 | 切换漫画单页和双页阅读 | [基][s97] | [同][s97] | [沿][s98] | [沿][s98] | [沿][s98] | [沿][ComicReaderView] | [沿][s99] | [沿][s100] | [沿][s100] |
| D02 | 漫画阅读器增加自动裁切白边 | [基][s97] | [同][s97] | [沿][s98] | [沿][s98] | [沿][s98] | [沿][ComicReaderView] | [改编][s99] | [沿][s100] | [沿][s100] |
| D03 | 用手机音量键翻页 | [基][s101] | [同][s101] | [限][s98] | [限][s98] | [异][s98] | [异][ComicReaderView] | [异][s99] | [限][s100] | [异][s100] |
| D04 | 添加和回看小说书签及标注 | [基][s102] | [同][s102] | [沿][s103] | [沿][s103] | [沿][s103] | [沿][NovelReaderView] | [沿][s104] | [沿][s105] | [沿][s105] |
| D05 | 分段朗读长章节，保留完整字符边界并支持停止 | [基][s106] | [同][s106] | [沿][s103] | [沿][s103] | [沿][s103] | [改编][NovelReaderView] | [沿][s107] | [沿][s105] | [沿][s105] |
| D06 | 小说阅读器调整朗读速度 | [基][s102] | [同][s102] | [沿][s103] | [沿][s103] | [沿][s103] | [改编][NovelReaderView] | [改编][s107] | [沿][s105] | [沿][s105] |
| D07 | 启停自动滚动并调整速度 | [基][s102] | [同][s102] | [沿][s103] | [沿][s103] | [沿][s103] | [改编][NovelReaderView] | [改编][s107] | [沿][s105] | [沿][s105] |
| D08 | 翻译授权后切换原文与双语对照 | [基][s108] | [同][s108] | [沿][s103] | [沿][s103] | [沿][s103] | [改编][NovelReaderView] | [沿][s104] | [沿][s105] | [沿][s105] |
| D09 | 按站点和语言管理标签词包，支持离线查词 | [基][s109] | [同][s109] | [沿][s110] | [沿][s110] | [沿][s110] | [沿][s111] | [改编][s46] | [沿][s112] | [沿][s112] |
| D10 | 翻译当前发现页标题 | [基][s113] | [同][s113] | [沿][s114] | [沿][s114] | [沿][s114] | [沿][s115] | [待编][s4] | [沿][s5] | [沿][s5] |
| E01 | 播放视频并恢复播放位置 | [基][s116] | [同][s116] | [沿][s117] | [沿][s117] | [沿][s117] | [沿][MediaPlayerView] | [沿][s118] | [沿][s119] | [沿][s119] |
| E02 | 视频播放倍速控制 | [基][s120] | [同][s120] | [沿][s117] | [沿][s117] | [沿][s117] | [沿][MediaPlayerView] | [改编][s118] | [沿][s119] | [沿][s119] |
| E03 | 按纯音频、带视频、混合或未标注筛作品 | [基][s69] | [同][s69] | [沿][s12] | [沿][s12] | [沿][s12] | [改编][s3] | [改编][s28] | [改演][s71] | [改演][s71] |
| E04 | 按配音、字幕、原版或未标注筛作品 | [基][s69] | [同][s69] | [沿][s12] | [沿][s12] | [沿][s12] | [改编][s3] | [改编][s28] | [改演][s71] | [改演][s71] |
| E05 | 打开音声目录并播放曲目 | [基][s121] | [同][s121] | [沿][s122] | [沿][s122] | [沿][s122] | [沿][s123] | [沿][s124] | [沿][s29] | [沿][s29] |
| E06 | 作品内另设目录类型与语言筛选 | [基][s121] | [同][s121] | [沿][s122] | [沿][s122] | [沿][s122] | [改编][s123] | [改编][s124] | [改演][s29] | [改演][s29] |
| E07 | 音声播放时选择外置字幕并显示当前字幕 | [基][s125] | [同][s125] | [沿][s122] | [沿][s122] | [沿][s122] | [改编][s126] | [沿][s124] | [沿][s119] | [沿][s119] |
| E08 | 合并多曲时间轴，按曲目时长偏移字幕并跨曲定位 | [基][s125] | [同][s125] | [沿][s122] | [沿][s122] | [沿][s122] | [改编][s126] | [改编][s118] | [改演][s127] | [改演][s127] |
| E09 | 通过系统媒体控件控制后台音声 | [基][s128] | [同][s128] | [沿][s117] | [沿][s117] | [沿][s117] | [待][s129] | [沿][s130] | [待][s131] | [待][s131] |
| E10 | 开关直播弹幕，退出时停止接收 | [基][s132] | [同][s132] | [沿][s117] | [沿][s117] | [沿][s117] | [改编][s126] | [沿][s133] | [沿][s134] | [沿][s134] |
| E11 | 直播录制、停止和分卷回看 | [基][s135] | [同][s135] | [沿][s136] | [沿][s136] | [沿][s136] | [沿][s137] | [改编][s133] | [沿][s138] | [沿][s138] |
| F01 | 暂停并继续下载队列 | [基][s139] | [同][s139] | [沿][s140] | [沿][s140] | [沿][s140] | [沿][s45] | [沿][s141] | [沿][s142] | [沿][s142] |
| F02 | 设置下载并发数量 | [基][s85] | [同][s85] | [沿][s140] | [沿][s140] | [沿][s140] | [沿][s45] | [沿][s141] | [沿][s143] | [沿][s143] |
| F03 | 打开已下载漫画章节 | [基][s101] | [同][s101] | [沿][s140] | [沿][s140] | [沿][s140] | [沿][ComicReaderView] | [沿][s144] | [沿][s145] | [沿][s145] |
| F04 | 从章节目录下载小说，由下载页打开本地正文 | [基][s102] | [同][s102] | [沿][s2] | [沿][s2] | [沿][s2] | [改核][s146] | [沿][s144] | [沿][s145] | [沿][s145] |
| F05 | 下载音声目录包，从本地目录选择曲目与字幕 | [基][s121] | [同][s121] | [沿][s147] | [沿][s147] | [沿][s147] | [改编][s148] | [沿][s124] | [沿][s145] | [沿][s145] |
| F06 | 保存文章与帖子附件，离线按原顺序展示并保留预览标记 | [基][s149] | [同][s149] | [沿][s147] | [沿][s147] | [沿][s147] | [改核][s148] | [沿][s124] | [沿][s145] | [沿][s145] |
| F07 | 从下载列表播放离线视频 | [基][s150] | [同][s150] | [沿][s140] | [沿][s140] | [沿][s140] | [沿][s45] | [沿][s144] | [沿][s145] | [沿][s145] |
| F08 | 满足条件的离线 HLS 自动封装为 MP4 | [基][s150] | [同][s150] | [待][s151] | [待][s151] | [待][s151] | [待][s45] | [待][s144] | [待][s142] | [待][s142] |
| F09 | 将本地漫画归档导入书库 | [基][s152] | [同][s152] | [沿][s140] | [沿][s140] | [沿][s140] | [沿][s45] | [沿][s153] | [沿][s145] | [沿][s145] |
| F10 | 导出漫画 CBZ 或章节 PDF | [基][s154] | [同][s154] | [沿][s140] | [沿][s140] | [沿][s140] | [沿][s155] | [沿][s141] | [沿][s145] | [沿][s145] |
| F11 | 只读引用父目录，按子目录成书，按文件名恢复原页 | [基][s156] | [同][s156] | [改静][s140] | [改静][s140] | [改静][s140] | [改编][s157] | [沿][s158] | [改演][s159] | [改演][s159] |
| F12 | 清理已读漫画章节的下载 | [基][s160] | [同][s160] | [沿][s140] | [沿][s140] | [沿][s140] | [沿][s161] | [沿][s141] | [沿][s162] | [沿][s162] |
| F13 | 选视频分集，多线路时在同一对话框选择后入队 | [基][s163] | [同][s163] | [沿][s164] | [沿][s164] | [沿][s164] | [改编][s146] | [沿][s28] | [沿][s29] | [沿][s29] |
| G01 | 从详情打开隔离的 HTML 游戏 | [基][s165] | [同][s165] | [限][s166] | [限][s166] | [限][s166] | [改核][s167] | [沿][s61] | [沿][s168] | [沿][s168] |
| G02 | 加载站点声明的同源 Ruffle 播放器和 SWF | [基][s165] | [同][s165] | [改静][s169] | [改静][s169] | [改静][s169] | [改核][s170] | [沿][s171] | [沿][s172] | [沿][s172] |
| G03 | 为当前游戏提供按下和松开虚拟按键的操作 | [基][s165] | [同][s165] | [沿][s166] | [沿][s166] | [沿][s166] | [改编][s167] | [改编][s171] | [沿][s168] | [沿][s168] |
| G04 | 导入导出 localStorage，校验站点、作品标识和来源，确认后写入 | [基][s165] | [同][s165] | [沿][s173] | [沿][s173] | [沿][s173] | [改编][s167] | [改编][s171] | [沿][s168] | [沿][s168] |
| G05 | 浏览独立游戏资源和下载项 | [基][s174] | [同][s174] | [沿][s175] | [沿][s175] | [沿][s175] | [沿][s176] | [沿][s61] | [沿][s177] | [沿][s177] |
| G06 | 管理角色卡和世界书 | [基][s178] | [同][s178] | [沿][s179] | [沿][s179] | [沿][s179] | [沿][s180] | [沿][s181] | [沿][s182] | [沿][s182] |
| G07 | 调用模型并从消息创建会话分支 | [基][s183] | [同][s183] | [沿][s184] | [沿][s184] | [沿][s184] | [沿][s185] | [沿][s181] | [沿][s186] | [沿][s186] |
| G08 | 重新生成当前回复 | [基][s183] | [同][s183] | [沿][s184] | [沿][s184] | [沿][s184] | [沿][s185] | [改编][s181] | [沿][s186] | [沿][s186] |
| G09 | 预览并确认会话摘要，检测会话变动 | [基][s183] | [同][s183] | [沿][s184] | [沿][s184] | [沿][s184] | [改核][s185] | [改编][s181] | [沿][s186] | [沿][s186] |
| G10 | 查看角色卡与世界书文本旧版本，预览不覆盖原文 | [基][s187] | [同][s187] | [沿][s179] | [沿][s179] | [沿][s179] | [改核][s180] | [改编][s181] | [沿][s182] | [沿][s182] |
| G11 | 单独导出会话及引用资源 | [基][s183] | [同][s183] | [沿][s184] | [沿][s184] | [沿][s184] | [沿][s185] | [沿][s181] | [待演][s186] | [待演][s186] |
| H01 | 首次启动完成引导 | [基][s188] | [同][s188] | [沿][s2] | [沿][s2] | [沿][s2] | [沿][s189] | [沿][s190] | [沿][s57] | [沿][s57] |
| H02 | 设置应用锁并进入锁屏 | [基][s191] | [同][s191] | [沿][s2] | [沿][s2] | [沿][s2] | [沿][s192] | [沿][s65] | [沿][s193] | [沿][s193] |
| H03 | 开启无痕浏览 | [基][s191] | [同][s191] | [沿][s2] | [沿][s2] | [沿][s2] | [沿][s192] | [沿][s65] | [沿][s57] | [沿][s57] |
| H04 | 模糊作品列表封面 | [基][s194] | [同][s194] | [沿][s195] | [沿][s195] | [沿][s195] | [沿][s67] | [沿][s65] | [沿][s196] | [沿][s196] |
| H05 | 阻止普通系统截屏捕获阅读内容 | [基][s191] | [同][s191] | [限][s2] | [限][s2] | [待][s2] | [沿][s197] | [待][s65] | [限][s86] | [限][s86] |
| H06 | 设置省流量策略 | [基][s1] | [同][s1] | [沿][s2] | [沿][s2] | [沿][s2] | [沿][s45] | [沿][s65] | [沿][s198] | [沿][s198] |
| H07 | 在客户端设置备用 DNS，继续校验 TLS | [基][s85] | [同][s85] | [改静][s2] | [改静][s2] | [改静][s2] | [沿][s45] | [改编][s65] | [异][s86] | [异][s86] |
| H08 | 设置备份密码并选择恢复文件 | [基][s199] | [同][s199] | [沿][s2] | [沿][s2] | [沿][s2] | [沿][s45] | [沿][s65] | [沿][s86] | [沿][s86] |
| H09 | 配置自动备份 | [基][s199] | [同][s199] | [沿][s200] | [沿][s200] | [沿][s200] | [沿][s201] | [沿][s202] | [沿][s86] | [沿][s86] |
| H10 | 备份往返保留进度、标注、订阅和酒馆 | [基][s199] | [同][s199] | [待][s203] | [待][s203] | [待][s203] | [待核][s45] | [待][s65] | [待核][s204] | [待核][s204] |
| H11 | 查看或导出运行日志 | [基][s205] | [同][s205] | [沿][s206] | [沿][s206] | [沿][s206] | [沿][s45] | [沿][s207] | [沿][s208] | [沿][s208] |
| H12 | 在应用内下载客户端更新并交给系统安装 | [基][s209] | [同][s209] | [限][s2] | [限][s2] | [异][s2] | [异][s45] | [异][s65] | [异][s86] | [异][s86] |

[s1]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HomeShelves.kt
[s2]: ../clients/apple/App/ParkApp.swift
[s3]: ../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs
[s4]: ../clients/linux/src/ui/sites/home.rs
[s5]: ../clients/web/apps/web/src/pages/discover-page.tsx
[s6]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DomainNavigation.kt
[s7]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AggregateSearch.kt
[s8]: ../clients/apple/App/AggregateSearchPage.swift
[s9]: ../clients/linux/src/ui/collections.rs
[s10]: ../clients/web/apps/web/src/pages/search-page.tsx
[s11]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DiscoveryFilters.kt
[s12]: ../clients/apple/App/SourceDirectory.swift
[s13]: ../clients/linux/src/ui/browse/filters.rs
[s14]: ../clients/web/apps/web/src/pages/source-page.tsx
[s15]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Rankings.kt
[s16]: ../clients/apple/App/ChartPage.swift
[s17]: ../clients/windows/src/Park.App/Views/RankingsView.cs
[s18]: ../clients/linux/src/ui/sites/rankings.rs
[s19]: ../clients/web/apps/web/src/rankings.tsx
[s20]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ReverseImage.kt
[s21]: ../clients/apple/App/ReverseImagePage.swift
[s22]: ../clients/windows/src/Park.App/Views/ReverseImageSearchView.cs
[s23]: ../clients/linux/src/ui/sites/reverse.rs
[s24]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ReverseSearch.kt
[s25]: ../clients/web/apps/web/src/reverse-history.tsx
[s26]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineDetail.kt
[s27]: ../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs
[ComicReaderView]: ../clients/windows/src/Park.App/Views/ComicReaderView.cs
[MediaPlayerView]: ../clients/windows/src/Park.App/Views/MediaPlayerView.cs
[NovelReaderView]: ../clients/windows/src/Park.App/Views/NovelReaderView.cs
[s28]: ../clients/linux/src/ui/browse.rs
[s29]: ../clients/web/apps/web/src/pages/work-page.tsx
[s30]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailComments.kt
[s31]: ../clients/windows/src/Park.App/Views/WorkDetailSection.cs
[s32]: ../clients/linux/src/ui/browse/comments.rs
[s33]: ../clients/web/apps/web/src/content-controls.tsx
[s34]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MediaAlbum.kt
[s35]: ../clients/apple/App/SiteAlbumPage.swift
[s36]: ../clients/windows/src/Park.App/Views/AlbumViews.cs
[s37]: ../clients/linux/src/ui/browse/community.rs
[s38]: ../clients/web/apps/web/src/pages/album-page.tsx
[s39]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteInstallDialogs.kt
[s40]: ../clients/windows/src/Park.App/Views/RepositoryActions.cs
[s41]: ../clients/linux/src/ui/sites/maintenance.rs
[s42]: ../clients/web/apps/web/src/source-packages-controls.tsx
[s43]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BatchSites.kt
[s44]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteOrderPage.kt
[s45]: ../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs
[s46]: ../clients/linux/src/ui/sites/tools.rs
[s47]: ../clients/web/apps/web/src/home-preferences.tsx
[s48]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SourceOptions.kt
[s49]: ../clients/apple/App/SiteSettingsPage.swift
[s50]: ../clients/windows/src/Park.App/Views/SiteAccountDialog.cs
[s51]: ../clients/linux/src/ui/site_settings.rs
[s52]: ../clients/web/apps/web/src/source-login-controls.tsx
[s53]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BrowserConfirmation.kt
[s54]: ../clients/apple/App/SiteConfirmation.swift
[s55]: ../clients/windows/src/Park.App/Views/SiteReview.cs
[s56]: ../clients/linux/src/browser/site.rs
[s57]: ../clients/web/apps/web/src/main.tsx
[s58]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteInteractions.kt
[s59]: ../clients/apple/App/HistoryShelf.swift
[s60]: ../clients/windows/src/Park.App/Views/SiteInteractionDialog.cs
[s61]: ../clients/linux/src/ui/extras.rs
[s62]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BlockSettings.kt
[s63]: ../clients/apple/App/ContentRulePage.swift
[s64]: ../clients/windows/src/Park.App/Views/DetailTagMenu.cs
[s65]: ../clients/linux/src/settings.rs
[s66]: ../clients/web/apps/web/src/block-preferences.tsx
[s67]: ../clients/windows/src/Park.App/Controls/WorkCardBuilder.cs
[s68]: ../clients/windows/src/Park.App/Views/PresetRules.cs
[s69]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt
[s70]: ../clients/web/apps/web/src/shared/work-card.tsx
[s71]: ../clients/web/apps/web/src/result-filters.tsx
[s72]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/CategoryManager.kt
[s73]: ../clients/apple/App/FavoriteShelf.swift
[s74]: ../clients/windows/src/Park.App/Views/CategoryManagerDialog.cs
[s75]: ../clients/linux/src/ui/categories.rs
[s76]: ../clients/web/apps/web/src/collection-controls.tsx
[s77]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HistoryPage.kt
[s78]: ../clients/windows/src/Park.App/Views/FavoriteShelfView.cs
[s79]: ../clients/linux/src/ui/mod.rs
[s80]: ../clients/web/apps/web/src/pages/library-page.tsx
[s81]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FavoriteMigration.kt
[s82]: ../clients/web/apps/web/src/library-migration.tsx
[s83]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LibraryUpdates.kt
[s84]: ../clients/apple/App/FavoriteUpdatesPage.swift
[s85]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt
[s86]: ../clients/web/apps/web/src/settings-page.tsx
[s87]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SubscriptionEditor.kt
[s88]: ../clients/apple/App/SubscriptionPage.swift
[s89]: ../clients/web/apps/web/src/subscriptions-page.tsx
[s90]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/UpdateWork.kt
[s91]: ../clients/apple/App/SubscriptionScheduler.swift
[s92]: ../clients/windows/src/Park.App/Services/SubscriptionChecks.cs
[s93]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AuthorPlaylistPages.kt
[s94]: ../clients/windows/src/Park.App/Views/AuthorPlaylistViews.cs
[s95]: ../clients/linux/src/ui/author_lists.rs
[s96]: ../clients/web/apps/web/src/author-playlists.tsx
[s97]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicOptions.kt
[s98]: ../clients/apple/App/ReaderAppearance.swift
[s99]: ../clients/linux/src/ui/reader.rs
[s100]: ../clients/web/apps/web/src/image-reader-layout.tsx
[s101]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ChapterReader.kt
[s102]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt
[s103]: ../clients/apple/App/NovelReader.swift
[s104]: ../clients/linux/src/ui/reader/text/tools.rs
[s105]: ../clients/web/apps/web/src/novel-reader.tsx
[s106]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelSpeech.kt
[s107]: ../clients/linux/src/ui/reader/text.rs
[s108]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ChapterTranslation.kt
[s109]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DictionaryManager.kt
[s110]: ../clients/apple/App/AppleTagPacks.swift
[s111]: ../clients/windows/src/Park.App/Views/DictionarySettings.cs
[s112]: ../clients/web/apps/web/src/tag-repository-controls.tsx
[s113]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Translation.kt
[s114]: ../clients/apple/App/ContentTranslation.swift
[s115]: ../clients/windows/src/Park.App/Views/DiscoveryTitles.cs
[s116]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoReader.kt
[s117]: ../clients/apple/App/MovieReader.swift
[s118]: ../clients/linux/src/media/player.rs
[s119]: ../clients/web/apps/web/src/pages/reader-page.tsx
[s120]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoControls.kt
[s121]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoiceDirectory.kt
[s122]: ../clients/apple/App/VoiceDirectoryPage.swift
[s123]: ../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs
[s124]: ../clients/linux/src/media/voice.rs
[s125]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoicePlayer.kt
[s126]: ../clients/windows/src/Park.App/Views/VoiceTimeline.cs
[s127]: ../clients/web/apps/web/src/voice-timeline.tsx
[s128]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoicePlaybackService.kt
[s129]: ../clients/windows/src/Park.App/Services/DesktopAudio.cs
[s130]: ../clients/linux/src/media/mpris.rs
[s131]: ../clients/web/apps/web/src/media-session.ts
[s132]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LiveChat.kt
[s133]: ../clients/linux/src/media/live.rs
[s134]: ../clients/web/apps/web/src/live-chat.tsx
[s135]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LivePlayer.kt
[s136]: ../clients/apple/App/BroadcastRecordings.swift
[s137]: ../clients/windows/src/Park.App/Views/RecordingShelf.cs
[s138]: ../clients/web/apps/web/src/recording-controls.tsx
[s139]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt
[s140]: ../clients/apple/App/DownloadQueue.swift
[s141]: ../clients/linux/src/media/downloads/actions.rs
[s142]: ../clients/web/apps/web/src/pages/downloads-page.tsx
[s143]: ../clients/web/apps/web/src/runtime-settings.tsx
[s144]: ../clients/linux/src/media/downloads.rs
[s145]: ../clients/web/apps/web/src/data-controls.tsx
[s146]: ../clients/windows/src/Park.App/Views/ChapterDirectory.cs
[s147]: ../clients/apple/App/BundleReaderPage.swift
[s148]: ../clients/windows/src/Park.App/Views/BundleView.cs
[s149]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BundleReader.kt
[s150]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DownloadTaskMenu.kt
[s151]: ../clients/apple/Sources/ParkCore/Downloads.swift
[s152]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicImport.kt
[s153]: ../clients/linux/src/ui/collections/files.rs
[s154]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicExports.kt
[s155]: ../clients/windows/src/Park.App/Views/ComicExportControls.cs
[s156]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FolderLibrary.kt
[s157]: ../clients/windows/src/Park.App/Views/FolderShelf.cs
[s158]: ../clients/linux/src/ui/folders.rs
[s159]: ../clients/web/apps/web/src/folder-books.tsx
[s160]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/StoragePage.kt
[s161]: ../clients/windows/src/Park.App/Views/StorageSettings.cs
[s162]: ../clients/web/apps/web/src/storage-controls.tsx
[s163]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkDownload.kt
[s164]: ../clients/apple/App/SiteDownload.swift
[s165]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineGame.kt
[s166]: ../clients/apple/App/SiteGame.swift
[s167]: ../clients/windows/src/Park.App/Views/GamePlayerView.cs
[s168]: ../clients/web/apps/web/src/extended-pages.tsx
[s169]: ../clients/apple/App/IsolatedSitePage.swift
[s170]: ../clients/windows/src/Park.App/Views/WebVideoView.cs
[s171]: ../clients/linux/src/browser/game.rs
[s172]: ../clients/web/apps/api/src/game-sessions.ts
[s173]: ../clients/apple/App/GameSaveMenu.swift
[s174]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/GameResources.kt
[s175]: ../clients/apple/App/GameResources.swift
[s176]: ../clients/windows/src/Park.App/Views/GameResourceView.cs
[s177]: ../clients/web/apps/web/src/pages/game-download-list.tsx
[s178]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernBooks.kt
[s179]: ../clients/apple/App/TavernLibraryPage.swift
[s180]: ../clients/windows/src/Park.App/Views/TavernCatalogView.cs
[s181]: ../clients/linux/src/ui/tavern.rs
[s182]: ../clients/web/apps/web/src/tavern-editor.tsx
[s183]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt
[s184]: ../clients/apple/App/TavernSessionsPage.swift
[s185]: ../clients/windows/src/Park.App/Views/TavernSessionView.cs
[s186]: ../clients/web/apps/web/src/tavern-chat.tsx
[s187]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernLibrary.kt
[s188]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnboardingSetup.kt
[s189]: ../clients/windows/src/Park.App/Views/OnboardingView.cs
[s190]: ../clients/linux/src/app/onboarding.rs
[s191]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MainActivity.kt
[s192]: ../clients/windows/src/Park.App/Shell/MainWindow.cs
[s193]: ../clients/web/apps/web/src/app-lock.tsx
[s194]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailOverview.kt
[s195]: ../clients/apple/App/ParkDesignSystem.swift
[s196]: ../clients/web/apps/web/src/cover-image.tsx
[s197]: ../clients/windows/src/Park.App/Interop/NativeWindowHelper.cs
[s198]: ../clients/web/apps/web/src/preference-fields.tsx
[s199]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Backups.kt
[s200]: ../clients/apple/Sources/ParkCore/ProgressSession.swift
[s201]: ../clients/windows/src/Park.App/Views/LocalBackupCatalog.cs
[s202]: ../clients/linux/src/app.rs
[s203]: ../clients/apple/Sources/ParkCore/BackupImport.swift
[s204]: ../clients/web/apps/api/src/backup.ts
[s205]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RuntimeLogPage.kt
[s206]: ../clients/apple/App/RuntimeLogPage.swift
[s207]: ../clients/linux/src/diagnostics.rs
[s208]: ../clients/web/apps/web/src/pages/logs-and-licenses.tsx
[s209]: ../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ClientUpdates.kt
