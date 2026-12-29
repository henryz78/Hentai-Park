# 全平台交互任务检查表

[审计结论与优先级](../INTERACTION_AUDIT.md) · [复现记录](EVIDENCE.md) · [平台交互方式](PLATFORMS.md) · [分类与音声](SITES.md) · [实施与回归](IMPLEMENTATION.md)

## 使用方法

按用户任务查找位置，先看修复前行为，再用右侧条件设计回归。编号沿用[第二轮功能对照](../../FEATURE_PARITY_R2.md)的 105 个动作，合并共用一条操作路径的相邻动作。新增 X 项检查多处共用的组件和原对照未单列的流程。每行链接按 Android、Apple、Windows、Linux、Web 排列，带 ² 的链接是同一端的第二处入口。链接指向当前文件。带行号的链接提示保留 `85eeaea0` 的定位信息。已修复行为与运行结果见[逐项记录](IMPLEMENTATION.md#逐项结果)。Apple 三种形态的共享入口合列，平台专属限制以[平台说明](../../PLATFORMS.md)为准。

- **实测**限明确写出形态和动作的样本，环境、实际数据与未验证部分见[证据边界](EVIDENCE.md#证据边界)。**源码**涉及实现条件、调用和可定位风险。**待验**或右栏给出建议的操作与判据，不表示已通过或已判缺陷。I 编号对应[问题清单](../INTERACTION_AUDIT.md#问题清单)。
- 安卓分别验手机、平板。Apple 分别验 iPhone、iPad、Mac。Web 分别验手机与桌面。再加 Windows 和 Linux，共九种形态。链接表示可以从该处开始检查，不能据此判断每种形态都具备相同功能。例如桌面不承接手机音量键，系统禁止的行为必须说明替代方式或限制。
- 修复前按已跟踪文件扫描 Android 应用 144 个 Kotlin、Apple App 39 个 Swift 与 ParkCore 36 个 Swift、Windows Park.App 87 个 C# / XAML、Linux 54 个 Rust、Web 前端 114 个 TS / TSX 和设计系统 1 个 TSX，共 475 个文件。用控件、事件、路由、焦点、取消、加载与错误状态等标识找入口，再按下表追读相关分支，并补查共享核心、Windows 书库、Web API、样式和插件。未逐行审读所有文件。匹配次数不代表可用动作数或完成率。
- 实施后每个形态分别记录构建与环境、输入方式、初始范围、操作序列、可见反馈、真实请求或写入、返回后的状态和结果。结论用通过、失败、受平台限制或未验证。不可把 105 项乘以九种形态当作实测次数。

| 任务 | 用户要完成的事 | 优先回归 |
| --- | --- | --- |
| [A · 找内容](#a-发现搜索与详情) | 推荐、范围、搜索、反搜、榜单、评论和相册 | I06–I10、I12、I13、I22、I24、I28 |
| [B · 站点](#b-站点管理与内容规则) | 安装、验证、原站互动、屏蔽、预览和批量管理 | I09、I14、I17、I18、I23 |
| [C · 收藏](#c-收藏历史与追更) | 选择、迁移、历史、追更、订阅与作者列表 | I01–I05、I15、I19、I20 |
| [D · 阅读](#d-阅读标注与翻译) | 画面、翻页、定位、朗读、词包与翻译 | 同一位置、单作覆盖、取消 |
| [E · 播放](#e-视频音声与直播) | 点播、音声目录、字幕、后台、直播与录制 | I09、手势和退出 |
| [F · 文件](#f-下载离线与文件) | 队列、离线、导入、目录授权、导出与清理 | I01、I11、I14、I25 |
| [G · 游戏与酒馆](#g-游戏与酒馆) | 释放按键、存档、资源、对话、分支和版本 | I12、I21、I26、I27 |
| [H · 系统](#h-引导隐私与维护) | 引导、锁、无痕、网络、备份、日志与升级 | I02、I16–I18、I21 |
| [X · 共用交互](#x-跨任务组件与状态) | 导航与窗口、输入、错误、表单、外部服务等 | 跨页、跨窗、重启与异常 |
| [跨任务回归场景](#跨任务回归场景) | 连续操作、故障注入和重开后的数据 | 无痕、迁移、恢复、播放、长期使用 |

## A 发现、搜索与详情

| 编号与动作 | 修复前观察与保留项 | 操作及通过条件 | 源码入口 |
| --- | --- | --- | --- |
| A01 分站推荐和进入站点 | 实测 Android 手机分站有独立进入与隐藏动作。Web 继续看轨道可左右移动，部分语言挤走标题行命令（I13） | 从推荐尾项开详情后返回原项。隐藏某站推荐不等于停用站点。省流量模式仍能手动进入 | [安卓][a-homeshelves] [Apple][i-parkapp-l2127] [Win][w-discoveryfeed] [Linux][l-home] [Web][b-discover-page] |
| A02、A03、A04 内容范围、媒体类型、音声和重置 | 源码有两个范围，Windows 明确筛发现分区，Web 重置还清地址参数。音声单列，不能重复落入其他 | 交叉选择两维，再一次重置。核对实际分区、摘要和重开值。移动端收起面板后仍知当前范围，无组合命中时可放宽 | [安卓][a-domainnavigation-l353] [Apple][i-parkapp-l2146] [Win][w-discoverandsearchviews-l107] [Linux][l-home-l114] [Web][b-discover-page-l438] |
| A05 选择参与站点、聚合检索 | [实测范围与标题不符](EVIDENCE.md#聚合搜索的实际参与范围)。Windows 展开后逐项保存，Android 弹窗点应用后才生效，Web 也有排除偏好 | 分别选零、一、多个。取消不扩大范围，排除站不收到聚合词。单站迟到、失败、需验证或重试时其他组仍可读，失败重试不清其他组 | [安卓][a-aggregatesearch-l504] [Apple][i-aggregatesearchpage-l243] [Win][w-searchsuggestions-l19] [Linux][l-collections-l18] [Web][b-search-page-l663] |
| A06 站内搜索、筛选与排版 | Android 直接进入或从聚合点“全部”均丢布局。Web 纯改布局重复搜索，两个站内入口的默认视图不同，Linux 换频道残留旧词。见 I06–I10 和[旧分类继续提交的 I28](EVIDENCE.md#分类页签和动态候选) | 关键词、标签、空词带条件、从分类进入各切两次视图。短目录无输入，长目录只显示本地查找。带勾选和零匹配分别打开作品搜索再后退。验证上游删除候选和加载失败。核对有效条件、实际请求、布局、清空草稿与返回位置 | [安卓][a-discovery-l898] [安卓²][a-discovery-l1065] [Apple][i-sourcedirectory-l1016] [Apple²][i-chartpage-l1016] [Win][w-discoverandsearchviews-l1301] [Win²][w-discoverandsearchviews-l995] [Linux][l-browse-l55] [Linux²][l-filters-l359] [Web][b-search-page-l942] [Web²][b-source-page-l289] |
| A07 排行榜、周期和条目 | 各端有独立榜单实现。Web 演示验证切周期、临时查看隐藏项、设置及搜索目标恢复，详见[其他样本](EVIDENCE.md#其余已运行样本) | 作品打开详情，人物、店铺、类型按能力进资料或资源搜索。换周期防止旧结果回写。配置分组保留各自选择，目标加载失败后可重试 | [安卓][a-rankings] [Apple][i-chartpage] [Win][w-rankingsview] [Linux][l-rankings] [Web][b-rankings] |
| A08、A09 选图、裁剪、服务、历史与清除 | 各端区分图片准备和提交。Web 实测换损坏图后保留原图操作，未上传。源码有无痕分支 | 换图失败保留旧候选，取消裁剪不上传。按服务组全选只影响本组。提交前说清接收方，失败能单组重试。无痕不新增记录，清历史不删原图 | [安卓][a-reversesearch] [Apple][i-reverseimagepage] [Win][w-reverseimagesearchview] [Linux][l-reverse] [Web][b-search-page-l92] |
| A10 详情、原文标签与动作 | 源码将标签搜索、详情主动作、原站链接分开。Android 小说返回实测显示最近进度 | 译名切回原文，组合标签再打开目标站，确认发送的是原值。无章节、需验证、仅预览、无有效封面和只支持外链各有准确动作。返回保留详情位置 | [安卓][a-onlinedetail] [Apple][i-sourcedirectory] [Win][w-detailandconsumptionviews-l317] [Linux][l-browse] [Web][b-work-page] |
| A11 评论和回复 | Android 回复有单独返回栈。Apple 区分内联与可继续取回复。Web 支持单独的回复加载状态 | 打开二层回复、换序、加载下一页、断线重试。先退回复再退详情，父项位置保留，迟到评论不串到下一部。只读站不出现发送动作 | [安卓][a-detailcomments-l59] [Apple][i-sourcedirectory-l3009] [Win][w-workdetailsection-l66] [Linux][l-comments] [Web][b-content-controls-l236] |
| A12 相册和附件 | 站点相册有单独入口与资源加载，Web 有取消，Linux 按能力开放 | 封面 → 相册 → 第 N 个附件 → 返回。核对图片和视频顺序、页号、失败重试与关闭后的释放。断网不能用占位图冒充已保存附件 | [安卓][a-mediaalbum] [Apple][i-sitealbumpage] [Win][w-albumviews] [Linux][l-community] [Web][b-album-page] |
| A13 跳页、回跳与游标 | Android 追踪页码时保留旧列表，Web 合并时检查重复游标。各端有跳页相关入口 | 依次试 0、超上限、提前末页、重复游标和中途取消。只有到达新位置才替换，失败保留旧页及重试，不让无限自动追加淹没错误 | [安卓][a-discovery-l753] [Apple][i-sourcedirectory-l1487] [Win][w-discoverandsearchviews-l531] [Linux][l-browse-l464] [Web][b-source-feed-l18] |

## B 站点管理与内容规则

| 编号与动作 | 修复前观察与保留项 | 操作及通过条件 | 源码入口 |
| --- | --- | --- | --- |
| B01 从仓库选择、安装与更新 | 各端有“仅选当前结果”。仓库导入保留跨筛选勾选，已安装项不应当成默认勾选的新站点 | 新装、已装、可更新和不可用混排。搜索、改分类、全选两次、仅选当前结果、取消、更新失败重试。核对最终清单、版本、权限、原启停和会话 | [安卓][a-siteinstalldialogs-l139] [Apple][i-sourcedirectory-l595] [Win][w-repositoryactions-l245] [Linux][l-maintenance-l474] [Web][b-source-packages-controls-l311] |
| B02、B12 单站与批量启停 | Web 取可见且已安装的交集，只请求需变化项，部分失败保留待重试项。Apple 改筛选清勾选。Linux 全选未随子项同步（I14） | 筛至一项再进批量操作。启用、停用、混合、未安装和边操作边刷新分别验计数。失败不伪装成成功，不重做已成功项 | [安卓][a-batchsites-l33] [Apple][i-sourcedirectory-l686] [Win][w-repositoryactions-l276] [Linux][l-maintenance-l120] [Web][b-source-page-l804] |
| B03、B13 测速、手动顺序与批量置顶置底 | Android 文案区分临时测速排序与手排。Windows 移动前重置测速排序。Linux 有无列表或需配置分支 | 同时含快、慢、超时、未配置和不支持站。测到一半取消，不误报最慢。置顶后同组选中项和剩余项均保持相对顺序。还原测速不丢手排 | [安卓][a-siteorderpage] [Apple][i-sourcedirectory] [Win][w-repositoryactions-l315] [Linux][l-tools] [Web][b-home-preferences-l83] |
| B04 站点账号、状态和退出 | Web 账号面板与站点选项分别管理，区分正在读取、信息已存但未验证、已登录与读取失败。Windows 单独账号对话框，Linux 有托管账号分支 | 切站、换账号、关闭重开和手动刷新。不能显示上次凭据，登录失败保留可修订输入，不影响其他站。退出和解除托管分开确认，账号刷新不覆盖旁边的草稿 | [安卓][a-sourceoptions] [Apple][i-sitesettingspage] [Win][w-siteaccountdialog] [Linux][l-site_settings] [Web][b-source-account-sheet-l95] |
| B05 浏览器验证和重试 | 各端有验证中转。Apple 明确未完成状态，Web 由发起页面重读 | 验证取消、过期、已完成、运行组件不可用。只重试原任务，保留原词、分页和未提交表单。不得自动重发有副作用的评论、订阅或下载命令 | [安卓][a-browserconfirmation] [Apple][i-siteconfirmation] [Win][w-verificationview-l12] [Win²][w-sitereview-l12] [Linux][l-site] [Web][b-source-login-controls] |
| B06 原站互动 | 原站动作由插件声明，Android 有已点赞但不支持取消的分支。Apple 原站收藏与本地书库分开 | 无登录、未授权、已执行、可撤销、不可撤销和超时待确认分别操作。明确对象、账号和发送站点，重复点击至多提交一次，本地收藏状态不跟着变 | [安卓][a-siteinteractions] [Apple][i-historyshelf-l381] [Win][w-siteinteractiondialog] [Linux][l-extras] [Web][b-content-controls] |
| B07、B08 标签和作者屏蔽 | 存在详情标签、卡片菜单与规则编辑多个入口。Android 图文标签复用长按菜单。Web 同一作者可另有关联作品 | 同名作者、多作者、带命名空间标签各加一次再撤销。使用原词匹配，显示的是实际作用范围，用户返回列表后有明确恢复路径 | [安卓][a-detailmetadata] [Apple][i-contentrulepage] [Win][w-detailtagmenu] [Linux][l-browse-l1907] [Web][b-detail-tag-actions] |
| B09 屏蔽预设、别名和扩大范围 | Web 五个多行字段实测会吞回车（I17），保存跨区（I18）。各端能看到预设和别名的编辑路径 | 普通与扩大范围分别启停，主词数不含别名。改名、删空、重置一组、无扩展条目、错误表达式和取消分别验证。预览与实际规则一致 | [安卓][a-blocksettings] [Apple][i-contentrulepage] [Win][w-presetrules] [Linux][l-settings-l1130] [Web][b-block-preferences] |
| B10、B11 暂显屏蔽项和公开预览 | Web [服务端](../../../clients/web/apps/api/src/index.ts "85eeaea0 · L205")只将单因预览隐藏标为可恢复，前端按此决定放行。Android 按能力显示预览开关 | 准备仅命中屏蔽、仅预览、同时命中和均未命中四项。关闭隐藏预览只能放行第二项。临时查看不解除全局规则，换站和退出后的范围明确 | [安卓][a-discovery-l1040] [Apple][i-sourcedirectory] [Win][w-discoverandsearchviews-l1182] [Linux][l-browse] [Web][b-result-filters-l51] |
| B14 调整发现分组与恢复默认 | Windows 的批量列表仅有具体分区（I23）。Android、Apple、Linux、Web 均有默认分支。此操作独立于站内分类和本地收藏分类 | 混合原始分区的两站先移到同一分区，再各自还原。更新和重开后核对上游默认值、发现结果、搜索范围、收藏身份和站点设置 | [安卓][a-batchsites-l82] [Apple][i-sourcedirectory-l499] [Win][w-repositoryactions-l286] [Linux][l-maintenance-l137] [Web][b-source-page-l995] |
| B15 卸载第三方插件 | Android 按项预检、记录失败项，Windows 确认前过滤内置，Web 还校验安装摘要。Linux 单独维护可卸载列表 | 混选内置和第三方，只列实际可卸载名单。取消零写入，确认后版本变化须复核。部分完成只重试余项，不删本地作品或擅自更改其他站点 | [安卓][a-batchsites-l39] [Apple][i-sourcedirectory-l504] [Win][w-repositoryactions-l323] [Linux][l-maintenance-l34] [Web][b-source-page-l837] |

## C 收藏、历史与追更

| 编号与动作 | 修复前观察与保留项 | 操作及通过条件 | 源码入口 |
| --- | --- | --- | --- |
| C01 收藏、分类管理与选择 | [I01–I05、I19、I20](EVIDENCE.md#选择和批量操作)涉及多选入口、实际目标、空选和恢复。Windows 分类编辑能提示重名，Linux 空名称点击无反馈 | 分别从详情和列表进入，试空名、重名、重排、删除分类与移出分类。显示归属，不能把移出某分类变成取消收藏。选择时切布局与筛选按不同规则处理 | [安卓][a-categorymanager] [安卓²][a-libraryfilters-l127] [Apple][i-favoriteshelf-l620] [Apple²][i-windowlibrary-l170] [Win][w-categorymanagerdialog-l142] [Win²][w-favoriteshelfview-l227] [Linux][l-categories-l14] [Linux²][l-library-l110] [Web][b-collection-controls] [Web²][b-library-page-l367] |
| C02 历史、逐项移除和清空 | Android、Web 的清空范围可能大于当前文字结果。Apple 确认区分选择和清空。Windows 清空会比较版本。Linux 另有集合命令 | 准备同作多章及跨站同名数据。核对按记录删除与按范围清空。确认后若另一窗改变集合，重新核实目标。重查收藏、已读、进度与下载，确保只改明示范围 | [安卓][a-historypage] [Apple][i-historyshelf-l575] [Win][w-favoriteshelfview-l341] [Linux][l-library-l495] [Web][b-library-page-l310] |
| C03 跨站复制与迁移 | Android 从原作寻找同类可搜索站。Linux 也有从目标挑原作的路径。Windows 与 Web 结果文案区分复制和迁移 | 测无候选、同名多候选、目标已收藏、部分章节无法匹配、目标写失败和中途取消。先预览可转移内容，不能因部分匹配或保存失败删除原收藏 | [安卓][a-favoritemigration] [Apple][i-favoriteshelf] [Win][w-favoriteshelfview-l558] [Linux][l-browse-l2357] [Web][b-library-migration] |
| C04、C05 追更与新章自动下载 | Android 手动检查和自动下载配置分开，Windows 区分当前分类与全部，Web 有独立更新列表。开关存在不能证明后台已经执行 | 分别对空分类、已读和未读、多章与单章检查。提示检查范围、跳过、失败和新章数。开启前交代存储与网络影响。重查不重复入队，取消只影响本次检查 | [安卓][a-libraryupdates] [Apple][i-favoriteupdatespage] [Win][w-favoriteupdatesview] [Linux][l-collections-l499] [Web][b-subscriptions-page] |
| C06 订阅目标、检查与未读 | 订阅、原站关注、本地收藏是不同写入。Windows 详情有作品订阅，其他维度依站点能力。新版 Android [标签菜单](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailMetadata.kt "85eeaea0 · L277")要求过滤订阅能力 | 相同译名不同原值、同名不同域、重复添加、暂停、取消、已读和删除分别验。展示原目标与生效条件。打开更新能返回原订阅，不把“全部已读”作用到作品章节 | [安卓][a-subscriptioneditor] [Apple][i-subscriptionpage] [Win][w-detailandconsumptionviews-l237] [Linux][l-collections-l440] [Web][b-subscriptions-page] |
| C07 定时检查与通知重入 | Android 有系统任务，Apple 区分系统调度，Windows 在运行期间计时，Linux 有锁定与无痕判断，Web 有实例任务。触发条件和可见通知须分别检查 | 自动与手动分开测。周期关闭、无痕、应用锁、拒绝通知权限及系统超时分别核对是否应执行、提示和留痕。锁屏无内容泄露。通知重入先解锁，路由正确且旧选择不串页 | [安卓][a-updatework-l118] [Apple][i-subscriptionscheduler-l83] [Win][w-subscriptionchecks-l93] [Linux][l-mod-l1189] [Web][b-index-l918] |
| C08 保存、续播与移除作者列表 | 各端有作者列表入口，需上游提供可用作者链接。队列位置和作品进度各有身份 | 从作者页保存两份同名列表，续播第二集。重开、失效、作者改名、当前集删除和末集结束均有明确后继。移除只删该列表 | [安卓][a-authorplaylistpages] [Apple][i-favoriteshelf] [Win][w-authorplaylistviews] [Linux][l-author_lists] [Web][b-author-playlists] |

## D 阅读、标注与翻译

| 编号与动作 | 修复前观察与保留项 | 操作及通过条件 | 源码入口 |
| --- | --- | --- | --- |
| D01、D15 单双页、独立封面与拆宽页 | 各端有配对或跨页逻辑。Windows 的单页拆分排除条漫与双页。Android 平板实测单作阅读方向与第 3 页重入，见[样本](EVIDENCE.md#其余已运行样本) | 用奇数页、首尾宽图、竖图和横图混排。中途改方向、旋转或开分栏，独立封面不错位，左右半页无遗漏。进度仍定位原图，切全局偏好不覆盖单作 | [安卓][a-comicoptions-l341] [Apple][i-readerappearance-l260] [Win][w-comicreaderview-l432] [Linux][l-reader-l777] [Web][b-image-reader-layout] |
| D02、D11、D12、D13、D14 裁白边、灰度、反色、暖色与遮光 | 裁切和颜色处理有不同层次。Windows 更改灰度等触发图像处理，暖色、遮光更新显示层。Apple 配置使用草稿 | 每项独立、叠加、重置和取消。白底文字、纯色页、透明图、原有黑边均不丢内容。明确立即生效或重开生效，原文件、导出与其他作品不变 | [安卓][a-comicoptions-l356] [Apple][i-readerappearance-l269] [Win][w-comicreaderview-l249] [Linux][l-reader] [Web][b-image-reader-layout] |
| D03、D16 音量键、点击区域和反向 | Android 按开关接管音量键，[iOS 和 iPadOS 不支持此用途](../../PLATFORMS.md#ios)。桌面和 Web 核对方向、键盘、点击区与可见按钮 | 正反方向、条漫、缩放、双击、选区、目录和系统音量调节分别测。开启时每次有效输入只翻一页，关闭后归还系统，面板打开时不误翻 | [安卓][a-chapterreader-l411] [Apple][i-readerappearance] [Win][w-comicreaderview-l579] [Linux][l-reader-l639] [Web][b-image-reader-layout-l513] |
| D04 书签和标注 | Android 手机实测原文跳回与高亮。各端有标注或书签管理，编辑页与阅读页是不同位置 | 短按书签、选文标注、编辑、取消、删除。换字号和单双语后重开仍定位同一原文，重名段落不串，保存失败能保留草稿而不报告成功 | [安卓][a-novelreader-l652] [Apple][i-novelreader-l951] [Win][w-novelreaderview-l381] [Linux][l-tools1] [Web][b-novel-note-editor] |
| D05、D06 长文朗读、停止与语速 | Android 逐块送到系统引擎，Web 用浏览器语音和[字符边界](../../../clients/web/apps/web/src/novel-speech.ts)。Windows 有音频释放，Linux 有子进程生命周期 | 从段中开始，跨空段、长段、代理对与章末。改速后无丢字，停止、切章、锁定和退出后旧段不复活，无可用语音时提示如何恢复。实际发声仍待设备验收 | [安卓][a-novelspeech] [Apple][i-novelreader-l811] [Win][w-novelreaderview-l543] [Linux][l-text-l267] [Web][b-novel-reader-l656] |
| D07 自动滚动与速度 | Web 应用锁事件会停止自动滚动，分页与连续模式分开。各端速度入口不一定在同一层 | 在正文中启停、调速、手动拖动、开目录、切后台和到章末。停止意图优先，恢复位置不跳顶，弹窗下不继续滚，滚动中也能靠可见动作停下 | [安卓][a-novelreader] [Apple][i-novelreader] [Win][w-novelreaderview-l437] [Linux][l-text] [Web][b-novel-reader-l501] |
| D08 翻译授权、原文和双语 | Android 保留已完成片段，Windows 全文失败提示保留原文。加载中和阅读位置可能并发变化 | 未授权时能先读原文。说明发送内容与服务，取消不发请求。部分失败只重试缺段，返回、换页、切语言不把旧译文写到新任务，选区和进度仍按原文定位 | [安卓][a-chaptertranslation] [Apple][i-novelreader] [Win][w-novelreaderview-l472] [Linux][l-tools-l134] [Web][b-novel-reader] |
| D09 标签词包与离线查词 | 站点、语言和词包更新是独立维度。Web 取消文案保留已安装包，Apple 有刷新列表 | 离线、缺包、版本冲突、取消、安装与删除。保留原标签及已安装可用版本，不因查不到而自动改用联网翻译。下载提醒和手动安装可分别控制 | [安卓][a-dictionarymanager] [Apple][i-appletagpacks] [Win][w-dictionarysettings] [Linux][l-dictionaries] [Web][b-tag-repository-controls] |
| D10 翻译当前发现页 | 各端有当前页标题翻译或翻译状态，Linux 有失败重试。展示翻译不应覆盖插件字段 | 改语言和范围后故意让旧翻译晚到，验证未串页。新增卡片按当前模式处理，恢复原文不重取作品。搜索、复制原文与订阅目标不被译名替换 | [安卓][a-translation] [Apple][i-contenttranslation-l72] [Win][w-discoverytitles] [Linux][l-home-l423] [Web][b-discovery-translation] |

## E 视频、音声与直播

| 编号与动作 | 修复前观察与保留项 | 操作及通过条件 | 源码入口 |
| --- | --- | --- | --- |
| E01、E02 点播恢复、拖动与倍速 | Android 拖动分预览和提交。Windows 直播关闭原生倍速。Web [静音片段实测](EVIDENCE.md#点播和直播的控件边界)取消回原位，播放设置关闭能还焦点 | 暂停和播放中分别拖动，取消、松手、切后台、重开。预览不写进度，松手只定位一次并恢复原播放意图。长按临时加速释放后回原倍速，方向键不抢滑块和输入焦点 | [安卓][a-videoreader-l96] [安卓²][a-videogestures-l366] [Apple][i-moviereader-l213] [Apple²][i-moviereader-l327] [Win][w-mediaplayerview-l66] [Linux][l-player-l238] [Linux²][l-player-l425] [Web][b-media-surface-l294] [Web²][b-reader-page-l1154] |
| E03、E04 按音声类型和语言找作品 | 各端都另有对作品元数据的筛选。未标注不等于纯音频或原版。I09 涉及入口、清除和筛空，详见[作用范围](SITES.md#音声的三个作用范围) | 用纯音频、含视频、混合、未标注与四类语言交叉测试。快捷条件与面板值、计数一致。清本地条件不请求原站，下一页继续应用，筛空仍能撤销或翻页 | [安卓][a-discovery-l1035] [Apple][i-sourcedirectory-l985] [Win][w-discoverandsearchviews-l1176] [Linux][l-browse-l342] [Web][b-result-filters-l35] |
| E05、E06 进入音声目录、选曲与过滤 | Android 区分“目录为空”和“没有符合条件的曲目”。Web 目录另按来源和作品保存当前条件，Windows 有曲目条件控件 | 进两层同名目录，开第二曲再筛掉该曲。播放归属清楚，父级能退回，字幕、封面不误成播放项。清除只影响本作品，返回时站点过滤保持 | [安卓][a-voicedirectory-l397] [Apple][i-voicedirectorypage-l234] [Win][w-voicedirectoryview-l19] [Linux][l-voice-l530] [Web][b-work-page-l485] |
| E07、E08 外置字幕与跨曲时间轴 | Android、Apple、Windows、Web 都区分时长是否齐全。Linux 播放器也判断能否合并。单曲时间和整部时间需有明显区别 | 用 60 秒、90 秒两曲，点第二曲第 5 秒字幕应落在总轴 65 秒。补测边界、未知时长、切字幕、加载迟到、损坏文件与自动换曲。不能合并时保留单曲定位 | [安卓][a-voiceplayer-l1005] [Apple][i-voicedirectorypage-l68] [Win][w-voicetimeline-l113] [Linux][l-player-l1077] [Web][b-voice-timeline-l105] |
| E09 后台与系统媒体控制 | Android 有播放服务，Apple 接远程命令，Windows 处理播放所有权，Linux 有 MPRIS，Web 有 Media Session。系统调度和实际支持随设备变化 | 播放 A 后开 B，切后台、耳机暂停、回前台、停止、锁定后再解锁。控件与标题只控制当前一份会话。中断后尊重原暂停意图，权限受限仍可前台使用 | [安卓][a-voiceplaybackservice] [Apple][i-moviereader-l33] [Win][w-desktopaudio] [Linux][l-mpris] [Web][b-media-session] |
| E10 直播、弹幕与退出 | Apple 有连接和重试状态。Windows 将接收任务接到取消令牌，Web 区分停止与断开。直播不沿用点播续播位置 | 换房、断线、重连、关闭弹幕、返回并重开。连接与显示状态一致，无重复接收或串房，离开后旧消息不再更新页面。直播不显示无效的进度、跳转或倍速命令 | [安卓][a-livechat] [Apple][i-moviereader-l804] [Win][w-voicetimeline-l153] [Linux][l-live] [Web][b-live-chat] |
| E11 录制、停止与分卷 | 录制和退出播放器是两件事。Android、Apple、Web 都有停止中状态，Windows 有分卷查看。iOS 后台可能被系统暂停 | 设置时长和容量，连续点停止，切后台或遇到磁盘不足。只发一次停止，能从下载看到结束原因和有效分卷。按顺序回放，不能把中断或未录区间报告为完整 | [安卓][a-liveplayer] [Apple][i-broadcastrecordings] [Win][w-recordingshelf] [Linux][l-live] [Web][b-recording-controls] |

## F 下载、离线与文件

| 编号与动作 | 修复前观察与保留项 | 操作及通过条件 | 源码入口 |
| --- | --- | --- | --- |
| F01 队列、所选与单项暂停继续 | Android 已完成本地书仍可点暂停和继续（I11）。Web 从可见任务排除损坏项，Windows 用扩展选择并单独刷新进度 | 混选排队、运行、暂停、完成、损坏、录制和游戏。对照标题、实际命令目标和队列状态。任务完成或换筛选立即重算资格，不因进度刷新丢勾选。删除与取消分开 | [安卓][a-offlinelibrary-l1038] [Apple][i-downloadqueue-l458] [Win][w-downloadlist-l18] [Win²][w-libraryandsettingsviews-l71] [Linux][l-actions-l273] [Web][b-downloads-page-l263] |
| F02 调并发及生效时间 | 站点、任务、每任务资源和页面图片加载数易混用。Linux 文案说明调低不会打断在途任务，Web 单列三种下载限制 | 改最小、最大、越界、非整数，清空后取消，再保存重开。错误定位字段并保留其他草稿。验证新开任务实际限额，说明对运行中任务的影响 | [安卓][a-settingspage-l547] [Apple][i-downloadqueue-l807] [Win][w-libraryandsettingsviews-l100] [Linux][l-actions-l160] [Web][b-runtime-settings] |
| F03、F04 离线打开漫画与小说 | Android 小说有缓存、本地、在线路径。Windows、Linux 区分正文和图片。[Web 在线优先取本地与直接离线入口](../../web/DEVELOPMENT.md)回退策略不同 | 从章节页入队，完成后断开站点连接，从下载打开、跨章、重进。校验章名、原页或文本位置。再删一份演示文件，区分可重试、损坏和在线回退，直接离线不冒充已修复 | [安卓][a-chapterreader-l568] [安卓²][a-novelreader-l346] [Apple][i-parkapp-l1139] [Win][w-comicreaderview-l685] [Win²][w-libraryandsettingsviews-l281] [Linux][l-view-l288] [Web][b-data-controls-l454] [Web²][b-data-controls-l461] |
| F05、F06 音声包、文章与附件 | 各端有离线内容与预览标识。Android 音声包复用播放器，Web 文章的下载入口按当前章查状态，见[模拟结果](EVIDENCE.md#增量复核) | 混排文字、图片、视频、附件与预览，保存后查顺序、权限标识、曲目字幕对应。缺一项仍能读其余，给出局部恢复。只删除下载副本不影响原站或其他作品 | [安卓][a-bundlereader-l104] [安卓²][a-bundlereader-l236] [Apple][i-bundlereaderpage-l44] [Win][w-bundleview-l92] [Linux][l-voice-l327] [Web][b-data-controls-l434] |
| F07、F08 离线点播、实际格式与回退 | [共享媒体实现](../../../native/park-media/src/download.rs "85eeaea0 · L670")存在分段和封装路径。[Web 导出](../../../clients/web/apps/api/src/data-service.ts "85eeaea0 · L349")区分多文件。各端最终成品仍须实验 | 直链、普通 HLS、初始化段改变、独立音轨、损坏分段分别测。对照实际文件、列表说明和导出后缀。断开站点后能起播、拖动、续播才算完成，回退清单不可标成单个 MP4 | [安卓][a-videoreader-l390] [安卓²][a-downloadtaskmenu-l262] [Apple][i-parkapp-l1139] [Win][w-libraryandsettingsviews-l291] [Linux][l-view-l288] [Web][b-data-controls-l452] |
| F09 导入漫画归档 | Android 平板实测 12 页演示书可以重开，Web 无效归档能报错。Apple 删除提示区分导入副本和原始归档 | 正常、重复、损坏、超限、取消文件选择、空间不足。导入一次只生成一份可读副本。报告跳过和失败原因，原归档不变，部分成果可识别和清理 | [安卓][a-comicimport] [Apple][i-downloadqueue-l406] [Win][w-libraryandsettingsviews-l122] [Linux][l-files] [Web][b-data-controls-l875] |
| F10 导出 CBZ 与 PDF | Android 有分卷参数，Windows 有导出作业，Web 先读 PDF 计划。各端保存位置和系统分享方式不同 | 选章节、顺序及分卷大小，超限给出可执行值。中止、目标重名、无权限与写满分别验。用独立阅读器打开成品，查页序、末页、卷数、原图及跨章边界 | [安卓][a-comicexports] [Apple][i-downloadqueue] [Win][w-comicexportcontrols] [Linux][l-actions] [Web][b-downloads-page-l50] [Web²][b-data-controls-l824] |
| F11 只读引用文件夹 | 五端有目录引用路径，Windows 按书和文件名保存位置，Web 受浏览器目录授权能力限制。与复制入库区别说明 | 选择父目录，加页重排后仍回原文件名。页被移除、授权撤回、设备断开时给重选或移除引用。移除、清理与恢复备份均不得改原目录 | [安卓][a-folderlibrary] [Apple][i-downloadqueue-l1173] [Win][w-foldershelf-l145] [Linux][l-folders] [Web][b-folder-books-l79] |
| F12 清理已读下载 | 各端有独立清理动作。已读、读到末页、下载完成与勾选状态不能互相代替 | 准备完读、读一半、未读、手动标记、只读引用与本地导入。确认前说清受影响对象和例外，取消零写入。执行后核验实际移除数与剩余文件，保留收藏和进度 | [安卓][a-storagepage-l103] [Apple][i-downloadqueue-l118] [Win][w-storagesettings-l39] [Linux][l-actions-l38] [Web][b-storage-controls-l42] |
| F13 选视频分集和线路 | 原生有入队前选线入口，Linux 另开子窗。Web [两档实测](EVIDENCE.md#视频选集线路和重试)先提交，暂停或失败后才能在任务中选线（I25） | 单线可直接确认，多线明确自动或自选。切线不丢分集，失效不静默替换。显示哪些已接收、哪些未提交，重试只对失败集，关闭不重复入队 | [安卓][a-workdownload-l59] [Apple][i-sitedownload-l60] [Win][w-chapterdirectory-l41] [Linux][l-player-l29] [Web][b-collection-controls-l98] [Web²][b-downloads-page-l603] |

## G 游戏与酒馆

| 编号与动作 | 修复前观察与保留项 | 操作及通过条件 | 源码入口 |
| --- | --- | --- | --- |
| G01、G02 进入 HTML 或兼容 Flash 游戏 | 各端有游戏容器与 Ruffle 路径。iOS 隔离游戏有系统版本要求，Windows 还依赖浏览组件，Web 有服务端会话 | 同站两作分别打开、关闭再进。仅按声明呈现可用入口，存档互不串用。运行时缺失、请求失败或不支持时给明确原因及可用出口，不开放额外域或减少隔离 | [安卓][a-onlinegame-l426] [Apple][i-sitegame-l35] [Apple²][i-isolatedsitepage-l139] [Win][w-gameplayerview-l55] [Win²][w-webvideoview-l113] [Linux][l-game-l242] [Web][b-extended-pages-l780] [Web²][b-game-sessions] |
| G03 虚拟键和焦点释放 | Android 有按键状态，Apple 离开时释放，Windows、Linux 也有松开处理。Web [实测画面失焦](EVIDENCE.md#web-导入游戏存档)发出对应松开请求 | 按住、滑出、双指、取消、关手柄、失焦、锁定再回前台。每个有效按下最终都有释放，不连发陈旧输入。打字、全屏和系统返回与游戏键各归本层 | [安卓][a-onlinegame-l825] [Apple][i-sitegame-l48] [Win][w-gameplayerview-l102] [Linux][l-game-l173] [Web][b-extended-pages-l1013] |
| G04 导入和导出存档 | 原生有确认，Web 选文件后就提交。现行格式可替换已有记录，旧兼容格式可合并，见 [I26 复现](EVIDENCE.md#web-导入游戏存档) | 用两条现有记录、一条写入值和来源不匹配样本。先说明游戏、范围、合并或替换、可否撤回。取消零写入，不匹配拒绝，失败不谎报成功。导出仅覆盖承诺的存储类型 | [安卓][a-onlinegame-l734] [Apple][i-gamesavemenu-l144] [Win][w-gameplayerview-l140] [Linux][l-game-l314] [Web][b-extended-pages-l1081] [Web²][b-game-sessions-l235] |
| G05 游戏资源、直链与外部服务 | Android、Linux 有重新下载从头开始的提示，Web 区分文件丢失和任务失败，Apple、Windows 有游戏资源队列 | 同作多个渠道、多个文件、仅需复制、需登录、需原站互动分别判断。开外部应用前告知目的地，授权不得跨账号复用。失败回到原资源，明确重新下载成本 | [安卓][a-gameresources] [Apple][i-gameresources] [Win][w-gameresourceview] [Linux][l-extras] [Web][b-game-download-list] |
| G06、G10 角色卡、世界书和旧版本 | 五端均有文本版本入口。Web 实测新建角色卡退出时有草稿说明，需与消息编辑冲突区分。旧文本版本不等于整库备份 | 导入、创建、改名、拖排或移动词条、关联、预览旧版、取消和另存。仅预览不改原作。保存冲突保留草稿，删除前列明引用影响，失败可继续编辑 | [安卓][a-tavernbooks-l117] [安卓²][a-tavernlibrary-l373] [Apple][i-tavernlibrarypage-l280] [Win][w-taverncatalogview-l120] [Linux][l-tavern-l243] [Web][b-tavern-editor-l393] |
| G07 发送、停止、保存与切换 | Windows 有生成进度和保存失败暂存提示，Web 卸载会取消请求，普通与无痕会话分离。真实服务未测试 | 先确认服务、发送范围和会话。模拟流式中断、空结果、停止、重试、切会话和无痕。迟到内容不得串入其他对话，暂存、已发、已保存区分。上翻阅读时不强制回底 | [安卓][a-tavernconversation-l133] [Apple][i-tavernsessionspage-l39] [Win][w-tavernsessionview-l423] [Linux][l-tavern-l770] [Web][b-tavern-chat-l315] |
| G08、G16、G17 重新生成、候选和续写 | 各端区分续写与重新生成。Web 使用预置候选切换，实测只更新原会话相应消息。预置候选不证明生成过程正确 | 在末条为用户、角色、截断或生成中的四种状态试操作。说明将替换、接续还是切换。无候选不可切换，切换不请求模型，失败不覆盖已保存回复 | [安卓][a-tavernconversation-l317] [Apple][i-tavernsessionspage-l293] [Win][w-tavernsessionview-l141] [Linux][l-tavern-l631] [Web][b-tavern-chat-l428] |
| G09 摘要预览与采用 | Apple 保留来源快照，Linux 保存前再对照文档，Windows 有预览窗。Web 展示生成预览和采用入口 | 先预览、编辑、取消，再模拟另一窗口追加消息后采用旧摘要。提示内容已经变化，选择重新生成或继续核对，不把过期摘要直接提交 | [安卓][a-tavernconversation-l245] [Apple][i-tavernsessionspage-l114] [Win][w-tavernsessionview-l503] [Linux][l-tavern-l844] [Web][b-tavern-chat-l781] |
| G11 导出当前会话 | Web 有“保存并导出会话”，Apple 走系统文件导出，Linux 临时文件写成后再保存。与角色卡导出和整库备份分别验 | 选有分支、候选和关联资源的会话，核对导出前是否保存、包含范围和目标。取消不显示完成，无关会话、连接凭据不进入文件。导出失败可重试 | [安卓][a-tavernconversation-l324] [Apple][i-tavernsessionspage-l397] [Win][w-tavernsessionview-l292] [Linux][l-tavern-l527] [Web][b-tavern-chat-l287] |
| G12、G13、G14 分支、回滚与删除 | Web [五条演示消息实测](EVIDENCE.md#酒馆分支放弃提示与编辑冲突)从第三条分支得到三条，回滚到第二条剩两条，删除第二条剩一条。原会话未变 | 从首、中、末条分别试。分支保留原会话，回滚保留当前条，删除含当前条。取消、重复提交、真实未保存修改和仅字段顺序变化分开判定（I27） | [安卓][a-tavernconversation-l430] [Apple][i-tavernsessionspage-l189] [Win][w-tavernsessionview-l221] [Linux][l-tavern-l682] [Web][b-tavern-chat-l636] |
| G15 编辑单条与版本冲突 | Web 空白不能保存，但提交前就关编辑器，冲突后重开丢草稿（I27）。各端仍需确认是否真正落盘 | 改有候选的中间消息，保存前由另一窗推进版本。拒绝旧写入，同时保留新输入。刷新前可复制，合并后只改目标消息，取消不改版本 | [安卓][a-tavernconversation-l348] [Apple][i-tavernsessionspage-l291] [Win][w-tavernsessionview-l237] [Linux][l-tavern-l628] [Web][b-tavern-chat-l588] |

## H 引导、隐私与维护

| 编号与动作 | 修复前观察与保留项 | 操作及通过条件 | 源码入口 |
| --- | --- | --- | --- |
| H01 首次启动与中途退出 | 原生有分区选择和初始设置。Web 先判断实例登录、年龄确认、引导状态。恢复书库不应跳过本机确认 | 新安装、覆盖更新、上一步、拒绝、旋转或刷新、最后一步写失败。说明可后改的偏好，保留必需确认。仅保存成功后进入主界面，再开不重复引导 | [安卓][a-onboardingsetup-l159] [Apple][i-parkapp-l3401] [Win][w-onboardingview] [Linux][l-onboarding] [Web][b-main-l178] |
| H02 应用锁、超时和回到任务 | Android 考虑系统认证中状态，Apple 校验设备所有者，Windows 有锁层，Linux 处理窗口失焦，Web 将底层内容置为不可交互 | 在详情、播放、表单和确认框里触发超时。失败或取消不能点击或聚焦底层，成功恢复安全上下文。多窗分别核对，锁定前未提交的删除和外部跳转不得重放 | [安卓][a-mainactivity-l987] [Apple][i-parkapp-l271] [Win][w-mainwindow-l1303] [Linux][l-mod-l871] [Web][b-app-lock-l82] |
| H03 无痕范围 | [I02](EVIDENCE.md#无痕与手动已读)涉及手动写。还须分开自动记录、联想、模型会话、订阅检查与显式收藏。无痕不保证站点和网络不可见 | 进入前、选中后、请求在途和另窗切换分别验。核对历史、进度、已读、联想、通知、临时会话和重启结果。恢复正常模式后不补写无痕行为 | [安卓][a-mainactivity-l846] [Apple][i-parkapp-l181] [Win][w-mainwindow-l1454] [Linux][l-settings-l381] [Web][b-settings-page-l456] [Web²][b-collection-controls-l104] |
| H04、H05 封面模糊、失焦遮挡与系统捕获 | Android 有安全窗口标志，Windows 请求系统排除捕获，Apple 处理非活跃及捕获状态，Linux 有失焦遮挡。Web 可模糊封面。iOS 不提供通用防截屏 | 列表、详情、相册、缓存命中和重用卡片先检查是否闪现清晰图。再分别测任务切换、失焦和真实系统截录。按系统能力表述，锁层、模糊和截屏保护不能互相替代 | [安卓][a-coverpicture-l46] [安卓²][a-mainactivity-l838] [Apple][i-parkdesignsystem-l1272] [Apple²][i-parkapp-l319] [Win][w-workcardbuilder-l69] [Win²][w-nativewindowhelper-l66] [Linux][l-browse-l1081] [Linux²][l-mod-l854] [Web][b-cover-image-l55] |
| H06、H07 省流量、备用 DNS 和网络错误 | 原生提供省流和备用 DNS 入口，Web 有省流量设置，代理与访问环境依[部署配置](../../../clients/web/DEPLOYMENT.md)。Linux 网络偏好随保存提交 | 切换各级省流后分别观察封面、自动预取、主动搜索及手动下载。错误要区分离线、登录和站点不可达。重试保持筛选，保留证书校验、域名限制和站点会话隔离 | [安卓][a-settingspage-l649] [Apple][i-parkapp-l3275] [Win][w-libraryandsettingsviews-l1251] [Linux][l-settings-l375] [Linux²][l-settings-l468] [Web][b-settings-page-l438] |
| H08 密码、分区与恢复确认 | [Web 两档实测](EVIDENCE.md#备份范围预览和确认)敏感项强制加密，旧密码提示在撤销加密后仍留。Android 提示合并范围，Windows 本机和外部文件共用确认 | 切每组、选择敏感项后反选、密码不符、文件取消、换文件和过期预览。计数、保护状态、文案、实际提交一致。取消零写入，错误就地纠正。检查深色对比（I16） | [安卓][a-backups-l289] [Apple][i-parkapp-l2911] [Win][w-localbackupcatalog-l60] [Linux][l-settings-l810] [Web][b-settings-backup-l69] |
| H09 自动备份与保留 | Android、Apple 提示本机恢复边界。Windows 有周期和保留份数。Linux 开关直接写 24 小时或关闭。Web 服务有定时检查 | 区分实际执行时机和设置值。关停与重启、无空间、已有手动备份、超过保留份数分别测试。手动备份不被轮换清理，失败不推进上次成功状态 | [安卓][a-backups-l165] [Apple][i-parkapp-l2845] [Win][w-libraryandsettingsviews-l1560] [Linux][l-settings-l699] [Linux²][l-app-l403] [Web][b-settings-page-l607] [Web²][b-maintenance-l25] |
| H10 恢复、合并与跨平台结果 | 范围遵循[备份契约](../../DEVELOPMENT.md#备份)。Web 演示 JSON 预览与合并的新增计数一致。其他格式和平台仍待往返验证 | 比对收藏、原文位置、书签、标注、订阅、站点设置和会话、角色与关联资源。不可恢复项、未装站点、冲突副本明确列出。失败回滚，旧页面不可回写覆盖新库。下载文件另核对 | [安卓][a-backups-l315] [Apple][i-backupimport] [Win][w-libraryandsettingsviews-l1535] [Linux][l-settings-l870] [Web][b-settings-backup-l135] [Web²][b-backup-l642] |
| H11 诊断、导出与清除 | 五端都有诊断界面，记录范围遵循[运行诊断](../../DEVELOPMENT.md#运行诊断)。自动记录、主动导出和用户分享需分开说明 | 用演示故障看空态、刷新、复制或保存、拒绝授权、清除和关闭调试。只出现允许的字段及文案，取消不显示已分享，清日志不能清书库 | [安卓][a-runtimelogpage] [Apple][i-runtimelogpage] [Win][w-libraryandsettingsviews-l1715] [Linux][l-diagnostics] [Web][b-logs-and-licenses] |
| H12 客户端、站点与运行时更新 | Android 有下载、安装和继续入口。iOS 侧载、Mac 和桌面安装包、Web 实例更新按各端分发方式处理。WebView2 缺失和站点更新是另外两条路径 | 检查最新、离线、包不可用、下载中断、用户取消安装、重新打开。只有实际运行版本变化才显示已升级，保留书库、进度、会话和配置。外部更新明确下一步和返回点 | [安卓][a-clientupdates-l252] [Apple][i-parkapp-l3342] [Win][w-libraryandsettingsviews-l1704] [Linux][l-settings-l903] [Web][b-settings-page-l631] |

## X 跨任务组件与状态

| 编号与动作 | 修复前观察与保留项 | 操作及通过条件 | 源码入口 |
| --- | --- | --- | --- |
| X01 主导航、返回栈和多窗口 | Android 宽高共同决定底栏或侧栏，阅读页另有预测性返回。Apple 用窗口和导航视图，Windows 有工作标签，Linux 有页面栈，Web 有浏览器历史 | 从第三页结果进详情、阅读、开面板，再退回。分别取消和完成返回手势。每次只退一层，同一目标从通知、深链接、后台标签打开不继承上页选择或待提交动作 | [安卓][a-rootnavigation-l30] [安卓²][a-readerbackpreview-l31] [Apple][i-parkapp-l57] [Apple²][i-parkapp-l603] [Win][w-mainwindow-l1116] [Linux][l-mod-l379] [Web][b-main-l576] |
| X02 键盘、命令与冲突 | Apple 菜单读取当前焦点窗口，Windows 缩放和快捷键有阅读及锁定判断，Linux Esc 考虑文本输入，Web 阅读判断修饰键 | 在文本框、滑块、选单、播放器、阅读页依次按方向、空格、Esc 和平台快捷键。输入时不误翻页，按键释放、失焦和返回后无连发。平台保留命令不被劫持 | [安卓][a-mainactivity-l687] [Apple][i-parkapp-l360] [Win][w-mainwindow-l294] [Linux][l-mod-l1076] [Web][b-reader-input-l2] [Web²][b-media-surface-l294] |
| X03 对话框、菜单与底部面板 | Web 确认框、账号与目录面板、离线面板关闭后焦点可落到页面根，播放器设置能还焦点。Linux 子窗和页面退出路径有差异（I12） | 鼠标、键盘、系统返回、点外部、下滑各测。打开时焦点在有效项，危险操作默认可取消。模态期间背景不可交互。关闭后聚焦原触发器或其逻辑后继，未消失的选择保留 | [安卓][a-offlinelibrary-l526] [Apple][i-gamesavemenu-l144] [Win][w-categorymanagerdialog-l131] [Linux][l-filters-l87] [Linux²][l-categories-l174] [Web][b-index-l335] [Web²][b-source-account-sheet-l95] |
| X04 输入法、联想、链接与编号直达 | Android、Apple、Web 有组合输入判断。Windows 全局框支持粘贴，Linux 有联想和按用户名或主页进入的路径。联想、直接打开与全文搜索应能区分 | 中日文选词、阿拉伯语加编号、粘贴多种链接、改词后旧联想迟到。选词回车不搜索，第二次只提交一次。多候选先辨认站点，无法识别不要无提示地把私有链接发给全部站点 | [安卓][a-searchfield-l256] [安卓²][a-aggregatesearch-l308] [Apple][i-aggregatesearchpage-l67] [Apple²][i-aggregatesearchpage-l176] [Win][w-mainwindow-l632] [Win²][w-searchsuggestions-l139] [Linux][l-suggestions-l79] [Linux²][l-community-l56] [Web][b-search-combobox-l140] [Web²][b-search-combobox-l219] |
| X05 文章混排、附件与原站动作 | Apple 按内容块展示正文和画廊，Windows 按详情内容块分支，Linux 有附件展示，Web 可内嵌阅读。与纯漫画章节路径不同 | 长按选文、点图放大、滑到视频、返回、复制编号、展开评论、站内标签再返回。保留原顺序、阅读位置和预览限制。媒体关闭即停，文本选择不触发打开详情 | [安卓][a-feedarticle-l60] [安卓²][a-detailmoreactions-l63] [Apple][i-articlebody-l14] [Win][w-detailandconsumptionviews-l425] [Linux][l-voice-l780] [Web][b-reader-page-l443] [Web²][b-work-page-l248] |
| X06 短视频、连续播放与手势竞争 | Android 横向拖动与纵向切换分别处理。Windows 短视频或短剧画面在多集时响应滚轮。Apple、Linux 有继续加载，Web 过滤交互子控件上的滑动 | 比较左右拖、上下切、长按、双击、点收藏、滚动设置和系统边缘返回。一次只认一种意图，只有当前项发声。分页空、重复游标和真正末页分开，切后台释放临时倍速 | [安卓][a-verticalmovies-l1946] [安卓²][a-verticalmovies-l1986] [Apple][i-moviereader-l567] [Win][w-mediaplayerview-l243] [Linux][l-sequence-l430] [Web][b-short-video-l84] |
| X07 单项收藏、撤销与跨页刷新 | Android 有短时撤销与分类动作。其他客户端有独立单项或管理入口。阅读、详情、搜索和书架可能同时显示同作 | 从结果、详情、播放或阅读中可达的入口分别切换，再返回和重开。新收藏取消分类不能留下半成品，已收藏改分类不重复收藏。撤销只作用于原事务，失败回显真实状态 | [安卓][a-workundo-l23] [安卓²][a-workfavoriteaction-l16] [Apple][i-favoriteshelf] [Win][w-favoritecommand] [Linux][l-library] [Web][b-favorite-button] |
| X08 单页另存、分享与系统授权 | Apple 有相册授权判断，Android 分享页面副本，Windows 有分享与另存入口，Web 操作绑定已选阅读页。Linux 单独检查文件与外部打开能力 | 在拆宽页、滤镜、未加载或受限页调用。说明分享原图还是当前画面。取消、拒绝、无目标应用和目标重名各有退路。不能把受保护目录、临时会话地址或未选页面交给接收方 | [安卓][a-comicpageactions-l13] [Apple][i-readerappearance-l380] [Win][w-comicpagemenu-l48] [Linux][l-files] [Linux²][l-extras-l447] [Web][b-reader-page-actions-l32] |
| X09 AI 服务与外发确认 | Android 返回可丢未保存提示词（I21），Apple 保存后清临时密钥字段，Windows 连接对话框有清除密钥选项，Web 独立连接编辑 | 修改地址、切换连接、获取模型列表、取消、保存失败、清空密钥和关闭窗口。区分保留原密钥与删除。仅在明确触发后才联系所选服务，告知发送内容，不带站点凭据 | [安卓][a-taverncreation-l42] [安卓²][a-tavernservice] [Apple][i-tavernservicepage-l31] [Win][w-tavernsessionview-l316] [Linux][l-tavern-l506] [Web][b-tavern-connections] |
| X10 创作、草稿、预览和采用 | Android、Apple、Web 有生成草稿流程，Windows 世界书有草稿恢复，Linux 有会话草稿存储。不能从有草稿推断所有编辑器都能恢复 | 用演示文本输入，关闭、重开、改版本、取消生成、预览差异、采用部分和撤销。预览不覆盖已保存版本。标清仅当前窗、本机或已保存。无痕、换用户和清除后不恢复旧私密草稿 | [安卓][a-taverncreation-l220] [Apple][i-tavernservicepage-l108] [Win][w-tavernloreeditorview-l31] [Linux][l-draft-l63] [Web][b-tavern-editor-l471] |
| X11 设置立即生效与显式保存 | Linux 预览列数和常亮取消可还原，自动备份开关独立写入。Web 同页存在即时与草稿提交（I17、I18）。Apple 分组设置与独立表单也需区分 | 先改未保存文本，再切即时开关、换分区、从另一窗口保存、返回。每个成功提示都指明已写范围，失败回滚开关并保留文本。取消仅撤回本组草稿，旧值不覆盖新版 | [安卓][a-settingspage] [Apple][i-parkapp-l3275] [Win][w-libraryandsettingsviews-l1251] [Linux][l-settings-l535] [Linux²][l-settings-l699] [Web][b-settings-page-l94] [Web²][b-runtime-settings] |
| X12 异步错误、运行时与权限变化 | Android 站点确认、Apple 验证、Linux 站点打开和 Web 异步操作有各自入口。Windows [实测缺少 WebView2](EVIDENCE.md#增量复核)与一般启动失败的操作不同 | 模拟断网、超时、取消、缺组件、恢复、换站和站点停用。提示只提供适合的动作。旧任务结束不再改新页面，重试只重做未完成部分，外部安装或登录后回到原任务 | [安卓][a-manualsitereader-l147] [Apple][i-siteconfirmation] [Win][w-mainwindow-l449] [Linux][l-browse-l150] [Web][b-request-timeout] [Web²][b-maintenance-status] |
| X13 大字、缩放、折叠和宽度切换 | Android 有折叠可用窗格计算，Apple 有共享排版，Windows 有应用缩放，Linux 受主题与系统字体影响，Web 以可用宽度重排 | 将主报告四个例子各放到临界宽度两侧验证。开键盘、转屏、分栏、改字体、反复收放工具区。核对输入栏上下间距和可见范围，收键盘后命令归属正确。菜单锚点有效，最后一行能露出并获得焦点，命令数量与真实可用空间匹配 | [安卓][a-foldviewport-l33] [Apple][i-parkdesignsystem] [Win][w-mainwindow-l272] [Linux][l-theme] [Web][b-desktop-navigation] |
| X14 语言、读屏和反馈 | Android 网格与列表勾选语义不同（I19）。Web 长译文、备份对比及工具栏键盘模式分别见 I13、I16、I24。其余端仍要检查动态名称和控件角色 | 八语言逐一查文案和占位符，原文、编号、网址混排查方向。用本端读屏核对名称、状态、顺序和等价动作。加载、空态、部分成功与错误可感知，不逐帧播进度，减弱动态效果后仍可判断结果 | [安卓][a-offlinelibrary-l912] [Apple][i-parkdesignsystem] [Win][w-workcardbuilder] [Linux][l-library] [Web][b-i18n] [Web²][b-settings-backup-l196] |

## 跨任务回归场景

用可丢弃的演示库复测。每次记录操作前的数据、用户看到的结果和重开后实际保留的内容。表中是通过条件，已执行范围见[补充验证记录](IMPLEMENTATION.md#跨平台修复复核)。

| 关联任务 | 操作 | 通过条件 |
| --- | --- | --- |
| A01 推荐刷新 | Web 分别启用只支持搜索的站点、请求失败的推荐站和正常推荐站，再混合启用。 | 无推荐来源时仍有搜索或站点管理入口。没有发出有效刷新请求时不报成功。部分失败时能看到成功站点的结果。 |
| A05、H03 无痕搜索 | Web 无痕搜索一个演示词，确认有命中。打开书库，再后退、前进、刷新，检查地址、历史状态和最近搜索。 | 搜索时有结果，离开后不从浏览器历史恢复该词。关闭无痕后不补记。 |
| C03 迁移 | 用“第1章 上”分别匹配“第1章 下”、两个同名章、已下架同名章及唯一可见同名章。勾选进度与移除原收藏，分别试完整和不完整目录。 | 错篇、重名和已下架目标都不接收进度。唯一匹配可以复制，目录不完整或有未匹配进度时仍保留原收藏。 |
| C01、F01 批量范围 | Web 倒序显示第 3、2、1 章，单选第 2 章，执行“按章节正序标为已读”。Apple 为两个站点各准备已完成、暂停和下载中的任务，再按单站筛选。 | Web 仅标记第 1 章，提交前能看到范围和数量。Apple 暂停和继续分别只处理筛选内符合条件的任务，勾选后进一步限于所选。 |
| D01、D15 阅读器 | Android 7.0、7.1 与较新系统分别打开漫画和小说，显隐工具并翻页。在支持关闭动画的系统上再测一次。 | 进入页面不崩溃。关闭动画后能直接到达可操作的最终状态。 |
| E01、E02 续播 | 在 Windows 点播、Android 音声和 Linux 播放器中让首次保存失败，暂停并恢复写入。另测持续失败、强制结束演示进程及 Linux 播完后关闭与重播。 | 同位置可重试，持续失败有提示。重开后从最后成功保存的位置继续。内部回零不覆盖结尾，主动重播可更新进度。 |
| E07–E09 音声 | 合并总长 25 小时的演示曲目，跳到 1.900 秒字幕。另测同名相邻曲目、首尾禁用、切换专辑和两个播放器争用系统控制。 | Windows 总时长不回绕，定位保留小数秒。Apple 读屏能辨方向。Web 连播遵循当前专辑开关。Linux 只发布当前播放器的跳转和能力变化。 |
| G07、H03 无痕切换 | 普通模式同时打开播放器与会话。切换无痕后播放、输入、暂停，再关闭无痕、关窗、重开。另测普通草稿写入中继续输入和转后台。 | 对比切换前后的记录。无痕内容不落盘、不补写。普通模式下已确认的草稿可恢复，迟到写入不覆盖新输入。 |
| H02、H04 多窗口 | 启用安全屏幕和应用锁，在 Linux 媒体窗或 macOS 设置窗与主窗间切换，再切到其他应用。失焦期间更换内容。 | 失焦窗口的画面、标题和读屏输出均不透露受保护内容。重新激活时应用锁仍有效。系统截图和窗口总览另记平台实测结果。 |
| F11、H02、H09 损坏与恢复 | 在演示副本上分别模拟设置截断、非对象、读取被拒、恢复副本缺失。Apple 另测坏文件夹引用和计划备份失败。 | 重试不积累损坏副本，不绕过锁，权限错误不改写原件。健康引用与页码仍在。两个设置入口看到相同失败状态，成功重试后同步清除。 |
| H08、X08 外部文件 | Android 和 Apple 分别选取大小恰好达到 128 MiB、超过上限 1 字节和长度未知的文件。复制中取消或模拟空间不足。Android 分享前移走文件。 | 恰好达到上限的文件仍需格式校验。超限、取消或复制失败不启动合并，不遗留临时副本。分享失败能返回原列表。 |
| H10 跨端备份 | 准备未收藏小说、漫画第 0 页、手动标为未读及零秒播放记录。清除历史后从原生端导出，恢复到空库再导出至 Web。更新 Web 进度并下架一章，再导入旧包两次。 | 文字偏移、页码、总页数和读态各自保留。无媒体记录时不生成播放时间。本地目录属性和较新进度不回退，已下架章不重现，使用过期版本号更新仍被拒绝。 |
| C01、C06、H10 长期使用 | 扩大收藏、去重记录和章节规模，重复全选、滚动、订阅检查和单章预览。中断后换租约重试。 | 分别记录首屏耗时、存活卡片数、预览耗时与峰值内存。选择随作品保留，过期任务不能提交，旧内容不重发，预览不改变主库。 |

[a-homeshelves]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HomeShelves.kt
[i-parkapp-l2127]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L2127"
[w-discoveryfeed]: ../../../clients/windows/src/Park.App/Views/DiscoveryFeed.cs
[l-home]: ../../../clients/linux/src/ui/sites/home.rs
[b-discover-page]: ../../../clients/web/apps/web/src/pages/discover-page.tsx
[a-domainnavigation-l353]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DomainNavigation.kt "85eeaea0 · L353"
[i-parkapp-l2146]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L2146"
[w-discoverandsearchviews-l107]: ../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs "85eeaea0 · L107"
[l-home-l114]: ../../../clients/linux/src/ui/sites/home.rs "85eeaea0 · L114"
[b-discover-page-l438]: ../../../clients/web/apps/web/src/pages/discover-page.tsx "85eeaea0 · L438"
[a-aggregatesearch-l504]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AggregateSearch.kt "85eeaea0 · L504"
[i-aggregatesearchpage-l243]: ../../../clients/apple/App/AggregateSearchPage.swift "85eeaea0 · L243"
[w-searchsuggestions-l19]: ../../../clients/windows/src/Park.App/Views/SearchSuggestions.cs "85eeaea0 · L19"
[l-collections-l18]: ../../../clients/linux/src/ui/collections.rs "85eeaea0 · L18"
[b-search-page-l663]: ../../../clients/web/apps/web/src/pages/search-page.tsx "85eeaea0 · L663"
[a-discovery-l898]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt "85eeaea0 · L898"
[a-discovery-l1065]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt "85eeaea0 · L1065"
[i-sourcedirectory-l1016]: ../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L1016"
[i-chartpage-l1016]: ../../../clients/apple/App/ChartPage.swift "85eeaea0 · L1016"
[w-discoverandsearchviews-l1301]: ../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs "85eeaea0 · L1301"
[w-discoverandsearchviews-l995]: ../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs "85eeaea0 · L995"
[l-browse-l55]: ../../../clients/linux/src/ui/browse.rs "85eeaea0 · L55"
[l-filters-l359]: ../../../clients/linux/src/ui/browse/filters.rs "85eeaea0 · L359"
[b-search-page-l942]: ../../../clients/web/apps/web/src/pages/search-page.tsx "85eeaea0 · L942"
[b-source-page-l289]: ../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L289"
[a-rankings]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Rankings.kt
[i-chartpage]: ../../../clients/apple/App/ChartPage.swift
[w-rankingsview]: ../../../clients/windows/src/Park.App/Views/RankingsView.cs
[l-rankings]: ../../../clients/linux/src/ui/sites/rankings.rs
[b-rankings]: ../../../clients/web/apps/web/src/rankings.tsx
[a-reversesearch]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ReverseSearch.kt
[i-reverseimagepage]: ../../../clients/apple/App/ReverseImagePage.swift
[w-reverseimagesearchview]: ../../../clients/windows/src/Park.App/Views/ReverseImageSearchView.cs
[l-reverse]: ../../../clients/linux/src/ui/sites/reverse.rs
[b-search-page-l92]: ../../../clients/web/apps/web/src/pages/search-page.tsx "85eeaea0 · L92"
[a-onlinedetail]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineDetail.kt
[i-sourcedirectory]: ../../../clients/apple/App/SourceDirectory.swift
[w-detailandconsumptionviews-l317]: ../../../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs "85eeaea0 · L317"
[l-browse]: ../../../clients/linux/src/ui/browse.rs
[b-work-page]: ../../../clients/web/apps/web/src/pages/work-page.tsx
[a-detailcomments-l59]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailComments.kt "85eeaea0 · L59"
[i-sourcedirectory-l3009]: ../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L3009"
[w-workdetailsection-l66]: ../../../clients/windows/src/Park.App/Views/WorkDetailSection.cs "85eeaea0 · L66"
[l-comments]: ../../../clients/linux/src/ui/browse/comments.rs
[b-content-controls-l236]: ../../../clients/web/apps/web/src/content-controls.tsx "85eeaea0 · L236"
[a-mediaalbum]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MediaAlbum.kt
[i-sitealbumpage]: ../../../clients/apple/App/SiteAlbumPage.swift
[w-albumviews]: ../../../clients/windows/src/Park.App/Views/AlbumViews.cs
[l-community]: ../../../clients/linux/src/ui/browse/community.rs
[b-album-page]: ../../../clients/web/apps/web/src/pages/album-page.tsx
[a-discovery-l753]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt "85eeaea0 · L753"
[i-sourcedirectory-l1487]: ../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L1487"
[w-discoverandsearchviews-l531]: ../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs "85eeaea0 · L531"
[l-browse-l464]: ../../../clients/linux/src/ui/browse.rs "85eeaea0 · L464"
[b-source-feed-l18]: ../../../clients/web/apps/web/src/source-feed.ts "85eeaea0 · L18"
[a-siteinstalldialogs-l139]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteInstallDialogs.kt "85eeaea0 · L139"
[i-sourcedirectory-l595]: ../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L595"
[w-repositoryactions-l245]: ../../../clients/windows/src/Park.App/Views/RepositoryActions.cs "85eeaea0 · L245"
[l-maintenance-l474]: ../../../clients/linux/src/ui/sites/maintenance.rs "85eeaea0 · L474"
[b-source-packages-controls-l311]: ../../../clients/web/apps/web/src/source-packages-controls.tsx "85eeaea0 · L311"
[a-batchsites-l33]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BatchSites.kt "85eeaea0 · L33"
[i-sourcedirectory-l686]: ../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L686"
[w-repositoryactions-l276]: ../../../clients/windows/src/Park.App/Views/RepositoryActions.cs "85eeaea0 · L276"
[l-maintenance-l120]: ../../../clients/linux/src/ui/sites/maintenance.rs "85eeaea0 · L120"
[b-source-page-l804]: ../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L804"
[a-siteorderpage]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteOrderPage.kt
[w-repositoryactions-l315]: ../../../clients/windows/src/Park.App/Views/RepositoryActions.cs "85eeaea0 · L315"
[l-tools]: ../../../clients/linux/src/ui/sites/tools.rs
[b-home-preferences-l83]: ../../../clients/web/apps/web/src/home-preferences.tsx "85eeaea0 · L83"
[a-sourceoptions]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SourceOptions.kt
[i-sitesettingspage]: ../../../clients/apple/App/SiteSettingsPage.swift
[w-siteaccountdialog]: ../../../clients/windows/src/Park.App/Views/SiteAccountDialog.cs
[l-site_settings]: ../../../clients/linux/src/ui/site_settings.rs
[b-source-account-sheet-l95]: ../../../clients/web/apps/web/src/shared/source-account-sheet.tsx "85eeaea0 · L95"
[a-browserconfirmation]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BrowserConfirmation.kt
[i-siteconfirmation]: ../../../clients/apple/App/SiteConfirmation.swift
[w-verificationview-l12]: ../../../clients/windows/src/Park.App/Views/VerificationView.cs "85eeaea0 · L12"
[w-sitereview-l12]: ../../../clients/windows/src/Park.App/Views/SiteReview.cs "85eeaea0 · L12"
[l-site]: ../../../clients/linux/src/browser/site.rs
[b-source-login-controls]: ../../../clients/web/apps/web/src/source-login-controls.tsx
[a-siteinteractions]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteInteractions.kt
[i-historyshelf-l381]: ../../../clients/apple/App/HistoryShelf.swift "85eeaea0 · L381"
[w-siteinteractiondialog]: ../../../clients/windows/src/Park.App/Views/SiteInteractionDialog.cs
[l-extras]: ../../../clients/linux/src/ui/extras.rs
[b-content-controls]: ../../../clients/web/apps/web/src/content-controls.tsx
[a-detailmetadata]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailMetadata.kt
[i-contentrulepage]: ../../../clients/apple/App/ContentRulePage.swift
[w-detailtagmenu]: ../../../clients/windows/src/Park.App/Views/DetailTagMenu.cs
[l-browse-l1907]: ../../../clients/linux/src/ui/browse.rs "85eeaea0 · L1907"
[b-detail-tag-actions]: ../../../clients/web/apps/web/src/pages/detail-tag-actions.tsx
[a-blocksettings]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BlockSettings.kt
[w-presetrules]: ../../../clients/windows/src/Park.App/Views/PresetRules.cs
[l-settings-l1130]: ../../../clients/linux/src/settings.rs "85eeaea0 · L1130"
[b-block-preferences]: ../../../clients/web/apps/web/src/block-preferences.tsx
[a-discovery-l1040]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt "85eeaea0 · L1040"
[w-discoverandsearchviews-l1182]: ../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs "85eeaea0 · L1182"
[b-result-filters-l51]: ../../../clients/web/apps/web/src/result-filters.tsx "85eeaea0 · L51"
[a-batchsites-l82]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BatchSites.kt "85eeaea0 · L82"
[i-sourcedirectory-l499]: ../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L499"
[w-repositoryactions-l286]: ../../../clients/windows/src/Park.App/Views/RepositoryActions.cs "85eeaea0 · L286"
[l-maintenance-l137]: ../../../clients/linux/src/ui/sites/maintenance.rs "85eeaea0 · L137"
[b-source-page-l995]: ../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L995"
[a-batchsites-l39]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BatchSites.kt "85eeaea0 · L39"
[i-sourcedirectory-l504]: ../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L504"
[w-repositoryactions-l323]: ../../../clients/windows/src/Park.App/Views/RepositoryActions.cs "85eeaea0 · L323"
[l-maintenance-l34]: ../../../clients/linux/src/ui/sites/maintenance.rs "85eeaea0 · L34"
[b-source-page-l837]: ../../../clients/web/apps/web/src/pages/source-page.tsx "85eeaea0 · L837"
[a-categorymanager]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/CategoryManager.kt
[a-libraryfilters-l127]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LibraryFilters.kt "85eeaea0 · L127"
[i-favoriteshelf-l620]: ../../../clients/apple/App/FavoriteShelf.swift "85eeaea0 · L620"
[i-windowlibrary-l170]: ../../../clients/apple/App/WindowLibrary.swift "85eeaea0 · L170"
[w-categorymanagerdialog-l142]: ../../../clients/windows/src/Park.App/Views/CategoryManagerDialog.cs "85eeaea0 · L142"
[w-favoriteshelfview-l227]: ../../../clients/windows/src/Park.App/Views/FavoriteShelfView.cs "85eeaea0 · L227"
[l-categories-l14]: ../../../clients/linux/src/ui/categories.rs "85eeaea0 · L14"
[l-library-l110]: ../../../clients/linux/src/ui/library.rs "85eeaea0 · L110"
[b-collection-controls]: ../../../clients/web/apps/web/src/collection-controls.tsx
[b-library-page-l367]: ../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L367"
[a-historypage]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HistoryPage.kt
[i-historyshelf-l575]: ../../../clients/apple/App/HistoryShelf.swift "85eeaea0 · L575"
[w-favoriteshelfview-l341]: ../../../clients/windows/src/Park.App/Views/FavoriteShelfView.cs "85eeaea0 · L341"
[l-library-l495]: ../../../clients/linux/src/ui/library.rs "85eeaea0 · L495"
[b-library-page-l310]: ../../../clients/web/apps/web/src/pages/library-page.tsx "85eeaea0 · L310"
[a-favoritemigration]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FavoriteMigration.kt
[i-favoriteshelf]: ../../../clients/apple/App/FavoriteShelf.swift
[w-favoriteshelfview-l558]: ../../../clients/windows/src/Park.App/Views/FavoriteShelfView.cs "85eeaea0 · L558"
[l-browse-l2357]: ../../../clients/linux/src/ui/browse.rs "85eeaea0 · L2357"
[b-library-migration]: ../../../clients/web/apps/web/src/library-migration.tsx
[a-libraryupdates]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LibraryUpdates.kt
[i-favoriteupdatespage]: ../../../clients/apple/App/FavoriteUpdatesPage.swift
[w-favoriteupdatesview]: ../../../clients/windows/src/Park.App/Views/FavoriteUpdatesView.cs
[l-collections-l499]: ../../../clients/linux/src/ui/collections.rs "85eeaea0 · L499"
[b-subscriptions-page]: ../../../clients/web/apps/web/src/subscriptions-page.tsx
[a-subscriptioneditor]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SubscriptionEditor.kt
[i-subscriptionpage]: ../../../clients/apple/App/SubscriptionPage.swift
[w-detailandconsumptionviews-l237]: ../../../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs "85eeaea0 · L237"
[l-collections-l440]: ../../../clients/linux/src/ui/collections.rs "85eeaea0 · L440"
[a-updatework-l118]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/UpdateWork.kt "85eeaea0 · L118"
[i-subscriptionscheduler-l83]: ../../../clients/apple/App/SubscriptionScheduler.swift "85eeaea0 · L83"
[w-subscriptionchecks-l93]: ../../../clients/windows/src/Park.App/Services/SubscriptionChecks.cs "85eeaea0 · L93"
[l-mod-l1189]: ../../../clients/linux/src/ui/mod.rs "85eeaea0 · L1189"
[b-index-l918]: ../../../clients/web/apps/task-worker/src/index.ts "85eeaea0 · L918"
[a-authorplaylistpages]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AuthorPlaylistPages.kt
[w-authorplaylistviews]: ../../../clients/windows/src/Park.App/Views/AuthorPlaylistViews.cs
[l-author_lists]: ../../../clients/linux/src/ui/author_lists.rs
[b-author-playlists]: ../../../clients/web/apps/web/src/author-playlists.tsx
[a-comicoptions-l341]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicOptions.kt "85eeaea0 · L341"
[i-readerappearance-l260]: ../../../clients/apple/App/ReaderAppearance.swift "85eeaea0 · L260"
[w-comicreaderview-l432]: ../../../clients/windows/src/Park.App/Views/ComicReaderView.cs "85eeaea0 · L432"
[l-reader-l777]: ../../../clients/linux/src/ui/reader.rs "85eeaea0 · L777"
[b-image-reader-layout]: ../../../clients/web/apps/web/src/image-reader-layout.tsx
[a-comicoptions-l356]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicOptions.kt "85eeaea0 · L356"
[i-readerappearance-l269]: ../../../clients/apple/App/ReaderAppearance.swift "85eeaea0 · L269"
[w-comicreaderview-l249]: ../../../clients/windows/src/Park.App/Views/ComicReaderView.cs "85eeaea0 · L249"
[l-reader]: ../../../clients/linux/src/ui/reader.rs
[a-chapterreader-l411]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ChapterReader.kt "85eeaea0 · L411"
[i-readerappearance]: ../../../clients/apple/App/ReaderAppearance.swift
[w-comicreaderview-l579]: ../../../clients/windows/src/Park.App/Views/ComicReaderView.cs "85eeaea0 · L579"
[l-reader-l639]: ../../../clients/linux/src/ui/reader.rs "85eeaea0 · L639"
[b-image-reader-layout-l513]: ../../../clients/web/apps/web/src/image-reader-layout.tsx "85eeaea0 · L513"
[a-novelreader-l652]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt "85eeaea0 · L652"
[i-novelreader-l951]: ../../../clients/apple/App/NovelReader.swift "85eeaea0 · L951"
[w-novelreaderview-l381]: ../../../clients/windows/src/Park.App/Views/NovelReaderView.cs "85eeaea0 · L381"
[l-tools1]: ../../../clients/linux/src/ui/reader/text/tools.rs
[b-novel-note-editor]: ../../../clients/web/apps/web/src/novel-note-editor.tsx
[a-novelspeech]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelSpeech.kt
[i-novelreader-l811]: ../../../clients/apple/App/NovelReader.swift "85eeaea0 · L811"
[w-novelreaderview-l543]: ../../../clients/windows/src/Park.App/Views/NovelReaderView.cs "85eeaea0 · L543"
[l-text-l267]: ../../../clients/linux/src/ui/reader/text.rs "85eeaea0 · L267"
[b-novel-reader-l656]: ../../../clients/web/apps/web/src/novel-reader.tsx "85eeaea0 · L656"
[a-novelreader]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt
[i-novelreader]: ../../../clients/apple/App/NovelReader.swift
[w-novelreaderview-l437]: ../../../clients/windows/src/Park.App/Views/NovelReaderView.cs "85eeaea0 · L437"
[l-text]: ../../../clients/linux/src/ui/reader/text.rs
[b-novel-reader-l501]: ../../../clients/web/apps/web/src/novel-reader.tsx "85eeaea0 · L501"
[a-chaptertranslation]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ChapterTranslation.kt
[w-novelreaderview-l472]: ../../../clients/windows/src/Park.App/Views/NovelReaderView.cs "85eeaea0 · L472"
[l-tools-l134]: ../../../clients/linux/src/ui/reader/text/tools.rs "85eeaea0 · L134"
[b-novel-reader]: ../../../clients/web/apps/web/src/novel-reader.tsx
[a-dictionarymanager]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DictionaryManager.kt
[i-appletagpacks]: ../../../clients/apple/App/AppleTagPacks.swift
[w-dictionarysettings]: ../../../clients/windows/src/Park.App/Views/DictionarySettings.cs
[l-dictionaries]: ../../../clients/linux/src/ui/sites/tools/dictionaries.rs
[b-tag-repository-controls]: ../../../clients/web/apps/web/src/tag-repository-controls.tsx
[a-translation]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Translation.kt
[i-contenttranslation-l72]: ../../../clients/apple/App/ContentTranslation.swift "85eeaea0 · L72"
[w-discoverytitles]: ../../../clients/windows/src/Park.App/Views/DiscoveryTitles.cs
[l-home-l423]: ../../../clients/linux/src/ui/sites/home.rs "85eeaea0 · L423"
[b-discovery-translation]: ../../../clients/web/apps/web/src/discovery-translation.tsx
[a-videoreader-l96]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoReader.kt "85eeaea0 · L96"
[a-videogestures-l366]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoGestures.kt "85eeaea0 · L366"
[i-moviereader-l213]: ../../../clients/apple/App/MovieReader.swift "85eeaea0 · L213"
[i-moviereader-l327]: ../../../clients/apple/App/MovieReader.swift "85eeaea0 · L327"
[w-mediaplayerview-l66]: ../../../clients/windows/src/Park.App/Views/MediaPlayerView.cs "85eeaea0 · L66"
[l-player-l238]: ../../../clients/linux/src/media/player.rs "85eeaea0 · L238"
[l-player-l425]: ../../../clients/linux/src/media/player.rs "85eeaea0 · L425"
[b-media-surface-l294]: ../../../clients/web/apps/web/src/media-surface.tsx "85eeaea0 · L294"
[b-reader-page-l1154]: ../../../clients/web/apps/web/src/pages/reader-page.tsx "85eeaea0 · L1154"
[a-discovery-l1035]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt "85eeaea0 · L1035"
[i-sourcedirectory-l985]: ../../../clients/apple/App/SourceDirectory.swift "85eeaea0 · L985"
[w-discoverandsearchviews-l1176]: ../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs "85eeaea0 · L1176"
[l-browse-l342]: ../../../clients/linux/src/ui/browse.rs "85eeaea0 · L342"
[b-result-filters-l35]: ../../../clients/web/apps/web/src/result-filters.tsx "85eeaea0 · L35"
[a-voicedirectory-l397]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoiceDirectory.kt "85eeaea0 · L397"
[i-voicedirectorypage-l234]: ../../../clients/apple/App/VoiceDirectoryPage.swift "85eeaea0 · L234"
[w-voicedirectoryview-l19]: ../../../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs "85eeaea0 · L19"
[l-voice-l530]: ../../../clients/linux/src/media/voice.rs "85eeaea0 · L530"
[b-work-page-l485]: ../../../clients/web/apps/web/src/pages/work-page.tsx "85eeaea0 · L485"
[a-voiceplayer-l1005]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoicePlayer.kt "85eeaea0 · L1005"
[i-voicedirectorypage-l68]: ../../../clients/apple/App/VoiceDirectoryPage.swift "85eeaea0 · L68"
[w-voicetimeline-l113]: ../../../clients/windows/src/Park.App/Views/VoiceTimeline.cs "85eeaea0 · L113"
[l-player-l1077]: ../../../clients/linux/src/media/player.rs "85eeaea0 · L1077"
[b-voice-timeline-l105]: ../../../clients/web/apps/web/src/voice-timeline.tsx "85eeaea0 · L105"
[a-voiceplaybackservice]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoicePlaybackService.kt
[i-moviereader-l33]: ../../../clients/apple/App/MovieReader.swift "85eeaea0 · L33"
[w-desktopaudio]: ../../../clients/windows/src/Park.App/Services/DesktopAudio.cs
[l-mpris]: ../../../clients/linux/src/media/mpris.rs
[b-media-session]: ../../../clients/web/apps/web/src/media-session.ts
[a-livechat]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LiveChat.kt
[i-moviereader-l804]: ../../../clients/apple/App/MovieReader.swift "85eeaea0 · L804"
[w-voicetimeline-l153]: ../../../clients/windows/src/Park.App/Views/VoiceTimeline.cs "85eeaea0 · L153"
[l-live]: ../../../clients/linux/src/media/live.rs
[b-live-chat]: ../../../clients/web/apps/web/src/live-chat.tsx
[a-liveplayer]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LivePlayer.kt
[i-broadcastrecordings]: ../../../clients/apple/App/BroadcastRecordings.swift
[w-recordingshelf]: ../../../clients/windows/src/Park.App/Views/RecordingShelf.cs
[b-recording-controls]: ../../../clients/web/apps/web/src/recording-controls.tsx
[a-offlinelibrary-l1038]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L1038"
[i-downloadqueue-l458]: ../../../clients/apple/App/DownloadQueue.swift "85eeaea0 · L458"
[w-downloadlist-l18]: ../../../clients/windows/src/Park.App/Views/DownloadList.cs "85eeaea0 · L18"
[w-libraryandsettingsviews-l71]: ../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L71"
[l-actions-l273]: ../../../clients/linux/src/media/downloads/actions.rs "85eeaea0 · L273"
[b-downloads-page-l263]: ../../../clients/web/apps/web/src/pages/downloads-page.tsx "85eeaea0 · L263"
[a-settingspage-l547]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt "85eeaea0 · L547"
[i-downloadqueue-l807]: ../../../clients/apple/App/DownloadQueue.swift "85eeaea0 · L807"
[w-libraryandsettingsviews-l100]: ../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L100"
[l-actions-l160]: ../../../clients/linux/src/media/downloads/actions.rs "85eeaea0 · L160"
[b-runtime-settings]: ../../../clients/web/apps/web/src/runtime-settings.tsx
[a-chapterreader-l568]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ChapterReader.kt "85eeaea0 · L568"
[a-novelreader-l346]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt "85eeaea0 · L346"
[i-parkapp-l1139]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L1139"
[w-comicreaderview-l685]: ../../../clients/windows/src/Park.App/Views/ComicReaderView.cs "85eeaea0 · L685"
[w-libraryandsettingsviews-l281]: ../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L281"
[l-view-l288]: ../../../clients/linux/src/media/downloads/view.rs "85eeaea0 · L288"
[b-data-controls-l454]: ../../../clients/web/apps/web/src/data-controls.tsx "85eeaea0 · L454"
[b-data-controls-l461]: ../../../clients/web/apps/web/src/data-controls.tsx "85eeaea0 · L461"
[a-bundlereader-l104]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BundleReader.kt "85eeaea0 · L104"
[a-bundlereader-l236]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BundleReader.kt "85eeaea0 · L236"
[i-bundlereaderpage-l44]: ../../../clients/apple/App/BundleReaderPage.swift "85eeaea0 · L44"
[w-bundleview-l92]: ../../../clients/windows/src/Park.App/Views/BundleView.cs "85eeaea0 · L92"
[l-voice-l327]: ../../../clients/linux/src/media/voice.rs "85eeaea0 · L327"
[b-data-controls-l434]: ../../../clients/web/apps/web/src/data-controls.tsx "85eeaea0 · L434"
[a-videoreader-l390]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoReader.kt "85eeaea0 · L390"
[a-downloadtaskmenu-l262]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DownloadTaskMenu.kt "85eeaea0 · L262"
[w-libraryandsettingsviews-l291]: ../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L291"
[b-data-controls-l452]: ../../../clients/web/apps/web/src/data-controls.tsx "85eeaea0 · L452"
[a-comicimport]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicImport.kt
[i-downloadqueue-l406]: ../../../clients/apple/App/DownloadQueue.swift "85eeaea0 · L406"
[w-libraryandsettingsviews-l122]: ../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L122"
[l-files]: ../../../clients/linux/src/ui/collections/files.rs
[b-data-controls-l875]: ../../../clients/web/apps/web/src/data-controls.tsx "85eeaea0 · L875"
[a-comicexports]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicExports.kt
[i-downloadqueue]: ../../../clients/apple/App/DownloadQueue.swift
[w-comicexportcontrols]: ../../../clients/windows/src/Park.App/Views/ComicExportControls.cs
[l-actions]: ../../../clients/linux/src/media/downloads/actions.rs
[b-downloads-page-l50]: ../../../clients/web/apps/web/src/pages/downloads-page.tsx "85eeaea0 · L50"
[b-data-controls-l824]: ../../../clients/web/apps/web/src/data-controls.tsx "85eeaea0 · L824"
[a-folderlibrary]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FolderLibrary.kt
[i-downloadqueue-l1173]: ../../../clients/apple/App/DownloadQueue.swift "85eeaea0 · L1173"
[w-foldershelf-l145]: ../../../clients/windows/src/Park.App/Views/FolderShelf.cs "85eeaea0 · L145"
[l-folders]: ../../../clients/linux/src/ui/folders.rs
[b-folder-books-l79]: ../../../clients/web/apps/web/src/folder-books.tsx "85eeaea0 · L79"
[a-storagepage-l103]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/StoragePage.kt "85eeaea0 · L103"
[i-downloadqueue-l118]: ../../../clients/apple/App/DownloadQueue.swift "85eeaea0 · L118"
[w-storagesettings-l39]: ../../../clients/windows/src/Park.App/Views/StorageSettings.cs "85eeaea0 · L39"
[l-actions-l38]: ../../../clients/linux/src/media/downloads/actions.rs "85eeaea0 · L38"
[b-storage-controls-l42]: ../../../clients/web/apps/web/src/storage-controls.tsx "85eeaea0 · L42"
[a-workdownload-l59]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkDownload.kt "85eeaea0 · L59"
[i-sitedownload-l60]: ../../../clients/apple/App/SiteDownload.swift "85eeaea0 · L60"
[w-chapterdirectory-l41]: ../../../clients/windows/src/Park.App/Views/ChapterDirectory.cs "85eeaea0 · L41"
[l-player-l29]: ../../../clients/linux/src/media/player.rs "85eeaea0 · L29"
[b-collection-controls-l98]: ../../../clients/web/apps/web/src/collection-controls.tsx "85eeaea0 · L98"
[b-downloads-page-l603]: ../../../clients/web/apps/web/src/pages/downloads-page.tsx "85eeaea0 · L603"
[a-onlinegame-l426]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineGame.kt "85eeaea0 · L426"
[i-sitegame-l35]: ../../../clients/apple/App/SiteGame.swift "85eeaea0 · L35"
[i-isolatedsitepage-l139]: ../../../clients/apple/App/IsolatedSitePage.swift "85eeaea0 · L139"
[w-gameplayerview-l55]: ../../../clients/windows/src/Park.App/Views/GamePlayerView.cs "85eeaea0 · L55"
[w-webvideoview-l113]: ../../../clients/windows/src/Park.App/Views/WebVideoView.cs "85eeaea0 · L113"
[l-game-l242]: ../../../clients/linux/src/browser/game.rs "85eeaea0 · L242"
[b-extended-pages-l780]: ../../../clients/web/apps/web/src/extended-pages.tsx "85eeaea0 · L780"
[b-game-sessions]: ../../../clients/web/apps/api/src/game-sessions.ts
[a-onlinegame-l825]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineGame.kt "85eeaea0 · L825"
[i-sitegame-l48]: ../../../clients/apple/App/SiteGame.swift "85eeaea0 · L48"
[w-gameplayerview-l102]: ../../../clients/windows/src/Park.App/Views/GamePlayerView.cs "85eeaea0 · L102"
[l-game-l173]: ../../../clients/linux/src/browser/game.rs "85eeaea0 · L173"
[b-extended-pages-l1013]: ../../../clients/web/apps/web/src/extended-pages.tsx "85eeaea0 · L1013"
[a-onlinegame-l734]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineGame.kt "85eeaea0 · L734"
[i-gamesavemenu-l144]: ../../../clients/apple/App/GameSaveMenu.swift "85eeaea0 · L144"
[w-gameplayerview-l140]: ../../../clients/windows/src/Park.App/Views/GamePlayerView.cs "85eeaea0 · L140"
[l-game-l314]: ../../../clients/linux/src/browser/game.rs "85eeaea0 · L314"
[b-extended-pages-l1081]: ../../../clients/web/apps/web/src/extended-pages.tsx "85eeaea0 · L1081"
[b-game-sessions-l235]: ../../../clients/web/apps/api/src/game-sessions.ts "85eeaea0 · L235"
[a-gameresources]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/GameResources.kt
[i-gameresources]: ../../../clients/apple/App/GameResources.swift
[w-gameresourceview]: ../../../clients/windows/src/Park.App/Views/GameResourceView.cs
[b-game-download-list]: ../../../clients/web/apps/web/src/pages/game-download-list.tsx
[a-tavernbooks-l117]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernBooks.kt "85eeaea0 · L117"
[a-tavernlibrary-l373]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernLibrary.kt "85eeaea0 · L373"
[i-tavernlibrarypage-l280]: ../../../clients/apple/App/TavernLibraryPage.swift "85eeaea0 · L280"
[w-taverncatalogview-l120]: ../../../clients/windows/src/Park.App/Views/TavernCatalogView.cs "85eeaea0 · L120"
[l-tavern-l243]: ../../../clients/linux/src/ui/tavern.rs "85eeaea0 · L243"
[b-tavern-editor-l393]: ../../../clients/web/apps/web/src/tavern-editor.tsx "85eeaea0 · L393"
[a-tavernconversation-l133]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt "85eeaea0 · L133"
[i-tavernsessionspage-l39]: ../../../clients/apple/App/TavernSessionsPage.swift "85eeaea0 · L39"
[w-tavernsessionview-l423]: ../../../clients/windows/src/Park.App/Views/TavernSessionView.cs "85eeaea0 · L423"
[l-tavern-l770]: ../../../clients/linux/src/ui/tavern.rs "85eeaea0 · L770"
[b-tavern-chat-l315]: ../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L315"
[a-tavernconversation-l317]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt "85eeaea0 · L317"
[i-tavernsessionspage-l293]: ../../../clients/apple/App/TavernSessionsPage.swift "85eeaea0 · L293"
[w-tavernsessionview-l141]: ../../../clients/windows/src/Park.App/Views/TavernSessionView.cs "85eeaea0 · L141"
[l-tavern-l631]: ../../../clients/linux/src/ui/tavern.rs "85eeaea0 · L631"
[b-tavern-chat-l428]: ../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L428"
[a-tavernconversation-l245]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt "85eeaea0 · L245"
[i-tavernsessionspage-l114]: ../../../clients/apple/App/TavernSessionsPage.swift "85eeaea0 · L114"
[w-tavernsessionview-l503]: ../../../clients/windows/src/Park.App/Views/TavernSessionView.cs "85eeaea0 · L503"
[l-tavern-l844]: ../../../clients/linux/src/ui/tavern.rs "85eeaea0 · L844"
[b-tavern-chat-l781]: ../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L781"
[a-tavernconversation-l324]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt "85eeaea0 · L324"
[i-tavernsessionspage-l397]: ../../../clients/apple/App/TavernSessionsPage.swift "85eeaea0 · L397"
[w-tavernsessionview-l292]: ../../../clients/windows/src/Park.App/Views/TavernSessionView.cs "85eeaea0 · L292"
[l-tavern-l527]: ../../../clients/linux/src/ui/tavern.rs "85eeaea0 · L527"
[b-tavern-chat-l287]: ../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L287"
[a-tavernconversation-l430]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt "85eeaea0 · L430"
[i-tavernsessionspage-l189]: ../../../clients/apple/App/TavernSessionsPage.swift "85eeaea0 · L189"
[w-tavernsessionview-l221]: ../../../clients/windows/src/Park.App/Views/TavernSessionView.cs "85eeaea0 · L221"
[l-tavern-l682]: ../../../clients/linux/src/ui/tavern.rs "85eeaea0 · L682"
[b-tavern-chat-l636]: ../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L636"
[a-tavernconversation-l348]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt "85eeaea0 · L348"
[i-tavernsessionspage-l291]: ../../../clients/apple/App/TavernSessionsPage.swift "85eeaea0 · L291"
[w-tavernsessionview-l237]: ../../../clients/windows/src/Park.App/Views/TavernSessionView.cs "85eeaea0 · L237"
[l-tavern-l628]: ../../../clients/linux/src/ui/tavern.rs "85eeaea0 · L628"
[b-tavern-chat-l588]: ../../../clients/web/apps/web/src/tavern-chat.tsx "85eeaea0 · L588"
[a-onboardingsetup-l159]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnboardingSetup.kt "85eeaea0 · L159"
[i-parkapp-l3401]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L3401"
[w-onboardingview]: ../../../clients/windows/src/Park.App/Views/OnboardingView.cs
[l-onboarding]: ../../../clients/linux/src/app/onboarding.rs
[b-main-l178]: ../../../clients/web/apps/web/src/main.tsx "85eeaea0 · L178"
[a-mainactivity-l987]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MainActivity.kt "85eeaea0 · L987"
[i-parkapp-l271]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L271"
[w-mainwindow-l1303]: ../../../clients/windows/src/Park.App/Shell/MainWindow.cs "85eeaea0 · L1303"
[l-mod-l871]: ../../../clients/linux/src/ui/mod.rs "85eeaea0 · L871"
[b-app-lock-l82]: ../../../clients/web/apps/web/src/app-lock.tsx "85eeaea0 · L82"
[a-mainactivity-l846]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MainActivity.kt "85eeaea0 · L846"
[i-parkapp-l181]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L181"
[w-mainwindow-l1454]: ../../../clients/windows/src/Park.App/Shell/MainWindow.cs "85eeaea0 · L1454"
[l-settings-l381]: ../../../clients/linux/src/settings.rs "85eeaea0 · L381"
[b-settings-page-l456]: ../../../clients/web/apps/web/src/settings-page.tsx "85eeaea0 · L456"
[b-collection-controls-l104]: ../../../clients/web/apps/web/src/collection-controls.tsx "85eeaea0 · L104"
[a-coverpicture-l46]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/CoverPicture.kt "85eeaea0 · L46"
[a-mainactivity-l838]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MainActivity.kt "85eeaea0 · L838"
[i-parkdesignsystem-l1272]: ../../../clients/apple/App/ParkDesignSystem.swift "85eeaea0 · L1272"
[i-parkapp-l319]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L319"
[w-workcardbuilder-l69]: ../../../clients/windows/src/Park.App/Controls/WorkCardBuilder.cs "85eeaea0 · L69"
[w-nativewindowhelper-l66]: ../../../clients/windows/src/Park.App/Interop/NativeWindowHelper.cs "85eeaea0 · L66"
[l-browse-l1081]: ../../../clients/linux/src/ui/browse.rs "85eeaea0 · L1081"
[l-mod-l854]: ../../../clients/linux/src/ui/mod.rs "85eeaea0 · L854"
[b-cover-image-l55]: ../../../clients/web/apps/web/src/cover-image.tsx "85eeaea0 · L55"
[a-settingspage-l649]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt "85eeaea0 · L649"
[i-parkapp-l3275]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L3275"
[w-libraryandsettingsviews-l1251]: ../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L1251"
[l-settings-l375]: ../../../clients/linux/src/settings.rs "85eeaea0 · L375"
[l-settings-l468]: ../../../clients/linux/src/settings.rs "85eeaea0 · L468"
[b-settings-page-l438]: ../../../clients/web/apps/web/src/settings-page.tsx "85eeaea0 · L438"
[a-backups-l289]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Backups.kt "85eeaea0 · L289"
[i-parkapp-l2911]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L2911"
[w-localbackupcatalog-l60]: ../../../clients/windows/src/Park.App/Views/LocalBackupCatalog.cs "85eeaea0 · L60"
[l-settings-l810]: ../../../clients/linux/src/settings.rs "85eeaea0 · L810"
[b-settings-backup-l69]: ../../../clients/web/apps/web/src/settings-backup.tsx "85eeaea0 · L69"
[a-backups-l165]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Backups.kt "85eeaea0 · L165"
[i-parkapp-l2845]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L2845"
[w-libraryandsettingsviews-l1560]: ../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L1560"
[l-settings-l699]: ../../../clients/linux/src/settings.rs "85eeaea0 · L699"
[l-app-l403]: ../../../clients/linux/src/app.rs "85eeaea0 · L403"
[b-settings-page-l607]: ../../../clients/web/apps/web/src/settings-page.tsx "85eeaea0 · L607"
[b-maintenance-l25]: ../../../clients/web/apps/api/src/maintenance.ts "85eeaea0 · L25"
[a-backups-l315]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Backups.kt "85eeaea0 · L315"
[i-backupimport]: ../../../clients/apple/Sources/ParkCore/BackupImport.swift
[w-libraryandsettingsviews-l1535]: ../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L1535"
[l-settings-l870]: ../../../clients/linux/src/settings.rs "85eeaea0 · L870"
[b-settings-backup-l135]: ../../../clients/web/apps/web/src/settings-backup.tsx "85eeaea0 · L135"
[b-backup-l642]: ../../../clients/web/apps/api/src/backup.ts "85eeaea0 · L642"
[a-runtimelogpage]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RuntimeLogPage.kt
[i-runtimelogpage]: ../../../clients/apple/App/RuntimeLogPage.swift
[w-libraryandsettingsviews-l1715]: ../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L1715"
[l-diagnostics]: ../../../clients/linux/src/diagnostics.rs
[b-logs-and-licenses]: ../../../clients/web/apps/web/src/pages/logs-and-licenses.tsx
[a-clientupdates-l252]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ClientUpdates.kt "85eeaea0 · L252"
[i-parkapp-l3342]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L3342"
[w-libraryandsettingsviews-l1704]: ../../../clients/windows/src/Park.App/Views/LibraryAndSettingsViews.cs "85eeaea0 · L1704"
[l-settings-l903]: ../../../clients/linux/src/settings.rs "85eeaea0 · L903"
[b-settings-page-l631]: ../../../clients/web/apps/web/src/settings-page.tsx "85eeaea0 · L631"
[a-rootnavigation-l30]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RootNavigation.kt "85eeaea0 · L30"
[a-readerbackpreview-l31]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ReaderBackPreview.kt "85eeaea0 · L31"
[i-parkapp-l57]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L57"
[i-parkapp-l603]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L603"
[w-mainwindow-l1116]: ../../../clients/windows/src/Park.App/Shell/MainWindow.cs "85eeaea0 · L1116"
[l-mod-l379]: ../../../clients/linux/src/ui/mod.rs "85eeaea0 · L379"
[b-main-l576]: ../../../clients/web/apps/web/src/main.tsx "85eeaea0 · L576"
[a-mainactivity-l687]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MainActivity.kt "85eeaea0 · L687"
[i-parkapp-l360]: ../../../clients/apple/App/ParkApp.swift "85eeaea0 · L360"
[w-mainwindow-l294]: ../../../clients/windows/src/Park.App/Shell/MainWindow.cs "85eeaea0 · L294"
[l-mod-l1076]: ../../../clients/linux/src/ui/mod.rs "85eeaea0 · L1076"
[b-reader-input-l2]: ../../../clients/web/apps/web/src/reader-input.ts "85eeaea0 · L2"
[a-offlinelibrary-l526]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L526"
[w-categorymanagerdialog-l131]: ../../../clients/windows/src/Park.App/Views/CategoryManagerDialog.cs "85eeaea0 · L131"
[l-filters-l87]: ../../../clients/linux/src/ui/browse/filters.rs "85eeaea0 · L87"
[l-categories-l174]: ../../../clients/linux/src/ui/categories.rs "85eeaea0 · L174"
[b-index-l335]: ../../../clients/web/packages/design-system/src/index.tsx "85eeaea0 · L335"
[a-searchfield-l256]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SearchField.kt "85eeaea0 · L256"
[a-aggregatesearch-l308]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AggregateSearch.kt "85eeaea0 · L308"
[i-aggregatesearchpage-l67]: ../../../clients/apple/App/AggregateSearchPage.swift "85eeaea0 · L67"
[i-aggregatesearchpage-l176]: ../../../clients/apple/App/AggregateSearchPage.swift "85eeaea0 · L176"
[w-mainwindow-l632]: ../../../clients/windows/src/Park.App/Shell/MainWindow.cs "85eeaea0 · L632"
[w-searchsuggestions-l139]: ../../../clients/windows/src/Park.App/Views/SearchSuggestions.cs "85eeaea0 · L139"
[l-suggestions-l79]: ../../../clients/linux/src/ui/browse/suggestions.rs "85eeaea0 · L79"
[l-community-l56]: ../../../clients/linux/src/ui/browse/community.rs "85eeaea0 · L56"
[b-search-combobox-l140]: ../../../clients/web/apps/web/src/shared/search-combobox.tsx "85eeaea0 · L140"
[b-search-combobox-l219]: ../../../clients/web/apps/web/src/shared/search-combobox.tsx "85eeaea0 · L219"
[a-feedarticle-l60]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FeedArticle.kt "85eeaea0 · L60"
[a-detailmoreactions-l63]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailMoreActions.kt "85eeaea0 · L63"
[i-articlebody-l14]: ../../../clients/apple/App/ArticleBody.swift "85eeaea0 · L14"
[w-detailandconsumptionviews-l425]: ../../../clients/windows/src/Park.App/Views/DetailAndConsumptionViews.cs "85eeaea0 · L425"
[l-voice-l780]: ../../../clients/linux/src/media/voice.rs "85eeaea0 · L780"
[b-reader-page-l443]: ../../../clients/web/apps/web/src/pages/reader-page.tsx "85eeaea0 · L443"
[b-work-page-l248]: ../../../clients/web/apps/web/src/pages/work-page.tsx "85eeaea0 · L248"
[a-verticalmovies-l1946]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VerticalMovies.kt "85eeaea0 · L1946"
[a-verticalmovies-l1986]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VerticalMovies.kt "85eeaea0 · L1986"
[i-moviereader-l567]: ../../../clients/apple/App/MovieReader.swift "85eeaea0 · L567"
[w-mediaplayerview-l243]: ../../../clients/windows/src/Park.App/Views/MediaPlayerView.cs "85eeaea0 · L243"
[l-sequence-l430]: ../../../clients/linux/src/media/sequence.rs "85eeaea0 · L430"
[b-short-video-l84]: ../../../clients/web/apps/web/src/short-video.tsx "85eeaea0 · L84"
[a-workundo-l23]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkUndo.kt "85eeaea0 · L23"
[a-workfavoriteaction-l16]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkFavoriteAction.kt "85eeaea0 · L16"
[w-favoritecommand]: ../../../clients/windows/src/Park.App/Controls/FavoriteCommand.cs
[l-library]: ../../../clients/linux/src/ui/library.rs
[b-favorite-button]: ../../../clients/web/apps/web/src/shared/favorite-button.tsx
[a-comicpageactions-l13]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicPageActions.kt "85eeaea0 · L13"
[i-readerappearance-l380]: ../../../clients/apple/App/ReaderAppearance.swift "85eeaea0 · L380"
[w-comicpagemenu-l48]: ../../../clients/windows/src/Park.App/Views/ComicPageMenu.cs "85eeaea0 · L48"
[l-extras-l447]: ../../../clients/linux/src/ui/extras.rs "85eeaea0 · L447"
[b-reader-page-actions-l32]: ../../../clients/web/apps/web/src/reader-page-actions.tsx "85eeaea0 · L32"
[a-taverncreation-l42]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernCreation.kt "85eeaea0 · L42"
[a-tavernservice]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernService.kt
[i-tavernservicepage-l31]: ../../../clients/apple/App/TavernServicePage.swift "85eeaea0 · L31"
[w-tavernsessionview-l316]: ../../../clients/windows/src/Park.App/Views/TavernSessionView.cs "85eeaea0 · L316"
[l-tavern-l506]: ../../../clients/linux/src/ui/tavern.rs "85eeaea0 · L506"
[b-tavern-connections]: ../../../clients/web/apps/web/src/tavern-connections.tsx
[a-taverncreation-l220]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernCreation.kt "85eeaea0 · L220"
[i-tavernservicepage-l108]: ../../../clients/apple/App/TavernServicePage.swift "85eeaea0 · L108"
[w-tavernloreeditorview-l31]: ../../../clients/windows/src/Park.App/Views/TavernLoreEditorView.cs "85eeaea0 · L31"
[l-draft-l63]: ../../../clients/linux/src/ui/tavern/draft.rs "85eeaea0 · L63"
[b-tavern-editor-l471]: ../../../clients/web/apps/web/src/tavern-editor.tsx "85eeaea0 · L471"
[a-settingspage]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt
[l-settings-l535]: ../../../clients/linux/src/settings.rs "85eeaea0 · L535"
[b-settings-page-l94]: ../../../clients/web/apps/web/src/settings-page.tsx "85eeaea0 · L94"
[a-manualsitereader-l147]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ManualSiteReader.kt "85eeaea0 · L147"
[w-mainwindow-l449]: ../../../clients/windows/src/Park.App/Shell/MainWindow.cs "85eeaea0 · L449"
[l-browse-l150]: ../../../clients/linux/src/ui/browse.rs "85eeaea0 · L150"
[b-request-timeout]: ../../../clients/web/apps/web/src/request-timeout.ts
[b-maintenance-status]: ../../../clients/web/apps/web/src/maintenance-status.tsx
[a-foldviewport-l33]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FoldViewport.kt "85eeaea0 · L33"
[i-parkdesignsystem]: ../../../clients/apple/App/ParkDesignSystem.swift
[w-mainwindow-l272]: ../../../clients/windows/src/Park.App/Shell/MainWindow.cs "85eeaea0 · L272"
[l-theme]: ../../../clients/linux/src/ui/theme.rs
[b-desktop-navigation]: ../../../clients/web/apps/web/src/desktop-navigation.tsx
[a-offlinelibrary-l912]: ../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt "85eeaea0 · L912"
[w-workcardbuilder]: ../../../clients/windows/src/Park.App/Controls/WorkCardBuilder.cs
[b-i18n]: ../../../clients/web/apps/web/src/i18n.ts
[b-settings-backup-l196]: ../../../clients/web/apps/web/src/settings-backup.tsx "85eeaea0 · L196"
