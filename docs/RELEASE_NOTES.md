## 中文

### 新功能

- iPhone、iPad 和 macOS 可使用原生客户端浏览站点、管理书库和阅读作品。Linux 桌面预览版提供 Ubuntu 26.04 x86_64 安装包。
- Android、Apple、Windows 和 Web 可直接阅读本地漫画文件夹，每个子文件夹对应一本书，原文件保持只读。
- Apple、Windows、Linux 和 Web 的站点列表可跳到指定页。Web 支持批量启停站点、调整顺序和更改发现分组。
- Windows 和 Linux 的酒馆支持从中间消息创建分支、编辑和回滚。Web 可单独保存并导出一段会话。
- Linux 漫画阅读器可拆分宽页、调整翻页区域，并设置灰度、反色、暖色和亮度。

### 改进

- 首次打开页面时，加载指示器居中显示在内容区。刷新和翻页时保留已有内容。
- Android 短视频在拖动时继续播放，松手切换，页面停稳后再更新观看历史。
- Android 小说可在调整字号和行距时预览排版，漫画阅读器改进了双页显示、缩放和翻页。
- 作品详情按组展示标签。图片反搜可先裁剪图片，再选择一个或多个服务查找出处。
- 视频拖动时可预览进度，长按加速后松手恢复原倍速。直播弹幕会避开播放控件。
- Android 音声可从文件目录选择曲目，按字幕跳转。Web 重新打开音声时会恢复专辑曲目和时间轴。
- 备份可用密码加密，仍可导入旧版明文备份。Web 支持通过 Docker Hub 或 GHCR 部署稳定版。

### 修复

- 修复 Android 漫画预加载完成后翻页或退出阅读时可能闪退的问题。
- 修复 Android 音声开始播放后进度可能不更新的问题。
- 修复 Windows 在收到较早的阅读进度时可能无法继续写入书库的问题，并改进收藏和历史的媒体类型识别。
- 修复 Windows 切换分区后筛选范围和选中状态不一致的问题。
- 修复游戏按键在隐藏控制区或窗口失去焦点后可能保持按下的问题。

### 插件更新

- 禁漫天堂 0.0.23 改用原站最新列表，修正后续页面的加载顺序。

## English

### New

- Native apps for iPhone, iPad and macOS let you browse sites, manage your library and read works. The Linux desktop preview is available for Ubuntu 26.04 x86_64.
- Android, Apple devices, Windows and Web can open local comic folders. Each subfolder appears as a book, and the original files remain read-only.
- Jump to a specific page in site listings on Apple devices, Windows, Linux and Web. On Web, you can also enable, disable, reorder and regroup multiple sites at once.
- In Tavern on Windows and Linux, you can branch from an earlier message, edit messages and roll back a conversation. Web can save and export a single conversation.
- The Linux comic reader can split wide pages, customize tap zones and adjust grayscale, color inversion, warmth and dimming.

### Improvements

- Loading indicators now appear in the center of the content area when a page first opens. Existing content stays visible during refreshes and pagination.
- On Android, short videos keep playing as you drag. Release to switch videos. Watch history updates once the page settles.
- Preview font size and line spacing changes in the Android novel reader. The comic reader improves two-page layouts, zooming and page turns.
- Work details now group related tags. Crop an image before searching for its source with one or more reverse image search services.
- Preview the playback position while seeking and release a long press to return to the previous speed. Live comments stay clear of playback controls.
- On Android, pick audio tracks from the file list or jump to a subtitle. Web restores the album track list and timeline when you reopen an audio work.
- Backups support password encryption and can still import older unencrypted files. You can deploy the stable Web release from Docker Hub or GHCR.

### Fixes

- Fixed a crash on Android when turning pages or leaving the comic reader after pages finished preloading.
- Fixed an issue on Android where audio progress could stop updating after playback started.
- Fixed a Windows issue where an older progress update could block subsequent library writes. Favorites and history now identify media types more reliably.
- Fixed inconsistent filters and selection when switching sections in Windows.
- Fixed game controls that could remain pressed after hiding the controls or switching away from the window.

### Plugin updates

- JMComic 0.0.23 now uses the site's latest releases list and loads subsequent pages in the correct order.
