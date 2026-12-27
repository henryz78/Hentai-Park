# 平台交互参照与验收方式

[回到交互审计](../INTERACTION_AUDIT.md) · [复现记录](EVIDENCE.md) · [各任务检查表](CHECKLIST.md) · [实施与回归](IMPLEMENTATION.md)

以下引用指向平台官方设计或开发文档，核对日期为 2026-12-26。它们提供选择、工具栏、导航和键盘交互的依据。站点结构、默认动作、筛选分组和排期属于本仓的设计建议。边界值取自本仓实现或测试样本。下表用于设计和验收，各端已覆盖的交互以[实施记录](IMPLEMENTATION.md#分平台验证)为准。

## 同一件事在九种形态怎么做

| 形态 | 选择与命令 | 站内浏览与分类 | 退出、输入和需要补验的场景 |
| --- | --- | --- | --- |
| Android 手机 | 明确的选择入口与长按共存。标题显示数量和退出，底部或上下文栏常驻高频命令，危险操作进菜单再确认 | 保持搜索与结果工具可达。目录单页，选叶子进结果。筛选底部面板可滚动，应用和取消避开输入法 | 确认框、面板、选择和页面各退一层。长按有 TalkBack 等价动作。360 dp 大字体、横屏、手势导航和实体返回分别测 |
| Android 平板 | 宽栏直接展示动作，窄分屏自动减项。不要把手机的隐藏策略套到有空间的窗格 | 目录与结果可分栏，保留站点内导航。跨铰链按实际连续区域计算可用宽度 | 旋转、分屏和折叠不清选择。使用外接键盘、触笔与触摸后，焦点落在当前栏，抽屉不吞下一次返回 |
| iPhone | 工具栏提供“选择”与“完成”或“取消”，进入选择后底部工具栏承载常用命令，图标有读屏名称 | 目录用导航栈，搜索可明确结束，分组条件用表单。操作表提供取消和破坏性样式 | 动态字体、VoiceOver、大字横屏、交互式返回取消、下拉关闭未保存表单。最底项不贴安全区 |
| iPad | 选择归属当前集合和窗口，工具栏跟随该栏。保留指针、键盘和辅助动作 | 宽窗侧栏或内容列表与详情联动。窄窗收成导航栈，保留两侧位置 | 分屏改宽、浮窗、键盘弹出、应用间切换与通知重入。收栏后返回不能跳过分类或关闭外层任务 |
| macOS | 原生列表或网格支持连续、离散选择。菜单、工具栏和右键使用同一批目标，快捷键按当前窗口生效 | 侧栏、工具栏搜索、详情窗格分工。筛选可用弹出面板，确认依附所属窗口 | 测 Cmd+A、Cmd 点选、Shift 范围、方向键、Esc、关闭子窗与多窗口。文本编辑时全选只作用于文本 |
| Windows | 列表或网格原位选择，命令栏按可用宽度转入更多。右键未选项时明确目标，右键已选项时维持多选 | 站内搜索和全局搜索分开。目录可用左列表，真实层级才用树。窄窗把次要命令放进展开区 | 键盘导航、鼠标侧键、Alt+左、Esc、触控、Narrator。调整分屏和显示缩放时核对吸附窗口及命令焦点 |
| Linux | 大型集合且有多个动作时用 GTK 选择模式，标题显示数量与取消，底部显示动作。只有一两项编辑时可用行内操作 | 频道直接切换，长候选用可搜索列表。少量独立同级视图才用视图切换器 | Ctrl+F 聚焦本页查找，Esc 先收候选或临时编辑，Alt+左退页面。检查系统主题、大字、Orca 和 Wayland |
| 手机 Web | 标签包含勾选热区。选择栏黏附在实际滚动容器内，和底栏、安全区及软键盘共存。触摸能直接找到动作 | 目录和叶子可通过链接进入。筛选抽屉保留原触发点，已应用条件可见。改视图保留页面身份 | 浏览器后退、前进、旋转、添加到主屏、键盘遮挡及 320 CSS px 回流。避免只在悬停时出现入口 |
| 桌面 Web | 同一操作组在长列表内持续可达。若采用真正的 `toolbar`，管理组内焦点。普通按钮组可以保持自然 Tab 顺序 | 域和分类可在侧栏，结果保留可复制链接。筛选与返回按历史条目恢复，刷新不重复提交操作 | Tab、Shift+Tab、Space、Enter、Esc、浏览器缩放 200% / 400%、高对比和新标签页。宽度跨 840 px 时验证位置 |

## 采用这些模式的依据

### Android

- [上下文操作模式](https://developer.android.com/develop/ui/views/components/menus)说明多选期间用操作栏承载作用于所选内容的命令。本仓使用 Compose，落实到[应用栏](https://developer.android.com/develop/ui/compose/components/app-bars)和现有 `ParkTool` 等组件即可。保留后续点选，确认仅用于有明确后果的操作。
- [Compose 无障碍默认值](https://developer.android.com/develop/ui/compose/accessibility/api-defaults)要求关注可交互元素的实际命中范围。优先满足 48 × 48 dp，避免相邻扩大区重叠。勾号图形可小，整行只需一个清楚的可切换语义节点。
- [自适应典型布局](https://developer.android.com/develop/ui/compose/layouts/adaptive/canonical-layouts)和[筛选芯片](https://developer.android.com/develop/ui/compose/components/chip)分别用于列表详情与少量当前条件。上百个候选、目录导航和底部主命令不宜都堆成芯片。
- 本仓对照[安卓准则](../ANDROID.md)、[根导航](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RootNavigation.kt "85eeaea0 · L30")和[折叠区域](../../../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FoldViewport.kt)。侧栏条件为宽至少 840 dp 且短边至少 600 dp。测试边界两侧，也要单独验证子栏实际宽度和字号。

### Apple

- [工具栏](https://developer.apple.com/design/human-interface-guidelines/toolbars)承载当前内容的常用动作。[列表和表格](https://developer.apple.com/design/human-interface-guidelines/lists-and-tables)用于组织与选择内容。按平台安排主要操作、溢出菜单和修改确认，不以可横向滚动的长按钮排代替选择反馈。
- [搜索框](https://developer.apple.com/design/human-interface-guidelines/search-fields)强调可编辑文本、清除和范围。[侧栏](https://developer.apple.com/design/human-interface-guidelines/sidebars)适合上级集合与目的地。搜索草稿、当前分类和结果排序分别有明确位置。
- [无障碍](https://developer.apple.com/design/human-interface-guidelines/accessibility)与[键盘](https://developer.apple.com/design/human-interface-guidelines/keyboards)区分触摸和桌面输入。iOS / iPadOS 常规控件以 44 × 44 pt 为参照，macOS 常规控件以 28 × 28 pt 为参照。结合实际命中范围、间距和辅助操作判断，不单按图标视觉高度认定失败。
- 本仓对照[iOS 准则](../IOS.md)和[窗口分支](../../../clients/apple/App/ParkApp.swift "85eeaea0 · L491")。普通字体下分栏与额外侧栏分别在 740、1000 pt 附近切换，辅助字号下为 1024、1280 pt，iOS 宽栏分支还检查 iPad 身份。[Mac 菜单](../../../clients/apple/App/ParkApp.swift "85eeaea0 · L360")使用当前场景，需验证多窗口快捷键与锁定。通知[直接改变分区](../../../clients/apple/App/ParkApp.swift "85eeaea0 · L484")，与[手动切换时清选择](../../../clients/apple/App/ParkApp.swift "85eeaea0 · L585")的行为应对照。

### Windows

- WinUI 的[命令栏](https://learn.microsoft.com/en-us/windows/apps/develop/ui/controls/command-bar)区分常用与次要动作，强调空间不足时可预期地进入更多。将收藏的命令从“批量选择”下拉与“应用”中拆开，保留原数据上下文。
- [ListView 和 GridView](https://learn.microsoft.com/en-us/windows/apps/develop/ui/controls/listview-and-gridview)提供原生集合选择能力。[键盘交互](https://learn.microsoft.com/en-us/windows/apps/develop/input/keyboard-interactions)关注焦点先后、可用性与快捷键。组合框需同时给可见标题和自动化名称。[联想框](https://learn.microsoft.com/en-us/windows/apps/develop/ui/controls/auto-suggest-box)要区分更新文本、选中候选和提交查询。
- 对照[Windows 准则](../WINDOWS.md)、[窗口快捷键](../../../clients/windows/src/Park.App/Shell/MainWindow.cs "85eeaea0 · L305")、[站点头部](../../../clients/windows/src/Park.App/Views/SourceHeader.cs)。在 840 epx 前后切换侧栏，紧凑窗与 150% 系统缩放、1.5 倍文字组合复验。物理像素和 epx 分别记录。

### Linux

- GNOME [选择与编辑模式](https://developer.gnome.org/hig/patterns/containers/selection-mode.html)区分批量命令和少数行内编辑。先定义批量作用范围，避免新加一个“全选”却没有对应命令。
- [搜索](https://developer.gnome.org/hig/patterns/nav/search.html)、[视图切换器](https://developer.gnome.org/hig/patterns/nav/view-switchers.html)、[侧栏](https://developer.gnome.org/hig/patterns/nav/sidebars.html)和[键盘](https://developer.gnome.org/hig/guidelines/keyboard.html)用于核对查找、过滤、导航和窗口级按键优先级。
- 本仓当前为 [GTK 桌面预览版](../../PLATFORMS.md#linux)。[标签栈](../../../clients/linux/src/ui/mod.rs "85eeaea0 · L400")与[主窗按键](../../../clients/linux/src/ui/mod.rs "85eeaea0 · L1079")有独立分支。弹窗和播放器在其他窗口时分别验证，不假定主窗的按键处理自动生效。

### Web

- [WCAG 2.2](https://www.w3.org/TR/WCAG22/) 的 1.4.3、1.4.10、2.1.1、2.4.3、2.4.7、2.4.11 和 2.5.8 分别用于对比、回流、键盘、焦点顺序与可见性、遮挡和指针目标。24 × 24 CSS px 是最小目标准则的参照，适用时检查间距、等价目标、行内、用户代理控件和必要呈现等例外。触摸高频控件优先留更宽松的命中区。
- WAI-ARIA APG 的[模态对话框](https://www.w3.org/WAI/ARIA/apg/patterns/dialog-modal/)、[工具栏](https://www.w3.org/WAI/ARIA/apg/patterns/toolbar/)和[组合框](https://www.w3.org/WAI/ARIA/apg/patterns/combobox/)提供键盘交互模式。核对了 W3C 发布的[准则源文](https://w3c.github.io/wcag/guidelines/22/)和 [APG 源文件](https://github.com/w3c/aria-practices/tree/main/content/patterns)。落实时结合原生 [dialog](https://developer.mozilla.org/en-US/docs/Web/HTML/Reference/Elements/dialog) 的打开和关闭时序。
- [History API](https://developer.mozilla.org/en-US/docs/Web/API/History_API/Working_with_the_History_API)区分加入条目、更新当前条目与响应后退。按[Web 准则](../WEB.md)和[现有路由](../../../clients/web/apps/web/src/main.tsx "85eeaea0 · L576")，把可分享的目的地与仅当前访问需要恢复的位置分开。不能把隐私数据为了恢复而额外写进 URL。
