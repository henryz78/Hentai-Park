# Apple（iOS / iPadOS / macOS）设计准则

与[公共设计准则](../DESIGN.md)配合使用。系统能力及安装限制见[平台说明](../PLATFORMS.md#ios)。

- **原生分平台导航壳层：**
  - **iPhone：** iOS 16+ 采用分标签页独立 `NavigationStack`（iOS 15 保留兼容回退），进入二级页面时自动收起底栏，标准子页面由原生导航栏承接标题、返回与右侧操作，自定义头部页面仍保持系统边缘右滑返回手势可用。
  - **iPad 与 macOS 宽屏：** iOS 16+ / macOS 13+ 采用原生 `NavigationSplitView` 侧栏导航。发现、收藏与下载在右侧内容区全宽排布（不保留空白半屏占位），“我的”在宽屏呈现左侧分类列表 + 右侧设置面板的双栏结构。
  - **macOS 专属体验：** 提供独立的原生 `Settings` 场景窗口（`⌘,`）与分组表单（`.formStyle(.grouped)`），菜单栏提供 `⌘1–4` 切换一级区域、`⌘F` 搜索、`⌘R` 刷新、`⌘[` 返回；图片反搜支持直接拖放图片或文件（`.onDrop`）。
- **Apple 语义色、材质与系统控件：**
  - 界面背景、卡片与分隔线使用系统语义色（iOS `systemGroupedBackground` / `secondarySystemGroupedBackground` / `separator`；macOS `windowBackgroundColor` / `controlBackgroundColor` / `separatorColor`）与系统材质，强调色通过 `.tint` 绑定用户 `seedColor`（`0` 表示跟随系统强调色）。UI Chrome 标题与控件统一使用 SF Pro 无衬线字体，衬线仅保留给无封面小说书衣与小说正文阅读。
  - 收藏与下载网格使用 `ScrollView { LazyVGrid }` 保持真实懒加载虚拟化；“我的”设置主列表使用原生 `List(.insetGrouped)`（macOS 使用 `.inset`）；浏览历史、分类管理与下载列表行提供原生 `.swipeActions`；非沉浸弹层在 iOS 16+ 适配 `.presentationDetents` 与拖拽指示条。
- 窗口尺寸、方向或导航位置变化时保留标签页及其浏览状态。一般页面为左右安全区留出空间。全屏视频与短视频让画面延伸到边缘，操作控件避开摄像头、状态区和主屏幕指示条。
- 分类目录用系统列表展示候选。短目录直接选择，长目录用共享 `ParkSearchCapsule` 过滤。目录标题栏的放大镜单独打开站内作品搜索，长上级列表也在独立面板查找。关闭面板后回到原目录，保留查找词、已选项和滚动位置。
- 搜索框用明确的范围提示和无障碍标签。iOS 输入行与清空按钮的最小触控尺寸为 `44 pt` 高，清空按钮宽度至少 `44 pt`。输入焦点绑定到文本字段。聚合作品资料搜索只提供一个清空按钮，同时清理旧结果。大字、分屏、软键盘、VoiceOver 与手势返回需在目标设备上核对。
