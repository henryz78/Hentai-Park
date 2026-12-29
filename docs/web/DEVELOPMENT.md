# Web 工程与发布

[开发说明入口](../DEVELOPMENT.md) · [部署](../../clients/web/DEPLOYMENT.md) · [Web 设计](../design/WEB.md) · [插件协议](../SOURCE_API.md)

## 构建与目录

Web 位于 `clients/web`，使用独立 pnpm workspace。从仓库根目录构建需要 Node.js 24.22.3+（24.x）、pnpm 10.33.2、Rust 与对应目标的 C 编译工具链。容器构建在独立的目标架构阶段编译 Rust。

```sh
pnpm --dir clients/web install --frozen-lockfile
pnpm --dir clients/web verify:structure
pnpm --dir clients/web typecheck
pnpm --dir clients/web build
pnpm --dir clients/web --filter @hentai-park/browser-worker exec playwright install chromium
node clients/web/scripts/test-ranking-voice-navigation.mjs
pnpm --dir clients/web start
pnpm --dir clients/web dev
```

Linux 原生运行还需 Playwright 系统库，可使用 `playwright install --with-deps chromium`。Dockerfile 已安装匹配锁文件的 Chromium 和系统库，不需要宿主机安装浏览器。运行镜像使用生产依赖，由 tini 管理进程。

[Web 检查工作流](../../.github/workflows/web-ci.yml)在构建并安装 Chromium 后执行[回归脚本](../../clients/web/scripts/test-ranking-voice-navigation.mjs)。脚本使用临时数据库、一次性卷密钥和本地演示站点，覆盖备份重放与迁移、榜单、音声及图文导航、无推荐空态和无痕搜索后退。无需启动正式实例或提供用户密钥。

`assets/sources/*.js`、`assets/runtime/park_runtime.js` 是唯一人工维护来源。`build` 生成被忽略的 `clients/web/assets` 副本、polyfill、应用版本和兼容索引，使用真实 SourceHost/QuickJS inspect 计算 manifest 与 SHA-256。插件声明和共享 SDK 原样使用；版本读取根 `pubspec.yaml`。`sources:index` 也重新复制共享资产。启动、开发与 Windows 启动器在产物缺失或共享资产变化时重建，普通 Web 源码修改后执行 `build`。

索引生成后按 `assets/sources/index.json` 逐个核对官方源的键。缺少任何官方源时构建失败并列出缺失项。其他候选的兼容性结果按索引日志和 `source-rejections.json` 核查。

运行路径从脚本位置确定，`.env` 固定读取 `clients/web/.env`，相对 `DATA_DIR` 和 `DOWNLOAD_DIR` 相对 `clients/web` 解释。默认数据位于 `clients/web/data`。启动器保留项目路径隔离的互斥、Windows Job Object 子进程回收、关闭通知及浏览器自动打开。

构建将工作区锁文件对应的 `park-daemon` 放入 `apps/api/dist/`。实例启动时通过标准输入管道管理子进程寿命，读取它实际绑定的回环端口，每次启动单独生成内部 Bearer 凭据。浏览器继续使用原来同源的会话、CSRF 和 URL。离线内容、文件 Range、酒馆文本版本和历史写入经该通道传输。历史命令在同一 SQLite 事务检查版本，提交进度、实例事件、SSE 修订和幂等回执。离线文件由任务 ID 的 SHA-256 目录及文件资源序号定位。旧客户端草稿保留在相同 origin 的 IndexedDB。

纵向漫画阅读器在上方图片解码改变排版时，会把保存页重新对齐到视口。翻页控件直接写入所选页，滚轮、触摸、键盘或滚动条产生的正文滚动按实际可见页写入。在线章节和离线下载共用这套定位逻辑。

Web 阅读页通过 `preferOffline=true` 优先查找已完成下载。服务端先检查屏蔽规则，再返回候选任务，浏览器通过已有的同源离线接口读取内容。预览、未完成任务和直播沿用在线路径，离线描述或文件读取失败时每章自动回退在线一次。直接打开 `/offline/` 仍只读本地文件，保留分卷播放与手动重试。

所有测试、夹具、截图和验收产物仅放根 `test/`，不纳入 Git。根 `/test/` 规则与 Web 依赖、产物、数据忽略规则必须保留。

存储页按数据所有者清理。首页卡片使用当前浏览器的 IndexedDB，清理封面会删除应用的具名封面缓存，并刷新后续封面请求的 URL。浏览器管理其 HTTP 缓存的实际回收时间。Service Worker 激活时只淘汰旧版应用外壳缓存。单站 Cookie 操作由 API 撤销该站在用的会话，再由插件宿主串行更新对应站点的 Cookie 分区。

发现首页和分区页共享同一站点的推荐列表。如果任一已展开的站点栏仍在读取该列表，收起另一处的站点栏会保留当前请求。最后一处收起时可取消尚未完成的读取。

无痕作品搜索把当前查询保存在 React 页面状态中。路由写浏览器历史前去掉查询词，`hpFrom` 从浏览器当前路径生成。搜索结果页读取内部查询，离页清理搜索快照。搜索框基础样式与焦点规则集中在 [search-box.css](../../clients/web/apps/web/src/search-box.css)。

## 本地构建容器

预构建镜像使用独立的 [compose.yaml](../../clients/web/compose.yaml)。从源码构建时，在仓库根目录执行以下命令。先按[部署说明](../../clients/web/DEPLOYMENT.md)通过环境变量或 `clients/web/.env` 配置凭据及访问地址，不要将凭据写入受 Git 跟踪的文件。

```sh
docker compose -f clients/web/compose.yaml -f clients/web/compose.build.yaml build
docker compose -f clients/web/compose.yaml -f clients/web/compose.build.yaml up -d --pull never
```

第二个文件添加仓库构建上下文并固定本地标签 `hentai-park-web:local`，避免覆盖发布镜像。源码更新后重复上述命令，后续管理同样带上两个文件。

## 发布流水线

独立发布从默认分支手动运行 `web-release.yml`。镜像版本取自 `clients/web/package.json`，与原生客户端独立。工作流先执行 Web 检查，再分别构建 linux/amd64 和 linux/arm64。关闭 `publish` 时只构建，不登录或推送。

[全平台发布](../DEVELOPMENT.md#跨平台构建与发布)的 `build` 和 `build-and-publish` 模式都并行运行 Web 检查、两个架构的 Docker 构建和原生端构建。候选镜像按摘要推送到两个仓库，不写入版本、提交或 `latest` 标签。即使某个平台随后失败，仓库也可能已收到无标签的镜像。候选运行将运行号、提交、版本、架构及镜像摘要分别保存为 `web-digest-amd64` 和 `web-digest-arm64` 工件，保留 7 天。

通过验包后，`build-and-publish` 自动创建版本标签并读取本次运行的两份镜像摘要，`publish` 则读取指定候选运行的摘要。两种模式都会核对来源并在两个仓库预检双架构索引。缺少工件、元数据不匹配或镜像不可用时停止发布。临时网络故障可重跑失败的作业。如果工件过期或无标签镜像已被清理，须重新构建并验收同一提交，再使用新的运行号及对应的 APK 摘要。

每个架构只构建一次，按摘要推送到 Docker Hub 和 GitHub Container Registry（GHCR）。两端各自合并架构清单，发布版本号和 `sha-<完整提交号>` 标签。稳定版同时更新两端的 `latest`，体验版须勾选 `prerelease`。工作流逐个核对同名标签的镜像索引和两种 Linux 架构。任一端失败时，全平台发布不会继续创建 GitHub Release。两个仓库的写入独立，重跑前应检查已推送的标签。

Docker Hub 使用仓库变量 `DOCKERHUB_IMAGE` 和 `release` 环境中的 `DOCKERHUB_USERNAME`、`DOCKERHUB_TOKEN`。GHCR 使用小写的 `ghcr.io/<仓库所有者>/<仓库名>`，通过 `GITHUB_TOKEN` 和 `packages: write` 授权。首次推送后检查包的可见性。需要匿名拉取时，将包设为 Public。已有同名包须授予此仓库的 Actions 写权限。

## Fork 自用镜像（GHCR）

`web-image-ghcr.yml` 面向没有 Docker Hub 密钥的 fork：往 `web` 或 `claude/**` 分支推送并改动 `clients/web`、`assets`、`native` 或根 `Cargo.*` 时自动构建，也可在 Actions 页面手动运行（可勾选 `latest`，或把 `platforms` 改为只构建 `amd64`）。推送 `web-v*` 标签同样会构建并更新 `latest`。

- amd64 与 arm64 各在原生机器上构建（不走模拟），带构建缓存，之后合并成一个多架构镜像，推送到 `ghcr.io/<账号>/hentai-park-web`，标签为 `sha-<提交前 7 位>` 和分支名。仓库变量 `WEB_IMAGE_PLATFORMS` 可设默认架构，例如只填 `amd64`。
- 只需要 `GITHUB_TOKEN` 的 `packages: write`，不读取任何仓库密钥。首次推送后，如果包已存在而被拒绝（`permission_denied: write_package`），在包设置的 “Manage Actions access” 里给本仓库 Write 权限。
- 包默认私有；部署机拉取私有包需用只勾选 `read:packages` 的令牌登录，公开包不需要。镜像只含代码，不含数据卷和密钥。
- 它与官方的 `web-release.yml`（Docker Hub，默认分支手动发布）互不影响。

## 工程文档

[架构](WEB_ARCHITECTURE.md) · [API](WEB_API.md) · [数据](WEB_DATA.md) · [插件宿主](WEB_PLUGIN_HOST.md) · [浏览器行为](WEB_NATIVE_BEHAVIOR.md) · [功能](WEB_FEATURES.md) · [验证方法](ACCEPTANCE.md)
