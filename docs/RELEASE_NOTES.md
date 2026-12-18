## 中文

### 新功能

- Windows 支持按分类浏览排行榜、逐层打开语音目录，并可在设置中开启站内搜索联想。
- Android 和 Windows 新增备用 DNS 选项。系统无法解析站点或媒体域名时，可通过 HTTPS 向 Google 查询域名。

### 改进

- Android 的下载通知和离线书库会显示下载进度与已传输大小，下载中断后可重试，失败时会提示原因。
- Android 酒馆对话增加头像和消息气泡，向上翻看历史时可以暂停跟随新回复。
- Android 和 Windows 改进站点验证，验证通过后可继续读取原来的页面，保留搜索条件和翻页位置。
- Windows 漫画阅读器支持滚轮翻页和复制单页或多页图片。支持网页播放的站点在原生线路不可用时可打开网页播放器。
- Web 阅读器优先使用已下载的章节，优化了长页滚动位置恢复、窄屏视频播放和触摸操作。

### 修复

- 修复 Android 部分短视频首帧不显示、网页视频无法续播，以及使用系统代理时本地播放可能失败的问题。
- 修复 Windows 调整窗口大小后部分区域无法点击，以及漫画续传时可能混用不同版本图片的问题。
- 修复 Web 离线漫画部分拼图无法加载、未读数量不准确和事件连接中断后未恢复的问题。

### 插件更新

- 禁漫天堂 0.0.18 支持多选分类，区分标签搜索和关键词搜索。iXXX 0.0.21 修复多语言分类目录。
- 谷歌智能镜头 0.0.12 支持分批加载反搜结果，筛选超时时保留原始匹配结果。
- FC2 0.0.14 改进未登录时的搜索提示。黑料网 0.0.13 改进线路识别、搜索翻页和资源地址解析。

### 注意事项

- 备用 DNS 在 Android 默认开启，在 Windows 默认关闭，可在网络设置中更改。查询仅发送域名，不包含页面路径或登录信息。
- 在 Android 和 Linux 上用本地文件替换第三方站点时，确认后会重置该站点的设置和登录状态。书库、进度和下载会保留。

## English

### New

- Windows now lets you browse rankings by category, navigate folders in audio collections and turn on site search suggestions in Settings.
- Android and Windows now offer fallback DNS. If the system cannot resolve a site or media domain, the app can query Google over HTTPS.

### Improvements

- Android download notifications and the offline library now show progress and bytes transferred. Interrupted downloads can retry, and failures show a reason.
- Android tavern conversations now show avatars and chat bubbles. Scrolling up pauses automatic scrolling as replies arrive.
- Android and Windows can resume the original page after site verification while keeping search filters and the current page number.
- The Windows comic reader supports mouse wheel navigation and copying one or more pages. Supported sites can open a web player when native playback is unavailable.
- The web reader now prefers downloaded chapters. Long pages restore their scroll position more reliably, and video controls work better on narrow touchscreens.

### Fixes

- Fixed missing first frames in some Android short videos, web videos failing to resume and local playback failures when using a system proxy.
- Fixed unresponsive areas after resizing the Windows app and prevented resumed comic downloads from mixing different versions of an image.
- Fixed missing tiles in offline web comics, inaccurate unread counts and event connections failing to reconnect.

### Plugin updates

- JM 0.0.18 supports multiple category filters and separate tag and keyword searches. iXXX 0.0.21 fixes category browsing across languages.
- Google Lens 0.0.12 loads more matches in batches and keeps the original results if filtering times out.
- FC2 0.0.14 improves search messages for signed-out users. Heiliao 0.0.13 improves mirror selection, search pagination and media link handling.

### Notes

- Fallback DNS is on by default on Android and off by default on Windows. You can change it in network settings. Queries include only the domain name, with no page path or sign-in data.
- On Android and Linux, confirming a local file replacement for a third-party site resets its settings and sign-in state. Your library, progress and downloads are preserved.
