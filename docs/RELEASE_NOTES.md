## 中文

### 新功能

- 聚合搜索可按站点语言自动补充译词，同时保留原词。此选项默认关闭，无痕模式下暂停自动翻译。
- 发现页可开启“优先最新”。有最新列表的站点会优先展示新作品，其他站点保留原来的入口。
- 支持原站收藏的站点可在书架切换查看本地收藏和原站收藏。部分点播视频可显示原站弹幕。
- 网络设置新增自定义 DoH。Windows 需重启应用后生效，Web 管理员可通过 WEB_DOH_URL 配置。

### 改进

- 聚合搜索优先显示精确匹配的作品，再显示标题或标签包含关键词的作品。已隐藏的结果不参与排序。
- Android 首页预览会沿用对应频道保存的筛选条件，支持记住日期范围和部分目录多选项。
- Apple 端可从直播详情封面直接播放。Android 横屏打开部分旧版网页游戏时，画面会按屏幕大小缩放。
- Android 和 Apple 端导入 Cookie 后会显示导入状态，格式错误和保存失败分别提示。

### 修复

- 修复了 iPhone 和 iPad 在全屏、画中画与页面内播放之间切换时可能丢失画面的问题。
- 修复了 Android 小说阅读时段落间距过大和复制时换行异常的问题。翻译失败时会区分限额和保存错误。
- 视频下载续传时，同一线路仅更新播放列表签名或过期时间后，仍可复用校验通过的分片。

### 插件更新

- 每日大赛 0.0.18 适配新版发布页的轮换线路。MissAV 0.0.19 改进登录状态识别。
- Hanime1 0.0.16 改进标签、日期和时长筛选。Iwara 0.0.9 更新列表、分级筛选和预览图。
- 91短剧 0.0.15、黄豆短剧 0.0.15 和黄果短剧 0.0.18 改进了线路切换。
- CamwhoresBay 亚洲录播 0.0.7、Eporner 0.0.14、Pornhub 0.0.19、Rule34Video 0.0.15、XVideos 0.0.15 和 PornPics 0.0.15 增加了榜单或排序选项。
- EroASMR 0.0.6 新增百强榜，色文网 0.0.14 和 Gamcore 0.0.5 增加了排序选项，itch.io 0.0.6 新增 HTML5 游戏目录。

## English

### New

- Aggregate search can add translated terms for each site's language while keeping your original query. This option is off by default and pauses in incognito mode.
- Turn on Prefer latest in Discover to see new releases first on sites with a latest feed. Other sites keep their usual starting page.
- Switch between local and site favorites on the bookshelf where supported. Some on-demand videos can now show timed comments from the site.
- Network settings now accept a custom DNS over HTTPS endpoint. Restart the app on Windows to apply it. Web administrators can set WEB_DOH_URL.

### Improvements

- Aggregate search lists exact matches first, followed by titles and tags containing your keywords. Hidden items no longer affect the order.
- Android home previews use the filters saved for each feed, including date ranges and selections from supported multi-select directories.
- On Apple devices, tap a live stream's cover to start playback. On Android, older web games with a fixed layout now fit the screen better in landscape.
- Android and Apple devices now show when cookies have been imported and distinguish invalid input from a failed save.

### Fixes

- Fixed video disappearing when switching between full screen, picture in picture and inline playback on iPhone and iPad.
- Fixed excessive paragraph spacing and incorrect line breaks in copied text in the Android novel reader. Translation errors now distinguish quota limits from save failures.
- Video downloads can reuse verified segments when only the playlist signature or expiry changes on the same stream.

### Plugin updates

- MRDS 0.0.18 recognizes rotating addresses on the new directory page. MissAV 0.0.19 improves sign-in detection.
- Hanime1 0.0.16 improves tag, date and duration filters. Iwara 0.0.9 updates feeds, content rating filters and preview images.
- 91 Drama 0.0.15, Huangdou 0.0.15 and Huangguo 0.0.18 improve switching between servers.
- CamwhoresBay Asian Recordings 0.0.7, Eporner 0.0.14, Pornhub 0.0.19, Rule34Video 0.0.15, XVideos 0.0.15 and PornPics 0.0.15 add rankings or sorting options.
- EroASMR 0.0.6 adds a top 100 list. Book18 0.0.14 and Gamcore 0.0.5 add sorting options. itch.io 0.0.6 adds an HTML5 game directory.
