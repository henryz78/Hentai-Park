# 站内分类、筛选与音声

[回到交互审计](../INTERACTION_AUDIT.md) · [动态与级联筛选](../../SOURCE_API.md#动态与级联筛选) · [站点浏览形态](../../DESIGN.md#站点浏览形态)

[实施与回归](IMPLEMENTATION.md) · [已声明目录的频道](#已声明目录的频道) · [五端布局](#默认布局与切换条件) · [音声条件](#音声的三个作用范围)

修复前的站点盘点覆盖 `628656bf` 至 `85eeaea0`。下文同时列出基于 `bba7175a` 工作区的目录声明和宿主处理方式。插件数量来自仓库本地脚本，未逐站联网。

## 点“分类”后先让人选分类

以 [Jable 的分类入口](../../../assets/sources/jable.js)为例。原先点“分类”先取默认频道的作品，分类名要再开筛选才能找到。现在点该频道先调用 `filterOptions` 读取候选，点选名称后才请求作品。默认作品流本来就有独立用途的站点保留原入口，另给“目录”快捷操作。

四种操作需要分别建模。切频道决定数据从哪里来，点目录决定要进哪一类，改站点条件会重新取数，筛当前结果只改变已取作品的显示。长目录可以查找。多选时可继续勾选，最后点“查看结果”。返回时保留所在目录。大窗分栏是可选布局，见[平台参照](PLATFORMS.md)。

| 当前意图 | 可见入口与结果 | 状态和数据边界 |
| --- | --- | --- |
| 在发现页缩小范围 | 内容域、媒体和范围 | 作用于发现和相关聚合范围，独立于站内目录 |
| 在站内换频道 | 推荐、最新、排行、分类等真实入口 | 用 `feeds[].key` 区分，保留频道内筛选、首个可见作品和偏移 |
| 选择分类或目录 | 单选点名称进结果，多选给“查看结果” | 原频道的选项仍走 `options`。文件夹、作者链接、标签查询、榜单与资料索引保留各自路径 |
| 筛选或排序原站结果 | 在结果页改草稿，再应用 | 浏览读 `options/commonFilters`，搜索读 `searchFilters/searchCommonFilters`。同名显示文本不代表同一参数 |
| 从当前结果里挑一部分 | 同一面板内的“当前结果”组，就地移除生效条件 | 仅重算可见集合，不把未加载项算作不匹配，不向插件传本地专用字段 |
| 管理收藏分类 | 在书架中修改归属 | 只改本地书库，不改变站点目录或原站收藏 |

## 102 个插件的分组

用 [probeScript](../../../tools/publish_sources.mjs) 在本地载入[运行时](../../../assets/runtime/park_runtime.js)和[清单](../../../assets/sources/index.json)中每个脚本，逐一核对注册键，取模板组合后的声明。没有登录实际站点、枚举线上候选或抓取内容。

- 17 个内容域，102 个插件，92 个声明了 `feeds`，合计 233 个浏览页签。另有 17 个插件声明 32 个榜单。插件按键去重，页签和榜单分别计数。
- 用原始 `label` **完全等于“分类”** 初筛，34 个插件有同名页签，43 个有同名浏览选项，17 个有同名搜索选项。浏览和搜索选项的并集为 46 个。下表按行互斥，不能将上述三个数字相加。
- 47 个插件有动态浏览或搜索候选，17 个有依赖，6 个用多选，2 个有依赖关键词的候选。集合有重叠。另查“分区”“索引”“类型”“标签”等语义。计数无法证明多数站点已有独立分类页，也不能当成待改站点数。客户端运行时不得按中文名、键的拼写或站点名单决定入口。

| 对照组 | 数量 | 判断入口的依据 |
| --- | ---: | --- |
| 同名页签和浏览选项都有 | 27 | 空选时是否回默认流，目录是否藏在漏斗，两处是否重复提交 |
| 有同名页签，浏览选项用其他名称或语义 | 7 | 核实类型、标签、分级等实际含义，保留排序和原站默认行为 |
| 无同名页签，浏览选项中有分类 | 16 | 适合独立探索的给目录，分级、性别、站点限定等可留在筛选 |
| 仅搜索选项同名 | 3 | 留在搜索作用域，已有频道和真实文件夹仍可直接浏览 |
| 有页签，以上三处均未命中 | 39 | 区分频道、分区、标签、索引、专题和纯排序，不能凭未命中认定缺功能 |
| 无浏览页签 | 10 | 保留订阅或反搜的专用入口，不补空页 |

### 34 个同名页签怎么改

按该页签自身选项分组。下表和下一表列出全部插件键，可直接反查脚本。

| 页签候选 | 插件 | 分类行为和反例 |
| --- | --- | --- |
| 单个动态分类，单选（17） | `pornpics`、`missav`、`jable`、`supjav`、`pornhub`、`porn91`、`eporner`、`thumbzilla`、`tubesafari`、`fyptt`、`cool18`、`book18`、`canovel`、`story69`、`literotica`、`lushstories`、`storiesonline` | 这些页签采用 `page`。点页签请求候选，点原站支持的“全部”或具体分类后才加载作品。参见 [Jable](../../../assets/sources/jable.js) 和 [Book18](../../../assets/sources/book18.js) |
| 单个动态分类，多选（3） | `feedheiliao`、`feedmrds`、`feed51cg` | 分类与标签各有作用域。显示已选数，搜候选不丢勾选，应用一次。保留[多分支翻页与去重](../../../assets/sources/feed51cg.js)，不逐项导航。`feedmrds` 新增的[原站标签链接](../../../assets/sources/feedmrds.js)用于订阅，不把同名标签当成分类 ID |
| 动态级联（4） | `rule34video`、`av123`、`spankbang`、`ixxx` | 真实上级逐级进入。索引、范围等分段只用于找候选，不当题材。`rule34video` 保留 `group → range → category` 的直接依赖。`spankbang` 的末项叫“标签” |
| 固定选项、类型或标签（9） | `jm`、`nhentai`、`wnacg`、`hanime1`、`rouvideo`、`huangdou`、`drama91`、`huangguo`、`rouvideo-drama` | 候选少时直显，长时给可检索列表。独立保留排序、语言或周期，核实类型和相邻频道是否重叠 |
| 分级和排序（1） | `danbooru` | [分类分支](../../../assets/sources/danbooru.js)传分级和排序查作品。没有独立分类候选时保留分级控制，复核页签命名 |

### 其余 68 个插件

| 入口形态 | 插件 | 保留的语义 |
| --- | --- | --- |
| 浏览选项里的分类（10） | `hentaiasmr`、`eroasmr`、`pixibb`、`xiuren`、`cosplaytele`、`nudecosplay`、`ehentai`、`cam4`、`xlovecam`、`myfans` | `cosplaytele`、`nudecosplay` 保留上级分级，`xlovecam` 保留组和下级。`ehentai` 保留多选，`cam4` 的 `gender` 不据名称自动升级 |
| 资料源浏览选项（6） | `catalog-dlsite`、`catalog-toranoana`、`catalog-mgs`、`catalog-studios`、`catalog-javmenu`、`metadata-javbus` | 结果继续去资料详情或资源搜索。核实楼层、站点与类别的依赖，不能暗示可直接播放 |
| 仅搜索选项同名（3） | `asmrgay`、`asmrmoon`、`catalog-fanza` | 搜索范围不取代根目录，资料源的 `floor` 不挪到普通作品频道 |
| 另有分区、类型或标签等线索（12） | `chub`、`character_tavern`、`risu_realm`、`asmrhoney`、`pica`、`hanime`、`xvideos`、`redgifs`、`fansly`、`pixiv`、`galgamex`、`shuishi` | `pica` 看分区，`xvideos`、`redgifs` 和 `galgamex` 看索引依赖，`fansly` 的动态项随查询变化。酒馆保留资源类型差异 |
| 其余有页签（27） | `literotica_audio`、`jasmr`、`yandere`、`gelbooru`、`iwara`、`hentaihaven`、`xhamster`、`tikporn`、`soop_shortvideo`、`shorties`、`swag_shortvideo`、`popkontv_shortvideo`、`koreanbj_recording`、`soop_recording`、`popkontv_recording`、`camwhoresbay_recording`、`stripchat_asia`、`soop`、`sinparty`、`reddit`、`x`、`itchio`、`gamcore`、`kungal`、`cycg`、`catalog-fc2`、`metadata-javdb` | 保留原频道、搜索、媒体或资料筛选。`metadata-javdb` 的候选依赖关键词。`itchio`、`kungal` 还需区分语言、类型与平台 |
| 订阅路径（2） | `fanbox`、`telegram` | 从目标与帖子浏览，能力取决于账号和插件 |
| 反搜服务（8） | `google_lens`、`yandex`、`baidu`、`trace_moe`、`anime_trace`、`iqdb`、`ehentai_reverse`、`avscan` | 按服务分组选择与上传，结果走候选或原站，不分配浏览页签 |

### 已声明目录的频道

**47 个插件、58 个频道**采用 [`feeds[].directory`](../../SOURCE_API.md#动态与级联筛选)。其中 36 个插件的 36 个频道使用 `page`，点开先选分类。另 11 个插件的 22 个频道使用 `shortcut`，先看作品，再按需进入目录。其余 55 个插件保留原入口。34 个同名页签中 33 个进入目录，`danbooru` 仍是分级与排序。非同名页签中，`pica` 的分区、`xvideos` 和 `redgifs` 的标签索引也走目录。

按频道计，51 个单选、7 个多选，42 个使用动态候选，13 个依赖上级。这几项统计会重叠。上文有动态浏览或搜索候选的 47 个插件，与声明目录的 47 个插件仅有 35 个重合。下表中逗号分隔的频道分别声明，箭头表示上级依赖顺序。目录主字段仍由原插件处理，字段类型省略时沿用单选。

| 插件键 | 频道键 | 入口 | 目录字段 | 选择方式 | 取值 | 上级 |
| --- | --- | --- | --- | --- | --- | --- |
| [`av123`](../../../assets/sources/av123.js) | `categories` | `page` | `category` | 单选 | 动态 | `range` |
| [`book18`](../../../assets/sources/book18.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`canovel`](../../../assets/sources/canovel.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`cool18`](../../../assets/sources/cool18.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`drama91`](../../../assets/sources/drama91.js) | `category` | `page` | `category` | 单选 | 固定 | 无 |
| [`eporner`](../../../assets/sources/eporner.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`feed51cg`](../../../assets/sources/feed51cg.js) | `category` | `page` | `category` | 多选 | 动态 | 无 |
| [`feedheiliao`](../../../assets/sources/feedheiliao.js) | `category` | `page` | `category` | 多选 | 动态 | 无 |
| [`feedmrds`](../../../assets/sources/feedmrds.js) | `category` | `page` | `category` | 多选 | 动态 | 无 |
| [`fyptt`](../../../assets/sources/fyptt.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`hanime1`](../../../assets/sources/hanime1.js) | `category` | `page` | `genre` | 单选 | 固定 | 无 |
| [`huangdou`](../../../assets/sources/huangdou.js) | `category` | `page` | `category` | 单选 | 固定 | 无 |
| [`huangguo`](../../../assets/sources/huangguo.js) | `category` | `page` | `category` | 单选 | 固定 | 无 |
| [`ixxx`](../../../assets/sources/ixxx.js) | `categories` | `page` | `category` | 单选 | 动态 | `range` |
| [`jable`](../../../assets/sources/jable.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`jm`](../../../assets/sources/jm.js) | `category` | `page` | `category` | 单选 | 固定 | 无 |
| [`literotica`](../../../assets/sources/literotica.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`lushstories`](../../../assets/sources/lushstories.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`missav`](../../../assets/sources/missav.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`nhentai`](../../../assets/sources/nhentai.js) | `category` | `page` | `category` | 单选 | 固定 | 无 |
| [`pica`](../../../assets/sources/pica.js) | `category` | `page` | `category` | 单选 | 固定 | 无 |
| [`porn91`](../../../assets/sources/porn91.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`pornhub`](../../../assets/sources/pornhub.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`pornpics`](../../../assets/sources/pornpics.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`redgifs`](../../../assets/sources/redgifs.js) | `categories` | `page` | `tag` | 单选 | 动态 | `tagGroup` → `tagRange` |
| [`rouvideo`](../../../assets/sources/rouvideo.js) | `category` | `page` | `category` | 单选 | 固定 | 无 |
| [`rouvideo-drama`](../../../assets/sources/rouvideo-drama.js) | `category` | `page` | `category` | 单选 | 固定 | 无 |
| [`rule34video`](../../../assets/sources/rule34video.js) | `categories` | `page` | `category` | 单选 | 动态 | `group` → `range` |
| [`spankbang`](../../../assets/sources/spankbang.js) | `categories` | `page` | `category` | 单选 | 动态 | `range` |
| [`storiesonline`](../../../assets/sources/storiesonline.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`story69`](../../../assets/sources/story69.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`supjav`](../../../assets/sources/supjav.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`thumbzilla`](../../../assets/sources/thumbzilla.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`tubesafari`](../../../assets/sources/tubesafari.js) | `categories` | `page` | `category` | 单选 | 动态 | 无 |
| [`wnacg`](../../../assets/sources/wnacg.js) | `category` | `page` | `category` | 单选 | 固定 | 无 |
| [`xvideos`](../../../assets/sources/xvideos.js) | `categories` | `page` | `tag` | 单选 | 动态 | `tagGroup` → `tagRange` |
| [`cosplaytele`](../../../assets/sources/cosplaytele.js) | `popular`、`latest` | `shortcut` | `category` | 单选 | 动态 | `rating` |
| [`ehentai`](../../../assets/sources/ehentai.js) | `category`、`latest`、`popular`、`toplist` | `shortcut` | `categories` | 多选 | 固定 | 无 |
| [`eroasmr`](../../../assets/sources/eroasmr.js) | `latest` | `shortcut` | `category` | 单选 | 动态 | 无 |
| [`galgamex`](../../../assets/sources/galgamex.js) | `latest` | `shortcut` | `section` | 单选 | 固定 | 无 |
| [`hentaiasmr`](../../../assets/sources/hentaiasmr.js) | `browse` | `shortcut` | `category` | 单选 | 固定 | 无 |
| [`myfans`](../../../assets/sources/myfans.js) | `ranking` | `shortcut` | `category` | 单选 | 动态 | 无 |
| [`nudecosplay`](../../../assets/sources/nudecosplay.js) | `popular`、`month`、`week`、`latest` | `shortcut` | `category` | 单选 | 动态 | `rating` |
| [`pixibb`](../../../assets/sources/pixibb.js) | `recommend`、`latest` | `shortcut` | `category` | 单选 | 动态 | 无 |
| [`shuishi`](../../../assets/sources/shuishi.js) | `latest` | `shortcut` | `category` | 单选 | 动态 | 无 |
| [`xiuren`](../../../assets/sources/xiuren.js) | `popular`、`month`、`week`、`latest` | `shortcut` | `category` | 单选 | 动态 | 无 |
| [`xlovecam`](../../../assets/sources/xlovecam.js) | `popular` | `shortcut` | `category` | 单选 | 动态 | `group` |

版本与兼容性核对包括[脚本清单](../../../assets/sources/index.json)、[生成模板](../../../tools/source-templates/)、[发布校验](../../../tools/publish_sources.mjs)、[Web 运行时校验](../../../clients/web/packages/source-contract/src/validation.ts)及 [JSON Schema](../../../clients/web/packages/source-contract/schema/manifest.schema.json)。47 个脚本和清单同步递增补丁版本。离线比较时还原版本号并去掉 `directory`，其余注册声明与 `bba7175a` 一致。没有新增插件调用、域名或权限。旧客户端仍能读取原 `options`，旧插件无需声明目录。

## 分类查找与作品搜索

用户在分类页寻找目录项时，屏幕里只常驻这一层的查找框。短目录直接展示选项。长目录输入“21”只匹配已经取得的候选，不向作品搜索提交“21”。支持站内搜索的站点提供独立入口。两种输入各有自己的草稿。

| 平台 | 目录查找 | 搜索作品与返回 |
| --- | --- | --- |
| [Android](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteDirectory.kt) | 超过 10 项显示带计数的查找栏。长上级列表独立查找。宽屏增加列数 | 顶栏文字或带读屏名称的放大镜。退出站内搜索后恢复所在层、查找词、勾选及列表位置 |
| [iPhone、iPad、macOS](../../../clients/apple/App/ChartPage.swift) | 超过 8 项显示共享查找框。长上级列表使用独立面板 | [标题栏放大镜](../../../clients/apple/App/SourceDirectory.swift)打开站内搜索面板。保留背后的目录。SwiftUI 运行待验 |
| [Windows](../../../clients/windows/src/Park.App/Views/SourceDirectoryView.cs) | 超过 8 项显示查找。标题栏全局搜索收为按钮，仍可用 `Ctrl+K` | 站内按钮打开独立导航项。窄窗使用放大镜，后退回到原目录 |
| [Linux](../../../clients/linux/src/ui/browse/filters/directory.rs) | 超过 8 项显示本地查找。`Ctrl+F` 优先定位当前目录的查找框 | “搜索作品”进入站内页。短目录没有查找框时快捷键可进入站内搜索。跳页输入按需弹出，零或无效页码无法提交 |
| [Web](../../../clients/web/apps/web/src/source-directory.tsx) | 超过 8 项显示范围标签和数量。页面不同时展开站内搜索表单 | 打开限定到本站的搜索页。会话内用随机历史标识关联最多 32 份目录草稿。后退优先回到原选项，零匹配回到本地查找栏 |

候选重新加载时，已有查找词必须能清空。多选的“清除本组”同时清除被查找词暂时隐藏的勾选。切换上级后重置不再适用的下级选择和查找词。离开目录去搜索作品、收起键盘、改变窗口宽度都不应触发这类重置。详见[回归记录](IMPLEMENTATION.md#搜索范围与间距复核)。

普通筛选也可能包含多个长列表。例如 `jm` 有四组标签，分别含 10、17、13、18 项。组内查找只缩小当前候选，切换组别保留其他组的勾选。Web 和 Apple 按需打开一组，Android、Windows 和 Linux 同时只展开一组查找。点外层应用才提交条件。详见[多组筛选回归](IMPLEMENTATION.md#长筛选组的查找)。

## 默认布局与切换条件

[公共准则](../../DESIGN.md#站点浏览形态)和[插件协议](../../SOURCE_API.md#manifest-字段)要求同类频道、目录、筛选和关键词结果沿用同一种浏览形态。102 个插件中只有 `literotica_audio` 与 `cycg` 显式声明 `browseLayout=list`，另外 100 个未指定，其中包括 7 个小说站。未指定的小说默认使用文字列表。推荐、聚合预览、帖子、资料、真实文件夹及沉浸播放有各自的上下文。

| 客户端 | 默认值与可选布局 | 切换及返回 |
| --- | --- | --- |
| Android 手机、平板 | [Discovery](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt)按来源读取布局。普通作品搜索与频道共享布局判断，保留文章、资料、短视频和作者链接的专用分支 | [标题栏](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteBrowserHeader.kt)和结果列数共用可切换条件。目录选择期间隐藏不适用的操作 |
| iPhone、iPad、macOS | [SourceDirectory](../../../clients/apple/App/SourceDirectory.swift)读取插件布局与小说默认值。文章和资料保留专属形态 | 站内列表、网格共享结果，目录保留先前作品流。单独核对[聚合预览](../../../clients/apple/App/AggregateSearchPage.swift)的字号和封面条件。SwiftUI 窗口仍需设备验证 |
| Windows | [站内视图](../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs)优先采用传入或显式布局，未指定的小说与文章用列表 | 从已加载集合重排并恢复锚点。[紧凑标题](../../../clients/windows/src/Park.App/Views/SourceHeader.cs)也提供当前分类、筛选和布局操作 |
| Linux | [Catalog](../../../clients/linux/src/ui/browse.rs)优先采用声明，未指定的小说和文章默认列表 | 记录首张可见卡片的序号和偏移，就地重建。切换频道清掉失效搜索词，清词回到对应频道 |
| 手机、桌面 Web | [布局与返回](../../../clients/web/apps/web/src/shared/browse-view.ts)为站内、快捷搜索和展开表单共用。多站搜索另可分组 | [站内](../../../clients/web/apps/web/src/pages/source-page.tsx)与[搜索](../../../clients/web/apps/web/src/pages/search-page.tsx)保留同一次访问的结果。视图变化更新当前历史条目，返回优先定位原作品，缺失时选择邻近项 |

**建议用同一组作品对照三次。** 首次进入先看默认值。手动换布局后分两路进入同站搜索，再从详情返回。每次核对按钮状态、实际列数、作品身份和新增请求。显式指定列表、未声明的小说和普通封面站分别做一遍。显式选过的布局在仍然适用时优先于默认值。临时因字号或内容形态收起切换时，回到原任务仍保留原选择。

## 音声的三个作用范围

**站内只给一个通用“筛选”入口。** 面板内分“站点条件”和“当前结果”。常用条件可在面板外显示为带值、可清除的快捷项，和面板读写同一个已应用值。作品内目录另设“筛选曲目”。用户可以先选原站频道，再从已返回结果里找中文字幕，最后只看这部作品中的音频。不能把三步折成一个“语言”字段。

| 音声分区插件 | 站内导航与原站条件 | 需要保护的差异 |
| --- | --- | --- |
| [hentaiasmr](../../../assets/sources/hentaiasmr.js) | 浏览和搜索均有分类、排序、标签 | 分类内“中文配音”“中文字幕”与本地语言项同名。原站分类值与已返回作品的实际标注可能不同，不能互相覆盖 |
| [asmrhoney](../../../assets/sources/asmrhoney.js) | 视频／音频频道，地区、排序、创作者等，搜索另有类型 | 频道与作品媒体标注分开。换地区或类型后只清受影响的动态候选，不能用本地类型模拟换频道 |
| [asmrgay](../../../assets/sources/asmrgay.js)、[asmrmoon](../../../assets/sources/asmrmoon.js) | 各四个频道，搜索有 `section` 和 `scope` | 保留根目录与真实文件夹。搜索类型和作品标注同屏时标出数据范围，不能压平目录 |
| [literotica_audio](../../../assets/sources/literotica_audio.js) | 排行、最新，默认文字列表，搜索有作者及编辑推荐等 | 不强加无意义的封面网格。无目录能力时不补选曲树 |
| [jasmr](../../../assets/sources/jasmr.js) | 热门、最新，含时长、发布时间和搜索曲目名称等条件 | 搜曲名是向站点查作品，不等于筛当前作品的曲目 |
| [eroasmr](../../../assets/sources/eroasmr.js) | 分类归音声，实际 `type=video` | 沿用视频站点的条件和播放能力。不能按所属域挂音声曲目控制 |

七个站点中六个为 `voice`。其中 hentaiasmr、asmrhoney、asmrgay、asmrmoon 声明 `voiceDirectory` 和 `voiceResource`。目录仍要等具体详情提供可用节点。没有标注的项目保留“未标注”。未知值不得归入外语或假定为纯音频。若当前页全部未标注，说明缺少可筛数据，提供查看全部或继续加载。

### 各端的筛选入口和状态

| 宿主 | 筛选与清除 | 作品内或独立目录 |
| --- | --- | --- |
| Android 手机、平板 | [分组筛选](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DiscoveryFilters.kt)把站点字段、本地类型和语言放在同一面板。[结果](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt)区分无作品与已取作品不匹配 | [站点分类](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteDirectory.kt)和[音声曲目](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoiceDirectory.kt)独立 |
| iPhone、iPad、macOS | [浏览页](../../../clients/apple/App/SourceDirectory.swift)打开[条件表单](../../../clients/apple/App/ChartPage.swift)，在本地条件与站点条件之间保留各自草稿 | [作品目录](../../../clients/apple/App/VoiceDirectoryPage.swift)沿用节点、播放和字幕状态 |
| Windows | [浏览页](../../../clients/windows/src/Park.App/Views/DiscoverAndSearchViews.cs)合并入口，站点值和当前结果分别清除。应用本地项时从现有集合重绘 | [分类目录](../../../clients/windows/src/Park.App/Views/SourceDirectoryView.cs)与[作品曲目](../../../clients/windows/src/Park.App/Views/VoiceDirectoryView.cs)各自处理 |
| Linux | [站点条件](../../../clients/linux/src/ui/browse/filters.rs)与[本地条件](../../../clients/linux/src/ui/browse/filters/local.rs)集成在同一对话框。提交时判断是否需要重新取数 | [站点目录](../../../clients/linux/src/ui/browse/filters/directory.rs)选分类，[曲目语言](../../../clients/linux/src/media/voice.rs)按作品判断 |
| 手机、桌面 Web | [当前结果](../../../clients/web/apps/web/src/result-filters.tsx)在站内和单站搜索面板内即时生效，原站条件点应用才查询。当前结果筛空可直接清除本组 | [站点分类](../../../clients/web/apps/web/src/source-directory.tsx)与[作品内曲目](../../../clients/web/apps/web/src/pages/work-page.tsx)使用不同的状态范围 |

## 提交、清除和返回

下表是交互约定和回归判据，实际覆盖见[实施记录](IMPLEMENTATION.md#搜索分类和筛选)。即时生效的本地开关和需要确认的表单分开判断。关闭时只丢弃尚未应用的草稿。

| 事件 | 保留什么 | 哪些值可变，是否发请求 |
| --- | --- | --- |
| 打开分类，检索候选 | 原频道结果、已选值、滚动位置 | 只取目录所需候选。候选内搜索仅过滤已取选项。需要远端搜索时明确写出作用域 |
| 目录中打开作品搜索再返回 | 目录所在层、查找词、未提交的选择、焦点或可见项 | 新输入初始为空。未提交不查作品。已授权联想按站内搜索规则处理，目录查找不触发原站联想 |
| 换上级、改关键词 | 未受影响的兄弟条件和翻译前的原值 | 清直接或间接依赖。未选上级不取子项。迟到的旧候选与失败都不得覆盖新分支。换词只重置 `keywordDependent` 及后代 |
| 目录单选或确认多选 | 目录返回位置、筛选中仍合法的条件 | 回到第一页，重置旧游标和去重状态。单选进入结果一次，多选确认一次。不先取默认流再重复取结果 |
| 编辑筛选，关闭或取消 | 已提交的查询、结果、预设和勾选 | 只丢草稿。候选请求可取消，取消不得触发内容请求或写偏好 |
| 同时改站点和本地条件并应用 | 来源、账号分区、原词、目录路径 | 对新查询只发一轮内容请求，再按本地标注过滤。只有本地改变时原地重算，不改原站游标。原站条件失败保留可重试草稿，不让新摘要配旧结果 |
| 删除一项、清除本组或全部 | 当前关键词及明确进入的目录，除非用户主动返回上一级 | 摘要按非默认条件组计数，多选值在组内计项。目录已用标题表示时不重复计入。清除全部重置两个筛选组，保留已有预设。屏蔽、预览可见性及翻译有独立名称，不顺带改动 |
| 已取结果全部被筛掉 | 已取集合、后续游标、当前条件 | 分开显示“本批无匹配”“站点无结果”“加载失败”“需登录”。本批无匹配给清除本地条件及继续加载。禁止无界自动翻页。站点总数与本地可见数分别标注 |
| 换布局、看详情再返回 | 同一频道或查询、已应用条件、结果、锚点和偏移 | 换布局不重新搜索。不带入另一作品的曲目筛选。桌面恢复焦点，Web 后退恢复历史条目，手机先收弹层再退目录 |
| 切账号、启停站点或改变权限 | 仍合法的偏好 | 使原会话数据与过期候选失效。不能从缓存跨账号恢复受限条目，不能把关键词、图片或敏感参数写进诊断 |

### 候选变化后如何处理旧值

修复前的 [Web 演示复现](EVIDENCE.md#分类页签和动态候选)中，原站下架的选择仍会随请求提交。复测时按下表区分查找隐藏、成功响应中缺项与请求失败。

| 情况 | 允许的行为 | 不能做的事 |
| --- | --- | --- |
| 仅在已取候选内查找 | 保留未命中的勾选和总数。清空查找后原选项重新可见 | 用当前可见子集覆盖整份选择 |
| 同一来源、账号和条件下，完整候选成功返回，旧值已消失 | 以原始值判定。改名只更新显示。已失效单独提示，可移除或重选，多选中仍有效的项保留 | 显示“不限制”却提交旧分类，或因一项失效清掉其他合法选择 |
| 超时、需登录、只取了部分候选或旧请求迟到 | 标出尚未核实的选择，保留原结果，可重试或撤销。已换范围的旧响应直接丢弃 | 当成已下架、覆盖预设或悄悄扩大查询范围 |
| 原站和本地两组同时修改 | 应用前展示完整摘要，按合法条件生成同一份请求与已应用状态。只有保存预设时才更新对应记录 | 一处显示旧值，一处提交新值，或把本地标注当原站参数 |

当前核对点包括 Android 的[预设与面板](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DiscoveryFilters.kt)、Apple 的[候选解析](../../../clients/apple/Sources/ParkCore/SiteBrowseOptions.swift)、Windows 的[候选校验](../../../clients/windows/src/Park.App/Views/SourceDirectoryView.cs)、Linux 的[依赖与失效处理](../../../clients/linux/src/ui/browse/filters.rs)和 Web 的[请求前校验](../../../clients/web/apps/web/src/shared/source-options.ts)。Android、Windows、Linux 与 Web 都注入过失效值。Apple 仅运行可分离的逻辑。

### 实施顺序与验收

1. 调整插件前先判断语义。已有浏览选项适合直接探索时指定 `page` 或 `shortcut`。搜索专属条件、单纯分级、排序及资料检索保留原路径。没有真实候选就不补空目录。
2. 用演示源覆盖固定值、动态单选、多选、级联及无目录对照。先核对默认值与旧预设，再验证失效值、换上级、换词、候选改名、超时和重试。真实文件夹与站内分类分别检查。
3. 对照请求和界面。打开独立目录时不请求作品，多选确认前不逐项请求。换布局、查找候选和筛本地结果不重新查作品。退回后核对标题、输入、勾选和焦点。
4. 变更声明同步脚本、清单版本、模板和生成产物，检查协议译文及宿主校验。联网验收另行记录站点权限、来源版本、候选有效期与真实翻页，不能从离线声明推断线上状态。
