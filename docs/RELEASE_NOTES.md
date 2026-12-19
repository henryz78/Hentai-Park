## 中文

### 新功能

- 反向搜图支持在隔离浏览器中完成上传和验证，并可继续加载更多候选结果。
- Web、Windows、Linux 和 Apple 客户端完善站点浏览、动态筛选与反向搜图流程。

### 改进

- 支持按应用版本范围安装和运行站点插件，超出范围的插件会暂停运行并保留用户数据。
- 应用更新检查可查看另一个候选版本，并在正式版低于当前版本时提示版本回退。
- 改进站点验证、资源访问、翻译响应和 Web 文本处理，减少验证卡住及内容读取失败。
- 动态筛选支持多选、选项搜索，并保留旧版本保存的筛选值。

### 修复

- 修复反向搜图上传后结果地址校验不严格、重复加载和分页续载异常。
- 修复 E-Hentai 切换站点设置后列表项目可能打开错误画廊的问题。
- 修复 PixiBB 标签请求重复和标签较多时加载缓慢的问题。
- 修复百度验证码结果未被明确提示，以及 Google Lens 结果模式失效的问题。

### 插件更新

- 谷歌智能镜头 0.0.13 修复当前结果页参数。
- 百度 0.0.9 增加验证码提示。
- E-Hentai 0.0.26 保留原站画廊地址。
- PixiBB 0.0.10 改进标签解析和并发加载。

### 注意事项

- 站点验证、反向搜图和部分翻译功能仍取决于第三方站点的可用性。
- 超出当前应用版本范围的已安装插件会暂停运行，不会删除设置、Cookie 或其他站点数据。

## English

### New

- Reverse image search can complete uploads and verification in an isolated browser, then load more candidates.
- Web, Windows, Linux and Apple clients improve site browsing, dynamic filters and reverse image search.

### Improvements

- Plugins can declare an application version range. Out-of-range plugins are paused while their user data is kept.
- App update checks can show an alternate candidate and warn when the stable release would be a downgrade.
- Site verification, resource loading, translation responses and Web text handling are more reliable.
- Dynamic filters support multiple selections and option search while preserving values saved by older versions.

### Fixes

- Fixed loose result URL checks, duplicate loads and continuation errors after reverse image uploads.
- Fixed E-Hentai list items opening the wrong gallery after changing the site setting.
- Fixed duplicate PixiBB tag requests and slow loading with many tags.
- Fixed unclear Baidu verification results and Google Lens result mode handling.

### Plugin updates

- Google Lens 0.0.13 fixes current result page parameters.
- Baidu 0.0.9 adds a verification message.
- E-Hentai 0.0.26 keeps the gallery origin in list items.
- PixiBB 0.0.10 improves tag parsing and concurrent loading.

### Notes

- Site verification, reverse image search and some translation features still depend on third-party service availability.
- Installed plugins outside the current application version range are paused. Their settings, cookies and other site data are kept.
