## 中文

### 新功能

- 五端统一新版排行榜，支持区分市场与站点榜单、按作品、女优、分类或卖家类型浏览，支持行内筛选项、显隐已屏蔽内容及按分区配置详情和搜索站点。
- Windows 新增音声后台播放迷你控制栏和收藏更新列表，可在书库查看新章节并直接打开或加入下载队列；Android、Apple、Windows、Linux 和 Web 进一步统一站内与聚合搜索联想，尊重无痕模式与排除站点设置。
- Linux 新增离线安装内置标签词包、列表与网格目录切换，以及指定章节和读到此处标记已读的入口。

### 改进

- 优化长章节下载、封面缓存、标签词包查找、屏蔽规则匹配和流式备份的速度与内存占用，减少后台备份与高频刷新的卡顿。
- 改善多端大字号、窄屏与主题对比度体验：Android 统一阅读器纸张与状态栏明暗对比并完整显示长标题和酒馆多会话信息；Windows 优化短窗与窄窗书架、下载行和操作栏布局；Linux 改善深浅主题对比度与全屏自动隐藏控制栏；Web 优化漫画翻页条、酒馆短屏布局、选文浮栏和字幕时间轴可读性。
- Web 漫画导出改为逐页流式生成，导出前可预览页数与体积上限并支持调整每卷页数，超限时可直接重选分卷重试。
- Apple 优化多窗口书库刷新、同站下载额度复用、省流模式封面缓存与音声目录字幕索引。

### 修复

- 修复 Android 漫画末页返回详情时阅读位置回退、进度保存失败无提示、移出最近任务后失败下载持续占用唤醒锁，以及音声暂停后仍轮询的问题。
- 修复 Windows 历史记录打开本地漫画和酒馆会话失败、切换标签时后台播放自动切集抢占当前页面、文章内视频无法播放或续播、酒馆离页丢草稿，以及窗口关闭准备失败导致标签页空白的问题。
- 修复 Linux 从首页进入详情缺失章节与下载入口、反复进出长会话导致内存持续增长、横封导致宽屏书架退化为单列、撤销操作误报成功，以及网页视频线路无法打开和快照绕过屏蔽规则的问题。
- 修复 Web 竖屏虚拟手柄遮挡游戏画面与离屏仍持续刷新、日漫模式页码反排、工具栏收起后压住下一章按钮、播放进度触发整库重复拉取，以及直播录制清单体积膨胀与无详情短视频无法播放的问题。
- 修复删除下载任务最后一个未完成章节后状态仍停留在失败或暂停，以及按章删除后已下载体积累计不准确的问题。

## English

### New

- Unified rankings across all five platforms with separate market and site boards, work, actress, genre and seller views, inline filter options, a toggle for blocked items, and per-category detail and search site preferences.
- Windows adds a background audio mini player bar and a favorites updates view to open or queue newly discovered chapters. Search suggestions across Android, Apple, Windows, Linux and Web now cover both site and aggregate search while respecting incognito mode and excluded sites.
- Linux adds offline installation for bundled tag packs, list and grid directory switching, and actions to mark specific chapters or chapters up to the current position as read.

### Improvements

- Improved performance and memory usage for long-chapter downloads, cover caching, tag dictionary lookups, block rule matching and streaming backups, reducing stalls during background backups and frequent refreshes.
- Improved large-font, narrow-screen and theme contrast across platforms: Android aligns paper and status bar contrast while preserving long titles and session details; Windows refines compact shelf, download row and toolbar layouts; Linux improves theme contrast and auto-hiding fullscreen controls; Web improves comic pager layout, compact chat screens, text selection bars and subtitle timelines.
- Web comic PDF export now streams pages incrementally, previews page counts and volume limits before exporting, and lets you adjust pages per volume and retry directly when a volume limit is exceeded.
- Apple improves multi-window library updates, per-site download slot reuse, data-saving cover caching and voice directory subtitle indexing.

### Fixes

- Fixed Android issues where returning from the last comic page reverted reading progress, failed progress saves showed no prompt, failed downloads kept holding a wake lock after swiping the app away, and paused audio kept polling.
- Fixed Windows issues with opening local comics and tavern sessions from history, background playback auto-advancing into another tab, article videos failing to play or resume, lost tavern drafts on exit, and blank tabs when shutdown preparation failed.
- Fixed Linux issues where opening details from home cards hid chapters and downloads, reopening long tavern sessions leaked memory, landscape covers collapsed wide shelves to one column, failed undo actions still reported success, web video streams failed to open, and cached snapshots bypassed block rules.
- Fixed Web issues where portrait virtual controls covered the game screen and kept refreshing offscreen, manga page numbers reversed order, hidden toolbars blocked the next-chapter button, playback progress triggered full library reloads, live recording manifests grew excessively, and short videos without a detail method failed to play.
- Fixed download tasks staying stuck in a failed or paused state after removing the last incomplete chapter, and inaccurate downloaded size totals after deleting individual chapters.
