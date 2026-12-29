# Windows 工程与开发说明

[开发说明入口](../DEVELOPMENT.md) · [Windows 设计准则](../design/WINDOWS.md) · [公共设计准则](../DESIGN.md) · [插件协议](../SOURCE_API.md)

## 环境与目录

Windows 原生客户端位于 `clients/windows`，采用 **.NET 10（C#）+ Windows App SDK（WinUI 3）** 单解决方案模块化架构，不修改根仓库 Flutter/Android 构建链。

- 工具链：.NET SDK 10.0+、Windows 10 SDK（10.0.19041.0+）、Node.js 24（至少 24.22.3）、pnpm 10.33.2（用于契约生成与资产同步）、Rust、Python、目标架构的 MSVC C++ 工具、Microsoft Edge WebView2 Evergreen Runtime。生成安装程序还需要 Inno Setup 6。
- Windows 按不区分大小写的文件名规则检查插件标识，防止不同站点共用 Cookie 文件。安装时保留已卸载站点的标识归属。加载旧注册表时跳过有歧义的第三方记录，并保留原文件。
- 唯一共享事实源：`assets/public-contract.json`、`assets/runtime/park_runtime.js`、`assets/sources/*.js`、`assets/i18n/*.json`、`assets/tag_translations/`、`assets/worldbook_terms/` 与根 `pubspec.yaml` 版本号。`clients/windows/assets/` 为构建期同步副本，已在 `.gitignore` 中忽略，不纳入版本控制。

| 目录 | 职责 |
| --- | --- |
| `clients/windows/scripts/` | 契约代码生成、共享资产同步（`sync-assets.mjs`）与八语言文案静态校验（`check-localizations.mjs`） |
| `clients/windows/locales/` | Windows 桌面补充界面文案（八语言同步，与根 `assets/i18n/` 叠加生效） |
| `clients/windows/src/Park.Core/` | 公共契约、领域模型、八语言国际化、12 领域 `AppSettings`、内容屏蔽匹配器、白名单 `Diagnostics` 与 `DesktopShutdown` |
| `clients/windows/src/Park.Library/` | 与原生客户端共用 Schema 10 的 SQLite WAL 书库、串行写入队列、进度合并、换源迁移、三级并发下载协调器与 `.parkbak` 流式备份互通 |
| `clients/windows/src/Park.Engine/` | 公网 IP/TLS SNI 校验网络栈、按源分区 Cookie、密码学与图片 AES-CBC 解密、WebView2 多 Profile 隔离宿主及站点交互 |
| `clients/windows/src/Park.Native/` | 为 Windows 生成并封装 Rust 绑定，管理窗口进度请求与播放会话的寿命 |
| `clients/windows/src/Park.App/` | WinUI 3 现代桌面界面（Mica Alt / Acrylic 暖调主题、沉浸标题栏、多标签与画中画、全品类浏览/阅读/播放/酒馆视图、Windows Hello 与防截屏桥接） |

## 构建与检查

在仓库根目录执行以下命令（PowerShell）：

```powershell
pnpm --dir clients/web --filter '@hentai-park/source-runner...' install --frozen-lockfile
node 'clients/windows/scripts/sync-assets.mjs'
node 'clients/windows/scripts/check-localizations.mjs'
dotnet build 'clients/windows/src/Park.App/Park.App.csproj' -c Release
```

生成便携目录（Unpackaged 自包含部署，`WindowsPackageType=None`）：

```powershell
dotnet publish 'clients/windows/src/Park.App/Park.App.csproj' -c Release -r win-x64 -o 'clients/windows/publish/win-x64'
```

使用统一打包脚本输出便携包与用户态安装包至被忽略的 `test/distribution/`（连带 `.sha256` 校验摘要）：

```powershell
node 'clients/windows/scripts/package-release.mjs' package x64
```

本机未安装 Inno Setup 6 时，可附加 `--skip-installer` 仅验证便携 ZIP 打包。

## 发布流水线

- `.github/workflows/windows-ci.yml`：仅供 `workflow_call` 调用，在 `windows-latest` 执行共享资产同步、八语言文案扫描与 WinUI 3 Release 编译检查。
- [全平台发布](../DEVELOPMENT.md#跨平台构建与发布)的 `build` 和 `build-and-publish` 模式会调用 `.github/workflows/windows-release.yml`。Windows 检查通过后构建 x64 和 ARM64 安装程序、便携 ZIP 及校验文件，发布时由主流程与其他平台的产物一起上传。每个目标独立构建对应架构的 `park_ffi.dll`。打包前核对主程序和核心 DLL 的 PE 架构。
- 代码签名：`release` 环境同时配置 `WINDOWS_PFX_BASE64` 与 `WINDOWS_PFX_PASSWORD` 时自动对主程序与安装包执行 SHA-256 Authenticode 签名及校验，结束后在 `always()` 步骤销毁 `test/signing/` 临时证书材料；部分缺失直接失败，完全未配置时输出带 `-unsigned` 标识的分发包。

## 运行机制与安全边界

- **插件沙箱与多 Profile 隔离：** 每个插件运行于独立的离屏 InPrivate WebView2 实例与虚拟来源 `https://<source>.source.park.invalid/`，启用 `default-src 'none'` CSP 并拦截全部浏览器网络请求，仅通过受控 `postMessage` 访问归属锁定的 `Park.__native` 桥。站点人工验证和网页视频分别使用一次性无痕 Profile，在线游戏使用加载前强校验名称的 `park_game_<sha256>` 持久 Profile。
- **站点验证：** WinUI 的目录与详情请求经过插件桥和托管 HTTP 客户端。需要交互时由用户操作原站页面，见[人工验证与读取恢复](#人工验证与读取恢复)。
- **网络、媒体代理与隐私：** 网络设置中的手动 HTTP/HTTPS 代理单独保存在本机 `site-proxy` 文件，重启应用后同时用于站点请求、WebView2、原生播放、录制、视频下载和模型请求。留空时按目标来源查询 .NET 默认代理和绕过规则，WebView2 使用系统网络设置。启动和恢复设置时仍移除旧版代理字段。站点连接校验公网地址，通过代理时向代理提交已校验的 IP，并保留原域名的 TLS 证书校验。自定义 DoH 地址单独保存在本机 `site-doh` 文件，重启应用后生效。托管请求和原生媒体共用 Rust 的 DoH 解析器。系统 DNS、Fake-IP、自定义 DoH 及可选的备用 DNS 遵循[原生网络规则](../DEVELOPMENT.md#页面与媒体资源)。直接输入的 IP 不享受 fake-ip 例外，跨源重定向自动剥离认证头且停止注入源 Cookie。酒馆 API 密钥经 Windows DPAPI 加密保存；防截屏使用 `SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE)`；自动诊断严格执行字段与文案键白名单。
- 站点管理可从用户指定的 HTTPS 清单选装第三方插件并检查已装插件的更新。安装时检查脚本标识、版本和最低客户端版本。仅从原清单更新同名插件，批量卸载前列出受影响的第三方站点。
- **数据与备份互通：** 默认数据位于 `%LOCALAPPDATA%\HentaiPark`（可执行文件同级存在 `portable.flag` 时使用 `./data`）。`park.db` 与 `.parkbak`（`version: 1`）保持与 Android 双向兼容合并；跨平台未知设置键原样保留，本机导出目录登记 `export_directories.json` 不进入备份。

## 测试与验证约束

- 所有单元测试、集成测试工程、冒烟脚本、截图及测试产物统一置于根目录 `test/windows/` 下，受根 `.gitignore` 的 `/test/` 规则保护，严禁跟踪或提交。
- 静态编译与单元测试通过不代替真实站点请求验证及 [Windows 设计准则](../design/WINDOWS.md#windows-界面验收边界) 规定的双组合场景（`1440×900` 标准桌面与 `800×720` 大字号分屏）真机运行验收。

## 人工验证与读取恢复

发现页书架、站点列表及翻页、站内与聚合搜索、榜单与榜单选项、作品与资料详情、在线漫画章节、小说正文及播放入口读取失败时，明确的挑战文档或具有 `network.confirmation` 规则的站内访问确认可显示“去验证”。仅处理单次同源 HTTPS 443、无请求体的 GET 或 HEAD。普通 403、限流、封禁、登录或付费限制不触发此流程。原请求先结束，聚合搜索不占用其他站点的并发名额。评论、相关推荐、缩略图、作者列表、相册、订阅、语音目录、游戏资源列表和链接解析等局部入口使用相同的验证窗口。后台下载、录制及资源解锁不参与恢复。

用户已在应用入口确认成年后，可在当前窗口的独立 WebView2 中手动处理。主框架只允许验证页同源导航，子框架及资源可额外使用 `https://challenges.cloudflare.com`。验证页和挑战资源先校验域名及 DNS 结果，允许已授权域名经系统代理解析到 fake-ip 段，仍拒绝直接 IP 地址及内网目标。浏览器沿用请求的用户代理和本站 Cookie，不开放插件桥、下载或新窗口。点击“完成并重试”后检查主文档成功加载、挑战消失及站点声明的就绪元素和必要 Cookie。仅合并当前站点范围内的 Cookie 变动。取消、离开、切换标签、清除会话、停用站点、锁定或退出会终止交互。

通过后核对原站点分区、脚本摘要、调用方法与请求摘要，仅允许同一请求重读一次，保留搜索条件、分页和其他站点的结果。原站仍可能拒绝读取，此时展示失败结果，用户可自行重试。登录、上传、回复和其他写操作不通过该流程重放。

若公开 GET 从 API 子域跳到同一声明域下的站点主页来源，且插件明确识别出访问确认页，浏览器模式可以单独提供主页验证入口。主页须为网络声明中的 HTTPS 根地址。窗口不接收 API 查询参数和重定向地址。用户完成验证后，原入口变为“重试”，下一次点击才会发起新查询。此流程不授予跨来源重读权限。

## 站点图片与阅读

视频播放优先使用原生线路。声明 `webVideo` 的插件在原生解析明确返回 `UNSUPPORTED` 时可以打开网页播放器。网页入口使用独立的临时无痕 WebView2，导航和子框架由共享核心的 `WebNavigation` 校验，资源加载前检查 HTTPS 和公网地址，不与插件交换 Cookie。离开页面、锁定或切换标签时关闭播放器。下载与录制不调用网页入口。

封面、正文插图、缩略图和漫画原页使用运行时插件的图片配置。直接从历史或收藏打开时，Windows 按需读取同一版本的插件清单。仅合并允许的公开请求头，页面声明可覆盖站点默认值。图片经过 20 MiB 上限检查、必要的 AES 解密与格式检查后才写入站点分区缓存。

章节只有图片标识时，阅读器与下载任务按需调用原站同版插件的 `resolveImage`。若首次返回非特权高端口的 HTTPS 节点，不连接该节点，请插件换一个地址。换图与响应 403、404、410 时的地址刷新共用一次机会，最终仍只允许 HTTPS 443。

声明 `imageNetwork.mode = browser` 的站点优先使用原生取图。原生返回 403 或无效图片时，只有明确授权且与图片来源同源的请求才可使用 WebView2。成功后在本次运行中按站点和主机记住取图方式。跨域章节原图的主地址可以携带插件声明的站点 HTTPS 根地址作为 Referer，不携带页面私有请求头和站点凭据。跨域备用地址保持匿名。

页面和图片分别授权。`network.mode` 为 `browser` 或 `auto` 时，运行时显式选择浏览器的同源 HTTPS 公开 GET 或 HEAD 可以使用 WebView2。仅接受默认端口、无自定义头、无请求体且未指定连接地址的文本请求。动态筛选和关键词联想也遵循页面读取限制，不授予验证后重读权限。

Windows 站内搜索框支持插件声明的 `searchSuggestions`。在线联想默认关闭，用户在设置中主动开启后，非无痕页面才会在输入暂停 300 毫秒后请求候选。取消输入、离开页面、开启无痕或关闭设置都会取消未完成请求。

上述 WebView2 请求使用隔离的临时无痕环境。宿主校验目标域和 DNS 结果后，默认从本地空白文档发起 fetch。插件可用 `document: true` 标注公开 HTML 页的 GET 请求。此时浏览器直接读取主文档，禁用脚本、消息桥、子框架和其他资源。成功响应仅接受 HTML 或 XHTML，宿主最多读取 24 MiB 的解压后内容。初次页面请求最多允许五次同源跳转，图片和验证后的重读禁止跳转。外部图片域不使用站点 Cookie。最终解析和 TLS 连接由 WebView2 或代理完成。原站要求人工验证时仍使用独立的可见验证窗口。

对于声明了确认层与就绪元素的公开 HTML GET，框架可在独立的无痕 WebView2 中渲染原页面。只允许主文档、同源脚本和样式的 GET，禁止子框架、消息桥和后台 POST。用户确认成年后可按声明操作页面，最多五次同源导航，每个文档只执行一次确认，总计不超过四次。普通确认最多等待 18 秒，多步问卷最多 24 秒。确认层消失、正文就绪、必要 Cookie 有效且页面稳定至少 500 毫秒后，合并本站会话变动并关闭该控制器。首次公开浏览器 GET 经同源跳转返回确认层，路径只增加两位小写语言前缀且原地址和最终地址均无查询参数时，确认前固定这次实际读取的资源地址。其他情况保留原地址。新的隔离控制器只重读一次已固定的地址，禁止再次跳转，也不使用确认窗口的落地页作为业务结果。人工验证仍严格绑定原始请求。无法完成时保留原站交互入口。

## 图片反搜与请求取消

作品详情收到插件的原站确认请求后，用户可在独立无痕 WebView2 中打开声明域的 HTTPS 页面。首次详情只发出一个同源、无正文的 GET 或 HEAD 时，页面加载成功后可选择重新读取原内容。宿主只允许同一方法、同一地址再次请求一次。取消、注销或离开确认页会结束此次交互。

从发现页选择图片和服务后，WinUI 在内存中解码并重编码为不超过 1,800,000 字节的 PNG。点击开始反搜才调用所选插件。共享核心校验候选格式，展开时读取缓存候选或调用同一插件的续载方法。

协议上传后，如果结果需要脚本加载，插件可以用同源的浏览器 GET 读取结果文档。反搜调用中的 `document: true` 会使用离屏无痕 WebView2，仅读入该插件分区中适用于目标来源的 Cookie。可用 `resultSelector` 等待候选元素。此时宿主禁止再次上传，也不打开原站窗口。

返回浏览器上传声明的服务使用单次独立的无痕 WebView2 会话。宿主只向声明域内的 HTTPS 上传地址提交这份 PNG，禁止插件注入脚本、跨域外跳与重新提交。结果地址、参数和选择器满足声明后，将最多 4 MiB 的文档交回同版插件解析。取消查询、清除会话或关闭窗口会终止读取。若原站要求额外验证，本次反搜可能无法完成。

每次插件调用为 HTTP 桥传入独立的调用标识。换图、换服务、取消或离开页面会撤销该次查询并丢弃晚到结果。清除某个源的会话会撤销该源在途的旧请求，其他源可以继续读取；Cookie 文件按变更顺序写入。

插件的 WebView2 控制器在创建时指定本站运行时专用的 InPrivate Profile，并在载入脚本前核对 Profile 身份。安装预览使用独立的 Profile。

## 视频播放

打开原生视频时，WebView2 从同一插件实例取出运行时清单和一次 `videos` 调用的返回值。Park.Native 把两者、站点标识、代理解析回调和系统信任根交给核心。核心校验授权域和请求头，选择线路，为系统播放器提供只在回环生效的会话地址。长 TS 点播按窗转封装为 fMP4。退出播放页会撤销回环地址并取消在途传输，画中画转交沿用原播放会话。

主播放器的 [PlaybackCheckpoint](../../clients/windows/src/Park.App/Views/PlaybackCheckpoint.cs) 在播放期间每 5 秒采样，暂停、提交跳转和离页时立即采样。写入期间只保留最新候选，成功后才按位置和时长去重。失败且没有更新的候选时重试一次。直播不走这条路径。`LibraryStore` 在入队和执行时复核播放历史权限。

[VoiceTimeline](../../clients/windows/src/Park.App/Views/VoiceTimeline.cs) 按字幕开始时间二分定位。跳转使用带小数的秒数，时间显示按总小时计算，持久化仍按[公共备份](../DEVELOPMENT.md#备份)的整数秒约定。

## 既有数据目录

WinUI 将既有数据目录的数据库路径交给 Park.Native。park-storage 在一个事务中把 Windows Schema 7 补齐到 Schema 10；原有下载目录、原始文件与设置沿用。离线漫画从下载任务的目录读取原页清单。

Schema 10 的已有库也会检查并补齐 `reading_started`。启动时的设置恢复与原生核心共用[同一套文件名和恢复顺序](../DEVELOPMENT.md#数据语义)。退出时 `PendingDisposals` 收集已经结束及仍在进行的任务，等待队列排空后报告首个失败，供关停流程决定是否恢复运行。

Windows 漫画下载按最终图片的文件头选择扩展名，未知格式保留 `.img`。完成后原子写入 `pages.json`，其中 `extensions` 按从零开始的页序记录每一页的后缀，长度必须等于 `count`。离线阅读和导出沿用同一后缀白名单。旧清单缺少该字段时所有页仍按 `.img` 读取，已有文件不批量改名。旧版客户端无法读取含其他后缀的新章节。

左右方向键按本次阅读方向翻页。Page Up、Page Down 在分页模式切换前后页，在条漫中移动当前视口高度的 80%。恢复日志在载入设置和下载前处理，退出写盘失败保留运行时供重试。

桌面小说阅读器以原文 UTF-16 偏移恢复当前段落和行。单栏和双栏使用相同的章节进度，两个段落之间的空行计入偏移，界面缩进不计入。窗口恢复排版时保留原有进度，实际滚动结束后以首个仍可辨读的行中点选取锚点，避免把视口边缘只剩一线的上一段写回。无痕沿用书库的禁写约束。

站点作品卡片和单行列表共用标准 WinUI 按钮，以作品名作为辅助功能名称。键盘焦点和 Enter 走同一条详情导航路径，鼠标中键和快捷修饰键沿用标签页操作。

收藏的“最近阅读”按同一站点与作品的历史时间排序。收藏筛选从本地队列识别已完成的章节，卡片与筛选使用相同的下载状态。媒体类型、站点选择、列数和标记在应用筛选时保存。

收藏的列表和网格布局独立于历史布局。检查当前分类时，WinUI 只向有资格参与检查的分类成员请求详情。单部作品失败后可以重试，其他作品已发现的新章保留。共享书库事务同时登记新章和启用自动下载时的桌面章节任务，多窗口沿用同一把检查锁。手动检查全部收藏后才更新时间戳。

发现页“继续看”和从该页打开的完整历史共用当前分区、维度、媒体与兴趣范围。书库的历史入口可查看全部分类。站点列表只列出范围内有历史的站点。完整历史先按范围、站点及标题或作品编号关键词筛选，再按时间、站点和作品标识分页。应用筛选时从第一页开始，取消时保留原筛选与页码。读取失败时收起旧结果，重试沿用当前范围。

完整历史可切换列表与网格，沿用用户设置的列数并保留当前分页和顺序。历史支持跨页选择，确认删除时列出选中的作品。“清空历史”的确认框列出内容范围与站点，关键词只筛选显示的记录。两个删除入口均按来源、作品与确认前读到的历史时间删除。其他窗口在确认期间更新的记录，以及关联的收藏、章节进度与下载文件均保留。

发现页的“作品资料”列出已启用的 `metadataOnly` 插件。站内列表和搜索按源声明取数，只有资料搜索的站点使用 `metadataSearch`。选择结果后按源内 ID 调用 `metadataDetail`，展示原站返回的标题、编号、封面和资料字段。离开资料页会取消在途的详情读取。

漫画阅读设置可更改背景、页码、调暗和暖色。滤镜位于图像与阅读工具之间，原下载文件不受影响。阅读器在打开时读取已保存的设置，并在显示期间跟随同进程的设置变更。

首次设置的隐私页即时保存防截屏和封面模糊选项。开启防截屏后，当前窗口立即应用系统捕获保护，重新打开隐私页时继续使用已保存的值。
