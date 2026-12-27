# Linux 设计准则（GTK4 / GNOME HIG）

本文件记录 Linux 桌面原生客户端（GTK 4）的窗口装饰、导航结构、键鼠交互与桌面集成规则，与[公共设计准则](../DESIGN.md)共同使用。工程构建、打包与能力覆盖见 [Linux 开发说明](../linux/DEVELOPMENT.md)。

## 窗口与装饰（CSD）

- **全窗口客户端装饰（CSD）：** 主窗口、设置窗口、筛选对话框、漫画/小说阅读器、音视频播放器、在线游戏窗口、解锁弹窗与裁剪弹窗统一装配 `gtk::HeaderBar`，避免在 X11/Wayland 混用服务端蓝灰标题栏（SSD）与客户端标题栏。
- **侧栏导航与内嵌下载：** 主窗口采用 GNOME 可折叠左侧导航侧栏（`HeaderBar` 提供侧栏显隐按钮），依次组织 **发现**、**书库**、**下载**、**站点管理**、**更多**，底部固定 **设置**（`Ctrl+,`）。下载任务直接内嵌于主窗口一级视图，不再每次点击弹出独立子窗口。
- **双栏首选项窗口：** 设置窗口采用 `HeaderBar`（左取消、右主操作保存）加左侧分类侧栏、右侧分组内容区的 GNOME 双栏布局，所有复选框保持统一左对齐基线。

## 主题、图标与卡片排版

- **动态深浅色跟随：** 主题模式为“跟随系统”时，动态监听 `org.gnome.desktop.interface` 的 `color-scheme` 与 `gtk-theme-name` 变化，运行时自动响应桌面深浅色切换，不缓存一次性启动快照。
- **符号图标：** 导航栏、工具栏与无封面占位统一使用 Adwaita / GTK Symbolic Icons（如 `accessories-dictionary-symbolic`、`audio-headphones-symbolic`、`video-x-generic-symbolic`、`input-gaming-symbolic`、`text-x-generic-symbolic`），不在界面控件中使用彩色 Unicode Emoji。
- **内容卡片与目录：**
  - 书库卡片展示已解析的站点显示名称而非原始插件键，低频操作（分类、移除）收进卡片浮出菜单与右键上下文菜单，不逐卡常驻按钮条。
  - 作品详情页操作区首位提供带 `suggested-action` 样式的主操作按钮（开始阅读 / 继续阅读 / 播放）。
  - 站点分类目录采用自适应多列 `FlowBox` 卡片网格，避免在宽屏窗口拉伸为通栏长按钮。

## 键鼠与桌面集成

- **快捷键符合 GNOME 习惯：** `Alt+Left` 与鼠标侧键后退返回上一页；`Escape` 仅用于退出全屏、关闭弹层或退出选择模式，不劫持为页面后退；`Ctrl+F` / `Ctrl+K` 聚焦搜索，`Ctrl+R` / `F5` 刷新，`Ctrl+,` 打开设置，`Ctrl+1..5` 切换主导航，`F11` 切换全屏。
- **文件拖放：** 图片反搜拾取区挂载 GTK4 `DropTarget`，支持从文件管理器直接拖放本地图片进行识别。
